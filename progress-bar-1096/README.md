# #1096 更新卡片下载进度 —— Before / After 截图

本分支只存放 PR 用图，不参与构建，可随时删除。

- `before-*.png`：`dev` @ `77ccc6c68` 的 `ProgressLogView` + `MainActivity.startUpdate` 旧进度文本（`下载中 $pct%（...）`，`total <= 0` 时 `else 0`）。
- `after-*.png`：本 PR 分支的 `ProgressLogView.setProgress(done, total)`。

生成方式：Robolectric 4.18.1 离屏渲染真实视图树（native graphics），411dp × 891dp、xxhdpi、`Theme.Coda` 浅色，卡片外壳由 harness 搭建，进度面板本身是两个版本各自的真实实现。本机无设备、无模拟器、无 `/dev/kvm`，因此不是设备截图；不确定态进度条的色块是动画，静态图里只看到空轨道。
