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

## v2：真机「按了没反应」修复（2026-11-30 晚）
- 现象：真机长按输入卡，无任何动画。
- 定位：手势原本挂在 `BasicTextField` 的 modifier 上，而输入卡可视高度 ≈97dp，文本行只有 ≈28dp；
  按在卡内文本行以下的空白/内边距区域时，长按事件到不了文本控件 —— 手感就是「死按没反应」。
  另有一处静默失败：`SpeechRecognitionManager.startRecording` 在无引擎/上一轮未收尾时只打日志、
  不回调 `onError`，UI 会永远停在「正在连接」且没有任何反馈。
- 改法：
  1. `holdToTalk` 移到最后整块输入卡的外层 `Box`（`enabled = inputText.isBlank()`，只观察不消费，
     卡内 + / `/` / 发送按钮照常可点；输入框非空时整条手势不启用，所以不会和发送键长按选「回车行为」打架）。
  2. 状态提升到 composer 分支外，并加显式阶段文案：正在连接 → 松手结束 → 正在识别；失败时红字
     显示 `语音启动失败：<原因>` 3.5s（没引擎 / 权限 / install failed / connect timeout / recognize timeout）。
  3. 长按触发瞬间给 LongPress 触感反馈；12s 未进 RECORDING、松手后 6s 仍 FINISHING 都由看门狗收摊。
  4. `holdToTalkActive` 保持到 final/error，避免 FINISHING 期间旧的波形分支抢走 composer。
- 新增字符串：`composer_hold_to_talk_starting/_finishing/_denied/_failed`（values + values-zh）。

## v4：补缺失类 + 通知去掉黑底（2026-12-01）
- 真机 v3 报 `NoClassDefFoundError: Failed resolution of: Lcom/...`。
- 根因：`sami-sdk.dex`（= 豆包 App 16.0.0 的 classes27.dex）里 `com.mammon.audiosdk.SAMICore`
  静态块调用 `com.bytedance.speech.speechaudio.SpeechAudioLoader.load()/createSAMICoreBridge()`，
  但该类只被引用、不在本 dex；原实现位于豆包 App 的 classes23.dex，且依赖 librarian / mira / 日志等一堆类。
- 处理：读原实现（jadx）后确认 mammon 只需要三件事——`getInstance()`、`load()`（加载
  `libaudioeffect.so`）、`createSAMICoreBridge()`（返回 `SAMICoreHostBridge`）。用 smali 写了
  2 KB 的同名替身类，汇编成 `assets/doubao-asr/sami-loader-stub.dex`；与 `sami-sdk.dex`
  用 `File.pathSeparator` 拼成一个 dexPath 交给同一个 `DexClassLoader`（跨 loader 会解析不到
  mammon 的 bridge 类型）。内存兜底同样改成两份 ByteBuffer（API 27+）。
- 通知：用户要求不要黑底卡片。移除 `AgentForegroundService` compat 分支的自定义 RemoteViews
  （`notification_agent_island` 深色底板），交回系统默认卡片，跟随 App/系统深浅色；
  同时删掉不再使用的 `islandCardViews()`。
- 失败提示 `maxLines` 2 → 4，长类名不再被截断。

## v5：修「松手后闪退」（2026-12-01）
- 现象：v4 不再报 install/NoClassDefFoundError，能进入录音（蓝色条 + 波形），松手后
  显示「正在识别…」时 App 直接闪退。
- 判断：`DoubaoAsr.stop()` 在 flush 之后立刻 `SAMICoreDestroyHandle()`。收尾的
  flush 把任务交给 SDK 的异步线程，TaskFinished 回调还在路上，native 句柄就被释放，
  属于 use-after-free 型 native 崩溃；时间点与「松手后立刻闪退」吻合。
- 改法：`stop()` 只 flush 不销毁；收到 Finished/Failed 回调后延迟 1s 释放；
  引擎超时/取消路径统一走 `releaseSoon()`；`cleanup()` 不再同步销毁句柄。
