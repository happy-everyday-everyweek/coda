package com.coda.mobileui

import android.content.Context
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import com.coda.mobileui.SettingsStore
import io.noties.markwon.Markwon
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tasklist.TaskListPlugin

/**
 * 全应用统一的 Markdown 渲染器。
 *
 * 只注册 CorePlugin 时删除线原样显示成符号、GFM 表格退化成一行竖线文本、
 * `- [ ]` 只是普通列表项。三处渲染点（主聊天、Coda Bot、文件预览）必须用同一套插件，
 * 否则同一段文本在不同页面长得不一样（#109）。
 */
object MarkdownRender {
    /**
     * 构建好的渲染器缓存。Markwon 的构建（解析插件配置、初始化解析与渲染器）比
     * 渲染本身贵得多，全应用共用一个实例即可，页面每次重建/复用不必重建渲染器。
     *
     * TablePlugin/TaskListPlugin 的表格与任务列表颜色在构建时从主题解析，
     * Configuration 也会在构建时捕获 Context 主题——缓存冻结后这些值不会随主题
     * 变化。因此缓存以「夜间模式 + 主色」为键：深浅色模式切换或用户改了
     * 强调色/自动取色后重建，避免渲染结果冻结在首次构建时的主题上。
     */
    @Volatile
    private var cached: Markwon? = null

    /** 缓存实例构建时对应的（夜间模式，主色主题，自动取色）三元组。 */
    @Volatile
    private var cachedKey: Key = Key(Int.MIN_VALUE, Int.MIN_VALUE, false)

    /** 渲染器主题键：夜间模式 + 用户主色 + 自动取色，任一变化都会触发重建。 */
    private data class Key(
        val uiMode: Int,
        val accentIndex: Int,
        val autoColor: Boolean,
    )

    /**
     * 取全应用统一的渲染器，首次调用构建并缓存，之后直接复用。
     *
     * 注意：Markwon 的 render/setMarkdown 非线程安全，而缓存实例被所有页面共用，
     * 约定只在主线程调用（三处渲染点本就都在 UI 线程写 TextView）。
     */
    fun create(ctx: Context): Markwon {
        val app = ctx.applicationContext
        val store = SettingsStore.get(app)
        val key =
            Key(
                uiMode = app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
                accentIndex = store.accentIndex,
                autoColor = store.autoColor,
            )
        val instance = cached
        if (instance != null && key == cachedKey) return instance
        return synchronized(this) {
            val reused = cached?.takeIf { key == cachedKey }
            if (reused != null) {
                reused
            } else {
                build(app, key).also {
                    cached = it
                    cachedKey = key
                }
            }
        }
    }

    /**
     * 用应用级 Context（不泄漏页面）但套上用户当前主色主题构建：
     * 强调色与动态取色只作用在 Activity 上，直接用 applicationContext 会解析到
     * manifest 的静态 Theme.Coda 色板，表格边框、任务列表复选框等颜色退化。
     * 这里按 BaseActivity 同一套规则把主色主题包进 ContextThemeWrapper——
     * 动态取色不可用时才是用户选的主题，自动取色时保持默认（其调色同样只在
     * Activity 层，插件能解析到的是 md3 默认色板，与页面渲染主区域一致）。
     */
    private fun build(
        app: Context,
        key: Key,
    ): Markwon {
        val themed: Context =
            if (key.autoColor) {
                app
            } else {
                ContextThemeWrapper(app, SettingsStore.ACCENT_THEMES[key.accentIndex])
            }
        return Markwon
            .builder(themed)
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TablePlugin.create(themed))
            .usePlugin(TaskListPlugin.create(themed))
            .build()
    }
}
