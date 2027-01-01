package com.coda.mobileui.core

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor
import kotlin.math.max

/** 定时任务业务错误（应答端会将 message 回传给内核）。 */
class AutomationException(
    message: String,
) : Exception(message)

internal data class AutomationDispatchClaim(
    val row: JSONObject,
    val ownerId: String,
    val dispatchId: String,
) {
    val id: String = row.getString("automation_id")
    val args: Array<String> get() = arrayOf(id, ownerId, dispatchId)
}

/**
 * 调度计算层：标准五段 cron 解析与下次触发时间、scheduleRule（自定义重复规则）推进。
 * 语义与桌面端一致：cron 仅用于「解析 + 算下次时间」，调度循环由本地 tick 完成。
 */
object AutomationSchedule {
    class CronField(
        val set: BooleanArray,
        val star: Boolean,
        val min: Int,
    )

    class CronExpr(
        val minute: CronField,
        val hour: CronField,
        val dom: CronField,
        val month: CronField,
        val dow: CronField,
    )

    private val ws = Regex("\\s+")
    private val fixedCalendar = Regex("^\\d+\\s+\\d+\\s+\\d+\\s+\\d+\\s+\\*$")

    /** 解析标准五段 cron；不合法返回 null。 */
    fun parseCron(expr: String): CronExpr? {
        val parts = expr.trim().split(ws)
        // 契约是「标准五段 cron」：6/7 段（带秒的 Quartz 写法）只解前五段会被
        // 静默错译成另一个时刻，必须整体拒绝而不是截断解码。
        if (parts.size != 5) return null
        val minute = parseField(parts[0], 0, 59) ?: return null
        val hour = parseField(parts[1], 0, 23) ?: return null
        val dom = parseField(parts[2], 1, 31) ?: return null
        val month = parseField(parts[3], 1, 12) ?: return null
        val dow = parseField(parts[4], 0, 7) ?: return null
        if (dow.set.size > 7 && dow.set[7]) dow.set[0] = true
        return CronExpr(minute, hour, dom, month, dow)
    }

    private fun parseField(
        seg: String,
        min: Int,
        max: Int,
    ): CronField? {
        val set = BooleanArray(max + 1)
        if (seg == "*" || seg == "?") {
            for (i in min..max) set[i] = true
            return CronField(set, true, min)
        }
        for (part in seg.split(',')) {
            if (part.isEmpty()) return null
            var body = part
            var step = 1
            val slash = part.indexOf('/')
            if (slash >= 0) {
                body = part.substring(0, slash)
                step = part.substring(slash + 1).toIntOrNull() ?: return null
                if (step <= 0) return null
            }
            var lo: Int
            var hi: Int
            if (body == "*" || body == "?") {
                lo = min
                hi = max
            } else {
                val dash = body.indexOf('-')
                if (dash >= 0) {
                    lo = body.substring(0, dash).toIntOrNull() ?: return null
                    hi = body.substring(dash + 1).toIntOrNull() ?: return null
                } else {
                    lo = body.toIntOrNull() ?: return null
                    hi = if (slash >= 0) max else lo
                }
            }
            if (lo < min || hi > max || lo > hi) return null
            var v = lo
            while (v <= hi) {
                set[v] = true
                v += step
            }
        }
        var any = false
        var i = min
        while (i <= max) {
            if (set[i]) {
                any = true
                break
            }
            i++
        }
        return if (any) CronField(set, false, min) else null
    }

    private fun dayMatches(
        e: CronExpr,
        date: LocalDate,
    ): Boolean {
        val domMatch = e.dom.set[date.dayOfMonth]
        val dowIdx = date.dayOfWeek.value % 7
        val dowMatch = e.dow.set[dowIdx]
        return when {
            e.dom.star && e.dow.star -> true
            e.dom.star -> dowMatch
            e.dow.star -> domMatch
            else -> domMatch || dowMatch
        }
    }

    /** cron 的下一次触发（严格晚于 from）；无未来触发返回 null。 */
    fun computeCronNext(
        expr: String,
        from: Long,
    ): Long? {
        val e = parseCron(expr) ?: return null
        val zone = ZoneId.systemDefault()
        var t = LocalDateTime.ofInstant(Instant.ofEpochMilli(from / 60_000L * 60_000L + 60_000L), zone)
        var guard = 0
        while (guard++ < 400_000) {
            if (!e.month.set[t.monthValue]) {
                t =
                    t
                        .plusMonths(1)
                        .withDayOfMonth(1)
                        .withHour(0)
                        .withMinute(0)
                        .withSecond(0)
                        .withNano(0)
                continue
            }
            if (!dayMatches(e, t.toLocalDate())) {
                t =
                    t
                        .plusDays(1)
                        .withHour(0)
                        .withMinute(0)
                        .withSecond(0)
                        .withNano(0)
                continue
            }
            if (!e.hour.set[t.hour]) {
                t =
                    t
                        .plusHours(1)
                        .withMinute(0)
                        .withSecond(0)
                        .withNano(0)
                continue
            }
            if (!e.minute.set[t.minute]) {
                t = t.plusMinutes(1).withSecond(0).withNano(0)
                continue
            }
            return t.atZone(zone).toInstant().toEpochMilli()
        }
        return null
    }