- 另加 `DoubaoAsr` 关键节点日志（stop / release），Java 崩溃时 ACRA 会把最后
  logcat 一起写进 `filesDir/logs/crash-*.log`；native 崩溃由 App 自带
  `NativeCrashHandler` 写 `native-crash-*.log`，都可在 设置 → 日志 里导出。

## v8（aee67d9）— libsscronet 的 JNI 注册表不止一个类

- 证据：v7 日志 `Failed to find class com/ttnet/org/chromium/net/impl/TTCompressManager` → SIGTRAP，发生点仍是 `install.classloader`。
- libsscronet.so rodata 里共 37 个 `com/ttnet/*` 类名（base 12 / net 12 / net.impl 11 / url 1），逐个手写桩不可维护。
- 做法：把豆包 `classes35.dex`（9,548,188 B，Cronet/TTNet Java 层）作为 `assets/doubao-asr/ttnet.dex`，dexPath 变为 stub + sami-sdk + ttnet；in-memory 兜底同样 3 个 direct buffer。
- 代价：APK +9.1 MB（80,922,016 B）；首次安装多一次 9.5 MB dex 落盘 + 只读化。
- 风险：若 sscronet 还注册了别的 dex 里的类，日志会打出下一个类名；ASR 若返回非 0，错误码会带 `@start.createHandle`。

## v9 — 670 在这个 .so 里是空实现；换 650，并修结果取值

- 证据（反汇编 `libaudioeffect.so`，脚本 `.work/dis_670.py`）：
  `SAMICoreCreateHandleByIdentify` 的 switch 表按 `identify-650` 索引；657–670 **全部**指向 `0x1628a0`。
  这个桩只做一件事：打印 `create identify SAMI_NOT_SUPPORT,:%d`，然后返回 `0x186A2` = **100002**。
  也就是说 670（Streaming_ASR_V2）在豆包 App 这份 so 里根本没有实现，之前无论怎么调参数都不可能成功。
- 改：identify 改为 **650（Streaming_ASR_Online）**，失败再试 653（Async）；每个候选新建一个
  `SAMICore` 实例，失败句柄不复用。
- 另修一个必然踩到的问题：ASR 结果不在 `SAMICoreBlock.extra`，也不在 `data`；
  它在 `audioData[0]` 的 `SAMICoreAsrResult.result` 里。旧代码按 ByteArray 取，永远不会出字。
- 加诊断：反射注册 `SAMICore.RegisterLog` 代理，native 的 `[SAMICORE: ...]` 同时进 logcat 和
  `filesDir/doubao-asr-native.txt`（128 KB 滚动）；`feed` 首次非 0 返回码写进 stage。
- 预期：若 650 建句柄成功但服务端不认这套 URL/token，日志里会直接出现握手/token 的具体错误，
  不用再靠错误码猜。

## v10 — 更正 v9：不是 670 空实现，是整份 so 带错（App 版没有 ASR）

- v9 的结论是误读跳表得到的：把一张不相干的表当成 identify 分发表，才会得出「650 有实现」。
- 用符号表复核：App 版 `SAMICoreCreateHandleByIdentify@0x1621c0`（6960 B）的分发只覆盖
  0/1/2/3、114–117/119、200–214、300–324、401/402/405、502–521、550–554、600–614、700、801、900、9100/9101、2000。
  **650 与 670 都不在其中**，全部落到 0x1628a0 的 NOT_SUPPORT 桩 → 100002。
- 反证：豆包输入法 1.5.7 的 `libaudioeffect.so`（12,852,216 B，App 版 11,708,600 B）在
  `SAMICoreCreateHandleByIdentify@0x4f19f8` 里显式比较：
  0x28a=650、0x28b=651、0x28d=653、0x29e=670，四条都是真实构造路径；
  且这份 so 独有 `AsrOnWorker`/`AsrOffWorker`/`asr_context stream result` 等整套 ASR 引擎符号，
  App 版一个都没有（App 版只有音效/变声，ASR 走的是另一套 `SpeechNativeCore`）。
