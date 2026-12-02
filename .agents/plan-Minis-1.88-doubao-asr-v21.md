# Minis 接入豆包输入法 ASR（v21：运行时加载，零体积）

基线：1.87(118) `2ba51cd`（豆包链路已整条移除）。本文推翻该结论并给出新方案。

## 一、v20 的结论错在哪

v20 判定「豆包 native 传输层不可能初始化成功」，依据是每绕一层 Cronet 初始化就冒出一个
`NoClassDefFoundError`（`ff.a` → `b0.c` → …），并认为这些宿主类不在手上。

实测核验（豆包输入法 1.5.8，NP 工作区 69365475）：

| 类 | 是否存在于 IME 的 4 个 dex |
|---|---|
| `ff.a` | **存在**（2 个方法） |
| `b0.c` | **存在**（3 个方法） |
| `com.ttnet.org.chromium.base.b` | 存在（含内部类 `b$a`） |
| `com.ttnet.org.chromium.net.impl.CronetLibraryLoader` | 存在（8 个方法 + 内部类） |

**根因**：v19 的 `ttnet.dex` 是从豆包 App 的 `classes35.dex` 里只抽 `com/ttnet/**` 裁出的
**有损子集**。`CronetLibraryLoader.a()/b()` 依赖宿主类 `ff.a`、`b0.c`，被裁掉了，
所以每绕一层就缺一个类——这是"抽取策略"的错误，不是"技术上不可行"。

豆包输入法 1.5.8 一共只有 4 个 dex（31.6 MB）：

```
classes.dex    9,276,916      classes2.dex  11,410,356
classes3.dex   9,197,504      classes4.dex   3,395,592
```

**整包加载 4 个 dex，缺失类问题自动消失**，Cronet 按它自己的正常路径初始化即可，不需要任何 hack。

## 二、新设计：不在仓库里放二进制

v20 之前把 so + dex 打进 `assets/` 和 `jniLibs/`，代价是 APK +27 MB，且版本漂移后
so 与 dex 不同源（v13 就是被这个坑到）。

**改为运行时从已安装的豆包输入法 APK 里取**。实测该 APK 对本 App 可读：

```
/data/app/~~1txXIJGNsImk5yo5qupivg==/com.bytedance.android.doubaoime-x7bo4QhunTB5o2E2Okqevg/base.apk
-rw-r--r-- system system 186,592,215
目录 drwxrwxr-x（world rx）
```

收益：
- 仓库、APK 体积 **零增长**（只多一段 Kotlin）。
- 永远与用户机上的输入法同源同版本，不会再出现 so/dex 错配。
- 输入法升级 → 下次启动自动跟着升，`appVersion` 直接读 `PackageInfo`。
- 输入法不存在 → 优雅回落到系统识别（现有 `EngineDegradationIsolation` 已支持）。

代价：首次启动要抽 31.6 MB dex 到私有目录（一次性，约 1–2 s），之后走缓存目录
`filesDir/doubao-asr/<versionCode>/`。

## 三、关键技术点

### 3.1 dex 加载：child-first

```kotlin
// 只把非平台类交给子 loader，避免宿主 App 的同名短类（a.a / ff.a / b0.c）被父 loader 抢走
private class ChildFirstDexLoader(dexPath: String, opt: File, lib: File?, parent: ClassLoader?)
    : DexClassLoader(dexPath, opt.absolutePath, lib?.absolutePath, parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (name.startsWith("java.") || name.startsWith("android.") ||
            name.startsWith("kotlin.") || name.startsWith("androidx.") ||
            name.startsWith("dalvik.")) return super.loadClass(name, resolve)
        return try { findClass(name) } catch (e: ClassNotFoundException) { super.loadClass(name, resolve) }
    }
}
```

dexPath = 四个 dex 用 `File.pathSeparator` 拼接。

**API 34+ 强制要求**：可写目录里的 dex 会被 ART 拒绝（`Writable dex file is not allowed`），
抽出来后必须 `setReadOnly()`（`chmod 444`）再交给 loader。v8 已经踩过这个规则，沿用。

### 3.2 so 加载：按 NEEDED 拓扑序

从 IME APK 的 `lib/arm64-v8a/` 抽这 5 个（输入法版的 `libaudioeffect` NEEDED 比 App 版少，
不需要 `libttffmpeg` / `libbytenn`）：

```
libiesapplogger.so   libttboringssl.so   libttcrypto.so
libsscronet.so       libaudioeffect.so
```

一律 `System.load(绝对路径)`（不要 `loadLibrary`，否则会去 `nativeLibraryDir` 找）。
顺序：`iesapplogger → ttboringssl → ttcrypto → sscronet → audioeffect`。

