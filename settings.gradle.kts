pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        // 镜像兜底（#881 CI）：官方源偶发解析失败时，Gradle 会按顺序继续试后面的
        // 仓库，而不是直接放弃。镜像只作兜底，官方源在前保证内容优先来自官方。
        maven("https://mirrors.cloud.tencent.com/gradle/") {
            name = "TencentGradlePlugins"
        }
        maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/") {
            name = "TencentMavenPublic"
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/") {
            name = "TencentMavenPublic"
        }
    }
}
rootProject.name = "ZCodeMobileUI"
include(":app")