- 结论：100002 与参数、token、format 全无关，是「包里的 so 不对」。
- 改：`jniLibs/arm64-v8a/libaudioeffect.so` 换成输入法版（sha256 前 16 `8042499EC243EDD9`）；
  identify 次序改回 670 → 650 → 653（三者在输入法版里都是真的）。
- 兼容性依据：两份 so 都导出 `Java_com_mammon_audiosdk_bridge_SAMICoreHostBridge_Native_1*`，
  所以现有 sami-sdk.dex + loader-stub + ttnet.dex 不用动；输入法版 NEEDED 更少（不再依赖
  libttffmpeg/libbytenn）。
- 风险：输入法版可能的 JNI 类/字段差异会在 `start.classes` 或 `start.param` 阶段暴露；
  错误码和 stage 已能区分。

## v11：修 dex 版本错配 + 给 TTNet 补 ApplicationContext

v10 真机日志给出两个确定结论：identify 670 已进入真实 `AsrOnWorker`（不再是 100002），
但 `createHandle` 返回 185002，且 JNI 连续抛 `NoSuchFieldError`
（`query` / `work_mode` / `asr_model_path` / `appCommonParameter`）。

- 根因 1：`sami-sdk.dex` 还是豆包 App 版，`SAMICoreAsrContextCreateParameter` 比输入法版少 39 个字段。
  改：换成输入法 `classes3.dex`（9,063,844 B），字段表与 so 对齐。
- 根因 2：输入法 `SAMICore` 静态块调用 `SpeechAudioLoader.getInstance().createSAMICoreBridge()`
  并要求返回类型是 `SAMICoreBridge`（App 版是 `SAMICoreHostBridge`）。
  改：新增 `sami-loader2.dex`（1,020 B），dexPath 排第一遮住旧同名类；旧 stub 保留，`J.N` 仍被 sscronet 需要。
- 根因 3：Cronet `StartWithParamsInternal ### NO global context` → `-300` → 185002。
  `SAMICoreAppCommonParameter` 没有 context 字段，`InitTTNetDynamicContext` 传 null。
  改：createHandle 前反射调 `com.ttnet.org.chromium.base.ContextUtils.initApplicationContext(app)`。
- 参数补齐：`appCommonParameter`（appId 401734 / appVersion 1.5.7 / deviceId / devicePlatform 1 / fpId 0x435）、
  `query=""`、`work_mode=0`、`asr_model_path=""`、`language="zh-CN"`、`sessionId`。
- 失败兜底：ttnet context 初始化失败只写 `doubao-asr-native.txt`，不阻断 createHandle，
  便于区分「context 没补上」和「dex 仍不匹配」。

## v12：修 SpeechAudioLoader.load() 返回值签名

v11.1 真机：`NoSuchMethodError: No virtual method load()Lcom/bytedance/speech/speechaudio/SpeechAudioLoader$State;`
发生在 `install.samicore-ok`（SAMICore 静态块）。

- 输入法版 `load()` 返回 `State` 枚举（UNKNOWN / PLUGIN_NOT_EXIST / PLUGIN_LOADED），
  不是 App 版的 void；只看反编调用处 `getInstance().load();` 会漏掉返回类型。
- 改：loader2 里补 `SpeechAudioLoader$State` 枚举，`load()` 改为返回 `PLUGIN_NOT_EXIST`；
  `createSAMICoreBridge()` 仍直接 `new SAMICoreHostBridge()`（原版在非插件态也是这条路）。

## v13：整套 native/TTNet 对齐到输入法版