如果日志报 `dlopen failed: library "libttquic.so" not found`，说明这份 so 还要 quic，
从同一 APK 的 `lib/arm64-v8a/` 里补同名文件即可（1.5.8 里是 `libquick.so`，注意名字）。

### 3.3 TTNet 初始化：走真实路径，不要绕

有了全量 dex，直接反射调用原版：

```kotlin
val builderCls = loader.loadClass("com.ttnet.org.chromium.net.impl.f0")
val builder = builderCls.getConstructor(Context::class.java, Boolean::class.javaPrimitiveType)
    .newInstance(app, false)
val loaderCls = loader.loadClass("com.ttnet.org.chromium.net.impl.CronetLibraryLoader")
loaderCls.getMethod("a", Context::class.java, builderCls.superclass).invoke(null, app, builder)
// 等 CronetLibraryLoader.d == true，最多 3 s；失败再退回只写 b.a
```

v17 已经验证过 `f0` 的构造签名是 `(Context, boolean)`、`a` 是
`a(Context, CronetEngineBuilderImpl)`，这两点不用再猜。

初始化时机：`Class.forName("com.mammon.audiosdk.SAMICore")` **之前**写好
`com.ttnet.org.chromium.base.b.a`，保证 `libsscronet` 的 `JNI_OnLoad` 第一次就拿到 Context；
然后再走 `a()` 完成 NetworkChangeNotifier + `J.N.MyweRqSS()`。

### 3.4 会话参数：与输入法逐项一致（含"轻声"）

"轻声识别"在 1.5.8 里**不是一个开关**——翻遍 dex 字符串与 `resource_table_values`，
没有 `轻声/耳语/whisper/soft_voice` 任何命中。它是**模型能力**：小音量、气声靠
`670(Streaming_ASR_V2)` 的两遍/三遍模型 + 服务端 AGC 处理。

所以"功能一致"的唯一做法是**用同一套引擎、同一套参数、音频原样送**：

| 参数 | 值 | 说明 |
|---|---|---|
| `identify` | **670 → 650 → 653** | 670 是 V2 两遍模型（输入法首选），650 兜底 |
| `url` | `wss://frontierx-audio-ime.doubao.com/api/v1/ws` | FrontierX 优先 |
| `appKey` / `appId` | `OrnqKvSSrs` / `401734` | 来自 `IAsr$b$a` 与 `appCommonParameter` |
| `token` | `{"device_id":did,"aid":"401734"}` | **不是 JWT**；JWT 只进 header |
| `header` | `{"proto-version":"v2","sdk-version":"2","x-tt-token":jwt}` | |
| `format` | `speech_opus`（670）/ `pcm`（650、653） | 按 identify 分别设置 |
| `sampleRate/channel` | 16000 / 1 | |
| `enable_punctuation` | 1 | 服务端加标点 |
| `business_info` | `enable_asr_twopass=1, enable_asr_threepass=1, end_smooth_window_ms=800` | 两遍/三遍 |
| 收尾 | 最后一帧 `extra={"finish_audio":true}` 再 `SAMICoreProcess` | 空音频会导致 `no transcript before timeout` |

**不要**在客户端做降噪、AGC、重采样——输入法自己不处理，任何增益都会破坏轻声的声学特征，
反而更不准。

### 3.5 快：把建连挪到按下之前

v14 的教训：`asr.start()` 在 `AudioRecord.startRecording()` 之前，长按 3 s 的用户录不到音。
现有引擎已经改成"先开麦、并行建连、未连上时 PCM 进 60 s 有界缓冲"。保留这个结构，再加：

- App 启动后台 warm-up：建一个 idle handle（拿 token + `createHandle`），按下时直接喂音频。
- `enable_audio_cache=1` + `audio_cache_size=320000`：断线期间不丢音。
- 首次抽 dex/so 也在 `Application.onCreate` 后台线程做掉，避免第一次长按等 2 s。

## 四、改动清单

```
新增  speech/doubao/DoubaoKit.kt          APK 定位、dex/so 抽取、ClassLoader 构建、缓存与版本校验
新增  speech/doubao/DoubaoAsr.kt          反射封装：参数装配、identify 候选、feed/finish、回调
新增  speech/DoubaoSpeechRecognitionEngine.kt   实现 SpeechRecognitionEngine，先开麦后建连
改动  speech/SpeechRecognitionManager.kt  注册引擎（+3 行）
删除  assets/doubao-asr/**、jniLibs/arm64-v8a/{7 个 so}   不再需要（本来也已删）
```

`build.gradle.kts` 不需要改（没有 assets、没有 jniLibs）。

## 五、验证清单（真机）

