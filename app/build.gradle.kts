plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.chaquo.python")
}

android {
    namespace = "com.coda.mobileui"
    compileSdk = 36

    defaultConfig {
        // 默认是 dev；正式版在下方按变体单独指定，两种任务一起运行也不会串包名。
        applicationId = providers.gradleProperty("codaDevApplicationId").orElse("com.coda.dev").get()
        minSdk = 26
        targetSdk = 28
        // 版本号遵循语义化版本（SemVer）：MAJOR.MINOR.PATCH。
        //   PATCH：缺陷修复、内部重构、构建与资源调整，以及既有能力的实现替换（用户可见能力不变）。
        //   MINOR：新增一条独立、完整的向后兼容功能线。
        //   MAJOR：出现不向后兼容的变更，并在提交信息里写明破坏点。
        // 前两位数字不随日常提交递增：升级必须能在提交信息里说清依据，且一次只升最低必要的那一位。
        // versionCode 与 versionName 同步递增，只增不减（覆盖安装依赖它单调）。
        //
        // 允许 CI 用 -PcodaVersionCode/-PcodaVersionName 覆盖，Tag 打包即用 Tag 号。
        // 本地默认号刻意不走时间序列（OCR low #26）：CI 的 dev/正式号由
        // tools/version-code.py 按时间算，量级已是数千万；本地若也按时间算，
        // 每次构建都变号，增量构建会反复失效。代价是本地包不能覆盖安装 CI 包，
        // 需要覆盖时显式传号：
        //   -PcodaVersionCode=$(python3 tools/version-code.py --channel dev)
        versionCode = (
            project.findProperty("codaVersionCode")?.toString()?.toIntOrNull()
                ?: System.getenv("CODA_VERSION_CODE")?.toIntOrNull()
        )?.also { require(it > 0) { "versionCode must be positive, got $it" } }
            ?: 28
        // 本地默认版本名不带后缀；Tag 与 CI 的版本名仍由 -PcodaVersionName 覆盖。
        versionName = project.findProperty("codaVersionName")?.toString() ?: "0.0.0"
        // Personal Agent 内核只提供 Python 3.12 的 64 位 Chaquopy 运行时。
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }
    signingConfigs {
        // 只有本地或 CI 提供密钥时才创建 release 签名配置。
        // 缺密钥不再静默回落 debug：仓库内的 coda-debug.jks 口令是公开的 "android"，
        // 任何人都能用它签出一个「可覆盖安装」的包，等于没有签名防线。
        val ksPath = System.getenv("CODA_KEYSTORE_PATH")
        if (!ksPath.isNullOrBlank()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("CODA_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("CODA_KEY_ALIAS")
                keyPassword = System.getenv("CODA_KEY_PASSWORD")
                // 见下方 debug 配置里的说明：三个签名方案全部显式打开。
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
        // 固定调试密钥。CI 每次在全新 runner 上自动生成一把临时 debug keystore，签名一次一换，
        // 上一版装得上、下一版装不上，也没法覆盖安装；这里固定成仓库自带密钥，本机与 CI 一致。
        val repoDebug = rootProject.file("keystore/coda-debug.jks")
        if (repoDebug.isFile) {
            getByName("debug").apply {
                storeFile = repoDebug
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
                // minSdk 26 时 AGP 默认只写 v2 签名，v1（JAR 签名）不生成；
                // 而只认 META-INF/*.RSA 那一套的检查工具（jarsigner -verify、部分签名查看器）
                // 会把这种包判成"未签名"。这里三个方案全开：v1 给老工具看，v2 给 Android 7+ 用，
                // v3 给新版系统做密钥轮换校验。签名者始终是仓库内那把固定密钥。
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            // 缺正式密钥时不再静默用公开的 debug 密钥签名。校验放在任务执行前而不是配置阶段：
            // 配置阶段抛异常会让 debug 构建与单元测试也一起跑不起来。
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            // 正式发行版：只从正式 Release 取更新（GitHub 的 releases/latest 会自动跳过 prerelease）
            buildConfigField("String", "UPDATE_CHANNEL", "\"release\"")
        }
        debug {
            // dev 预览版：只从固定的 dev-latest 预发行版取更新
            buildConfigField("String", "UPDATE_CHANNEL", "\"dev\"")
        }
    }
    buildFeatures {
        // 更新检查要读 BuildConfig.VERSION_CODE / UPDATE_CHANNEL / 仓库地址
        buildConfig = true
        // 界面全部迁到 Jetpack Compose（#1136）。
        compose = true
    }
    lint {
        // targetSdk 固定 28 是本项目的有意选择，按项关掉这条政策告警，其余致命检查保留。
        disable += "ExpiredTargetSdkVersion"
        // 文本报告落到稳定路径：AGP 内部的 lint_intermediate_text_report 目录结构
        // 随版本变化，tools/lint.sh 按那个路径找报告会失效。
        textReport = true
        textOutput = rootProject.file("build/lint-reports/android-lint.txt")
    }
    androidResources {
        // 网关程序与插件是不压缩的二进制：被 AAPT 再压一遍只会带来两个坏处——
        // openFd 拿不到长度（回退成整包读一遍）、以及解压流写盘时更容易出半截文件。
        // 管理面板（management.html）同理：它要被完整释放到网关目录，不进压缩层。
        noCompress += listOf("cli-proxy-api", "so", "html")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            // 纯逻辑单测跑在 JVM 上，不愿为 android.* 桩方法单独写 mock；
            // 让未实现的桩返回默认值，测试只触碰真正的纯函数。
            isReturnDefaultValues = true
            // Robolectric 离屏截图/Compose 渲染测试需要真实的 res/assets。
            isIncludeAndroidResources = true
        }
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.applicationId.set(providers.gradleProperty("codaReleaseApplicationId").orElse("com.coda.mobile"))
    }
}

chaquopy {
    defaultConfig {
        version = "3.12"
        pip {
            install("-r", "../kernel/maibot-lite/requirements-lite.txt")
            // pydantic-core 没有 Android 轮子，由 CI 交叉编译后放到这里。
            options("--find-links", file("wheels").absolutePath)
        }
    }
    sourceSets {
        getByName("main") {
            srcDirs(
                layout.buildDirectory.dir("maibot-core").get().asFile.absolutePath,
            )
        }
    }
}

val syncMaibotCore by tasks.registering(Exec::class) {
    workingDir = rootProject.projectDir
    commandLine("bash", "tools/sync-maibot-core.sh")
    // 声明输入：否则只要 build/maibot-core 存在，任务就永远 UP-TO-DATE，
    // 脚本或内核源码（含 requirements-lite.txt）改动都会被忽略，打包进去的是过期的 Python 载荷。
    // 脚本支持用 MAIBOT_CORE_SOURCE 覆盖源树，这里按同一来源声明输入。
    inputs.file(rootProject.file("tools/sync-maibot-core.sh"))
    inputs.dir(
        System.getenv("MAIBOT_CORE_SOURCE")?.let { rootProject.file(it) }
            ?: rootProject.file("kernel/maibot-lite"),
    )
    outputs.dir(layout.buildDirectory.dir("maibot-core"))
}

tasks.named("preBuild").configure {
    dependsOn(syncMaibotCore)
}

// Chaquopy 的源码合并任务直接读 build/maibot-core；Gradle 9 要求显式声明这层依赖，
// 否则会以「使用了别的任务的输出却没声明依赖」直接失败（CI 在 mergeDebugPythonSources 上报过）。
// 按 Chaquopy 具体的任务名形态匹配（merge/extract/install + …PythonSources/Assets/Requirements），
// 不再用裸的 "Python" 子串，避免把名字里恰含 Python 的无关任务也挂上依赖。
val pythonCoreTask = Regex("^(merge|extract|install).*Python(Sources|Assets|Requirements)$")
tasks.configureEach {
    if (pythonCoreTask.matches(name)) dependsOn(syncMaibotCore)
}

// 生产代码使用 JDK 17，与字节码目标一致；单元测试的 JDK 21 在下方单独配置。
kotlin {
    jvmToolchain(17)
}

dependencies {
    // ---- Jetpack Compose（#1136）----
    // BOM 与 backdrop 1.0.2 对齐到 Compose 1.10.0（material3 1.4.0），
    // backdrop 1.0.2 的 Kotlin stdlib 是 2.2.21，能被 Kotlin 2.2.20 编译器读取。
    val composeBom = platform("androidx.compose:compose-bom:2025.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    // 玻璃/模糊：Kyant0/AndroidLiquidGlass（Apache-2.0），替代手写位图模糊。
    implementation("io.github.kyant0:backdrop:1.0.2")

    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.13.0")
    // AI 回复的 Markdown 渲染（加粗、列表、代码块、引用、链接等）
    implementation("io.noties.markwon:core:4.6.2")
    // 删除线：core 不包含，需要扩展。
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    // 表格与任务列表：只注册 CorePlugin + 删除线时，GFM 表格会退化成一行竖线文本，
    // `- [ ]` 也只是普通列表项（#109）。
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-tasklist:4.6.2")
    // 网络层：WebSocket（豆包语音反代）、multipart 上传（ASR 转写）、
    // 超时与取消。之前用裸 HttpURLConnection，豆包那条要走 WebSocket，
    // 手写握手与帧掩码不值得，直接上 OkHttp。
    // 4.12.0 是最后一个支持 API 21+ 的稳定版，minSdk 26 完全覆盖。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Shizuku：借已授权的 shell 身份做屏幕操作、开无障碍、起虚拟窗口。
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // 协程：把后台任务（转写、录音收尾、超时兜底）从散落各处的
    // Thread + Handler.postDelayed 收敛到 structured concurrency。
    // 之前每个调用点各写一份 Thread{} 和 postDelayed，生命周期没人管，
    // 页面销毁后回调还可能打到已拆的 View 上。
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // 单元测试：端点归一化、路径/链接越界判定这类纯逻辑不依赖设备，直接在 JVM 上跑。
    testImplementation("junit:junit:4.13.2")
    // 让解析类逻辑能在 JVM 上真跑 org.json，而不是对着 android.jar 的桩断言
    testImplementation("org.json:json:20240303")
    // Robolectric + Compose UI 测试：离屏渲染真实 Activity/Composable 成位图（无模拟器环境用）。
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// 单元测试：Robolectric 4.18.1 需要 native runtime；本机离线依赖目录可用
// -ProbolectricDepsDir=... 传入（CI 不传时由 Robolectric 自己按需下载）。
// CI 的单测步骤用 -x installDebugPythonRequirements 跳过 Chaquopy 的 pip 安装；
// 但 isIncludeAndroidResources=true 后单测需要打包 debug 资源，会触发
// generateDebugPythonRequirementsAssets。该任务要求 build/python/pip/<variant> 目录存在
// （平时由 installDebugPythonRequirements 创建），这里在执行前补建空目录，避免 CI 失败。
val pythonRequirementsAssets = Regex("generate(\\w+)PythonRequirementsAssets")
tasks.matching { pythonRequirementsAssets.matches(it.name) }.configureEach {
    val variant =
        requireNotNull(pythonRequirementsAssets.find(name)) {
            "任务名不符合 generate<Variant>PythonRequirementsAssets：$name"
        }.groupValues[1]
    val pipDir = layout.buildDirectory.dir("python/pip/${variant.replaceFirstChar { it.lowercase() }}")
    // 在配置期就建好目录：Gradle 在任务 action（含 doFirst）之前就会校验输入目录是否存在，
    // 放到 doFirst 里对声明为 @InputDirectory 的任务无效（OCR low）。
    pipDir.get().asFile.mkdirs()
}

tasks.withType<Test>().configureEach {
    // backdrop:1.0.2 ships Java 21 bytecode loaded by Robolectric; keep tests on JDK 21 while production targets 17.
    javaLauncher.set(
        javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(21)
        },
    )
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    maxHeapSize = "3g"
    rootProject.findProperty("robolectricDepsDir")?.toString()?.let { dir ->
        systemProperty("robolectric.offline", "true")
        systemProperty("robolectric.dependency.dir", rootProject.file(dir).absolutePath)
    }
    rootProject.findProperty("shotsOutDir")?.toString()?.let { dir ->
        outputs.upToDateWhen { false }
        systemProperty("shots.outDir", rootProject.file(dir).absolutePath)
    }
}

// release 必须用正式密钥签名：仓库内 keystore/coda-debug.jks 的口令是公开的 "android"，
// 任何人都能用它签出一个「可覆盖安装」的包，用它发 release 等于没有签名防线。
// OCR #819：不能只拦 package/assemble——bundleRelease 等其它 release 产物任务会绕过检查，
// 用公开口令的 debug 密钥签出 AAB。这里匹配一切 release 打包/签署任务（package* / assemble* /
// bundle* / sign* 且以 Release / ReleaseBundle / ReleaseApk 结尾），覆盖此前漏网的
// signReleaseBundle、packageReleaseBundle；并在执行前校验全部签名环境变量与密钥库文件，
// debug 与测试不受影响。
val signingProjectDir = project.projectDir
tasks
    .matching {
        val n = it.name
        (n.startsWith("package") || n.startsWith("assemble") ||
            n.startsWith("bundle") || n.startsWith("sign")) &&
            (n.endsWith("Release") || n.endsWith("ReleaseBundle") || n.endsWith("ReleaseApk"))
    }.configureEach {
        doFirst {
            val ksPath = System.getenv("CODA_KEYSTORE_PATH")
            val missing =
                listOf(
                    "CODA_KEYSTORE_PATH" to ksPath,
                    "CODA_KEYSTORE_PASSWORD" to System.getenv("CODA_KEYSTORE_PASSWORD"),
                    "CODA_KEY_ALIAS" to System.getenv("CODA_KEY_ALIAS"),
                    "CODA_KEY_PASSWORD" to System.getenv("CODA_KEY_PASSWORD"),
                ).filter { it.second.isNullOrBlank() }.map { it.first }
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "release 构建需要正式签名：缺少环境变量 ${missing.joinToString(" / ")}。" +
                        "仓库内 debug 密钥口令公开，不能用于 release；" +
                        "本机需要可安装的调试包请用 assembleDebug。",
                )
            }
            val resolvedPath = ksPath!!
            // 不能写 java.io.File：Gradle Kotlin DSL 里 `java` 会先命中 Project 的
            // java 扩展访问器，`java.io` 变成未解析引用（CI 脚本编译错误）。
            // kotlin-dsl 默认隐式 import java.io.*，直接用 File 即可。
            val ks = File(resolvedPath)
            val ksFile = if (ks.isAbsolute) ks else File(signingProjectDir, resolvedPath)
            if (!ksFile.isFile) {
                throw GradleException(
                    "release 构建需要正式签名：CODA_KEYSTORE_PATH 指向的密钥库不存在：$resolvedPath",
                )
            }
        }
    }