v12 真机：按住后「正在连接」→ 闪退（native 崩溃，Java 层无可捕获异常）。
v12 与 v10 的差异只剩「ime sdk + loader2 + context 注入 + InitTTNetDynamicContext」，
而 jniLibs 里 `libsscronet.so` / `libttboringssl.so` / `libttcrypto.so` 仍是豆包 App 版，
`ttnet.dex` 也是 App 的 classes35 —— 与输入法版 `libaudioeffect.so` 不是同一次构建。

- 对齐：`libsscronet.so` 6,979,520（sha `eee45e59…`）、`libttboringssl.so` 380,208（`f43dd760…`）、
  `libttcrypto.so` 1,240,008（`f890c0ba…`）换成输入法 1.5.7 版本；
  `ttnet.dex` 换成输入法 `classes4.dex`（3,078,104 B，36 个 `com/ttnet/*` 类）。
- 去掉 `InitTTNetDynamicContext()`：native 入口、参数 null，是 v12 里唯一新增的 native 调用，
  先排除它；`ContextUtils.initApplicationContext` 保留（纯 Java，不会崩）。
- 若仍崩，下次启动红字里的 `[上次中断于 …]` 会指出是 `start.createHandle` 还是更早。

## v14：修「长按无反应 / 20 ms 空音频 / token 解析失败」

真机日志（2026-12-01 17:34，1.80(111)）给出完整链路：

- 17:34:21.787 按下 → 22.096 `manager.start.rejected state=RECORDING`：
  上一轮的状态机泄漏，用户按下去就被自己拒掉。
- 17:34:30.455 才建 ASR → 30.468 `parse the token failed <JWT>` →
  `init websocket failed: 100001`；30.468 开麦、30.488 关麦，只录到 20 ms。
- 抬手 4.85 s 后 ASR 才建连：`asr.start()`（取 token + createHandle）在
  `AudioRecord.startRecording()` 之前，长按 3 s 的用户永远录不到音。

改法（4 个文件）：

1. `DoubaoSpeechRecognitionEngine`：先开麦并立刻 `ready()`（波形立即有数据），
   ASR 在 `doubao-asr-connect` 线程并行建连；未连上时 PCM 进 60 s 有界缓冲，
   连上后按序补发；抬手最多等 3 s 建连，连不上报真实原因。
   新增 `generation` + `Signals`（一次会话最多一个 final/error，旧回调丢弃），
   并且清理字段前校验 generation，避免旧收尾线程把新会话的 AudioRecord/asr 置空。
2. `SpeechRecognitionManager`：`sessionGen` / `stateSince` / watchdog；
   STARTING 8 s、FINISHING 15 s、RECORDING 65 s 或 `!isCapturing` 时复位；
   `onReadyForSpeech` 只在 STARTING 置 RECORDING；旧会话回调全部丢弃。
3. `SpeechRecognitionEngine`：接口加 `isCapturing`（默认 true）。
4. `DoubaoAsr`：`abort` 让「抬手后才建完连」的会话自毁；token 包装成
   `{"token","sami_token","device_id","iid"}`（native 把 token 当 JSON 解析）；
   identify 顺序 650 → 670 → 653。

未验证假设：native 取的是 `token` 还是 `sami_token` 字段；`iid` 暂用 device_id；
650 链路是否仍受 Cronet -300 影响。下一次真机日志的 `parse the token failed`
是否消失是第一个判据。

## v15：按输入法 1.5.8 的真实调用序列修收尾与 token

从 `com.bytedance.android.input.common.asr.sdkImp.SdkImpl`（豆包输入法 classes.dex）
反编译出真实参数，和当前实现逐项对齐：

- `token` 不是 JWT：输入法传 `{"device_id": did, "aid": "401734"}`；
  JWT 只放在 `header["x-tt-token"]`。v14 把 JWT 塞进 token，native 会把它当
  query 参数，服务端鉴权/路由都不对。
