package com.coda.mobileui.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * GitHub 集成：OAuth 设备码登录 + 基础 REST 调用（仓库 / 分支 / PR）。
 * 设备流不需要 Client Secret；访问令牌存本地 SharedPreferences。
 * 所有回调都会切到主线程。
 */
object GitHub {
    /** OAuth App 的公开 Client ID（设备流安全，可内置）。 */
    private const val CLIENT_ID = "Ov23liMFnKusjVXcXfb0"
    private const val SCOPE = "repo read:user"
    private const val UA = "Coda-Android"
    private const val PREFS = "github_bridge"

    /**
     * PR 是否已合并。
     *
     * `merged_at` 在未合并时是 JSON null，而 org.json 的 optString 会把 null 变成 ""，
     * 直接判 isNotEmpty() 会把每个未合并 PR 都标成已合并。必须先判 null。
     */
    private fun mergedOf(p: org.json.JSONObject): Boolean =
        p.optBoolean("merged", false) ||
            (!p.isNull("merged_at") && p.optString("merged_at").isNotEmpty())

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    private fun ui(block: () -> Unit) {
        main.post(block)
    }

    // ---------------------------------------------------------------- 令牌存储
    fun token(ctx: Context): String? = prefs(ctx).getString("token", null)?.takeIf { it.isNotEmpty() }

    fun loginName(ctx: Context): String? = prefs(ctx).getString("login", null)?.takeIf { it.isNotEmpty() }

    /**
     * 会话代际：logout() 时自增。设备流/用户信息等网络请求开始前记录代际，
     * 写回令牌前比对；期间若发生过登出就丢弃这次写入，
     * 避免在途请求把用户刚清掉的令牌又补回去、撤销退出登录。
     */
    @Volatile
    private var sessionGen = 0

