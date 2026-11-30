# Minis 1.77 计划与实现记录

基线：`6d4ca41`（1.74，versionCode 105）。目标：`1.77` / `versionCode 108`，强制推送 `feature/media-gallery` 触发 CI。

## 一、附件面板（重做，不打补丁）
- 状态：**输入框 attachments 为唯一数据源**。`AttachSheet` 新增 `preselected: Map<uri, order>`，面板不再持有 selection。
- 手势：按下即锚点，拖动画矩形选区；范围随手回缩，出框的格子恢复原状。
- 提交：拖动期间只改本地乐观 map（`mutableStateMapOf<id, badge>`），抬手 `onCommit(added, removed)` 一次写入 ViewModel。
- 滚动：删除「滚动/选择」切换；网格 `userScrollEnabled = false`，指针贴上下边缘时由独立协程 `dispatchRawDelta` 滚动（16ms 一帧）。
- 重开面板由 `preselected` 自动勾选；输入框删芯片同步取消勾选。

## 二、每轮用量
- `ChatTokenUsage.durationMs`（先 `turnMs`，回退 `streamMs`）；`ChatMessage.modelName` 取自 `model_display_name` 快照。
- 助手气泡底部：`耗时 · 输入 → 输出 · 模型`；移除时钟与缓存拆分。

## 三、子代理气泡
- 徽标：`includeFontPadding=false` + `lineHeight=fontSize` + 居中，修正数字偏下。
- 外圈边框 0.75dp/0.28 → 1dp/0.5；环形描边 0.18 → 0.4。

## 四、通知卡片
- 标题改为动作：思考中 / 生成回复 / 待命；工具仍是工具标题。
- 副标题：`细节 · 会话`（去掉竖线，格式串 `%2$s · %1$s`）。
- 时间：RemoteViews 内置 `Chronometer`，系统进程走秒；取消 ASKING 的 1s 重发（统一 5s 粗粒度）。
- 停止：标准 `addAction`，折叠在通知动作区；卡片内不再放按钮。
- smallIcon：新增 24dp 单色 `ic_notification_agent`，替换 108dp 启动器图标。
- 去掉兼容分支的 `setProgress`，删除未使用的 ProgressStyle 构建。

## 五、全屏输入
- 输入框尾随图标（`OpenInFull`）打开全屏 Dialog；与输入框共用同一个 `TextFieldValue`，同步 `viewModel.setInputText`，关闭不丢字。

## 风险
- 无法本地编译验证（无 Android SDK），以 CI 为准；边缘滚动改为独立协程，避免受限挂起作用域编译错误。