- 收尾不是空音频：输入法把最后一帧 `block.extra` 设为
  `{"finish_audio":true}` 再 `SAMICoreProcess`，native 才会 `send FinishTask`。
  v14 只送 `ByteArray(0)`，服务端一直等音频，必然
  `no transcript before timeout`。
- `format=speech_opus` 保留（输入法先写 pcm 后又覆盖成 speech_opus，
  由 SDK 内部编码）；`enable_multi_connection=true`、`query` 带
  did/iid/version 元数据、`appVersion=1.5.8`。
- 670（Streaming_ASR_V2）提回首选，和输入法一致；650/653 兜底。
- TTNet 全局上下文：`CronetLibraryLoader.a()` 真正写的是
  `com.ttnet.org.chromium.base.b.a`，不是 ContextUtils；v14 反射的
  `ContextUtils` 在 ttnet.dex 里不存在，`CronetLibraryLoader.ensureInitialized`
  也不存在，等于没初始化。v15 直接写 `b.a`。
- 超时错误追加 `fed=KB rc=stage`，下次失败能一眼区分「没连上/没出字」。

版本 1.82(113)。

## v16：650 提前到首位，绕开 670 的 16 秒死等

1.82 真机日志（09:00:12–09:00:31）把两个卡点都拍死了：

- 09:00:12.068 开始 createHandle 670，native 一直卡到 09:00:28.431 才报
  `StartWithParamsInternal ### NO global context` → `Cronet_Engine_StartWithParams failed -300`
  → `ServiceWrapper init failed, ret: 185002`。用户 09:00:16 就抬手了，管理器 09:00:21
  已 TIMED_OUT，670 还在 native 里阻塞。
- 09:00:28.439 670 失败后才轮到 650，`createHandle 650 -> 0`；但 09:00:21 的 cancel()
  已把 abort 置位，于是 09:00:28.440 立刻 `SAMICoreDestroyHandle`，650 的 WS 一次都没跑。

改法：
- 候选顺序改为 650 → 653，移除 670。650 建句柄同步返回 0，不再有 16 秒阻塞；
  670 在这份 ttnet.dex 上缺 native 全局上下文，短期修不好，先不参与。
- 修 `buildParam` 里 `query` 被第二次 `setField(p, "query", "")` 覆盖的问题：
  现在 native 能拿到完整的 did/iid/version JSON，而不是只有 token 里的 device_id。
- 版本 1.83(114)。

本地验证：三个 Kotlin 文件用 kotlinc + android-35 编译通过（仅 unchecked cast 警告）；
用真机同款 did 取 token，`wss://frontierx-audio-ime.doubao.com/api/v1/ws?device_id=...`
带 `x-tt-token` 握手返回 101（带不带 aid 都是 101）。

## v17：真正调用 CronetLibraryLoader，补 native global context

1.83 真机日志（09:28:20–09:30:03）确认 650 也走 TTNet：

- 09:28:23.801 在 `manager.start` 之前就出现 `NO global context` /
  `Cronet_Engine_StartWithParams failed -300` / `init websocket failed: 100027`，
  说明 SDK 加载阶段已经尝试过 Cronet，且全局上下文是坏的。
- 09:28:24.809 `ttnet base context ok` 只证明 Java 字段 `b.a` 被赋值；
  24.810 `createHandle 650 -> 0` 后 24.811 `websocket init begin`，
  但之后再无连接成功日志，32.476 管理器超时。

反编译 `ttnet.dex` 找到真正的入口：

- `CronetLibraryLoader.a(Context, CronetEngineBuilderImpl)`：
  `b.a = context` → 起 `CronetInit` 线程并 post `b()` → `c(builder)` 加载
  `libsscronet.so` → 版本校验 → `c=true` → `e.open()`。
- `b()`：`NetworkChangeNotifier.init()` → `e.block()` → `J.N.MyweRqSS()` → `d=true`。
  `MyweRqSS()` 才是 native `ApplicationContext` 落地的位置。
