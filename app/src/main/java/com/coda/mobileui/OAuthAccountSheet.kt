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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.core.OAuthAccounts
import com.coda.mobileui.core.OAuthActions
import com.coda.mobileui.core.OAuthProviders
import com.coda.mobileui.ui.ComposeCodaSheet
import com.coda.mobileui.ui.OAuthActionItem
import com.coda.mobileui.ui.OAuthCard
import com.coda.mobileui.ui.OAuthHealthDot
import com.coda.mobileui.ui.OAuthInlineButton
import com.coda.mobileui.ui.OAuthNote
import com.coda.mobileui.ui.oauthHealthColor
import com.coda.mobileui.ui.oauthHealthLabel
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * 单个账号的控制面板（Compose 版，#1136）。
 *
 * 上一级是账号列表，点进来这里才做具体动作：看健康、看额度、签到、领成长奖励、刷新额度、
 * 续令牌、删账号。动作都打到宿主的管理接口，客户端不自己算。
 *
 * 删除是唯一不可逆的操作，单独放到底部并要求二次确认。
 *
 * 界面由 Compose 状态驱动（[account] / [caps] / [loading] / [loadError]），
 * 卡片是 [ComposeCodaSheet]；异步结果回到主线程后改状态，重组自然重画。
 */
class OAuthAccountSheet(
    private val host: BaseActivity,
    private val provider: OAuthProviders.Provider,
    initial: OAuthAccounts.Account,
    /** 动作完成后通知上一级刷新。 */
    private val onChanged: () -> Unit,
) {
    /**
     * 当前展示的账号。动作完成后会重新拉一次，所以不能是 val。
     *
     * 主线程写；后台线程需要它时由 [reload] 在主线程先取快照（#586）。
     */
    private var account by mutableStateOf(initial)

    /** 账号已在插件侧被删除：列表里找不到它，不能再显示旧快照与操作入口（#583）。 */
    private var accountRemoved by mutableStateOf(false)

    /**
     * 当前承载本页的卡片。
     *
     * show() 时是新建的那张；attachTo 复用列表那张卡时会指过去，否则页内 dismiss() 会关错卡片。
     */
    private lateinit var hostSheet: ComposeCodaSheet
    private val main = Handler(Looper.getMainLooper())

    /** 后台单线程池：关闭时 shutdown；同一实例再次 show/attachTo 复用时需要重建。 */
    private var io = Executors.newSingleThreadExecutor()

    /** null 表示能力尚未加载完成，与「确实不支持」必须分开（#582）。 */
    private var caps by mutableStateOf<OAuthAccounts.Capabilities?>(null)
    private var loading by mutableStateOf(true)
    private var loadError by mutableStateOf<String?>(null)
    private var working = false

    /** 卡片已关闭：在途请求回到主线程后不能再碰状态、弹提示或回调上一级。 */
    @Volatile
    private var closed = false

    /** 主按钮的当前文案与回调（只在真的变化时才重建页面，见 [setPrimary]）。 */
    private var primaryText = "签到"
    private var primaryBlock: (ComposeCodaSheet) -> Unit = {}

    private val primaryCheckin: (ComposeCodaSheet) -> Unit = { checkin() }
    private val primaryClose: (ComposeCodaSheet) -> Unit = { self -> self.dismiss() }
    private val primaryRetry: (ComposeCodaSheet) -> Unit = {
        renderLoading()
        reload()
    }

    /** 内容块（同一实例，状态驱动）。 */
    private val accountContent: @Composable ColumnScope.() -> Unit = { AccountContent() }

    /**
     * 本页在卡片上的全部配置，两条入口共用一份（#585）。
     *
     * 之前 show() 与 attachTo() 各抄一遍标题、内容、两个按钮和 onDismiss，
     * 改一处漏一处会让两条入口的行为悄悄分叉。
     */
    private fun ComposeCodaSheet.bindAccountPage() {
        title(account.title)
        subtitle(provider.name)
        content(accountContent)
        primaryAction("签到", primaryCheckin)
        secondaryAction("关闭", primaryClose)
        val gen = flowGen
        onDismiss {
            // 旧一代的关闭回调（卡片退出过渡期间再次 show/attachTo 复用同一实例时，
            // 旧链会被补发）不能把新一代流程的 closed 置回 true 或关掉新线程池。
            if (gen != flowGen) return@onDismiss
            // shutdown() 只拒绝新任务，已在排队/执行的请求仍会把回调投回主线程。
            // 关闭后统一作废：丢弃还没跑的回调，并让新投回来的回调看到 closed。
            closed = true
            main.removeCallbacksAndMessages(null)
            io.shutdown()
        }
        reload()
    }

    /** 当前展示流程的代际：关闭回调只在仍是同一代时生效。 */
    private var flowGen = 0

    /** 每轮展示开始时复位：同一实例关闭（closed=true、io 已 shutdown）后再次 show/attachTo 复用。 */
    private fun resetFlow() {
        flowGen++
        closed = false
        loading = true
        caps = null
        loadError = null
        working = false
        if (io.isShutdown) io = Executors.newSingleThreadExecutor()
    }

    fun show() {
        val own = ComposeCodaSheet(host)
        hostSheet = own
        resetFlow()
        primaryText = "签到"
        primaryBlock = primaryCheckin
        own.bindAccountPage()
        own.show()
    }

    /**
     * 把这一页挂到一张**已经打开**的卡片上，不新开卡片。
     *
     * 账号列表点某一行时用它：列表卡片原地换成这个账号的面板，
     * 而不是先关列表再弹一张新卡（那样卡片会先沉下去再升起来）。
     */
    fun attachTo(target: ComposeCodaSheet) {
        // 复用列表那张卡：本页的关闭动作必须作用在它上面，而不是自己 new 的那张
        hostSheet = target
        resetFlow()
        primaryText = "签到"
        primaryBlock = primaryCheckin
        target.navigate { bindAccountPage() }
    }

    /** 最近一轮 reload 的代际：动作后与「重试」可能并发排队，旧一轮的结果不能覆盖新一轮。 */
    private var loadGen = 0

    /** 拉一次最新状态：能力与账号数据一起更新，然后重画。 */
    private fun reload() {
        // 后台线程要按索引查账号：在主线程先把快照取下来（#586）。
        val target = account.authIndex
        val current = account
        val gen = ++loadGen
        submit {
            // 读接口在后台线程，异常不接住会直接杀死进程；接住后要在界面上给出结果，
            // 不能把界面留在“正在读取账号状态…”。
            // 只接 Exception：OOM 这类致命 Error 不能被盖成一次普通的读取失败。
            val loaded =
                try {
                    val c = OAuthAccounts.capabilities(host, provider)
                    // 列表里找不到它，说明账号已经在插件侧被删掉了。这时不能拿旧快照当最新，
                    // 否则界面会继续显示健康度、额度并放行签到/删除（#583）。
                    val found =
                        OAuthAccounts
                            .list(host, provider)
                            .firstOrNull { it.authIndex == target }
                    Triple(c, found ?: current, found == null)
                } catch (e: Exception) {
                    main.post {
                        // 卡片已关闭（或正在播放退出动画）/已被更新一轮取代：结果直接丢弃。
                        if (gen != loadGen || closed || !hostSheet.isShowing) return@post
                        renderLoadFailure(e)
                    }
                    return@submit
                }
            main.post {
                // 卡片已关闭（或正在播放退出动画）/已被更新一轮取代：结果直接丢弃。
                if (gen != loadGen || closed || !hostSheet.isShowing) return@post
                val (c, fresh, removed) = loaded
                caps = c
                account = fresh
                accountRemoved = removed
                render()
            }
        }
    }

    /**
     * 提交一个后台任务，返回是否真的提交成功。
     *
     * 面板关闭时 onDismiss 已经 shutdown 线程池，此后任何延迟提交都会抛
     * RejectedExecutionException——它发生在主线程，等于直接崩溃。关闭后的回调直接丢弃。
     * 调用方据此复位 working 这类“已占用”标记，否则之后每次动作都会静默空转。
     */
    private fun submit(block: () -> Unit): Boolean =
        try {
            io.execute(block)
            true
        } catch (e: RuntimeException) {
            if (!OAuthSheetErrors.isPoolClosed(e)) throw e
            false
        }

    /** 更新主按钮：文案与回调都没变时不重建页面（避免内容区无谓地重新组合）。 */
    private fun setPrimary(
        text: String,
        block: (ComposeCodaSheet) -> Unit,
    ) {
        if (primaryText == text && primaryBlock === block) return
        primaryText = text
        primaryBlock = block
        hostSheet.primaryAction(text, block)
    }

    /** 读取失败也要有可见结果，否则卡片会一直停在加载态。 */
    private fun renderLoadFailure(e: Throwable) {
        // 失败不能是死路（OCR #820）：caps 停在 null 时签到只会一直提示
        // 「正在读取平台能力」，必须给重试入口；主按钮也换成重试。
        loading = false
        loadError = OAuthSheetErrors.reloadMessage(e)
        setPrimary("重试", primaryRetry)
    }

    private fun renderLoading() {
        loading = true
        loadError = null
    }

    private fun render() {
        // 页脚主按钮属于卡片而不是内容区，重画内容时要一起还原：
        // 读取失败时它被换成了「重试」，成功重读后必须回到「签到」；账号被删则换成「关闭」。
        loading = false
        loadError = null
        if (accountRemoved) {
            setPrimary("关闭", primaryClose)
        } else {
            setPrimary("签到", primaryCheckin)
        }
    }

    // ---------------------------------------------------------------- 内容区

    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun AccountContent() {
        val error = loadError
        when {
            loading -> {
                OAuthNote("正在读取账号状态…")
            }

            error != null -> {
                OAuthNote(error)
                Text(
                    text = "重试",
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 15.sp,
                    modifier =
                        Modifier
                            .clickable {
                                renderLoading()
                                reload()
                            }.padding(vertical = 12.dp),
                )
            }

            accountRemoved -> {
                // 账号已不存在：只说明状态，不再渲染健康度、额度与任何动作入口（#583）。
                OAuthNote("该账号已不存在，可能已在插件面板中被删除。")
                OAuthNote("关闭这张卡片后重新打开列表即可看到最新账号。")
            }

            else -> {
                HealthCard()
                CreditsCard()
                CheckinCard()
                ActionRow()
                DeleteRow()
            }
        }
    }

    /** 健康度卡：大字状态 + 一句解释，颜色跟着状态走。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun HealthCard() {
        val a = account
        val health = a.health
        OAuthCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OAuthHealthDot(health, 10f)
                Spacer(Modifier.width(9.dp))
                Text(
                    text = oauthHealthLabel(health),
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (a.selected) {
                    Text(
                        text = "当前路由",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(start = 10.dp),
                    )
                }
            }
            // 解释只在该说的话上说，正常账号不啰嗦。
            val note =
                when (health) {
                    OAuthAccounts.Health.COOLING -> {
                        val left = (a.coolUntil * 1000 - System.currentTimeMillis()) / 60_000
                        if (left > 0) "冷却中，约 $left 分钟后恢复" else "冷却即将结束"
                    }

                    OAuthAccounts.Health.EXHAUSTED -> {
                        "额度已耗尽，签到或等周期刷新后可恢复"
                    }

                    OAuthAccounts.Health.DISABLED -> {
                        "已被停用，插件不会再给它派请求"
                    }

                    OAuthAccounts.Health.SUSPECT -> {
                        "定时探活失败，但仍有额度"
                    }

                    OAuthAccounts.Health.LOW -> {
                        "余额低于调度红线，请求会被优先绕开"
                    }

                    OAuthAccounts.Health.UNKNOWN -> {
                        a.error.ifEmpty { "暂时读不到状态" }
                    }

                    OAuthAccounts.Health.GOOD -> {
                        ""
                    }
                }
            if (note.isNotEmpty()) {
                Text(
                    text = note,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.5.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            // 请求成功率，只有真有请求时才显示。
            val total = a.success + a.failed
            if (total > 0) {
                val rate = a.success * 100 / total
                Text(
                    text = "累计请求 $total 次，成功 $rate%",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }

    /** 额度卡：有数据就画一条进度，没拉到数据就只提示。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun CreditsCard() {
        val a = account
        val variant = MaterialTheme.colorScheme.onSurfaceVariant
        OAuthCard {
            Text(text = "额度", color = variant, fontSize = 11.5.sp)
            if (a.creditsSize <= 0) {
                Text(
                    text = "尚未拉到额度。点下方「刷新额度」向服务端取一次。",
                    color = variant,
                    fontSize = 12.5.sp,
                    modifier = Modifier.padding(top = 5.dp),
                )
            } else {
                Text(
                    text = "${a.creditsRemain} / ${a.creditsSize}",
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 3.dp),
                )
                // 一条细进度：剩余部分用状态色，已用部分留底色。
                val ratio = a.creditsRatio
                if (ratio >= 0f) {
                    val shape = RoundedCornerShape(3.dp)
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 9.dp)
                                .height(6.dp)
                                .clip(shape)
                                .background(variant.copy(alpha = 0x33 / 255f)),
                    ) {
                        if (ratio > 0f) {
                            Box(
                                modifier =
                                    Modifier
                                        .fillMaxWidth(ratio)
                                        .fillMaxHeight()
                                        .clip(shape)
                                        .background(oauthHealthColor(a.health)),
                            )
                        }
                    }
                }
                if (a.creditsUsed > 0) {
                    Text(
                        text = "本期已用 ${a.creditsUsed}",
                        color = variant,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
    }

    /** 签到卡：今天签没签、连签几天，右侧一个签到按钮。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun CheckinCard() {
        val a = account
        val c = caps
        OAuthCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "签到",
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    val bits = mutableListOf<String>()
                    bits += if (a.todayCheckedIn) "今天已签" else "今天未签"
                    if (a.streakDays > 0) bits += "连签 ${a.streakDays} 天"
                    if (a.weekCheckinDays > 0) bits += "本周 ${a.weekCheckinDays} 天"
                    if (a.todayCredit > 0) bits += "今日 +${a.todayCredit}"
                    Text(
                        text = bits.joinToString(" · "),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
                // 三态：未加载 / 不支持 / 支持。把未加载当成不支持会在弱网下误报（#582）。
                when {
                    c == null -> {
                        Text(
                            text = "正在读取…",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp,
                        )
                    }

                    !c.checkin -> {
                        Text(
                            text = "该平台不支持",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp,
                        )
                    }

                    else -> {
                        OAuthInlineButton(
                            text = if (a.todayCheckedIn) "再签一次" else "立即签到",
                            tint = MaterialTheme.colorScheme.primary,
                        ) { checkin() }
                    }
                }
            }
            // 国际版账号走加油包，没有签到。
            if (a.region == "global") {
                Text(
                    text = "国际版账号没有每日签到，额度靠专家加油包。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 7.dp),
                )
            }
        }
    }

    /** 已知平台的动作清单按插件的真实路由逐条试探，界面只照结果渲染。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun ActionRow() {
        val c = caps ?: return
        // 签到有专门的卡片，这里跳过，避免同一个动作出现两次。
        // 判空必须用过滤后的集合：否则只有 delete 的平台会渲染出一行空白（#587）。
        val actions = OAuthActions.available(c).filter { it.id != "checkin" && it.id != "delete" }
        Column(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            if (actions.isEmpty()) {
                OAuthNote("该平台插件没有提供额外的账号操作。")
            } else {
                actions.forEach { action ->
                    OAuthActionItem(
                        title = action.title,
                        note = action.note,
                        tint = if (action.danger) DANGER else MaterialTheme.colorScheme.onSurface,
                    ) { perform(action) }
                }
            }
        }
    }

    /** 删除单独一节，颜色用错误的红，明确它是不可逆的。 */
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    @Composable
    private fun DeleteRow() {
        Column(modifier = Modifier.fillMaxWidth()) {
            // 与 OAuthActions.available 同一判据（OCR #820）：只看 panel 会让
            // 没实现 /delete 的插件也显示不可逆的「删除」，点了必然 404。
            if (caps?.routes?.contains("/delete") == true) {
                OAuthActionItem("删除账号", "同时删掉本地凭据，需要重新授权", DANGER) { confirmDelete() }
            } else {
                OAuthNote("该平台的账号需要在插件的管理面板里删除。")
            }
        }
    }

    // ---------------------------------------------------------------- 动作

    /** 执行表里的动作。需要确认的先弹二次确认，否则直接跑。 */
    private fun perform(action: OAuthActions.Action) {
        if (accountRemoved) {
            Toast.makeText(host, "该账号已不存在", Toast.LENGTH_SHORT).show()
            return
        }
        val target = account.authIndex
        if (!action.confirm) {
            runAction { OAuthActions.run(host, provider, action, target) }
            return
        }
        ComposeCodaSheet(host)
            .compact()
            .title(action.title)
            .subtitle(action.note)
            .content {
                Text(
                    text = "确认要对「${account.title}」执行吗？",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp,
                )
            }.primaryAction("确认") { self ->
                self.dismiss()
                runAction { OAuthActions.run(host, provider, action, target) }
            }.secondaryAction("取消") { self -> self.dismiss() }
            .show()
    }

    /**
     * 所有动作统一走这里：跑在后台、防重入、结果提示、完成后刷新。
     *
     * [onSuccess] 只在动作真的成功时执行。删除这类不可逆操作要靠它关面板——
     * 之前不看结果就关，失败时用户会以为已经删掉了。
     */
    private fun runAction(
        onSuccess: (() -> Unit)? = null,
        block: () -> OAuthAccounts.Outcome,
    ) {
        if (working) return
        working = true
        // 流程代际：卡片关了又复用同一实例时 resetFlow 会把 closed 复位、flowGen 前进，
        // 上一轮动作的迟到结果只查 closed 会弹旧提示、关掉新一轮卡片（OCR high）。
        val gen = flowGen
        // 线程池已关闭时提交会失败：复位 working，否则之后每次动作都成了静默空操作。
        val submitted =
            submit {
                // 只接 Exception：OOM 这类致命 Error 不能被盖成一次普通的操作失败。
                val result =
                    try {
                        block()
                    } catch (e: Exception) {
                        OAuthAccounts.Outcome(false, e.message ?: "操作失败")
                    }
                main.post {
                    // 旧一代的迟到结果：不碰新一代的 working、不弹提示、不回调。
                    if (gen != flowGen) return@post
                    working = false
                    // 卡片已关闭（或正在播放退出动画）：结果直接丢弃，别再弹提示、
                    // 回调上一级或刷新界面。
                    if (closed || !hostSheet.isShowing) return@post
                    Toast.makeText(host, result.message, Toast.LENGTH_LONG).show()
                    if (result.ok) {
                        onChanged()
                        if (onSuccess != null) {
                            onSuccess()
                            // 页面已经关掉或换走：不再刷新，避免操作已移除的界面
                            return@post
                        }
                    }
                    // 无论成败都重读一次，避免界面停在旧状态。
                    reload()
                }
            }
        if (!submitted) working = false
    }

    private fun checkin() {
        val c = caps
        // 尚未加载完成不等于不支持：弱网下首次进页面就点签到会收到错误结论（#582）。
        if (c == null) {
            Toast.makeText(host, "正在读取平台能力，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        if (!c.checkin) {
            Toast.makeText(host, "该平台不支持签到", Toast.LENGTH_SHORT).show()
            return
        }
        if (accountRemoved) {
            Toast.makeText(host, "该账号已不存在", Toast.LENGTH_SHORT).show()
            return
        }
        val target = account.authIndex
        runAction { OAuthAccounts.checkin(host, provider, target) }
    }

    /** 删除要二次确认：这一步连本地凭据一起删，删完只能重新授权。 */
    private fun confirmDelete() {
        val target = account.authIndex
        ComposeCodaSheet(host)
            .compact()
            .title("删除账号")
            .subtitle(account.title)
            .content {
                Text(
                    text = "会连同本地凭据一起删除，之后需要重新授权才能使用。已经产生的额度不会退回。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            }.primaryAction("删除") { self ->
                self.dismiss()
                val action = OAuthActions.byId("delete")
                if (action == null) {
                    Toast.makeText(host, "删除动作不可用", Toast.LENGTH_LONG).show()
                    return@primaryAction
                }
                // 只有真的删成功才关面板：失败时面板要留着，错误提示可见、可以重试
                runAction(onSuccess = { hostSheet.dismiss() }) {
                    OAuthActions.run(host, provider, action, target)
                }
            }.secondaryAction("取消") { self -> self.dismiss() }
            .show()
    }

    private companion object {
        /** 危险动作与删除的提示色（错误红，与旧版一致）。 */
        val DANGER = Color(0xFFC62828)
    }
}

/**
 * 账号面板错误处理的判定。
 *
 * 这两条都是“边界”，不是格式偏好：既要只吞关闭后预期的拒绝执行异常（不能连 OOM
 * 一起吞），也要保证读取失败时界面上有一句非空提示，而不是停在加载态。
 */
internal object OAuthSheetErrors {
    /** 线程池已关闭导致的提交失败：面板关掉之后才会出现，可以丢弃。 */
    fun isPoolClosed(e: Throwable): Boolean = e is RejectedExecutionException

    /** 读取失败的提示文本；异常没有 message 时退回类名，保证不是空串。 */
    fun reloadMessage(e: Throwable): String = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}
