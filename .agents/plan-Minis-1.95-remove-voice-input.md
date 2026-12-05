# Minis 1.95 — 删除 Android 输入框语音输入（含长按说话）

## 为什么

输入框内的语音输入（麦克风按钮、内联语音面板、长按说话、语音纠错）整条链路被判定为不再需要：
用户直接用系统键盘自带的语音输入法即可。留着它意味着两条并行的麦克风占用路径、一套只为面板存在的
ASR 引擎（系统 / provider / 从已安装 IME APK 加载的豆包 SDK）、一份独立的纠错 SQLite 库，以及一个
只在语音模式下可达的 TTS 朗读胶囊 —— 都是持续的维护和线上风险面。

## 目标

1. 输入框只剩文字输入：无麦克风按钮、无内联语音面板、无按住说话手势、无语音语言 pill。
2. 语音输入子系统整体删除：`SpeechRecognitionManager`、三个引擎、VAD/分段/重试/日志、语音纠错整包、
   豆包 SDK 加载器、`VoiceSendGate` / `VoiceModePrefs` / `ComposerInputModePrefs` / `VoiceScreenContext`。
3. 入口一并删除：App 图标 `minis://action/voice_chat` 快捷方式、`DeepLinkAction.NewVoiceChat`、
   `DeepLinkCoordinator.ChatAction.START_VOICE`、设置页「语音纠错」段、debug RPC `debug.voice.injectFailedAudio`。
4. 不误删仍然活着的东西（见下「不做」）。

## 不做（刻意保留）

- **朗读（TTS）**：`ReadAloudPlayer`、`SpeechPlayerCapsule`、`VoiceOutputState`、长按选中文本朗读、
  设置里的 Voice Output、`VoiceOutputPickerSheet`（原在 `VoiceInputPickerSheet.kt`，现独立成文件）。
- **agent 侧 `speech` 沙箱工具**：`sandbox/offload/SpeechSystem.kt` + `SpeechProviderBridge.kt` +
  `MicInUse` / `Recognizer*` 工具类 + `RecognitionError` 枚举 —— 该工具转写的是磁盘音频文件，
  与聊天输入引擎无关；`micBusyReason()` 改为恒 `null`（再也没有聊天侧录音会抢麦克风）。
- 已装机器上的旧 `voice_correction.db` 不主动删（代码不再打开它，留着不产生任何行为）。

## 改动清单

### Composer（`ui/chat/ChatScreen.kt`，9077 → ~8290 行）

- 删 `ensureMicPermissionFlow`（三段式麦克风授权）、`voiceScreenItems` 及其 `SideEffect`。
- 删长按说话状态机（`holdToTalk*`、看门狗 `LaunchedEffect`、`restoreKeyboard`）与整块输入卡的
  `.holdToTalk(...)` 手势；`.pointerInput` 上滑发送保留。
- 删语音面板分支与录音波形分支，输入区恒为文本域。
- 删麦克风按钮、录制中的语言 pill、`triggerVoiceInput`、`SpeechLanguagePickerSheet` 弹出、
  以及消费 `START_VOICE` 深链的 `LaunchedEffect`。
- 删语音模式内的「朗读回复」胶囊及其 `ReadAloudPlayer` 驱动（约 280 行，仅在该 `if` 内可达）。
- 发送链路去语音化：删 `submitAfterVoice` / `deferSendUntilVoiceFinished` / `VoiceSendGate.owesText()`
  三处门禁，`performSendOrEnqueue` 直接转发 `performSendOrEnqueueNow`；`hasContent` 回到
  `hasText || attachments.isNotEmpty()`；发送按钮不再有 voice-busy 态。
- 删 `voiceUsedSinceClear` / `noteSendForInputModePref` / `VoiceCorrection.mineVocabularyIfNeeded`
  与 `captureSelectionReplacement` 调用。

### 其它挂点