- `ensureInitializedFromNative()` 是 `JNI_OnLoad` 的回调：`c=true`、`e.open()`，
  再以 `b.a` 递归调用 `a(null builder)`；所以必须先有 `b.a`，再加载 so。
- `f0` 是 `CronetEngineBuilderImpl` 的唯一 public 具体子类，构造器 `(Context, boolean)`。

改法：
- 新增 `ensureCronet(app, loader)`：反射 `new f0(app,false)` 后调用
  `CronetLibraryLoader.a(app, builder)`，并等 `d` 为 true（最多 3 s）。
- 在 `ensureInstalled()` 里、`Class.forName("com.mammon.audiosdk.SAMICore")`
  **之前**调用，保证 `libsscronet` 的 `JNI_OnLoad` 回调能看到非空 `b.a`；
  内存 dex 兜底路径同样调用。
- `start()` 里保留兜底：`ensureCronet` 失败才退回只写 `b.a`。
- 650/653 的 `format` 改为 `pcm`（650 的 native 日志没有 Opus 编码器，
  只有 670 才需要 `speech_opus`）；候选循环里按 identify 设置，670 若恢复仍用 Opus。
- 版本 1.84(115)。

本地验证：`DoubaoAsr.kt` 用 kotlinc + android-35 编译通过，仅原有 unchecked cast 警告；
`f0` 构造器 `(Landroid/content/Context;Z)V`、`CronetLibraryLoader.a` 签名已复核。
待真机验证：`cronet.ready` 是否出现、650 是否真的握手并出字。

## v18：绕开 CronetLibraryLoader.a，直接调用它的 b()

1.84 真机日志（10:02:02–10:02:37）给出了确定的失败点：

- `stage: start.classes` 后 `stage: cronet.fail NoClassDefFoundError: ys0.c`，
  堆栈是 `CronetLibraryLoader.a` → `Handler.post` → `us0.b.sendMessageAtTime`
  → `us0.a.d` → `ys0.c.<clinit>` → `uu0.k.<init>` → 缺 `ff.a`。
- `ff.a` 是这份 `ttnet.dex` 所来自的豆包 App dex 里的数学工具类，
  不在当前 4 个 dex 中；`ys0.c` 只是 bytex 对 `Handler` 的收敛 hook，
  和 Cronet native 初始化无关。
- `CronetLibraryLoader.a` 在 `Handler.post` 就抛了，后面的 `c(builder)` 没执行，
  `b()` 也没跑，所以 `J.N.MyweRqSS()` 从来没被调用，native 仍然 `NO global context`。

改法：
- `ensureInstalled()` 顺序反过来：先 `Class.forName("SAMICore")` 加载
  `libaudioeffect` → `libsscronet`，并完成 `J.N` 的 native 注册；再 `ensureCronet()`。
- `ensureCronet()` 不再调 `CronetLibraryLoader.a`，改为直接调它的 `b()`：
  先把 `c` 置 true、`e` 打开，再在 `CronetInit` 线程上用普通
  `android.os.Handler` post `b()`。`b()` 会初始化 `NetworkChangeNotifier`、
  调 `J.N.MyweRqSS()`、把 `d` 置 true。
- 这样完全避开 `CronetLibraryLoader.a` 里的 `us0.b.post` → `ys0.c` → `ff.a`
  这条 bytex/懒加载链，同时保留 `b()` 里 native 需要的初始化顺序。
- 旧进程若已把 `d` 置 true 但 `b.a` 为空，先重置 `d=false`，否则 `b()` 会直接返回。
- 版本 1.85(116)。

本地验证：`DoubaoAsr.kt` 用 kotlinc + android-35 编译通过，仅原有 unchecked cast 警告。
待真机验证：`cronet.ready` 是否出现、`NO global context` 是否消失、650 是否出字。
- 最终提交 `05a1499`，CI run `46799542457` success。
- Release `1.85` 资产 `MinisApp-1.85-build116-arm64-v8a.apk`，78,319,124 B，
  sha256 `576951A7A3F7C56525BB3E8FFCCAD8397E840A8873D814ED630E33DA253E2BD6`。
