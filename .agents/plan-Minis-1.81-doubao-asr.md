# Minis + 豆包语音识别（按住输入框说话）

基线：1.80（6ecad67，versionCode 111），未改 versionCode/versionName。

## 问题
输入框只有键盘输入；语音入口是「点麦克风 → 进语音面板 → 再点一次录音」，且识别后端是系统 SpeechRecognizer / 云端 provider。
系统识别在国内 ROM 上经常不可用或中文很差，用户要求「按住输入框就能说话，说完文字进输入框」。

## 做法
1. **把豆包输入法的流式 ASR 引擎整条搬进来**（不是重放协议）：
   `libaudioeffect.so`（SAMI 引擎，内含 VAD / Opus / 重连）+ `libsscronet` 等依赖 + `sami-sdk.dex`（`com.mammon.audiosdk.*`）。
   Java 层只是壳，用反射调用，不引入编译期依赖。
2. 新增 `DoubaoSpeechRecognitionEngine`，实现项目已有的 `SpeechRecognitionEngine` 接口：
   自己开 `AudioRecord`（16k/mono/PCM16，20ms 一帧），边录边喂 SDK，`supportsPartialResults = true`；
   注册进 `SpeechRecognitionManager` 并放在列表首位 ⇒ arm64 机器上默认选中。
3. 新增 `Modifier.holdToTalk`：只观察不消费指针事件，长按超过系统阈值触发 `onStart`，抬起触发 `onStop`；
   挂在 composer 的 `BasicTextField` 上，**仅在输入框为空时启用**（有文字时长按仍然是选词）。
4. 松手走 `SpeechRecognitionManager.stopRecording()`，SDK 收尾后 `onFinal` 把整段文字写回输入框，不自动发送。

## 改动文件
```
新增  app/src/main/java/com/openminis/app/speech/doubao/DoubaoAsr.kt        SDK 反射封装 + token 缓存
新增  app/src/main/java/com/openminis/app/speech/DoubaoSpeechRecognitionEngine.kt
新增  app/src/main/java/com/openminis/app/ui/chat/voice/HoldToTalk.kt       长按手势 modifier
新增  app/src/main/assets/doubao-asr/sami-sdk.dex                          9.9 MB
新增  app/src/main/jniLibs/arm64-v8a/lib{audioeffect,sscronet,ttboringssl,ttcrypto,iesapplogger,ttffmpeg,bytenn}.so
改动  speech/SpeechRecognitionManager.kt   +3 行（注册引擎）
改动  ui/chat/ChatScreen.kt                +37 行（长按手势 + 起停接线）
```
`jniLibs/*.so` 被 `.gitignore` 忽略（仓库策略：native 由 deps 脚本构建），本地必须保留；
`.work/kit/` 里有同一套文件，删了可以从那里再拷。

## 验证
- 已做：`kotlinc 2.0.21 + android-35 android.jar` 单独编译 `SpeechRecognitionEngine.kt` +
  `DoubaoSpeechRecognitionEngine.kt` + `DoubaoAsr.kt`，零错误（13 个 class 产出）。
- 未做：整包 Gradle 编译 —— 本机没有 JDK/Gradle/Android SDK/NDK（项目既有约定也是走 CI `vd-build`）。
- 未做：真机跑通。第一次安装后按下面清单验：
  1. `adb logcat -s DoubaoAsr DoubaoASR ProviderASR`：应看到 `SDK installed`，不应有 `install failed`。
  2. 输入框为空时长按 0.5 s，松手 → 输入框出现文字；说话过程中应能看到中间结果刷新。
  3. 失败路径：无网 → `onError(NETWORK/UNKNOWN)` 且不会卡在录音态。
  4. 切到语音面板 → 点麦克风，确认新引擎在“语音输入”选择器里叫「豆包语音」。

## 风险
- `OrnqKvSSrs` 是豆包输入法的内部测试 appkey，服务端随时可能回收；回收后整套失效，需要换 appkey 并重走 `get_config`。
- 只支持 arm64-v8a（APK 本来就只打这个 ABI）与 16 kHz 单声道。
- 目前只声明中文 locale；英文会按中文模型断句。
- APK 体积 +约 27 MB（7 个 so + 9.9 MB dex）。
- 长按手势与「长按选词」互斥处理：输入框非空时不启用语音长按。
- 若 logcat 出现 `UnsatisfiedLinkError: dlopen failed: library "libttquic.so"/"libspeechengine.so"`，
  说明 SDK 还要别的 so：从豆包 APK 的 `lib/arm64-v8a/` 里把同名文件补进 `jniLibs` 即可（`.work/kit` 的原始包里也有）。

## 回滚
```
git checkout -- src/android/app/src/main/java/com/openminis/app/speech/SpeechRecognitionManager.kt \
                 src/android/app/src/main/java/com/openminis/app/ui/chat/ChatScreen.kt
rm -rf src/android/app/src/main/java/com/openminis/app/speech/doubao \
       src/android/app/src/main/java/com/openminis/app/speech/DoubaoSpeechRecognitionEngine.kt \
       src/android/app/src/main/java/com/openminis/app/ui/chat/voice/HoldToTalk.kt \
       src/android/app/src/main/assets/doubao-asr
rm -f src/android/app/src/main/jniLibs/arm64-v8a/lib{audioeffect,sscronet,ttboringssl,ttcrypto,iesapplogger,ttffmpeg,bytenn}.so
```