    /**
     * 退出登录。OCR #819：commit 是同步磁盘写，不能在主线程点击回调里直接做，
     * 整体挪到后台；清除失败要如实回调给调用方，不能在令牌还活着时提示「已断开」。
     * 回调在主线程执行，参数为是否完全清除成功。
     */
    fun logout(
        ctx: Context,
        done: ((Boolean) -> Unit)? = null,
    ) {
        // 先作废 PR 缓存：否则换号后抽屉里还会显示上一个账号的 PR。
        invalidatePullCache()
        // 会话代际自增：此刻起任何在途请求的 store 结果都应被丢弃，
        // 否则设备流/用户信息请求可能把刚清掉的令牌又写回去。
        sessionGen++
        val appCtx = ctx.applicationContext
        Bg.run {
            // 用 commit 而不是 apply：清不掉令牌必须能被发现，否则用户以为已退出，
            // 实际推送仍带着旧 token。
            val cleared = prefs(appCtx).edit().clear().commit()
            if (!cleared) AppLog.w("GitHub", "清除本地 GitHub 令牌失败，退出登录未完全生效")
            // 容器里的 hosts.yml/.gitconfig 必须同步清理，否则旧令牌留在 rootfs 里，
            // git push 仍会带着它去认证。清理失败必须上报，不能谎称已完全断开。
            val synced = runCatching { LinuxEnv(appCtx).syncGitHubCredentials() }.isSuccess
            if (!synced) AppLog.w("GitHub", "容器内 GitHub 凭据清理失败，旧令牌可能仍留在 hosts.yml/.gitconfig")
            done?.let { cb -> ui { cb(cleared && synced) } }
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun store(
        ctx: Context,
        token: String,
        login: String?,
    ) {
        val previous = loginName(ctx)
        // login 为 null 表示「只刷新 token」：保留已保存的登录名，
        // 写成空串会让重新登录后账号名短暂丢失、容器凭证 login 为空。
        // OCR #819：首次登录（设备流 login=null 且无历史名）时干脆不写 login 键，
        // 键保持缺失，等 fetchUser 补真名；写空串会让后续 token-only 刷新
        // 永远把空串当「已保存的名字」保留下来。
        val effectiveLogin = login ?: previous
        prefs(ctx)
            .edit()
            // TODO: 令牌目前明文存入 SharedPreferences，应改用 EncryptedSharedPreferences / Android Keystore，
            //  并确保 android:allowBackup / 备份规则排除该 prefs 文件。
            .putString("token", token)
            .apply { if (effectiveLogin != null) putString("login", effectiveLogin) }
            .apply()
        // 换了账号就作废旧缓存，避免把上一个账号的 PR 当成当前账号的。
        if (previous != null && previous != effectiveLogin) invalidatePullCache()
        // 登录/换号成功即把凭据推进容器，不用等下次 App 重启：
        // 此前只有启动时同步一次，登录完成后容器里还是旧凭据（或没有凭据）。
        // 同步失败要留日志，避免 UI 报告登录成功而容器里仍是旧凭据。
        if (!runCatching { LinuxEnv(ctx).syncGitHubCredentials() }.isSuccess) {
            AppLog.w("GitHub", "容器内 GitHub 凭据同步失败，容器可能仍使用旧令牌或无凭据")
        }
    }

    // ---------------------------------------------------------------- 设备流
    data class DeviceCode(
        val deviceCode: String,
        val userCode: String,
        val verificationUri: String,
        val interval: Int,
        val expiresIn: Int,
    )

    fun requestDeviceCode(cb: (Boolean, DeviceCode?, String?) -> Unit) {
        Bg.run {
            val result =
                try {
                    val resp =
                        postForm(
                            "https://github.com/login/device/code",
                            "client_id=" + enc(CLIENT_ID) + "&scope=" + enc(SCOPE),
                            null,
                        )
                    val j = JSONObject(resp)
                    val dc = j.optString("device_code")
                    if (dc.isEmpty()) {
                        Triple(false, null, j.optString("error_description").ifEmpty { "申请设备码失败" })
                    } else {
                        Triple(
                            true,
                            DeviceCode(
                                deviceCode = dc,
                                userCode = j.optString("user_code"),
                                verificationUri = j.optString("verification_uri", "https://github.com/login/device"),
                                interval = j.optInt("interval", 5),
                                expiresIn = j.optInt("expires_in", 900),
                            ),
                            null,
                        )
                    }
                } catch (e: Throwable) {
                    Triple(false, null, e.message ?: "网络错误")
                }
            ui { cb(result.first, result.second, result.third) }
        }
    }

    /** 单次轮询。status：ok / pending / slow_down / expired / denied / error。 */
    fun pollAccessToken(
        ctx: Context,
        deviceCode: String,
        cb: (String, String?, String?) -> Unit,
    ) {
        // 请求前记录会话代际，写回令牌前比对，防止在途请求撤销登出。
        val genAtStart = sessionGen
        Bg.run {
            var status = "error"
            var token: String? = null
            var message: String? = null
            try {
                val resp =
                    postForm(
                        "https://github.com/login/oauth/access_token",
                        "client_id=" + enc(CLIENT_ID) +
                            "&device_code=" + enc(deviceCode) +
                            "&grant_type=" + enc("urn:ietf:params:oauth:grant-type:device_code"),
                        null,
                    )
                val j = JSONObject(resp)
                val t = j.optString("access_token")
                if (t.isNotEmpty()) {
                    token = t
                    status = "ok"
                } else {
                    when (val err = j.optString("error")) {
                        "authorization_pending" -> {
                            status = "pending"
                        }

                        "slow_down" -> {
                            status = "slow_down"
                        }

                        "expired_token" -> {
                            status = "expired"
                            message = "设备码已过期，请重新登录"
                        }

                        "access_denied" -> {
                            status = "denied"
                            message = "授权被拒绝"
                        }

                        else -> {
                            status = "error"
                            message = j.optString("error_description").ifEmpty { err }
                        }
                    }
                }
                if (status == "ok" && token != null) {
                    // 期间登出过就不要把新令牌写回，避免撤销用户的退出操作。
                    if (sessionGen == genAtStart) store(ctx, token, null)
                }
            } catch (e: Throwable) {
                message = e.message ?: "网络错误"
            }
            val st = status
            val tk = token
            val msg = message
            ui { cb(st, tk, msg) }
        }
    }

    // ---------------------------------------------------------------- 用户
    data class GhUser(
        val login: String,
        val name: String?,
        val avatarUrl: String?,
    )

    fun fetchUser(
        ctx: Context,
        cb: (Boolean, GhUser?, String?) -> Unit,
    ) {
        // 先取会话代际再取令牌：若之后发生登出，store 前比对会丢弃结果；
        // 若登出已先发生，token 为空会直接返回，避免把旧令牌写回。
        val genAtStart = sessionGen
        val token = token(ctx) ?: return ui { cb(false, null, "未登录") }
        Bg.run {
            try {
                val j = JSONObject(get("https://api.github.com/user", token))
                val u =
                    GhUser(
                        login = j.optString("login"),
                        // JSON null 用 isNull 判定：optString 会把 null 转成 "null" 字面量。
                        name = j.optString("name").takeIf { it.isNotEmpty() && !j.isNull("name") },
                        avatarUrl = j.optString("avatar_url").takeIf { it.isNotEmpty() && !j.isNull("avatar_url") },
                    )
                // 期间登出过就不要写回，避免把刚清掉的令牌/账号又补回来。
                if (sessionGen == genAtStart) store(ctx, token, u.login)
                ui { cb(true, u, null) }
            } catch (e: Throwable) {
                ui { cb(false, null, e.message ?: "网络错误") }
            }
        }
    }

    // ---------------------------------------------------------------- 仓库 / 分支 / PR
    data class Repo(
        val fullName: String,
        val name: String,
        val owner: String,
        val description: String?,
        val privateRepo: Boolean,
        val defaultBranch: String?,
        val pushedAt: String?,
    )

    data class Branch(
        val name: String,
        val sha: String?,
    )

    data class Pull(
        val number: Int,
        val title: String,
        val state: String,
        val merged: Boolean = false,
        val draft: Boolean,
        val user: String,
        val headRef: String,
        val baseRef: String,
        val updatedAt: String?,
    )

    fun fetchRepos(
        ctx: Context,
        cb: (Boolean, List<Repo>?, String?) -> Unit,
    ) {
        val token = token(ctx) ?: return ui { cb(false, null, "未登录") }
        Bg.run {
            try {
                val arr = JSONArray(get("https://api.github.com/user/repos?sort=pushed&per_page=50", token))
                val out = mutableListOf<Repo>()
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONObject(i) ?: continue
                    out +=
                        Repo(
                            fullName = r.optString("full_name"),
                            name = r.optString("name"),
                            owner = r.optJSONObject("owner")?.optString("login").orEmpty(),
                            description = r.optString("description").takeIf { it.isNotEmpty() && !r.isNull("description") },
                            privateRepo = r.optBoolean("private", false),
                            defaultBranch = r.optString("default_branch").takeIf { it.isNotEmpty() },
                            pushedAt = r.optString("pushed_at").takeIf { it.isNotEmpty() },
                        )
                }
                ui { cb(true, out, null) }
            } catch (e: Throwable) {
                ui { cb(false, null, e.message ?: "网络错误") }
            }
        }
    }

    fun fetchBranches(
        ctx: Context,
        owner: String,
        repo: String,
        cb: (Boolean, List<Branch>?, String?) -> Unit,
    ) {
        val token = token(ctx) ?: return ui { cb(false, null, "未登录") }
        Bg.run {
            try {
                val arr =
                    JSONArray(
                        get("https://api.github.com/repos/${enc(owner)}/${enc(repo)}/branches?per_page=50", token),
                    )
                val out = mutableListOf<Branch>()
                for (i in 0 until arr.length()) {
                    val b = arr.optJSONObject(i) ?: continue
                    out += Branch(b.optString("name"), b.optJSONObject("commit")?.optString("sha"))
                }
                ui { cb(true, out, null) }
            } catch (e: Throwable) {
                ui { cb(false, null, e.message ?: "网络错误") }
            }
        }
    }

    fun fetchPulls(
        ctx: Context,
        owner: String,
        repo: String,
        cb: (Boolean, List<Pull>?, String?) -> Unit,
    ) {
        val token = token(ctx) ?: return ui { cb(false, null, "未登录") }
        Bg.run {
            try {
                val arr =
                    JSONArray(
                        get(
                            "https://api.github.com/repos/${enc(owner)}/${enc(repo)}/pulls?state=all&sort=updated&per_page=30",
                            token,
                        ),
                    )
                val out = mutableListOf<Pull>()
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    out +=
                        Pull(
                            number = p.optInt("number"),
                            title = p.optString("title"),
                            state = p.optString("state"),
                            merged = mergedOf(p),
                            draft = p.optBoolean("draft", false),
                            user = p.optJSONObject("user")?.optString("login").orEmpty(),
                            headRef = p.optJSONObject("head")?.optString("ref").orEmpty(),
                            baseRef = p.optJSONObject("base")?.optString("ref").orEmpty(),
                            updatedAt = p.optString("updated_at").takeIf { it.isNotEmpty() },
                        )
                }
                ui { cb(true, out, null) }
            } catch (e: Throwable) {
                ui { cb(false, null, e.message ?: "网络错误") }
            }
        }
    }