- 本地交付路径 `artifacts/1.85/MinisApp-1.85-build116-arm64-v8a.apk`。

## v19（1.86 / 117）：跳过 CronetLibraryLoader，直接跑 MyweRqSS

1.85(116) 真机日志（11:14:55）把 `b()` 也排除了：绕过 post 之后，`b()` 的第 9 个
字节 `sput-wide ... Lb0/c;->d` 直接 `NoClassDefFoundError: Failed resolution of: Lb0/c`。
`b0.c` 是宿主 App 的计时类，同样不在裁剪后的 `ttnet.dex` 里。也就是说
`CronetLibraryLoader.a()/b()` 在这份 dex 上无论怎么绕都跑不通，`J.N.MyweRqSS()`
一次都没执行过——这才是 `### NO global context` 的真正来源。

改法：
- `ensureInstalled()` 在 `Class.forName("SAMICore")` 之前先写
  `com.ttnet.org.chromium.base.b.a`，让 `libsscronet` 的 `JNI_OnLoad`
  第一次就能看到非空 Context（晚写不会被 native 重新读取）。
- `ensureCronet()` 彻底删掉 `CronetLibraryLoader` 的 `a/b/c/d/e` 反射：
  只 `NetworkChangeNotifier.init()` 建单例（不注册 auto-detect，
  避免 `us0.b` → `ff.a` 崩溃），然后直接 `J.N.MyweRqSS()`，最后把 `d`
  置 true，让后续任何 `a()` 调用直接短路。
- 版本 1.86(117)。

本地验证：`DoubaoAsr.kt` 用 kotlinc + android-35 编译通过，仅原有 unchecked cast 警告。
待真机验证：`cronet.ready.direct` 之后 `NO global context` 是否消失、650 是否出字。

## v20（1.87 / 118）：放弃本地豆包 ASR，整链路移除

1.86 真机仍失败（用户口述「还是不行」，未给日志）。从材料上判定不可修复：

- `ttnet.dex` 是从豆包 App 里只抽 `com/ttnet/**` 裁出的**有损子集**。
  `CronetLibraryLoader.a()/b()` 依赖宿主类 `ff.a`、`b0.c`，都不在包里；
  每绕过一层就冒出下一个 `NoClassDefFoundError`，链条无法收敛。
- `libsscronet.so` 的 `.dynsym` 里没有任何 `Java_*` 导出（全部 `RegisterNatives`），
  二进制里也没有 `ContextUtils` 字符串，`com.ttnet.org.chromium.base.b`
  只有 `public static Context a`。native 的 global context 没有 Java 侧入口。
- `J.N`（自写 stub）209 个 native 方法里没有一个收 `Context`，
  无法补 `InitApplicationContext`。

结论：以本仓库现有材料，豆包 native 传输层不可能初始化成功。

改法（彻底移除，不再保留死代码）：
- 删 `speech/doubao/`（`DoubaoAsr.kt`）、`speech/DoubaoSpeechRecognitionEngine.kt`。
- 删 `assets/doubao-asr/`（`sami-sdk.dex` 9.06 MB、`ttnet.dex` 3.08 MB、
  两个 loader dex）。
- 删 `jniLibs/arm64-v8a` 下只服务该链路的 so：`libaudioeffect`、`libsscronet`、
  `libttboringssl`、`libttcrypto`、`libiesapplogger`、`libbytenn`、`libttffmpeg`
  （共约 38.6 MB）。`libproot-loader*.so` 属 PRoot 终端，保留。
- `SpeechRecognitionManager.init()` 删掉豆包引擎注册，系统识别排第一；
  已保存的 `engineId=doubao` 会被 sanitize 掉，回落到默认引擎。
- 版本 1.87(118)。
