package com.coda.mobileui

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.core.OAuthAccounts
import com.coda.mobileui.core.OAuthProviders
import com.coda.mobileui.core.ProviderStore
import com.coda.mobileui.ui.ComposeCodaSheet
import com.coda.mobileui.ui.OAuthHealthDot
import com.coda.mobileui.ui.OAuthNote
import com.coda.mobileui.ui.oauthHealthLabel
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 账号列表（Compose 版，#1136）。一个平台一张卡，卡里按账号逐行铺开。
 *
 * 点账号进 [OAuthAccountSheet]，那一层才是健康度与签到这些操作。列表这一层只回答两个问题：
 * 这个平台上有几个号、各自还健康吗。右上角给批量动作（全部签到、刷新额度、加新账号）。
 *
 * 数据每次都从宿主现取，不在客户端留副本——账号可能在网关内部被自动禁用或删除，缓存会骗人。
 *
 * @param onlyProviderId 非空时只看这一个平台。从「模型设置 → 某个已添加的供应商」
 *   点进来就是这种情形：用户点的是某一条 provider，想看的是它下面的账号，
 *   不该把所有平台的账号都铺一遍。从旧的「OAuth 账号」总入口进来时为空，保持全量。
 */
class OAuthAccountsSheet(
    private val host: BaseActivity,
    private val onlyProviderId: String? = null,
) {
    private val sheet = ComposeCodaSheet(host)
    private val main = Handler(Looper.getMainLooper())

    /** 后台单线程池：关闭时 shutdown；同一实例再次 show() 复用时需要重建。 */
    private var io = Executors.newSingleThreadExecutor()
    private var busy = false

    /** 当前展示流程的代际：旧一代的关闭回调不能关掉新一代的线程池或把 closed 置回 true。 */
    private var flowGen = 0

    @Volatile
    private var closed = false

    // ---- Compose 状态 ----
    private var loading by mutableStateOf(true)
    private var error by mutableStateOf<String?>(null)
    private var platforms by mutableStateOf<List<PlatformRow>>(emptyList())

    /** 卡片内容被子页接管：置位后列表渲染一律让路，重新显示列表页时复位。 */
    private var takenOver = false

    /** 内容块（同一实例，状态驱动）。 */
    private val listContent: @Composable ColumnScope.() -> Unit = { ListContent() }

    /** 稳定的回调实例：避免无谓的页面重建。 */
    private val primaryCheckinAll: (ComposeCodaSheet) -> Unit = { checkinAll() }
    private val primaryClose: (ComposeCodaSheet) -> Unit = { self -> self.dismiss() }

    /**
     * 本次作用域内的平台（#591 #593）。
     *
     * 渲染与「全部签到」共用同一份，避免两处各算一遍导致
     * 「界面只显示一个平台、批量操作却打到所有平台」。
     * 指定了 id 但注册表里没有时返回空列表——不能回退到全量，
     * 那会把「平台不存在」伪装成「平台列表正常」。
     */
    private fun scopedPlatforms(): List<OAuthProviders.Provider> =
        onlyProviderId?.let { id -> OAuthProviders.all.filter { it.id == id } } ?: OAuthProviders.all

    /**
     * 每轮展示开始时复位：同一实例关闭（closed=true、io 已 shutdown）后再次 show() 复用时
     * 不能沿用旧状态，否则 loadList() 会被 closed 静默丢弃，界面永远停在「正在读取账号…」。
     */
    private fun resetFlow() {
        flowGen++
        closed = false
        takenOver = false
        loading = true
        error = null
        platforms = emptyList()
        busy = false
        if (io.isShutdown) io = Executors.newSingleThreadExecutor()
    }

    fun show() {
        val one = onlyProviderId?.let { OAuthProviders.byId(it) }
        resetFlow()
        val gen = flowGen
        sheet
            .title(one?.let { "${it.name} 账号" } ?: "OAuth 账号")
            .subtitle("点账号查看健康与签到")
            .headerAction("＋") { openAdd() }
            .content(listContent)
            .primaryAction("全部签到", primaryCheckinAll)
            .secondaryAction("关闭", primaryClose)
            .onDismiss {
                // 旧一代的关闭回调（退出过渡期间再次 show() 复用同一实例时）不能关掉新一代。
                closeFlow(gen)
            }.show()
        loadList()
    }

    /** 卡片关闭：作废线程池，之后不再接收任务，也不把结果写回已分离的界面。 */
    private fun closeFlow(gen: Int) {
        if (gen != flowGen) return
        closed = true
        io.shutdownNow()
    }

    /** 关闭后不再接收任务，也不把结果写回已分离的界面。返回是否真的提交成功。 */
    private fun submit(work: () -> Unit): Boolean {
        if (closed) return false
        return try {
            io.execute {
                if (closed) return@execute
                work()
            }
            true
        } catch (_: RejectedExecutionException) {
            // 已关闭，忽略。
            false
        }
    }

    /** 一个平台的账号数，用于列表里展示。 */
    private data class PlatformRow(
        val provider: OAuthProviders.Provider,
        val accounts: List<OAuthAccounts.Account>,
    )

    /** 逐个平台取账号。没有账号的平台也画出来，并提示去添加。 */
    private fun loadList() {
        loading = true
        error = null
        // 流程代际：卡片关了又重新 show 时 resetFlow 把 closed 复位，上一轮迟到结果
        // 只查 closed 会覆盖新一轮的列表（OCR medium）。
        val gen = flowGen
        submit {
            try {
                val store = ProviderStore.load(host)
                val pool = scopedPlatforms()
                val rows =
                    pool.map { p ->
                        val authorized = store.any { it.id == p.id }
                        PlatformRow(p, if (authorized) OAuthAccounts.list(host, p) else emptyList())
                    }
                main.post {
                    // 子页 attachTo 复用同一个内容：接管期间到达的渲染结果一律作废，
                    // 否则会把账号详情页刷成列表（OCR #820）。换代的结果同样作废。
                    if (closed || takenOver || gen != flowGen) return@post
                    platforms = rows
                    loading = false
                    error = null
                }
            } catch (e: Exception) {
                main.post {
                    if (closed || takenOver || gen != flowGen) return@post
                    loading = false
                    error = e.message ?: "网络或网关异常"
                }
            }
        }
    }

    /** 子面板改动后回到这里重新拉数据。 */
    private fun refreshList() {
        if (closed || takenOver || !sheet.isShowing) return
        loadList()
    }

    // ---------------------------------------------------------------- 内容区

    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun ListContent() {
        val failure = error
        val rows = platforms
        when {
            loading -> {
                OAuthNote("正在读取账号…")
            }

            failure != null -> {
                OAuthNote("读取账号失败：$failure")
                Text(
                    text = "重试",
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 13.sp,
                    modifier = Modifier.clickable { loadList() }.padding(top = 4.dp, bottom = 10.dp),
                )
            }

            rows.isEmpty() -> {
                // 指定了平台却一个都没匹配上：这是「平台不存在」，不是「没有账号」。
                OAuthNote("未找到该平台，可能已被移除或不再支持。")
                OAuthNote("返回供应商列表重新选择一个平台即可。")
            }

            else -> {
                if (rows.all { it.accounts.isEmpty() }) {
                    OAuthNote("还没有账号。点右上角 ＋ 选一个平台授权，同一个平台可以加多个账号。")
                }
                rows.forEach { row -> PlatformCard(row) }
            }
        }
    }

    /** 一个平台一张卡：标题行 + 账号行。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun PlatformCard(row: PlatformRow) {
        val p = row.provider
        val accounts = row.accounts
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 6.dp)) {
                // 标题行：平台名 + 账号数，右侧给一个"添加账号"的入口。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = p.name,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (accounts.isEmpty()) "未登录" else "${accounts.size} 个账号",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(end = 10.dp),
                    )
                    Text(
                        text = "添加账号",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 12.5.sp,
                        modifier =
                            Modifier
                                .clickable { openAdd(p) }
                                .padding(start = 8.dp, top = 4.dp, bottom = 4.dp),
                    )
                }
                if (accounts.isEmpty()) {
                    Text(
                        text = "尚未授权。点「添加账号」登录一个。",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.5.sp,
                        modifier = Modifier.padding(top = 8.dp, bottom = 10.dp),
                    )
                    return@Column
                }
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .height(1.dp)
                            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0x33 / 255f)),
                )
                accounts.forEach { account -> AccountRow(p, account) }
            }
        }
    }

    /** 一行账号：健康点、名称、额度/签到摘要，右侧箭头。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun AccountRow(
        p: OAuthProviders.Provider,
        a: OAuthAccounts.Account,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clickable {
                        // 不再"关列表 → 弹详情"：直接把同一个卡片换成该账号的面板
                        takenOver = true
                        OAuthAccountSheet(host, p, a) { refreshList() }.attachTo(sheet)
                    }.padding(vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 健康点，用颜色说话，省掉一个文字标签。
            OAuthHealthDot(a.health, 8f)
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = a.title,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val bits = mutableListOf<String>()
                if (a.creditsSize > 0) bits += "余额 ${a.creditsRemain}"
                if (a.todayCheckedIn) {
                    bits += "今日已签"
                } else if (a.streakDays > 0) {
                    bits += "连签 ${a.streakDays} 天"
                }
                if (a.region == "global") bits += "国际版"
                // 健康度不是「正常」时必须写出来：只剩彩色圆点的话，
                // 有额度或有连签的异常账号看起来和健康账号没区别（OCR medium）。
                if (bits.isEmpty() || a.health != OAuthAccounts.Health.GOOD) bits += oauthHealthLabel(a.health)
                Text(
                    text = bits.joinToString(" · "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(text = "›", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp)
        }
    }

    /** 打开某个平台的授权流程；不指定平台就先让用户选。 */
    private fun openAdd(provider: OAuthProviders.Provider? = null) {
        if (provider != null) {
            OAuthSheet(host, provider) { refreshList() }.show()
            return
        }
        // 与 loadList()/checkinAll() 同一份作用域：单平台模式下不能在这里
        // 提供其它平台，否则授权出来的账号在本列表里看不见（#591 #593）。
        val pool = scopedPlatforms()
        if (pool.isEmpty()) {
            Toast.makeText(host, "未找到该平台，可能已被移除或不再支持。", Toast.LENGTH_SHORT).show()
            return
        }
        // 单平台模式下作用域里只会有这一个平台，不必再让用户选，直接进它的授权页。
        if (onlyProviderId != null && pool.size == 1) {
            OAuthSheet(host, pool.first()) { refreshList() }.show()
            return
        }
        val picker = ComposeCodaSheet(host).title("选择平台")
        picker.content {
            pool.forEach { p ->
                Text(
                    text = p.name,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 16.sp,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            // 同一个卡片换成"添加账号"那一页，不要再关掉选择器另开一张
                            .clickable { OAuthSheet(host, p) { refreshList() }.attachTo(picker) }
                            .padding(start = 2.dp, end = 2.dp, top = 14.dp, bottom = 14.dp),
                )
            }
        }
        picker.show()
    }

    /**
     * 全部签到。逐平台跑，每个平台一次批量请求，插件那边并发上限 4。
     *
     * 失败与「今天已签」都算正常情况，只有真的报错才提示。
     */
    private fun checkinAll() {
        if (busy || closed) return
        busy = true
        val gen = flowGen
        Toast.makeText(host, "正在签到…", Toast.LENGTH_SHORT).show()
        val submitted =
            submit {
                try {
                    val store = ProviderStore.load(host)
                    val lines = mutableListOf<String>()
                    var anyFail = false
                    // 与界面同一份作用域：单平台模式下不能打到其它平台（#591）。
                    scopedPlatforms().forEach { p ->
                        if (store.none { it.id == p.id }) return@forEach
                        val caps = OAuthAccounts.capabilities(host, p)
                        if (!caps.checkin) return@forEach
                        val r = OAuthAccounts.checkin(host, p, "")
                        lines += "${p.name}：${r.message}"
                        if (!r.ok) anyFail = true
                    }
                    main.post {
                        if (closed || gen != flowGen) return@post
                        val text = if (lines.isEmpty()) "没有可签到的账号" else lines.joinToString("\n")
                        Toast.makeText(host, text + if (anyFail) "\n部分失败" else "", Toast.LENGTH_LONG).show()
                        // 走 refreshList 的 takenOver 守卫：批量签到跑完时
                        // 用户可能已经在账号详情页里，不能直接重画列表把他顶回去（OCR medium）。
                        refreshList()
                    }
                } catch (e: Exception) {
                    main.post {
                        if (!closed && gen == flowGen) {
                            Toast.makeText(host, "签到失败：${e.message ?: "网络异常"}", Toast.LENGTH_LONG).show()
                        }
                    }
                } finally {
                    // 无论成功、失败还是异常，都要复位；否则批量签到会永久失效。
                    // 只复位自己这一轮：换代时 resetFlow 已把 busy 复位，不能把新一轮置的 busy 清掉。
                    main.post { if (gen == flowGen) busy = false }
                }
            }
        // 线程池已关闭时提交会失败：复位 busy，否则之后每次「全部签到」都成了静默空操作（OCR low）。
        if (!submitted) busy = false
    }
}