    // ---------------------------------------------------------------- 分支关联 PR

    /** 分支 → 关联 PR 的缓存：抽屉重绘较频繁，避免重复请求。 */
    private val pullByBranch = HashMap<String, Pair<Long, Pull?>>()
    private const val PULL_TTL_MS = 60_000L

    /** 缓存代际：invalidatePullCache 时自增。请求开始前记录代际，写回前比对，
     *  期间被清空过就丢弃本次结果，避免登出/换号后旧 PR 数据又被写回缓存。 */
    private var pullCacheGen = 0

    /** 按 head 分支查关联 PR（含已关闭与已合并）；没有关联 PR 时回调 null，结果同样进缓存。 */
    fun fetchPullForBranch(
        ctx: Context,
        owner: String,
        repo: String,
        branch: String,
        cb: (Pull?) -> Unit,
    ) {
        if (owner.isEmpty() || repo.isEmpty() || branch.isEmpty()) return ui { cb(null) }
        val token = token(ctx) ?: return ui { cb(null) }
        // 缓存键带上账号：同一工作区里换号后，旧账号的 PR 不能命中新账号的查询。
        val account = loginName(ctx).orEmpty()
        val key = "$account@$owner/$repo#$branch"
        val now = System.currentTimeMillis()
        val genAtStart =
            synchronized(pullByBranch) {
                pullByBranch[key]?.let { (at, pull) ->
                    if (now - at < PULL_TTL_MS) return ui { cb(pull) }
                }
                pullCacheGen
            }
        Bg.run {
            var found: Pull? = null
            // 失败与「确实没有 PR」必须分开：失败不进缓存，否则网络抖动一次
            // 就被当成「无关联 PR」缓存满 TTL，用户看到的是错误结论。
            var failed = false
            try {
                val url =
                    "https://api.github.com/repos/${enc(owner)}/${enc(repo)}/pulls" +
                        "?state=all&head=${enc("$owner:$branch")}&per_page=10"
                val arr = JSONArray(get(url, token))
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    if (p.optJSONObject("head")?.optString("ref") != branch) continue
                    found =
                        Pull(
                            number = p.optInt("number"),
                            title = p.optString("title"),
                            state = p.optString("state"),
                            merged = mergedOf(p),
                            draft = p.optBoolean("draft", false),
                            user = p.optJSONObject("user")?.optString("login").orEmpty(),
                            headRef = branch,
                            baseRef = p.optJSONObject("base")?.optString("ref").orEmpty(),
                            updatedAt = p.optString("updated_at").takeIf { it.isNotEmpty() },
                        )
                    break
                }
            } catch (e: Exception) {
                // OCR #819：这里跑在 Bg.run 的普通线程池上，没有协程可传播取消；
                // 重抛 CancellationException 只会被 Bg 吞掉并跳过下面的回调，
                // 抽屉将永远等不到结果。一律按普通失败处理，保证 cb 必然执行。
                failed = true
                AppLog.w("GitHub", "查询分支关联 PR 失败（不缓存）：${e.javaClass.simpleName}: ${e.message}")
            }
            if (!failed) {
                synchronized(pullByBranch) {
                    // 请求期间缓存被 invalidate 过就丢弃这次结果，避免登出/换号后旧数据被写回。
                    if (pullCacheGen == genAtStart) {
                        pullByBranch[key] = System.currentTimeMillis() to found
                    }
                }
            }
            ui { cb(found) }
        }
    }

    /** 清空分支 PR 缓存（重新登录、手动刷新时用）。 */
    fun invalidatePullCache() {
        synchronized(pullByBranch) {
            pullByBranch.clear()
            pullCacheGen++
        }
    }

    // ---------------------------------------------------------------- HTTP
    private fun postForm(
        url: String,
        body: String,
        token: String?,
    ): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.setRequestProperty("User-Agent", UA)
            token?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            return readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun get(
        url: String,
        token: String?,
    ): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", UA)
            token?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
            return readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun readBody(conn: HttpURLConnection): String {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            val message =
                try {
                    JSONObject(text).optString("message").takeIf { it.isNotEmpty() }
                } catch (_: Throwable) {
                    null
                }
            throw java.io.IOException(message ?: "HTTP $code")
        }
        return text
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