| 文件 | 改动 |
| --- | --- |
| `MinisApp.kt` | 删 `SpeechRecognitionManager.init(this)` |
| `speech/ReadAloudPlayer.kt` | 删「录音中不出声」的前置判断 |
| `sandbox/offload/SpeechSystem.kt` | `micBusyReason()` → `null` |
| `debug/DebugRPCHandler.kt` | 删 `debug.voice.injectFailedAudio` 分发与实现 |
| `ui/settings/SystemPermissionsScreen.kt` | 删「语音纠错」consent 开关 + 清除数据 + 确认弹窗 |
| `ui/chat/ChatScreenHelpers.kt` | 删 `captureSelectionReplacement` |
| `deeplink/DeepLinkHandler.kt` | 删 `NewVoiceChat`、`"voice_chat"` 映射 |
| `deeplink/DeepLinkCoordinator.kt` | `ChatAction` → `{ OPEN_CAMERA }` |
| `MainActivity.kt` / `ui/navigation/AppNavigation.kt` | 删 `NewVoiceChat` 分支 |
| `res/xml/shortcuts.xml` | 删 `voice_chat` 快捷方式 |
| `app/build.gradle.kts` | 删 `RealTimeCutVADLibraryForAndroid`（仅语音输入使用） |
| `ui/chat/SendReturnModeMenu.kt` | `ComposerSendButton` 去 `busy` 参数与 spinner 分支 |
| `ui/chat/voice/VoiceOutputPickerSheet.kt` | 从被删的 `VoiceInputPickerSheet.kt` 拆出（TTS 仍需要） |

### 删除文件

`ui/chat/voice/`：`HoldToTalk` `InlineVoiceInputPanel` `VoiceInputPickerSheet` `VoiceSendGate`
`VoiceTranscriptEditor`；`ui/chat/`：`ComposerInputModePrefs` `SpeechLanguagePickerSheet`
`VoiceScreenContext`；`speech/`：`SpeechRecognitionManager` `SystemSpeechRecognitionEngine`
`ProviderSpeechRecognitionEngine` `DoubaoSpeechRecognitionEngine` `VoiceActivityDetector`
`VadCaptureWindow` `VadManualStopOutcome` `VoiceAsrRetry` `WavSegmentMerger` `SkippableAsrAttempts`
`VoicePipelineLog` `ReentrantSafeRelease`；`speech/doubao/*`；`speech/correction/*`；以及对应的
单元测试 / instrumented test。

## 验证

1. `:app:compileGithubDebugKotlin` — 通过（Windows, JDK17, compileSdk 36）。
2. `:app:compileGithubDebugUnitTestKotlin` — 通过。
3. 全仓库 grep：`SpeechRecognitionManager|VoiceModePrefs|VoiceSendGate|InlineVoiceInputPanel|holdToTalk|
   VoiceScreenItems|captureSelectionReplacement|ComposerInputModePrefs|SpeechLanguagePickerSheet|
   NewVoiceChat|START_VOICE` 在 `src/main` 只剩历史注释。
4. `ui.chat` 单测与 HEAD 基线对照（本仓库该 package 在 HEAD 上已有大量源码断言失败，逐个比对差集，
   不允许新增失败）。
5. 手工：输入框无麦克风/长按；上滑发送正常；Enter 发送正常；长按气泡「朗读」仍可用。

## 风险

- 深链 `minis://action/voice_chat` 从此落到 `Unknown`：外部（快捷方式/脚本）若还发这个 URL，
  行为是「什么都不发生」，不会崩。App 图标快捷方式已同步删除。
- `SpeechRecognitionEngine.kt` 只剩 `RecognitionError` 等数据类型供 agent 侧 `speech` 工具使用；
  接口本身已无实现类，保留是为了不动沙箱工具的编译面（后续可单独收口）。
- 未清理语言包里的 `composer_hold_to_talk_*` / `voice_correction_*` / `shortcut_voice_chat_*`
  字符串与 `ic_shortcut_voice_chat` 图标（未引用资源，不阻塞构建），作为后续清理项。
