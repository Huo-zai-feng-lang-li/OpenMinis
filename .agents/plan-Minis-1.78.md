# Minis 1.78（build 109）— 1.77 真机反馈四处修复

基线：`44858ba`（1.77，versionCode 108）→ 本次 1.78 / 109（必须 >108，否则真机拒绝覆盖安装）。

## 1. 去掉通知栏停止按钮
- `AgentForegroundService.buildNotification`（compat）与 `buildPromotedNotification`（island）两处 `builder.addAction(0, 停止, …)` 删除。
- 卡片元素保持不变：icon / 动作标题 / 细节副标题 / Chronometer。
- MIUI 媒体面板的 `MediaSession.onStop` 保留（那是系统控件，不是我们加的一行 action）。

## 2. 会话底部默认显示 用时 · 输入 → 输出 · 模型
- 三处渲染默认可见：`ChatScreen`（flat）改直接渲染 `UsageCapsule`；`AssistantMessageView` 只留 `!isStreaming` 门；`HelperUi`（子会话）同样常显。
- 顺带删掉不再需要的 `revealedUsageIds` 读取，避免"藏在空白点击后面"的旧语义残留。

## 3. 非全屏（0.52 高度）的最近照片条也能拖动多选
- 把 1.77 只存在于 `GalleryPane` 的 marquee 手势抽成 `Modifier.marqueeGridSelection(...)`（anchors → 矩形 → 出框回退 → 抬手一次 commit）。
- `CollapsedPane` 的 `LazyVerticalGrid` 复用同一手势，配 `stripDrag` 普通布尔持有者，让"上滑展开"手势在照片条上让位给选择。
- 手势内自带 tap 判定（位移 < 12dp 视为点选），因为 DOWN 已被消费，cell 自身的 `clickable` 不会再触发。

## 4. 上滑全屏卡顿
- 边缘自动滚动循环从"永久 16ms 空转"改为"有速度才 16ms，静止 64ms"。
- `AttachSheet` 的 `preselected` map 在 `ChatScreen` 里 `remember(attachments)`，不再每次重组新建（流式输出时每秒都在重组）。

## 验证
- 本地无 JDK/Gradle（只有 CI 能编译），故静态复核 + CI 构建作为编译门。
- CI：push `feature/minis-1.78` → force-with-lease 覆盖 `origin/feature/media-gallery`，workflow `vd-build` 出包并建 Release `1.78`。