    /** 解析 scheduleRule JSON（库内 schedule_rule 列）。 */
    fun parseRule(json: String?): Rule? {
        if (json.isNullOrBlank() || json == "null") return null
        return try {
            val o = JSONObject(json)
            val unit = o.optString("unit")
            if (unit.isEmpty()) return null
            // 持久化 JSON 可能被手改/写坏：越界的 hour/minute/monthDays/months
            // 会一路带到 computeRuleNext 的 LocalDate.of / atTime 里抛
            // DateTimeException，而调度回调链上没有 try/catch（行永远卡在 running=1）。
            // 这里直接判定为无效规则，按「无规则」回退 cron 语义。
            val hour = o.optInt("hour", 0)
            val minute = o.optInt("minute", 0)
            if (hour !in 0..23 || minute !in 0..59) return null
            val monthDays = intListOf(o.optJSONArray("monthDays"))
            if (monthDays != null && monthDays.any { it !in 1..31 }) return null
            val months = intListOf(o.optJSONArray("months"))
            if (months != null && months.any { it !in 1..12 }) return null
            Rule(
                unit = unit,
                interval = max(1, o.optInt("interval", 1)),
                hour = hour,
                minute = minute,
                weekdays = intListOf(o.optJSONArray("weekdays")),
                monthDays = monthDays,
                months = months,
                monthlyMode = o.optString("monthlyMode").takeIf { it.isNotEmpty() },
                anchorAt = o.optLong("anchorAt", 0L),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun intListOf(a: JSONArray?): List<Int>? {
        if (a == null) return null
        val out = mutableListOf<Int>()
        for (i in 0 until a.length()) out += a.optInt(i)
        return out.ifEmpty { null }
    }

    class Rule(
        val unit: String,
        val interval: Int,
        val hour: Int,
        val minute: Int,
        val weekdays: List<Int>?,
        val monthDays: List<Int>?,
        val months: List<Int>?,
        val monthlyMode: String?,
        val anchorAt: Long,
    )

    /** 自定义重复规则的下一次运行（本地日历时间）。 */
    fun computeRuleNext(
        rule: Rule,
        from: Long,
    ): Long? {
        val zone = ZoneId.systemDefault()
        val interval = max(1, rule.interval)
        val anchor = Instant.ofEpochMilli(rule.anchorAt).atZone(zone)
        when (rule.unit) {
            "minute" -> {
                val step = interval * 60_000L
                val steps = max(1L, floor((from - rule.anchorAt).toDouble() / step).toLong() + 1)
                return rule.anchorAt + steps * step
            }

            "hourly" -> {
                val base =
                    anchor
                        .toLocalDateTime()
                        .withMinute(rule.minute)
                        .withSecond(0)
                        .withNano(0)
                val step = interval * 3_600_000L
                val steps = max(0L, floor((from - base.atZone(zone).toInstant().toEpochMilli()).toDouble() / step).toLong() + 1)
                return base.atZone(zone).toInstant().toEpochMilli() + steps * step
            }

            "daily" -> {
                for (index in 0 until 36_600) {
                    val date = anchor.toLocalDate().plusDays(index.toLong() * interval)
                    val candidate = atTime(date, rule.hour, rule.minute, zone)
                    if (candidate > from) return candidate
                }
                return null
            }

            "weekly" -> {
                var anchorWeek = anchor.toLocalDate()
                val dowSun0 = anchorWeek.dayOfWeek.value % 7
                anchorWeek = anchorWeek.minusDays(((dowSun0 + 6) % 7).toLong())
                // cron 周日为 0，间隔周以周一为起点，遍历顺序须与下方 dayOffset 一致。
                val weekdays = (rule.weekdays?.takeIf { it.isNotEmpty() } ?: listOf(1)).sortedBy { (it + 6) % 7 }
                var week = 0
                while (week < 5_220) {
                    for (weekday in weekdays) {
                        val dayOffset = (weekday + 6) % 7
                        val date = anchorWeek.plusDays((week * 7 + dayOffset).toLong())
                        val candidate = atTime(date, rule.hour, rule.minute, zone)
                        if (candidate > from) return candidate
                    }
                    week += interval
                }
                return null
            }

            "monthly" -> {
                var offset = 0
                while (offset <= 1_200) {
                    val monthBase = LocalDate.of(anchor.year, anchor.monthValue, 1).plusMonths(offset.toLong())
                    val candidates: List<LocalDate> =
                        if (rule.monthlyMode == "weekday") {
                            listOf(firstWeekdayOfMonth(monthBase.year, monthBase.monthValue, rule.weekdays?.firstOrNull() ?: 1))
                        } else {
                            (rule.monthDays?.takeIf { it.isNotEmpty() } ?: listOf(1)).sorted().mapNotNull { day ->
                                val d = monthBase.plusDays((day - 1).toLong())
                                if (d.monthValue == monthBase.monthValue) d else null
                            }
                        }
                    for (d in candidates) {
                        val candidate = atTime(d, rule.hour, rule.minute, zone)
                        if (candidate > from) return candidate
                    }
                    offset += interval
                }
                return null
            }

            "yearly" -> {
                val targetMonth = rule.months?.firstOrNull()?.let { (((it - 1) % 12) + 12) % 12 } ?: (anchor.monthValue - 1)
                val targetDay = rule.monthDays?.firstOrNull() ?: anchor.dayOfMonth
                var offset = 0
                while (offset < 400) {
                    val year = anchor.year + offset
                    val d = LocalDate.of(year, 1, 1).plusMonths(targetMonth.toLong()).plusDays((targetDay - 1).toLong())
                    if (d.monthValue - 1 != targetMonth) {
                        offset += interval
                        continue
                    }
                    val candidate = atTime(d, rule.hour, rule.minute, zone)
                    if (candidate > from) return candidate
                    offset += interval
                }
                return null
            }
        }
        return null
    }

    private fun firstWeekdayOfMonth(
        year: Int,
        month: Int,
        weekday: Int,
    ): LocalDate {
        val first = LocalDate.of(year, month, 1)
        val firstDow = first.dayOfWeek.value % 7
        return first.plusDays(((weekday - firstDow + 7) % 7).toLong())
    }

    private fun atTime(
        date: LocalDate,
        hour: Int,
        minute: Int,
        zone: ZoneId,
    ): Long =
        date
            .atTime(hour, minute)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

    /** 统一入口：有 scheduleRule 用规则推进，否则回退 cron 解析。 */
    fun computeNext(
        cronExpr: String,
        rule: Rule?,
        from: Long,
    ): Long? = if (rule != null) computeRuleNext(rule, from) else computeCronNext(cronExpr, from)

    /**
     * 新建任务的首次触发。一次性固定月日 cron 刚错过目标分钟（小于 1 分钟）立即补执行；
     * 已陈旧（超过 1 分钟、30 分钟窗口内）的目标视为模型算错，拒绝并提示改用相对延迟。
     */
    fun computeInitialNext(
        cronExpr: String,
        rule: Rule?,
        oneShot: Boolean,
        from: Long,
    ): Long? {
        val next = if (rule != null) computeRuleNext(rule, from) else computeCronNext(cronExpr, from)
        if (!oneShot || rule != null) return next
        if (!fixedCalendar.matches(cronExpr.trim())) return next
        val firedAt = computeCronNext(cronExpr, from - 30 * 60_000L)
        val targetAge = if (firedAt != null && firedAt <= from) from - firedAt else null
        val rolledFar = next == null || next - from > 30 * 60_000L
        if (targetAge != null && rolledFar) {
            if (targetAge < 60_000L) return from
            throw AutomationException(
                "一次性定时任务的目标时间已过去；相对时间请使用 relativeDelayMinutes，绝对时间请确认未来时刻后重试",
            )
        }
        return next
    }

    /** 「每 N 单位」carrier（intervalUnit + interval）归一化为权威 scheduleRule。 */
    fun buildIntervalRule(
        unit: String,
        interval: Int,
        cronExpr: String,
        anchorAt: Long,
    ): JSONObject {
        val parts = cronExpr.trim().split(ws)

        // 展开 cron 字段：支持通配、单值、逗号、区间（1-5）与步长（0/2、1-15/3）。
        // 旧实现只接受纯整数，1-5 会被静默丢掉并回退成单日，用户设置的规则形同被改写。
        fun expand(
            idx: Int,
            min: Int,
            max: Int,
        ): List<Int>? {
            if (idx >= parts.size) return null
            val s = parts[idx].trim()
            if (s == "*" || s == "?") return null
            val out = sortedSetOf<Int>()
            for (token in s.split(',')) {
                val body = token.trim()
                if (body.isEmpty()) throw AutomationException("无效的 cron 字段: $s")
                val step =
                    body.substringAfter('/', "1").toIntOrNull()
                        ?: throw AutomationException("无效的 cron 步长: $body")
                if (step < 1) throw AutomationException("无效的 cron 步长: $body")
                val range = body.substringBefore('/')
                val (lo, hi) =
                    when {
                        range == "*" -> {
                            min to max
                        }

                        '-' in range -> {
                            val pair = range.split('-', limit = 2)
                            val a = pair[0].toIntOrNull() ?: throw AutomationException("无效的 cron 区间: $body")
                            val b = pair[1].toIntOrNull() ?: throw AutomationException("无效的 cron 区间: $body")
                            a to b
                        }

                        else -> {
                            val v = range.toIntOrNull() ?: throw AutomationException("无效的 cron 字段: $body")
                            // 带步长的裸值是 v..max（OCR #819）：与 parseCron 同口径，
                            // 否则 5/2 校验成 {5,7,...} 而规则里只剩 {5}。
                            if ('/' in body) v to max else v to v
                        }
                    }
                if (lo < min || hi > max || lo > hi) throw AutomationException("cron 字段超出范围: $body")
                var v = lo
                while (v <= hi) {
                    out += v
                    v += step
                }
            }
            if (out.isEmpty()) throw AutomationException("无效的 cron 字段: $s")
            return out.toList()
        }

        // 分钟/小时只接受单值或通配（#757）：interval 规则一个周期只有一个
        // 分钟/小时槽位，多值/步长（0,30、*/15、9-17）表达不了。旧实现
        // takeIf{size==1} 把它们静默丢掉回退 anchor，用户规则被悄悄改写。
        // 现在显式拒绝，让用户改用 cron 规则（computeCronNext 支持多值）。
        // 分钟与小时各自的范围不同（0-59 / 0-23）：统一按 0-59 校验会让
        // hour=25 落库，之后 atTime(25, …) 直接抛 DateTimeException。
        fun single(
            idx: Int,
            min: Int,
            max: Int,
        ): Int? {
            val values = expand(idx, min, max) ?: return null
            if (values.size != 1) {
                throw AutomationException(
                    "每 N 单位的规则里分钟/小时只能是单值或 *；多值与步长请用 cron 表达式",
                )
            }
            return values.first()
        }
        val zone = ZoneId.systemDefault()
        val anchor = Instant.ofEpochMilli(anchorAt).atZone(zone)
        val minute = single(0, 0, 59) ?: anchor.minute
        val hour = single(1, 0, 23) ?: anchor.hour
        val monthDays = expand(2, 1, 31) ?: listOf(anchor.dayOfMonth)
        val months = expand(3, 1, 12) ?: listOf(anchor.monthValue)
        // 周日 0/7 双写法归一到 0（OCR #819）：内核校验 weekdays 只收 0-6，
        // 7 会让整条规则被拒；去重防 0-7 展开出双份周日。
        val weekdays = (expand(4, 0, 7)?.map { if (it == 7) 0 else it }?.distinct()?.sorted()) ?: listOf(1)
        val o = JSONObject().put("interval", interval).put("anchorAt", anchorAt)
        when (unit) {
            "minute" -> {
                o.put("unit", "minute").put("hour", anchor.hour).put("minute", anchor.minute)
            }

            "hourly" -> {
                o.put("unit", "hourly").put("hour", 0).put("minute", minute)
            }

            "daily" -> {
                o.put("unit", "daily").put("hour", hour).put("minute", minute)
            }

            "weekly" -> {
                o
                    .put("unit", "weekly")
                    .put("hour", hour)
                    .put("minute", minute)
                    .put("weekdays", JSONArray(weekdays))
            }

            "monthly" -> {
                o
                    .put("unit", "monthly")
                    .put("hour", hour)
                    .put("minute", minute)
                    .put("monthDays", JSONArray(monthDays))
                    .put("monthlyMode", "date")
            }

            "yearly" -> {
                o
                    .put("unit", "yearly")
                    .put("hour", hour)
                    .put("minute", minute)
                    .put("months", JSONArray(months))
                    .put("monthDays", JSONArray(monthDays))
            }

            else -> {
                throw AutomationException("不支持的 intervalUnit: $unit")
            }
        }
        return o
    }
}

/**
 * automations 表的本地读写层。与内核共用 tasks-index.sqlite；
 * 写入仅在应答内核请求与本地调度时发生，读取全部经由本类。
 */
class AutomationStore(
    private val ctx: Context,
) {
    // 所有调度任务共用同一个数据库，备份排空任务后才能确定最后一个连接已经关闭。
    internal object Connection {
        @Volatile
        var db: SQLiteDatabase? = null

        @Synchronized
        fun closeForBackup() {
            db?.close()
            db = null
        }
    }

    private companion object {
        // 每次认领生成新的所有者令牌；慢回调由进程内登记续租。进程退出后租约到期即可接管。
        const val LEASE_MS = 10 * 60_000L
        val liveOwners = ConcurrentHashMap.newKeySet<String>()

        // 暂停或重试耗尽后只允许原键对账。进程在回调前退出时，回收的认领可能没有 retry_at。
        const val EXHAUSTED = """dispatch_attempts >= 3"""
        const val DUE = """running = 0 AND (
            (enabled = 1 AND NOT ($EXHAUSTED) AND lifecycle_status = 'active' AND dispatch_status IN ('idle', 'retry')) OR
            (enabled = 0 AND lifecycle_status IN ('paused', 'failed') AND dispatch_id IS NOT NULL
                AND dispatch_status IN ('idle', 'retry', 'failed_to_dispatch')))
            AND COALESCE(retry_at, CASE WHEN enabled = 0 THEN 0 ELSE next_run_at END) <= CAST(? AS INTEGER)"""

        // 发送前原子预扣，不能等回调才计次：进程退出或后台队列拒绝回调都会丢失该次记账。查账不扣。
        const val CLAIM = """UPDATE automations SET running = 1, dispatch_status = 'claimed',
            dispatch_attempts = dispatch_attempts + enabled,
            claimed_at = ?, claim_owner = ?, claim_lease_until = ?, dispatch_id = COALESCE(dispatch_id, ?),
            revision = ?, updated_at = ? WHERE automation_id = ? AND revision = ? AND $DUE"""
        const val OWNED = """automation_id = ? AND running = 1 AND claim_owner = ? AND dispatch_id = ?"""
        const val RESUBMIT = """UPDATE automations SET dispatch_attempts = dispatch_attempts + 1
            WHERE $OWNED AND enabled = 1 AND NOT ($EXHAUSTED)"""
        const val RELEASE = """running = 0, claimed_at = NULL, claim_owner = NULL, claim_lease_until = NULL"""
        const val RENAME = """UPDATE automations SET title = ?, revision = ?, updated_at = ?
            WHERE automation_id = ? AND workspace_key = ?"""
        const val EDITABLE = """running = 0 AND dispatch_id IS NULL"""

        // 设置页与 CronUpdate 共用开关。暂停不得撤销在途记账；重新启用不能跳过对账或次数上限。
        const val TOGGLE = """UPDATE automations SET enabled = ?1, next_run_at = CASE WHEN ?1 THEN ?2 END,
            lifecycle_status = CASE WHEN ?1 THEN 'active' ELSE 'paused' END,
            title = COALESCE(?3, title), updated_at = ?4, revision = ?5,
            dispatch_status = CASE WHEN $EDITABLE THEN 'idle' ELSE dispatch_status END,
            dispatch_attempts = CASE WHEN $EDITABLE THEN 0 ELSE dispatch_attempts END,
            dispatch_session_id = CASE WHEN NOT ($EDITABLE) THEN dispatch_session_id END,
            retry_at = CASE WHEN NOT ($EDITABLE) THEN retry_at END,
            last_error = CASE WHEN NOT ($EDITABLE) THEN last_error END
            WHERE automation_id = ? AND revision = ? AND workspace_key = ?
            AND (?1 = 0 OR ((enabled = 1 OR dispatch_id IS NULL)
                AND (recurring = 1 OR scheduled_run_count < COALESCE(max_runs, 1))))"""
        const val SETTLE = """UPDATE automations SET $RELEASE,
            run_count = run_count + 1, scheduled_run_count = scheduled_run_count + 1,
            last_run_at = ?1, next_run_at = CASE WHEN enabled = 1 THEN ?2 END,
            enabled = CASE WHEN ?2 IS NULL THEN 0 ELSE enabled END,
            lifecycle_status = CASE WHEN ?2 IS NULL THEN 'completed' WHEN enabled = 0 THEN 'paused' ELSE lifecycle_status END,
            dispatch_id = NULL, dispatch_session_id = NULL, retry_at = NULL, dispatch_status = 'idle',
            dispatch_attempts = 0, last_error = NULL, updated_at = ?1, revision = ?3 WHERE $OWNED"""

        // 三次上限只限制发送，不限制对账。读取写入时的 enabled，涵盖 RPC 发出后用户才暂停的情形。
        const val STOP_SENDING = """(?1 = 'NONE' OR $EXHAUSTED)"""
        const val RETRY_PENDING = """(?1 = 'SAME_COMMAND' OR (enabled = 1 AND NOT $STOP_SENDING))"""
        const val FAIL = """UPDATE automations SET $RELEASE,
            dispatch_status = CASE WHEN enabled = 0 AND ?1 != 'SAME_COMMAND' THEN 'idle'
                WHEN $STOP_SENDING THEN 'failed_to_dispatch' ELSE 'retry' END,
            retry_at = CASE WHEN $RETRY_PENDING THEN ?2 END,
            next_run_at = CASE WHEN enabled = 1 AND NOT $STOP_SENDING THEN ?2 END,
            last_error = CASE WHEN enabled = 0 AND ?1 = 'NEW_COMMAND' THEN NULL ELSE ?3 END,
            updated_at = ?4, revision = ?5,
            enabled = CASE WHEN $STOP_SENDING THEN 0 ELSE enabled END,
            lifecycle_status = CASE WHEN enabled = 1 AND $STOP_SENDING THEN 'failed' ELSE lifecycle_status END,
            dispatch_id = CASE WHEN ?1 = 'SAME_COMMAND' THEN dispatch_id END,
            dispatch_session_id = CASE WHEN $RETRY_PENDING THEN dispatch_session_id END WHERE $OWNED"""
        const val RENEW = """UPDATE automations SET claim_lease_until = ? WHERE running = 1 AND claim_owner = ?"""
        const val RECOVER = """UPDATE automations SET $RELEASE,
            dispatch_status = CASE WHEN $EXHAUSTED THEN 'failed_to_dispatch' ELSE 'idle' END,
            enabled = CASE WHEN $EXHAUSTED THEN 0 ELSE enabled END,
            lifecycle_status = CASE WHEN enabled = 1 AND $EXHAUSTED THEN 'failed' ELSE lifecycle_status END,
            next_run_at = CASE WHEN NOT ($EXHAUSTED) THEN next_run_at END
            WHERE (running = 1 OR dispatch_status = 'claimed')
            AND (claim_owner IS NULL OR claim_lease_until IS NULL OR claim_lease_until <= ?)"""
    }

    private val tag = "AutomationStore"

    private val schemaStatements =
        listOf(
            "CREATE TABLE IF NOT EXISTS automations (" +
                "automation_id TEXT PRIMARY KEY, title TEXT NOT NULL DEFAULT '', cron_expr TEXT NOT NULL, " +
                "prompt TEXT NOT NULL, model TEXT, provider TEXT, mode TEXT, thought_level TEXT, " +
                "model_selection TEXT, workspace_key TEXT NOT NULL, workspace_path TEXT NOT NULL, " +
                "workspace_identity TEXT, target_task_id TEXT, bot_delivery_target TEXT, " +
                "location_kind TEXT NOT NULL DEFAULT 'local', recurring INTEGER NOT NULL DEFAULT 1, " +
                "max_runs INTEGER, end_at INTEGER, schedule_rule TEXT, " +
                "schedule_edited_by_user INTEGER NOT NULL DEFAULT 0, run_count INTEGER NOT NULL DEFAULT 0, " +
                "scheduled_run_count INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1, " +
                "lifecycle_status TEXT NOT NULL DEFAULT 'active', next_run_at INTEGER, last_run_at INTEGER, " +
                "running INTEGER NOT NULL DEFAULT 0, claimed_at INTEGER, " +
                "dispatch_status TEXT NOT NULL DEFAULT 'idle', dispatch_attempts INTEGER NOT NULL DEFAULT 0, " +
                "retry_at INTEGER, last_error TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS idx_automations_due ON automations (enabled, next_run_at)",
            "CREATE INDEX IF NOT EXISTS idx_automations_retry ON automations (enabled, retry_at)",
            "CREATE INDEX IF NOT EXISTS idx_automations_workspace ON automations (workspace_key)",
        )

    private fun open(): SQLiteDatabase? {
        Connection.db?.let { if (it.isOpen) return it }
        synchronized(Connection) {
            Connection.db?.let { if (it.isOpen) return it }
            return try {
                val f = File(ctx.filesDir, "zcode-data/.zcode/v2/tasks-index.sqlite")
                f.parentFile?.mkdirs()
                val d =
                    SQLiteDatabase.openDatabase(
                        f.absolutePath,
                        null,
                        SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
                    )
                try {
                    d.execSQL("PRAGMA busy_timeout=5000")
                } catch (e: Throwable) {
                    AppLog.w(tag, "设置 busy_timeout 失败：${e.message}")
                }
                try {
                    for (stmt in schemaStatements) d.execSQL(stmt)
                    ensureClaimColumns(d)
                } catch (e: Exception) {
                    runCatching { d.close() }
                    throw IllegalStateException("初始化 automations 表失败", e)
                }
                // 一次性回填（#758，OCR r7 修正）：只修旧版 fail() 留下的
                // 死行——failed_to_dispatch 且 enabled=1/active/无重试时刻。
                // claimed（内核在途）与 retry（退避中）都是内核管理的活状态，
                // 一律不碰：重置它们会绕过重试上限并让热失败任务紧循环。
                // 门控用私有标记表（OCR r9 medium）：user_version 是整库头字段，
                // 这个 sqlite 与内核共用，app 私有回填占住 1 会让内核未来的
                // 合法迁移被 ver<1 闸门跳过，内核先升位也会永久跳过本回填。
                runCatching {
                    d.execSQL("CREATE TABLE IF NOT EXISTS _app_migrations (name TEXT PRIMARY KEY, applied_at INTEGER)")
                    val done =
                        d
                            .rawQuery("SELECT 1 FROM _app_migrations WHERE name = 'dispatch_backfill_v1'", null)
                            .use { c -> c.count > 0 }
                    if (!done) {
                        d.execSQL(
                            "UPDATE automations SET dispatch_status = 'idle', dispatch_attempts = 0 " +
                                "WHERE dispatch_status = 'failed_to_dispatch' AND enabled = 1 " +
                                "AND lifecycle_status = 'active' AND running = 0 AND retry_at IS NULL",
                        )
                        d.execSQL(
                            "INSERT OR REPLACE INTO _app_migrations (name, applied_at) " +
                                "VALUES ('dispatch_backfill_v1', ${System.currentTimeMillis()})",
                        )
                    }
                }.onFailure { AppLog.w(tag, "dispatch_status 回填失败：${it.message}") }
                Connection.db = d
                d
            } catch (e: Throwable) {
                AppLog.e(tag, "打开任务库失败", e)
                null
            }
        }
    }

    private fun ensureClaimColumns(d: SQLiteDatabase) {
        // 内核也可能先建共享表；事务内检查、补列，避免多个 Store 同时升级。
        d.beginTransaction()
        try {
            val columns = mutableSetOf<String>()
            d.rawQuery("PRAGMA table_info(automations)", null).use { c ->
                val name = c.getColumnIndexOrThrow("name")
                while (c.moveToNext()) columns += c.getString(name)
            }
            val additions =
                listOf(
                    "claim_owner TEXT",
                    "claim_lease_until INTEGER",
                    "dispatch_id TEXT",
                    "dispatch_session_id TEXT",
                    "revision TEXT NOT NULL DEFAULT ''",
                )
            for (definition in additions) {
                if (definition.substringBefore(' ') !in columns) {
                    d.execSQL("ALTER TABLE automations ADD COLUMN $definition")
                }
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    private fun rowToJson(c: Cursor): JSONObject {
        val o = JSONObject()
        for (i in 0 until c.columnCount) {
            val name = c.getColumnName(i)
            when (c.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> {
                }

                Cursor.FIELD_TYPE_INTEGER -> {
                    o.put(name, c.getLong(i))
                }

                Cursor.FIELD_TYPE_FLOAT -> {
                    o.put(name, c.getDouble(i))
                }

                else -> {
                    o.put(name, c.getString(i))
                }
            }
        }
        return o
    }

    fun insert(values: ContentValues): Boolean {
        val d = open() ?: return false
        return try {
            d.insertWithOnConflict("automations", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L
        } catch (e: Throwable) {
            AppLog.e(tag, "插入任务失败", e)
            false
        }
    }

    fun getRow(
        id: String,
        workspaceKey: String? = null,
    ): JSONObject? {
        val d = open() ?: return null
        return try {
            val (where, args) =
                if (workspaceKey == null) {
                    "automation_id = ?" to arrayOf(id)
                } else {
                    "automation_id = ? AND workspace_key = ?" to arrayOf(id, workspaceKey)
                }
            d.rawQuery("SELECT * FROM automations WHERE $where", args).use { c ->
                if (c.moveToNext()) rowToJson(c) else null
            }
        } catch (e: Throwable) {
            AppLog.e(tag, "读取任务失败：$id", e)
            null
        }
    }

    fun listRows(workspaceKey: String): List<JSONObject> {
        val d = open() ?: return emptyList()
        val out = mutableListOf<JSONObject>()
        try {
            d
                .rawQuery(
                    "SELECT * FROM automations WHERE workspace_key = ? ORDER BY created_at DESC",
                    arrayOf(workspaceKey),
                ).use { c ->
                    while (c.moveToNext()) out += rowToJson(c)
                }
        } catch (e: Throwable) {
            AppLog.e(tag, "列出任务失败", e)
        }
        return out
    }

    /** 标题不影响本轮输入，也不能抹掉在途命令、重试退避或结算结果。 */
    internal fun rename(
        id: String,
        workspaceKey: String,
        title: String,
        now: Long,
    ): Boolean {
        val d = open() ?: return false
        return d.compileStatement(RENAME).use { st ->
            st.bindString(1, title)
            st.bindString(2, UUID.randomUUID().toString())
            st.bindLong(3, now)
            st.bindString(4, id)
            st.bindString(5, workspaceKey)
            st.executeUpdateDelete() == 1
        }
    }

    internal fun update(
        row: JSONObject,
        values: ContentValues,
        workspaceKey: String? = null,
    ): Boolean {
        val d = open() ?: return false
        val id = row.getString("automation_id")
        return try {
            val revision = row.getString("revision")
            val newRevision = UUID.randomUUID().toString()
            val changesInput = listOf("prompt", "cron_expr", "schedule_rule", "recurring", "max_runs").any(values::containsKey)
            if (!changesInput && values.containsKey("enabled") && values.getAsString("lifecycle_status") != "completed") {
                return d.compileStatement(TOGGLE).use { st ->
                    st.bindLong(1, values.getAsLong("enabled"))
                    values.getAsLong("next_run_at")?.let { st.bindLong(2, it) }
                    values.getAsString("title")?.let { st.bindString(3, it) }
                    st.bindLong(4, values.getAsLong("updated_at"))
                    st.bindString(5, newRevision)
                    st.bindString(6, id)
                    st.bindString(7, revision)
                    st.bindString(8, workspaceKey ?: row.getString("workspace_key"))
                    st.executeUpdateDelete() == 1
                }
            }
            val (where, args) =
                if (workspaceKey == null) {
                    "automation_id = ? AND revision = ?" to arrayOf(id, revision)
                } else {
                    "automation_id = ? AND revision = ? AND workspace_key = ?" to arrayOf(id, revision, workspaceKey)
                }
            // 认领、结算或另一次编辑已推进版本时，不得以旧快照覆盖它。暂停只阻止后续
            // 发送，不撤销已发出命令的记账权；结果未明时不允许改写同一 ID 的输入或计划。
            val edited = ContentValues(values)
            edited.put("revision", newRevision)
            edited.put("dispatch_status", "idle")
            edited.put("dispatch_attempts", 0)
            edited.putNull("dispatch_session_id")
            edited.putNull("retry_at")
            d.update("automations", edited, "$where AND $EDITABLE", args) > 0
        } catch (e: Throwable) {
            AppLog.e(tag, "更新任务失败：$id", e)
            false
        }
    }

    fun delete(
        id: String,
        workspaceKey: String? = null,
    ): Boolean {
        val d = open() ?: return false
        return try {
            val (where, args) =
                if (workspaceKey == null) {
                    "automation_id = ?" to arrayOf(id)
                } else {
                    "automation_id = ? AND workspace_key = ?" to arrayOf(id, workspaceKey)
                }
            d.delete("automations", where, args) > 0
        } catch (e: Throwable) {
            AppLog.e(tag, "删除任务失败：$id", e)
            false
        }
    }

    fun checkBinding(
        workspaceKey: String,
        targetTaskId: String,
    ): Boolean {
        val d = open() ?: return false
        return try {
            d
                .rawQuery(
                    "SELECT COUNT(*) FROM automations WHERE workspace_key = ? AND target_task_id = ?",
                    arrayOf(workspaceKey, targetTaskId),
                ).use { c -> c.moveToNext() && c.getLong(0) > 0 }
        } catch (_: Throwable) {
            false
        }
    }

    /** 到期的发送或对账；已停用的任务只能按原键查询。 */
    fun listDue(now: Long): List<JSONObject> {
        val d = open() ?: return emptyList()
        val out = mutableListOf<JSONObject>()
        try {
            d
                .rawQuery(
                    "SELECT * FROM automations WHERE $DUE",
                    arrayOf(now.toString()),
                ).use { c ->
                    while (c.moveToNext()) out += rowToJson(c)
                }
        } catch (e: Throwable) {
            AppLog.e(tag, "查询到期任务失败", e)
        }
        return out
    }

    /** 只有仍到期且未被编辑的快照才能派发；每次认领也推进版本，阻止旧 tick 重用快照。 */
    internal fun claim(
        row: JSONObject,
        now: Long,
    ): AutomationDispatchClaim? {
        val d = open() ?: return null
        val owner = UUID.randomUUID().toString()
        val dispatchId = if (row.isNull("dispatch_id")) UUID.randomUUID().toString() else row.getString("dispatch_id")
        val claim = AutomationDispatchClaim(row, owner, dispatchId)
        liveOwners.add(owner)
        var claimed = false
        try {
            d.compileStatement(CLAIM).use { st ->
                st.bindLong(1, now)
                st.bindString(2, owner)
                st.bindLong(3, now + LEASE_MS)
                st.bindString(4, dispatchId)
                st.bindString(5, owner)
                st.bindLong(6, now)
                st.bindString(7, claim.id)
                st.bindString(8, row.getString("revision"))
                st.bindLong(9, now)
                claimed = st.executeUpdateDelete() == 1
            }
            return claim.takeIf { claimed }
        } catch (e: Exception) {
            AppLog.e(tag, "认领任务失败：${claim.id}", e)
            return null
        } finally {
            if (!claimed) liveOwners.remove(owner)
        }
    }

    /** 后台队列拒绝回调时停止续租，下一次回收可安全重放同一命令。 */
    internal fun stopRenewing(claim: AutomationDispatchClaim) {
        liveOwners.remove(claim.ownerId)
    }

    /** 冷恢复后的第二帧也是一次发送，预扣同时复查所有者和暂停状态。 */
    internal fun reserveResubmit(claim: AutomationDispatchClaim): Boolean {
        val d = open() ?: return false
        return d.compileStatement(RESUBMIT).use { st ->
            st.bindAllArgsAsStrings(claim.args)
            st.executeUpdateDelete() == 1
        }
    }

    /** 临时会话只绑定到本轮，确保 ACK 丢失后仍在同一个会话内去重。 */
    internal fun bindDispatchSession(
        claim: AutomationDispatchClaim,
        sid: String,
    ): Boolean {
        val d = open() ?: return false
        val values = ContentValues().apply { put("dispatch_session_id", sid) }
        return d.update("automations", values, "$OWNED AND enabled = 1", claim.args) == 1
    }

    /** 按所有者而非编辑版本结算一次；已暂停的任务仍计次，但不安排下一轮。 */
    internal fun settle(
        claim: AutomationDispatchClaim,
        now: Long,
        nextRunAt: Long?,
    ) {
        try {
            open()?.execSQL(SETTLE, arrayOf<Any?>(now, nextRunAt, UUID.randomUUID().toString(), *claim.args))
        } catch (e: Exception) {
            AppLog.e(tag, "结算任务失败：${claim.id}", e)
        } finally {
            stopRenewing(claim)
        }
    }

    /** 未收到明确拒绝时沿用原 commandId；否则旧失败 ACK 会阻止真正的重试。 */
    internal fun fail(
        claim: AutomationDispatchClaim,
        message: String,
        now: Long,
        retry: DispatchRetry = DispatchRetry.SAME_COMMAND,
    ) {
        try {
            open()?.execSQL(
                FAIL,
                arrayOf<Any>(retry.name, now + 300_000L, message.take(500), now, UUID.randomUUID().toString(), *claim.args),
            )
        } catch (e: Exception) {
            AppLog.e(tag, "记录派发失败时出错：${claim.id}", e)
        } finally {
            stopRenewing(claim)
        }
    }

    /** 先续租再回收，避免休眠后首个 tick 把仍在等回调的慢任务重复派发。 */
    fun resetStaleRunning(now: Long) {
        val d = open() ?: return
        d.beginTransaction()
        try {
            for (owner in liveOwners) d.execSQL(RENEW, arrayOf(now + LEASE_MS, owner))
            // 两个闸门一起复位；保留 dispatch_id 和本轮会话，重放由 CommandInbox 去重。
            d.execSQL(RECOVER, arrayOf(now))
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    fun setEnabled(
        id: String,
        enabled: Boolean,
        nextRunAt: Long?,
        now: Long,
    ): Boolean {
        val row = getRow(id) ?: return false
        val cv = ContentValues()
        cv.put("enabled", if (enabled) 1 else 0)
        if (enabled) {
            // 算不出下次运行的启用请求直接拒绝（不落库）：否则会写出
            // enabled=1 + 无 next_run_at 的「显示启用却永不触发」行，
            // 与 AutomationHost.update 的拒绝口径一致。
            if (nextRunAt == null) return false
            cv.put("next_run_at", nextRunAt)
            cv.put("lifecycle_status", "active")
        } else {
            // 停用时清掉陈旧的下次时刻：避免暂停行留着过期 next_run_at 被误展示/误用。
            cv.putNull("next_run_at")
            cv.put("lifecycle_status", "paused")
        }
        cv.put("updated_at", now)
        return update(row, cv)
    }
}

/**
 * automation 反向请求应答端（内核工具 CronCreate/CronList 等的落地实现）。
 * 五个方法均为「内核向客户端发起」，在此完成校验、落库与应答。
 */
object AutomationHost {
    // OCR low #221：原本持有指向自身的 inst + 忽略 ctx 的双重检查 get(ctx)，
    // 是纯冗余间接层；调用方已改成直接引用本 object。

    /** 返回 true 表示该请求已受理（异步应答，勿在调用线程等待）。 */
    fun handleReverse(
        rt: CoreRuntime,
        ctrl: ZController,
        id: Any,
        method: String,
        params: JSONObject,
    ): Boolean {
        if (!method.startsWith("automation/")) return false
        BackupTransaction.submitAutomation {
            // 等待后台执行期间可能已停核、重启或被默认应答抢先结算；不得再写宿主库。
            if (!rt.isReversePending(id)) return@submitAutomation
            try {
                when (method) {
                    "automation/create" -> {
                        val a = create(ctrl, params)
                        rt.respond(id, JSONObject().put("automation", a))
                    }

                    "automation/list" -> {
                        val arr = JSONArray()
                        list(ctrl).forEach { arr.put(it) }
                        rt.respond(id, JSONObject().put("automations", arr))
                    }

                    "automation/update" -> {
                        val a =
                            update(ctrl, params)
                                ?: throw AutomationException("Scheduled task not found in the current workspace.")
                        rt.respond(id, JSONObject().put("automation", a))
                    }

                    "automation/delete" -> {
                        rt.respond(id, JSONObject().put("deleted", delete(ctrl, params)))
                    }

                    "automation/checkTaskBinding" -> {
                        rt.respond(id, JSONObject().put("bound", checkBinding(ctrl, params)))
                    }

                    else -> {
                        rt.respond(id, JSONObject())
                    }
                }
            } catch (e: AutomationException) {
                rt.respondError(id, -32603, e.message ?: "automation error")
            } catch (t: Throwable) {
                rt.respondError(id, -32603, t.toString())
            }
        }
        return true
    }

    // ------------------------------------------------------------ 各方法实现

    fun create(
        ctrl: ZController,
        params: JSONObject,
    ): JSONObject {
        val now = System.currentTimeMillis()
        val title = params.optString("title", "")
        val prompt = params.optString("prompt").trim()
        if (prompt.isEmpty()) throw AutomationException("prompt is required")
        var cronExpr = params.optString("cronExpr").trim()
        if (cronExpr.isEmpty()) throw AutomationException("cronExpr is required")
        if (AutomationSchedule.parseCron(cronExpr) == null) throw AutomationException("无效的 cron 表达式: $cronExpr")
        val relativeDelayMinutes =
            if (params.has("relativeDelayMinutes") &&
                !params.isNull("relativeDelayMinutes")
            ) {
                params.optInt("relativeDelayMinutes")
            } else {
                null
            }
        val intervalUnit = params.optString("intervalUnit").takeIf { it.isNotEmpty() }
        val interval = if (params.has("interval") && !params.isNull("interval")) params.optInt("interval") else null
        if ((intervalUnit == null) != (interval == null)) throw AutomationException("intervalUnit 与 interval 必须配对")
        if (relativeDelayMinutes != null && intervalUnit != null) {
            throw AutomationException("relativeDelayMinutes 不能与 intervalUnit 同传")
        }
        if (interval != null && (interval < 1 || interval > 200)) throw AutomationException("interval 必须在 1-200 之间")
        // 与 interval 同一套口径：0/负数会被 parseRule 的 max(1,…) 静默锚到未来 1 分钟，
        // 任意大的值也会溢出成过去时间（#219）。上限取一年。
        if (relativeDelayMinutes != null && (relativeDelayMinutes < 1 || relativeDelayMinutes > 525_600)) {
            throw AutomationException("relativeDelayMinutes 必须在 1-525600 之间（最多一年）")
        }
        val mode = params.optString("mode").takeIf { it.isNotEmpty() }
        val targetTaskId = params.optString("targetTaskId").takeIf { it.isNotEmpty() }
        val modelSelectionJson = params.optJSONObject("modelSelection")?.toString()
        val recurring = if (params.has("recurring")) params.optBoolean("recurring", true) else true
        val maxRuns = if (params.has("maxRuns") && !params.isNull("maxRuns")) params.optInt("maxRuns") else null
        val botDeliveryTarget = params.optJSONObject("botDeliveryTarget")?.toString()

        var ruleJson: String? = null
        if (relativeDelayMinutes != null) {
            val zone = ZoneId.systemDefault()
            val target = Instant.ofEpochMilli(now + relativeDelayMinutes * 60_000L).atZone(zone)
            cronExpr = "${target.minute} ${target.hour} ${target.dayOfMonth} ${target.monthValue} *"
            ruleJson =
                JSONObject()
                    .put("unit", "minute")
                    .put("interval", relativeDelayMinutes)
                    .put("hour", target.hour)
                    .put("minute", target.minute)
                    .put("anchorAt", now)
                    .toString()
        } else if (intervalUnit != null && interval != null) {
            ruleJson = AutomationSchedule.buildIntervalRule(intervalUnit, interval, cronExpr, now).toString()
        }

        val rule = AutomationSchedule.parseRule(ruleJson)
        val oneShot = !recurring && (maxRuns ?: 1) <= 1
        val nextRunAt = AutomationSchedule.computeInitialNext(cronExpr, rule, oneShot, now)

        val wp = ctrl.workspacePath()
        val id = UUID.randomUUID().toString()
        val cv = ContentValues()
        cv.put("automation_id", id)
        cv.put("title", title)
        cv.put("cron_expr", cronExpr)
        cv.put("prompt", prompt)
        cv.put("model_selection", modelSelectionJson ?: "null")
        if (mode != null) cv.put("mode", mode) else cv.putNull("mode")
        cv.put("workspace_key", wp)
        cv.put("workspace_path", wp)
        if (targetTaskId != null) cv.put("target_task_id", targetTaskId) else cv.putNull("target_task_id")
        if (botDeliveryTarget != null) cv.put("bot_delivery_target", botDeliveryTarget) else cv.putNull("bot_delivery_target")
        cv.put("location_kind", "local")
        cv.put("recurring", if (recurring) 1 else 0)
        if (maxRuns != null) cv.put("max_runs", maxRuns) else cv.putNull("max_runs")
        cv.putNull("end_at")
        if (ruleJson != null) cv.put("schedule_rule", ruleJson) else cv.putNull("schedule_rule")
        cv.put("schedule_edited_by_user", 0)
        cv.put("run_count", 0)
        cv.put("scheduled_run_count", 0)
        cv.put("enabled", if (nextRunAt == null) 0 else 1)
        cv.put("lifecycle_status", if (nextRunAt == null) "completed" else "active")
        if (nextRunAt != null) cv.put("next_run_at", nextRunAt) else cv.putNull("next_run_at")
        cv.putNull("last_run_at")
        cv.put("running", 0)
        cv.putNull("claimed_at")
        cv.put("dispatch_status", "idle")
        cv.put("dispatch_attempts", 0)
        cv.putNull("retry_at")
        cv.putNull("last_error")
        cv.put("created_at", now)
        cv.put("updated_at", now)

        val store = AutomationStore(ctrl.appContext())
        if (!store.insert(cv)) throw AutomationException("写入 automations 表失败")
        val row = store.getRow(id) ?: throw AutomationException("读取新任务失败")
        return toProtocol(row)
    }

    fun list(ctrl: ZController): List<JSONObject> = AutomationStore(ctrl.appContext()).listRows(ctrl.workspacePath()).map { toProtocol(it) }

    fun update(
        ctrl: ZController,
        params: JSONObject,
    ): JSONObject? {
        val id = params.optString("automationId")
        if (id.isEmpty()) throw AutomationException("automationId is required")
        val store = AutomationStore(ctrl.appContext())
        val wp = ctrl.workspacePath()
        // 先按工作区取行：跨工作区访问一律按“不存在”处理，不泄露其存在性。
        val cur = store.getRow(id, wp) ?: return null
        val now = System.currentTimeMillis()
        val cv = ContentValues()
        var newCron = cur.optString("cron_expr")
        var ruleJson = cur.optString("schedule_rule").takeIf { it.isNotEmpty() && it != "null" }

        fun has(k: String): Boolean = params.has(k) && !params.isNull(k)

        if (has("title") && listOf("prompt", "cronExpr", "recurring", "maxRuns", "intervalUnit", "interval", "enabled").none(::has)) {
            if (!store.rename(id, wp, params.optString("title"), now)) return null
            return store.getRow(id, wp)?.let(::toProtocol)
        }
        if (has("title")) cv.put("title", params.optString("title"))
        if (has("prompt")) {
            val p = params.optString("prompt").trim()
            if (p.isEmpty()) throw AutomationException("prompt 不能为空")
            cv.put("prompt", p)
        }
        // 提前取 interval 对：改 cronExpr 的分支要用它判断「有没有同时给新规则」。
        val iu = params.optString("intervalUnit").takeIf { it.isNotEmpty() }
        val iv = if (has("interval")) params.optInt("interval") else null
        if (has("cronExpr")) {
            val c = params.optString("cronExpr").trim()
            if (AutomationSchedule.parseCron(c) == null) throw AutomationException("无效的 cron 表达式: $c")
            newCron = c
            cv.put("cron_expr", c)
            // 只改 cronExpr、未同时传 interval 对时必须清掉旧 schedule_rule（对齐内核
            // automationService.update 的 cronChanged 分支）：否则 computeNext 仍按旧
            // 规则推进，新 cron 被静默忽略，interval 任务也永远退不回纯 cron 调度。
            if (c != cur.optString("cron_expr") && iv == null) {
                ruleJson = null
                cv.putNull("schedule_rule")
            }
        }
        if (has("recurring")) {
            val rec = params.optBoolean("recurring", true)
            cv.put("recurring", if (rec) 1 else 0)
            // 对齐内核 automationService.update：转无限循环时清掉次数上限，
            // 否则之后再切回有限任务会带着陈旧 max_runs（OCR r7 medium）。
            if (rec) cv.putNull("max_runs")
        }
        if (has("maxRuns")) cv.put("max_runs", params.optInt("maxRuns"))
        if ((iu == null) != (iv == null)) throw AutomationException("intervalUnit 与 interval 必须配对")
        if (iu != null && iv != null) {
            if (iv < 1 || iv > 200) throw AutomationException("interval 必须在 1-200 之间")
            ruleJson = AutomationSchedule.buildIntervalRule(iu, iv, newCron, now).toString()
            cv.put("schedule_rule", ruleJson)
        }
        val rule = AutomationSchedule.parseRule(ruleJson)
        val next = AutomationSchedule.computeNext(newCron, rule, now)
        // 是否动了计划本身（#759）：只有改 cronExpr/interval/recurring 或显式
        // 传 enabled 才允许复活；改标题/prompt 不得把用户暂停的任务重新拉起。
        // maxRuns 只在新上限**超过已执行次数**时才算计划变化（OCR r9 medium）：
        // 内核 automationService.update 重算 reachedMax，完成 5 次后回存
        // maxRuns=3 或原样回存 5 都保持 completed，不能见 has 就复活。
        val nextRecurring = if (has("recurring")) params.optBoolean("recurring", true) else cur.optInt("recurring", 1) == 1
        val maxRunsRevives =
            if (has("maxRuns") && !nextRecurring) {
                params.optInt("maxRuns") > cur.optInt("scheduled_run_count", 0)
            } else {
                false
            }
        val scheduleChanged =
            has("cronExpr") || has("interval") || has("recurring") || has("enabled") || maxRunsRevives
        val curEnabled = cur.optInt("enabled", 1) == 1
        // optBoolean 对数字 0 会落到默认 true，把用户要暂停的任务悄悄拉起
        // （OCR r7 low）：非布尔形状一律拒绝，fail-closed。
        var explicitEnabled: Boolean? = null
        if (has("enabled")) {
            val on = params.get("enabled") as? Boolean
                ?: throw AutomationException("enabled 必须是布尔值")
            explicitEnabled = on
            cv.put("enabled", if (on) 1 else 0)
            cv.put("lifecycle_status", if (on) "active" else "paused")
        }
        // 内核还会把已达上限的活跃有限任务置 completed（OCR r11）：
        // 降低 maxRuns 到 <= 已执行次数时不能让它再多跑一轮。
        // OCR r12：update 不带 maxRuns 时回退到已存上限——否则改 cron 就能把
        // 已达上限的完成任务复活多跑一轮；explicitEnabled=true 也不能绕过上限。
        val effectiveMax: Int? =
            when {
                has("maxRuns") -> params.optInt("maxRuns")
                !cur.isNull("max_runs") -> cur.optInt("max_runs")
                else -> null
            }
        // 与创建、结算和设置页开关一致：单次任务省略 maxRuns 时上限仍为 1。
        val reachedMaxNow = !nextRecurring && (effectiveMax ?: 1) <= cur.optInt("scheduled_run_count", 0)
        // 已达上限时用户仍显式要求启用：不能一边回「启用成功」一边把行留成 completed
        // （下面两个分支都会置 enabled=0）。与 next==null 分支同口径，显式启用意图
        // 无法满足时直接报错，不静默丢弃。
        if (explicitEnabled == true && reachedMaxNow) {
            throw AutomationException("该计划已达执行次数上限，无法启用；请先调高 maxRuns")
        }
        if (next == null) {
            cv.putNull("next_run_at")
            // 显式暂停保持 paused；显式启用但算不出下次运行的拒绝，
            // 不能静默丢弃用户意图（OCR r7 medium）。
            if (explicitEnabled == false) {
                cv.put("lifecycle_status", "paused")
                cv.put("enabled", 0)
            } else if (explicitEnabled == true && !reachedMaxNow) {
                throw AutomationException("该计划算不出下次运行时间，无法启用")
            } else if (reachedMaxNow || curEnabled || scheduleChanged) {
                cv.put("lifecycle_status", "completed")
                cv.put("enabled", 0)
            }
        } else if (reachedMaxNow) {
            // 新上限已被执行次数追平：与内核一致直接完成，不再排下一轮。
            cv.putNull("next_run_at")
            cv.put("lifecycle_status", "completed")
            cv.put("enabled", 0)
        } else {
            cv.put("next_run_at", next)
            if (scheduleChanged || curEnabled) {
                // 计划变了或本来就启用：复活，否则 listDue 永远取不到它。
                if (!has("enabled")) {
                    cv.put("enabled", 1)
                    cv.put("lifecycle_status", "active")
                }
            }
            // 否则保持 cur 的 enabled/lifecycle_status：暂停仍是暂停。
        }
        // 旧失败与重试状态由 Store.update 同编辑版本一起重置。
        cv.putNull("last_error")
        cv.put("updated_at", now)
        if (!store.update(cur, cv, wp)) throw AutomationException("任务正在派发或已变更，请稍后重试")
        val row = store.getRow(id, wp) ?: return null
        return toProtocol(row)
    }

    fun delete(
        ctrl: ZController,
        params: JSONObject,
    ): Boolean {
        val id = params.optString("automationId")
        if (id.isEmpty()) throw AutomationException("automationId is required")
        return AutomationStore(ctrl.appContext()).delete(id, ctrl.workspacePath())
    }

    fun checkBinding(
        ctrl: ZController,
        params: JSONObject,
    ): Boolean {
        val taskId = params.optString("targetTaskId")
        if (taskId.isEmpty()) throw AutomationException("targetTaskId is required")
        return AutomationStore(ctrl.appContext()).checkBinding(ctrl.workspacePath(), taskId)
    }

    /** 库行 → 协议对象（zcodeAutomationProtocolSchema：strict，null 字段一律省略）。 */
    fun toProtocol(row: JSONObject): JSONObject {
        val o = JSONObject()
        o.put("automationId", row.optString("automation_id"))
        o.put("title", row.optString("title"))
        o.put("cronExpr", row.optString("cron_expr"))
        o.put("prompt", row.optString("prompt"))
        row.optString("model_selection").takeIf { it.isNotEmpty() && it != "null" }?.let {
            try {
                o.put("modelSelection", JSONObject(it))
            } catch (_: Throwable) {
            }
        }
        row.optString("mode").takeIf { it.isNotEmpty() }?.let { o.put("mode", it) }
        row.optString("target_task_id").takeIf { it.isNotEmpty() }?.let { o.put("targetTaskId", it) }
        o.put("enabled", row.optLong("enabled", 0L) != 0L)
        o.put("lifecycleStatus", row.optString("lifecycle_status").ifEmpty { "active" })
        if (!row.isNull("next_run_at")) o.put("nextRunAt", row.optLong("next_run_at"))
        if (!row.isNull("last_run_at")) o.put("lastRunAt", row.optLong("last_run_at"))
        o.put("runCount", row.optLong("run_count", 0L))
        o.put("recurring", row.optLong("recurring", 1L) != 0L)
        if (!row.isNull("max_runs")) o.put("maxRuns", row.optLong("max_runs"))
        row.optString("schedule_rule").takeIf { it.isNotEmpty() && it != "null" }?.let {
            try {
                o.put("scheduleRule", JSONObject(it))
            } catch (_: Throwable) {
            }
        }
        return o
    }
}

/**
 * 移动端前台调度器：应用核心进程存活时周期性检查到期任务，
 * 向绑定会话派发；没有绑定才新建本轮独立会话。进程被杀后由后续 tick 回收过期认领。
 */
class AutomationScheduler private constructor(
    @Volatile private var ctrl: ZController,
) {
    companion object {
        // 单次派发最多三个 RPC。坏帧或丢包不意味着内核未接收；超时按原命令退避重放。
        private const val RPC_TIMEOUT_MS = 120_000L

        @Volatile
        private var instance: AutomationScheduler? = null

        fun start(ctrl: ZController) {
            synchronized(this) {
                val cur = instance
                if (cur == null) {
                    instance = AutomationScheduler(ctrl)
                } else if (cur.ctrl !== ctrl) {
                    // 控制器换代后必须重绑（OCR r8 medium）：只建一次会让
                    // 调度器永远拿旧 controller/runtime 轮询，任务派发进僵尸内核。
                    cur.ctrl = ctrl
                }
            }
            instance?.ensureRunning()
        }

        /** 宿主退到后台/回前台：拉长或恢复轮询间隔（#222）。 */
        fun setForeground(value: Boolean) {
            instance?.setForeground(value)
        }

        // 配置变更时旧实例的 onStop/onDestroy 晚于新实例 onResume（OCR r11）：
        // 按「活跃宿主计数」判前后台，旧实例的迟到后台信号不会盖掉新实例。
        private var foregroundHosts = 0

        @Synchronized
        fun hostResumed() {
            foregroundHosts++
            instance?.setForeground(true)
        }

        @Synchronized
        fun hostPaused() {
            foregroundHosts = (foregroundHosts - 1).coerceAtLeast(0)
            if (foregroundHosts == 0) instance?.setForeground(false)
        }

        /** 宿主销毁时停掉轮询，避免进程里留一个永远自我重投递的 Runnable（#222）。 */
        fun stop() {
            instance?.stop()
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var running = false

    /** 前台 30s、后台 5min：退到后台后不必再每半分钟唤醒一次（#222）。 */
    private val TICK_FOREGROUND_MS = 30_000L
    private val TICK_BACKGROUND_MS = 300_000L

    @Volatile
    private var foreground = true

    private val tick =
        object : Runnable {
            override fun run() {
                // 被 stop() 停掉后不再自我重投递：原实现无条件 postDelayed，
                // 没有任何停止入口，进程只要启动过就永远每 30 秒醒一次（#222）。
                if (!running) return
                BackupTransaction.submitAutomation {
                    try {
                        runDue()
                    } catch (e: Exception) {
                        AppLog.w("Automation", "定时轮询失败：${e.message ?: e.javaClass.simpleName}")
                    }
                }
                if (running) {
                    handler.postDelayed(this, if (foreground) TICK_FOREGROUND_MS else TICK_BACKGROUND_MS)
                }
            }
        }

    fun ensureRunning() {
        if (running) return
        running = true
        handler.postDelayed(tick, 8_000)
    }

    /** 停止轮询：退出调度或宿主销毁时调用，移除在途回调。 */
    fun stop() {
        running = false
        handler.removeCallbacks(tick)
    }

    /** 前后台切换：后台时拉长间隔，回前台立即恢复节奏。 */
    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (running) {
            handler.removeCallbacks(tick)
            handler.postDelayed(tick, if (value) 1_000L else TICK_BACKGROUND_MS)
        }
    }

    private fun runDue() {
        if (!ctrl.runtime.isRunning) return
        val store = AutomationStore(ctrl.appContext())
        val now = System.currentTimeMillis()
        store.resetStaleRunning(now)
        for (row in store.listDue(now)) {
            val claim = store.claim(row, now) ?: continue
            try {
                dispatch(store, claim)
            } catch (e: Exception) {
                AppLog.e("AutomationScheduler", "派发任务失败：${claim.id}", e)
                store.fail(claim, e.message ?: e.toString(), System.currentTimeMillis())
            }
        }
    }

    private fun dispatch(
        store: AutomationStore,
        claim: AutomationDispatchClaim,
    ) {
        val runtime = ctrl.runtime
        val generation = runtime.generation

        fun call(
            method: String,
            params: JSONObject,
            callback: (Boolean, JSONObject) -> Unit,
        ): RpcSubmission =
            runtime.tryCall(method, params, timeoutMs = RPC_TIMEOUT_MS) { ok, body ->
                // RPC 回调来自主线程，认领校验与结算必须切回后台。
                val accepted =
                    BackupTransaction.submitAutomation {
                        if (runtime.generation != generation) {
                            store.stopRenewing(claim)
                            return@submitAutomation
                        }
                        try {
                            callback(ok, body)
                        } catch (e: Exception) {
                            store.fail(claim, e.message ?: e.toString(), System.currentTimeMillis())
                        }
                    }
                if (!accepted) store.stopRenewing(claim)
            }
        val sender = AutomationDispatch(claim, ::call)

        fun send(sid: String) {
            fun stillOwned(): Boolean {
                val row = store.getRow(claim.id) ?: return false
                return row.optString("claim_owner") == claim.ownerId && row.optInt("enabled") == 1
            }
            sender.send(sid, ::stillOwned, { store.reserveResubmit(claim) }) { error, retry ->
                val now = System.currentTimeMillis()
                if (error == null) {
                    settleRow(store, claim, now)
                } else {
                    store.fail(claim, error, now, retry)
                }
            }
        }
        if (sender.target != null) {
            send(sender.target)
            return
        }
        // 未绑定会话必须先落库才能发送；回收后仍没有会话即确认未发，暂停时不得新建。
        if (sender.queryOnly) {
            store.fail(claim, "会话尚未绑定", System.currentTimeMillis(), DispatchRetry.NEW_COMMAND)
            return
        }
        val create =
            JSONObject()
                .put("workspace", sender.workspace)
                .put("mode", claim.row.optString("mode").takeIf { it.isNotEmpty() && it != "null" } ?: ctrl.defaultMode())
                .put("titleGenerationEnabled", false)
                .put("model", sender.model)

        fun onCreated(
            ok: Boolean,
            body: JSONObject,
        ) {
            val sid = if (ok) ZParse.parseSessionIdFromSnapshot(body) else null
            when {
                sid == null -> store.fail(claim, "会话创建失败: ${errText(body)}", System.currentTimeMillis(), DispatchRetry.NEW_COMMAND)
                !store.bindDispatchSession(claim, sid) -> store.fail(claim, "绑定会话失败", System.currentTimeMillis(), DispatchRetry.NEW_COMMAND)
                else -> send(sid)
            }
        }
        if (call("session/create", create, ::onCreated) == RpcSubmission.NOT_SENT) {
            store.fail(claim, "核心未运行", System.currentTimeMillis(), DispatchRetry.NEW_COMMAND)
        }
    }

    private fun settleRow(
        store: AutomationStore,
        claim: AutomationDispatchClaim,
        now: Long,
    ) {
        val row = claim.row
        val rule = AutomationSchedule.parseRule(row.optString("schedule_rule").takeIf { it != "null" })
        val recurring = row.optLong("recurring", 1L) != 0L
        val maxRuns = if (!row.isNull("max_runs")) row.optLong("max_runs") else null
        val runCountAfter = row.optLong("scheduled_run_count", 0L) + 1
        val done = !recurring && (maxRuns ?: 1L) <= runCountAfter
        val next = if (done) null else AutomationSchedule.computeNext(row.optString("cron_expr"), rule, now)
        store.settle(claim, now, next)
    }

    private fun errText(body: JSONObject): String = body.optString("message").ifEmpty { body.toString().take(160) }
}