1. `adb logcat -s DoubaoAsr DoubaoKit DoubaoASR`：
   - `kit.apk /data/app/.../base.apk v1.5.8(100508018)`
   - `kit.dex 4 files 31633568 B`、`kit.so 5 loaded`
   - `cronet.ready`（不应再出现 `NO global context`）
   - `createHandle 670 -> 0`
2. 长按说话 → 中间结果刷新 → 松手出最终文本。
3. **轻声测试**：用气声/很小音量说同一句话，与豆包输入法自身的结果对比，字数与关键词应一致。
4. 弱网/飞行模式：不卡死，回落系统识别。
5. 卸载豆包输入法：App 不崩，`engineId=doubao` 被 sanitize 回默认引擎。

## 六、风险

| 风险 | 说明 | 应对 |
|---|---|---|
| `OrnqKvSSrs` 被回收 | 输入法内部 appkey，服务端可随时停用 | 无法对冲；失败时明确提示"豆包引擎不可用"，回落系统 ASR |
| 首次加载耗时 | 31.6 MB dex 抽取 + 4 dex 验证 | `Application.onCreate` 预热；失败重试一次 |
| dex 里有与宿主同名类 | child-first 已规避；若仍冲突，日志会给出类名 | 按类名加白名单 |
| 输入法改版 | dex 结构/参数变化 | 版本号写进缓存目录；识别失败自动重建 |
| 合规 | 复用第三方私有 appkey，仅限自用实验，不可对外分发 | 代码里加开关，默认关闭，设置页需显式启用 |

## 七、里程碑

1. **M1（半天）**：`DoubaoKit` 能定位 APK、抽 dex/so、构建 loader、`SAMICore` 类加载成功。
2. **M2（一天）**：Cronet 初始化通过（`NO global context` 消失），`createHandle 670 -> 0`。
3. **M3（一天）**：喂音出字，接进 `SpeechRecognitionEngine`，长按可用。
4. **M4（半天）**：轻声/弱网/降级三项回归。

## 八、回滚

```
git checkout -- src/android/app/src/main/java/com/openminis/app/speech/SpeechRecognitionManager.kt
rm -rf src/android/app/src/main/java/com/openminis/app/speech/doubao \
       src/android/app/src/main/java/com/openminis/app/speech/DoubaoSpeechRecognitionEngine.kt
```
无二进制残留（本方案不写 assets/jniLibs）。

---

## 实施记录（代码已落地，未编译）

改了什么：

1. `speech/doubao/DoubaoKit.kt`（新增）— 从已安装的豆包输入法 APK 抽 4 个 dex + 6 个 so，
   child-first DexClassLoader（so 目录作为 libraryPath），dex 降 0444，缓存到
   `filesDir/doubao-asr/<versionCode>/{dex,lib,odex}`。
2. `speech/doubao/DoubaoAsr.kt` — `ensureInstalled` 改走 `DoubaoKit`（assets 分支、`copyAsset`、
   `InMemoryDexClassLoader` 兜底、4 个 `ASSET_*` 常量全部删除）；`ensureCronet` 改成
   「官方 `CronetLibraryLoader.a(Context, f0)` 优先，失败才退回 v19 的直调 `J.N.MyweRqSS()`」。
3. `speech/DoubaoSpeechRecognitionEngine.kt` — `isAvailable` 追加 `DoubaoKit.isImeInstalled()`，
   没装输入法时不会被 `pickDefaultEngineId()` 选中。
4. `ui/chat/voice/HoldToTalk.kt` — 加 `onCancel` / `onCancelArmed` / `cancelSlop = 90.dp`：
   按住后上滑超过阈值进入取消区，抬手走 cancel，滑回来仍可继续。
5. `ui/chat/ChatScreen.kt` — 开录前 `keyboardController.hide()`；final / error / cancel 后
   `restoreKeyboard()`（requestFocus + show）；取消接 `SpeechRecognitionManager.cancelRecording()`；
   压条文案在取消区切成「松开取消」。
6. `res/values{,-zh}/strings.xml` — 新增 `composer_hold_to_talk_release_cancel`、
   `composer_hold_to_talk_cancelled`。
7. `build.gradle.kts` — 1.87(118) → **1.88(119)**。

未验证（本机无 JDK/Kotlin，只能靠 CI）：

- 4 个 dex 整包加载是否还缺类（`NoClassDefFoundError` / `NoSuchMethodError`）。
- `CronetLibraryLoader.a()` 官方路径在整包后是否真的走到 `MyweRqSS()`。
- 匿名 `device_id` 能否通过鉴权出字（appKey `OrnqKvSSrs` + `x-tt-token` 空）。
- 长按收键盘 / 上滑取消的真机手感与焦点时序。

下一步：push 触发 `doubao-asr-build`，拿 artifact 安装后看
`files/doubao-asr-stage.txt` 最后一行停在哪一步 —— 那行字就是门禁位置。
