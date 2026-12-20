# #1115 提示文本最小化：改前改后对比

每个 `*.before-after.png` 是并排对比图：**左边改前（`dev` @ `470bcb315`），右边改后**。
两侧同一视口（1080px / density 2.75 / 浅色主题 / 全新安装状态）、同一主题、同一份代码路径。

`*.rows.before.txt` / `*.rows.after.txt` 是渲染时从真实视图树 dump 出来的逐行清单，
比看图快。这三个页面是本次唯一有可见变化的：关于页与系统提示词页前后完全一致，未收录。

## 怎么截的

容器里没有模拟器、没有系统镜像、没有 `/dev/kvm`、`adb devices` 为空，所以用
Robolectric 4.18.1 的 `GraphicsMode.NATIVE`（aarch64 原生 Skia）跑真的
`SettingsDetailActivity`，走 `onCreate → renderPage → SettingsData.xxx() →
SettingsViewBuilder.render` 这条与真机完全相同的路径，再把真实视图树
`View.draw(Canvas)` 进 Bitmap。

**不忠实**：没有系统状态栏；字体是 android-all 的 Noto Sans CJK 而非 OEM 字体；
状态是全新安装。

**缺口**：手机控制的「不再提示」`CodaSheet` 需要真实交互才能弹出，没有渲染进
静态对比图。它由 `SettingsRowInventoryTest.phoneControlSafetyTextMovedToFirstEnableNotice`
按源码钉住。
