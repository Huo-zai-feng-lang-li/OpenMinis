package com.openminis.app.speech.doubao

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID

/**
 * 豆包（输入法）流式 ASR 引擎的独立封装。
 *
 * 纯反射调用 `com.mammon.audiosdk.*`，所以编译期不依赖 dex 里的任何类；
 * dex 从 assets 解出后用 [dalvik.system.DexClassLoader] 挂载，
 * native 库走 APK 的 jniLibs（见 README 的“接入步骤”）。
 *
 * 线程模型：[start] / [feed] / [stop] 都会阻塞（取 token、建连、flush），
 * 调用方必须在工作线程上用，回调线程由 SDK 决定，本类只做事件翻译。
 */
internal class DoubaoAsr(private val appContext: Context) {

    companion object {
        private const val TAG = "DoubaoAsr"
        private const val NATIVE_LOG = "doubao-asr-native.txt"
        private const val TOKEN_URL = "https://ime.doubao.com/api/v1/user/get_config"
        private const val APP_KEY = "OrnqKvSSrs"
        // frontierx 那条是给 AddFtxPoolClient 预热连接池用的；不走连接池直连过去，
    // 服务端握手完就把连接关掉（真机 ws=3）。context 走 ocean 这条经典通道。
    private const val WS_URL = "wss://frontier-audio-ime-ws.doubao.com/ocean/api/v1/ws"
        /** 输入法包名：dex 与 so 都从它现装的 APK 里取，见 [DoubaoKit]。 */

        /** 进程内只装一次；失败后不再重试，避免每次说话都等一次 IO。 */
        @Volatile private var installed = false
        @Volatile private var installFailed = false
        @Volatile private var sdkLoader: ClassLoader? = null

        /**
         * Cronet/TTNet 的 native global context 是否已经真的初始化。
         *
         * 只写 `com.ttnet.org.chromium.base.b.a` 不够：native 的
         * `Cronet_Engine_StartWithParams` 读的是 Chromium 的
         * `base::android::ApplicationContext`，它由
         * `CronetLibraryLoader.a(Context, builder)` 里的 `b()`
         * 调 `J.N.MyweRqSS()` 才落下去。1.82/1.83 一直漏了这一步，
         * 所以 650/670 都在 `NO global context` 上死。
         */
        @Volatile private var cronetReady = false

        /**
         * `SAMICore.InitTTNetDynamicContext()` 的返回值；null = 还没调过。
         *
         * 这是 native 认不认「ttnet 已就绪」的唯一依据，和上面那个 Java 侧
         * 的 [cronetReady] 是两套状态，见 [initTtnetDynamic]。
         */
        @Volatile private var samiTtnetRc: Int? = null

        /** 装不上时把原因留在内存里，UI 能把「装不上」和「连不上」区分开。 */
        @Volatile private var installError: String? = null

        /**
         * 最后一步走到哪了。native 崩溃时进程直接没了，留不下堆栈，
         * 只能靠崩溃前落盘的这行字判断死在哪一步 —— 下次启动读文件即可。
         */
        @Volatile private var stage: String = "none"

        fun currentStage(): String = stage

        fun lastStageFromDisk(context: Context): String? = runCatching {
            File(context.filesDir, "doubao-asr-stage.txt").readText().trim().takeLast(200)
        }.getOrNull()

        private fun mark(context: Context, next: String) {
            stage = next
            Log.i(TAG, "stage: $next")
            runCatching {
                File(context.filesDir, "doubao-asr-stage.txt")
                    .appendText("${System.currentTimeMillis()} $next\n")
            }
        }

        fun lastInstallError(): String? = installError

        /**
         * 挂载 SDK。
         *
         * v21：不再从 assets 解压 so/dex，而是取用户机上已安装的豆包输入法 APK
         * （见 [DoubaoKit]）。v20 判定「不可修复」的根因是 ttnet.dex 被裁成了
         * 有损子集，`ff.a` / `b0.c` 这些宿主类没有进包；整包加载 4 个 dex 后
         * 缺失类问题消失，Cronet 可以按它自己的正常路径初始化。
         */
        @Synchronized
        fun ensureInstalled(context: Context): Boolean {
            if (installed) return true
            if (installFailed) return false
            val app = context.applicationContext
            return try {
                mark(app, "install.kit")
                val kit = DoubaoKit.ensure(app)
                    ?: throw IllegalStateException(DoubaoKit.error() ?: "豆包输入法未安装或 APK 不可读")
                sdkLoader = kit.loader
                mark(app, "install.classloader v${kit.versionName}(${kit.versionCode}) dex=${kit.dexBytes / 1024}KB")
                // 不再自己写 `com.ttnet.org.chromium.base.b.a`：输入法那份 dex 里
                // 这个类被 App 自己的 R8 重命名过，`a` 已经不是静态 Context
                // （1.90 真机在这里抛 NullPointerException: null receiver）。
                // 真正的写入由 `CronetLibraryLoader.a(Context, builder)` 内部完成。
                // 触发静态块：SpeechAudioLoader.load() + createSAMICoreBridge()。
                // 这里的 loadLibrary("audioeffect") 靠 DexClassLoader 的 libraryPath
                // 解析到 filesDir/doubao-asr/<ver>/lib。
                Class.forName("com.mammon.audiosdk.SAMICore", true, kit.loader)
                mark(app, "install.samicore-ok")
                ensureCronet(app, kit.loader)
                installed = true
                true
            } catch (t: Throwable) {
                installError = "${t.javaClass.simpleName}: ${t.message}"
                mark(app, "install.fail ${installError?.take(120)}")
                Log.e(TAG, "install failed", t)
                installFailed = true
                false
            }
        }

        /**
         * 初始化 TTNet。
         *
         * v21：4 个 dex 整包加载后，`CronetLibraryLoader.a(Context, builder)` 依赖的
         * 宿主类（`ff.a`、`b0.c`）都在包里，所以先走官方路径，让它的 `b()` 自己
         * 把 `J.N.MyweRqSS()` 跑完；官方路径失败再退回直调（v19 的做法）。
         */
        @Synchronized
        private fun ensureCronet(app: Context, loader: ClassLoader): Boolean {
            if (cronetReady) return true

            val official = runCatching { initCronetOfficial(app, loader) }
                .onFailure { mark(app, "cronet.official.fail ${it.javaClass.simpleName}") }
                .getOrDefault(false)
            if (official) {
                cronetReady = true
                mark(app, "cronet.ready")
                return true
            }

            // 不再伪造 `CronetLibraryLoader.d`。
            //
            // 1.89 真机日志：d=true 让 SAMI 认为宿主已初始化 TTNet
            // （native: `app init ttnet, sdk use inject`），但 Chromium 的
            // ApplicationContext 仍是空的 → `ttnet use inject mode , but not inited`
            // → WebSocket 从未建立 → `no transcript before timeout`。
            // 现在只做真实初始化，并清掉假标志，让 SDK 检测到未初始化后走自己的
            // non-inject 路径（用 libraryPath 里的 libsscronet.so 初始化）。
            return try {
                loader.loadClass("J.N")   // 静态块里 loadLibrary("sscronet")
                runCatching {
                    loader.loadClass("J.N").getDeclaredMethod("MyweRqSS").invoke(null)
                }.onFailure { mark(app, "cronet.mywerqss ${it.javaClass.simpleName}") }
                runCatching {
                    loader.loadClass("com.ttnet.org.chromium.net.impl.CronetLibraryLoader")
                        .getDeclaredField("d").apply { isAccessible = true }
                        .setBoolean(null, false)
                }
                cronetReady = true
                mark(app, "cronet.direct")
                true
            } catch (t: Throwable) {
                val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                mark(app, "cronet.fail ${cause.javaClass.simpleName}: ${cause.message}")
                Log.e(TAG, "cronet init failed", cause)
                false
            }
        }

        /**
         * 让 SAMI 的 native 自己去初始化 TTNet（`SAMICoreContextType.TTNETDynamicInit` = 11）。
         *
         * 1.90 真机把 Java 侧 Cronet 初始化做全了 —— `CronetLibraryLoader.a(...)` 返回、
         * `d=true`、`Cronet version 107.0.5273.2` 都打出来了 —— native 依旧报：
         *   `app init ttnet, sdk use inject`
         *   `ttnet use inject mode ,but not inited`
         *   `Cronet_Engine_StartWithParams failed -300` / `### NO global context`
         * 说明 `libaudioeffect.so` 里那份 ttnet 和 `libsscronet.so` 的全局状态是两套，
         * Java 侧写进去的 context 传不过去。`InitTTNetDynamicContext()` 才是 SDK 留给
         * 宿主初始化**它自己那份** ttnet 的入口，豆包输入法启动时调的就是它。
         */
        private fun initTtnetDynamic(loader: ClassLoader): Int {
            samiTtnetRc?.let { return it }
            val cls = loader.loadClass("com.mammon.audiosdk.SAMICore")
            val rc = runCatching {
                cls.getMethod("InitTTNetDynamicContext").invoke(null) as Int
            }.recoverCatching {
                // 方法被 R8 裁掉时退到 bridge：Native_SAMICoreInitContext(11, null)
                val bridge = cls.getDeclaredField("globalBridge")
                    .apply { isAccessible = true }.get(null) ?: return@recoverCatching -2
                bridge.javaClass
                    .getMethod("Native_SAMICoreInitContext", Integer.TYPE, Any::class.java)
                    .invoke(bridge, 11, null) as Int
            }.getOrElse {
                Log.w(TAG, "InitTTNetDynamicContext 不可用: ${it.message}")
                -1
            }
            Log.i(TAG, "InitTTNetDynamicContext -> $rc")
            samiTtnetRc = rc
            return rc
        }

        /**
         * `CronetLibraryLoader.a(Context, CronetEngineBuilderImpl)`。
         * 内部走 Handler.post，所以没有 Looper 的线程上要切主线程再等。
         */
        private fun initCronetOfficial(app: Context, loader: ClassLoader): Boolean {
            val builderCls = loader.loadClass("com.ttnet.org.chromium.net.impl.f0")
            val builder = builderCls
                .getConstructor(Context::class.java, java.lang.Boolean.TYPE)
                .newInstance(app, false)
            val coreCls = loader.loadClass("com.ttnet.org.chromium.net.impl.CronetLibraryLoader")
            val method = coreCls.getMethod("a", Context::class.java, builderCls.superclass)
            val invoke = { runCatching { method.invoke(null, app, builder) } }

            if (android.os.Looper.myLooper() == null) {
                val latch = java.util.concurrent.CountDownLatch(1)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    invoke()
                    latch.countDown()
                }
                latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
            } else {
                invoke()
            }

            val readyField = coreCls.getDeclaredField("d").apply { isAccessible = true }
            repeat(60) {
                if (readyField.getBoolean(null)) return true
                Thread.sleep(50)
            }
            return readyField.getBoolean(null)
        }

        

        

        fun isSupported(): Boolean =
            android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a") &&
                android.os.Build.VERSION.SDK_INT >= 26
    }

    /** 回调；都在 SDK 线程上，调用方自己切线程。 */
    interface Listener {
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onError(code: Int, message: String?)

        /**
         * SDK 自己认为会话已经起来了（回调 ASR_Started）。
         * 只用来打日志和判断「170002 是不是抢跑」：start() 返回 0 只代表句柄建好，
         * 不代表 native 已经允许送音频。
         */
        fun onReady() {}

        /** WS 连接状态变化（握手失败、断链原因都在这里的 textMsg）。 */
        fun onTransport(state: Int, detail: String) {}
    }

    private var core: Any? = null
    private var block: Any? = null
    private var audioBin: Any? = null
    private var audioBinArray: Any? = null
    private var clsBlock: Class<*>? = null
    @Volatile private var running = false
    @Volatile private var lastFeedRc = 0
    @Volatile private var fedBytes = 0L
    @Volatile private var lastPcm: ByteArray? = null

    /**
     * [T-doubao-voice-start-race] start() 内部要取 token（最长 8 s）。
     * 这期间用户可能已经抬手调 stop()/cancel()，旧实现因为 running 还是 false
     * 直接 return，等 start() 完成后句柄才「复活」，对着已经结束的会话继续建连。
     * 用一个 abort 标记让 start() 在建连完成后自己退出。
     */
    @Volatile private var abort = false

    @Volatile private var pending = StringBuilder()
    @Volatile private var lastText: String = ""

    /**
     * 建连。返回 0 表示成功；非 0 见 [Listener.onError]。
     * 阻塞：内部有一次 HTTPS 取 token。
     */
    fun start(listener: Listener): Int {
        if (!ensureInstalled(appContext)) return -10
        val loader = sdkLoader ?: return -10
        return try {
            mark(appContext, "start.token")
            // 输入法的 native 在 x-tt-token 为空时**干脆不写这个 header**（静态分析
            // 里那个三元判断），说明匿名是允许的。取 token 失败不该让整次长按直接死，
            // 退化成空串再试；服务端到底认不认，是下一个门禁。
            val token = runCatching { TokenCache.get(appContext) }
                .onFailure { Log.w(TAG, "token fetch failed: ${it.message}") }
                .getOrDefault("")
            val did = TokenCache.deviceId(appContext)
            // 只打长度，不打内容：token 是登录态，did 是设备号。
            Log.i(TAG, "token len=${token.length} did=${if (did.isBlank()) "blank" else "ok(${did.length})"}")
            appendNativeLog("token len=${token.length} did=${did.length}\n")

            mark(appContext, "start.classes")
            val clsCore = loader.loadClass("com.mammon.audiosdk.SAMICore")
            clsBlock = loader.loadClass("com.mammon.audiosdk.structures.SAMICoreBlock")
            val clsBin = loader.loadClass("com.mammon.audiosdk.structures.SAMICoreAudioBin")
            val clsIdentify = loader.loadClass("com.mammon.audiosdk.enums.SAMICoreIdentify")
            val clsDataType = loader.loadClass("com.mammon.audiosdk.enums.SAMICoreDataType")

            registerNativeLog(loader)
            // ensureInstalled 里已经跑过；这里只是兜底，正常会直接命中 cronetReady。
            if (!ensureCronet(appContext, loader)) initTtnetContext(loader)
            // v13 曾因为「App 版 so + 裁剪 dex」在这里闪退而跳过这一句；现在 dex 和 so
            // 全部来自同一个输入法 APK，可以调了。它是 native 认「ttnet 已就绪」的
            // 唯一依据 —— 1.90 真机 Java 侧全绿、native 依然 not inited 就卡在这。
            val ttnetRc = initTtnetDynamic(loader)
            mark(appContext, "start.ttnet-dynamic=$ttnetRc")

            mark(appContext, "start.param")
            val param = buildParam(loader, token, did)

            // 关键事实（对比豆包 App 与豆包输入法两份 libaudioeffect.so 得到）：
            // App 版（11.7MB）的 SAMICoreCreateHandleByIdentify(0x1621c0) 分发范围里
            // 根本没有 650–673，任何 ASR identify 都落到 0x1628a0 的 NOT_SUPPORT 桩 → 100002。
            // 输入法版（12.8MB）在 0x4f19f8 显式实现 650/651/653/670（cmp w20,#0x28a/#0x28b/#0x28d/#0x29e），
            // 且 so 内含 AsrOnWorker/AsrOffWorker/asr_context 等整套 ASR 引擎字符串。
            // 所以 100002 从来不是参数问题，是包里的 so 带错了。现在换成输入法那份。
            // v16：670 在这份 ttnet.dex 上没有可用的 Cronet 全局上下文，
            // createHandle 会先卡 16 s 再报 185002；用户抬手 4 s 后就 cancel，
            // 兜底的 650 即使建好句柄也会被 abort 立刻销毁（1.82 真机日志实锤）。
            // 650 建句柄是同步返回 0 的，先跑它；670 不再参与候选，避免再拖死整次长按。
            val candidates = listOf(
                "SAMICoreIdentify_Streaming_ASR_Online",       // 650
                "SAMICoreIdentify_Streaming_ASR_Async_Online", // 653，兜底
            )
            // 监听器：SDK 用接口回调，语言层用动态代理接住
            val iface = loader.loadClass("com.mammon.audiosdk.SAMICoreCallBackListener")
            var coreObj: Any? = null
            var chosen = ""
            var lastRc = -1
            for (name in candidates) {
                // 650/653 走 native 自己的 WS 实现，不发 Opus；format 写 speech_opus
                // 会让服务端按 Opus 解 PCM，最后只等到超时。670 才需要 Opus。
                setField(param, "format", if (name.contains("_V2")) "speech_opus" else "pcm")
                // 每次换 identify 都新建一个 SAMICore：失败的句柄状态未知，
                // 复用同一个对象重试可能踩到半初始化的 native 字段。
                val candidate = clsCore.getDeclaredConstructor().newInstance()
                val proxy = Proxy.newProxyInstance(loader, arrayOf(iface)) { _, method, args ->
                    if (method.name == "onMessageReceived" && args != null && args.size >= 2) {
                        dispatch(args[0], args[1], listener)
                    }
                    null
                }
                candidate.javaClass.getMethod("setListener", iface).invoke(candidate, proxy)
                val identify = enumOf(clsIdentify, name)
                mark(appContext, "start.createHandle:$name")
                val rc = candidate.javaClass
                    .getMethod("SAMICoreCreateHandleByIdentify", clsIdentify, Any::class.java)
                    .invoke(candidate, identify, param) as Int
                Log.i(TAG, "createHandle $name -> $rc")
                if (rc == 0) {
                    coreObj = candidate
                    chosen = name
                    break
                }
                lastRc = rc
            }
            if (coreObj == null) {
                listener.onError(lastRc, "createHandle rc=$lastRc tried=${candidates.joinToString("/")}")
                mark(appContext, "start.fail:createHandle=$lastRc")
                return lastRc
            }

            val blk = clsBlock!!.getDeclaredConstructor().newInstance()
            val bin = clsBin.getDeclaredConstructor().newInstance()
            setField(blk, "dataType", enumOf(clsDataType, "SAMICoreDataType_AudioBin"))
            setField(blk, "numberAudioData", 1)
            setField(blk, "extra", "{}")

            if (abort) {
                // 取 token / createHandle 期间用户已经抬手或取消：句柄直接销毁，
                // 不要留给一个已经结束的会话。
                runCatching {
                    coreObj!!.javaClass.getMethod("SAMICoreDestroyHandle").invoke(coreObj)
                }
                mark(appContext, "start.aborted")
                return -12
            }

            core = coreObj
            block = blk
            audioBin = bin
            audioBinArray = java.lang.reflect.Array.newInstance(clsBin, 1)
            pending = StringBuilder()
            lastText = ""
            lastFeedRc = 0
            fedBytes = 0
            lastPcm = null
            running = true
            mark(appContext, "start.ready:$chosen")
            0
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            mark(appContext, "start.fail:${t.javaClass.simpleName}")
            listener.onError(-11, "${t.message} @${currentStage()}")
            -11
        }
    }

    /** 送一帧 PCM（16k / mono / s16le），建议 20ms = 640 字节。 */
    fun feed(pcm: ByteArray): Int {
        if (!running) return -3
        val c = core ?: return -3
        return try {
            setField(audioBin!!, "audioData", pcm)
            (audioBinArray as Array<Any>)[0] = audioBin!!
            setField(block!!, "audioData", audioBinArray)
            setField(block!!, "extra", "{}")
            val rc = c.javaClass
                .getMethod("SAMICoreProcess", clsBlock!!, clsBlock!!)
                .invoke(c, block, null) as Int
            lastPcm = pcm
            fedBytes += pcm.size
            if (rc != 0 && lastFeedRc == 0) {
                lastFeedRc = rc
                Log.w(TAG, "first feed error rc=$rc @${currentStage()}")
                mark(appContext, "feed.rc=$rc")
            }
            rc
        } catch (t: Throwable) {
            Log.w(TAG, "feed failed: ${t.message}")
            -4
        }
    }

    /**
     * 收尾：只把「没有更多音频」告诉 SDK，**不立刻销毁句柄**。
     *
     * 之前在这里直接 `SAMICoreDestroyHandle()`，真机上表现为松手后瞬间闪退：
     * 收尾的 flush 刚把任务交给引擎的异步线程，回调（TaskFinished）还在路上，
     * native 句柄就被释放了 —— 典型的 use-after-free。等最终回调到达、
     * 或调用方超时后，再走 [release]。
     */
    fun stop() {
        if (!running) {
            // start() 还在取 token 就抬手了：让它建完直接退出，别把句柄挂到空气里。
            abort = true
            return
        }
        running = false
        Log.i(TAG, "stop: sending finish_audio, handle stays alive until final callback")
        flush(finish = true)
    }

    /** 丢弃这次识别；同样先发送结束帧，延迟释放，避免在回调在途时销毁。 */
    fun cancel() {
        abort = true
        running = false
        flush(finish = true)
        releaseSoon(800)
    }

    /**
     * 延迟销毁 native 句柄。正常路径由 [dispatch] 收到 Finished/Failed 后触发，
     * 超时路径由引擎在等不到结果时触发。延迟是为了让 SDK 的回调线程先退出
     * native 栈，别在回调里把回调者拆掉。
     */
    fun releaseSoon(delayMs: Long = 1_000) {
        Thread({
            runCatching { Thread.sleep(delayMs) }
            release()
        }, "doubao-asr-release").start()
    }

    @Synchronized
    fun release() {
        val c = core ?: return
        core = null
        mark(appContext, "release.destroy")
        Log.i(TAG, "release: destroying native handle")
        try {
            c.javaClass.getMethod("SAMICoreDestroyHandle").invoke(c)
        } catch (_: Throwable) {
        }
        mark(appContext, "release.done")
        Log.i(TAG, "release: destroyed")
    }

    /**
     * 收尾帧必须是「真实 PCM + extra.finish_audio=true」。
     *
     * 输入法 SdkImpl.r() 的实现：最后一帧 block.extra 写入
     * `{"finish_audio":true}` 后再 SAMICoreProcess，native 才会 send FinishTask。
     * 只送一个空 ByteArray 不会触发收尾，服务端一直等音频，最后就是
     * "no transcript before timeout"。
     */
    private fun flush(finish: Boolean) {
        val c = core ?: return
        try {
            val data = lastPcm ?: ByteArray(640)
            setField(audioBin!!, "audioData", data)
            (audioBinArray as Array<Any>)[0] = audioBin!!
            setField(block!!, "audioData", audioBinArray)
            setField(block!!, "extra", if (finish) "{\"finish_audio\":true}" else "{}")
            val rc = c.javaClass.getMethod("SAMICoreProcess", clsBlock!!, clsBlock!!)
                .invoke(c, block, null) as Int
            if (rc != 0) Log.w(TAG, "flush rc=$rc finish=$finish")
        } catch (_: Throwable) {
        }
    }

    /** 给超时错误带上现场，下一次失败能直接定位是没连上还是没出字。 */
    fun summary(): String =
        "fed=${fedBytes / 1024}KB rc=$lastFeedRc stage=$stage"

    /**
     * 把 native 的 `[SAMICORE: ...]` 日志接到 logcat 和文件里。
     * 之前只能靠错误码猜，有了这行就能看到它到底卡在哪一步（握手 / token / codec）。
     */
    private fun registerNativeLog(loader: ClassLoader) {
        runCatching {
            val clsCore = loader.loadClass("com.mammon.audiosdk.SAMICore")
            val iface = loader.loadClass("com.mammon.audiosdk.SAMICoreLogCallback")
            val proxy = Proxy.newProxyInstance(loader, arrayOf(iface)) { _, method, args ->
                if (method.name == "onHandle" && args != null && args.size >= 2) {
                    val msg = args[1] as? String
                    if (!msg.isNullOrEmpty()) {
                        Log.i("DoubaoAsrNative", msg)
                        appendNativeLog(msg)
                    }
                }
                null
            }
            clsCore.getMethod("RegisterLog", iface).invoke(null, proxy)
        }.onFailure { Log.w(TAG, "registerNativeLog failed: ${it.message}") }
    }

    // 最近几十行 native 日志的内存副本：失败时直接拼进 UI 文案，
    // 用户截一张图就等于把 logcat 发过来了。
    private val nativeRing = ArrayDeque<String>()

    @Synchronized
    private fun appendNativeLog(msg: String) {
        val line = msg.trim()
        if (line.isNotEmpty()) {
            if (nativeRing.size >= 40) nativeRing.removeFirst()
            nativeRing.addLast(line.take(200))
        }
        runCatching {
            val f = File(appContext.filesDir, NATIVE_LOG)
            if (f.length() > 128 * 1024) f.delete()
            f.appendText(msg.take(600) + "\n")
        }
    }

    /** 失败时给 UI 用：最后几行 SAMICORE 日志。 */
    @Synchronized
    fun nativeTail(maxLines: Int = 5): String =
        nativeRing.toList().takeLast(maxLines).joinToString(" | ") { it.take(120) }

    fun bestText(): String = lastText

    // ── 回调翻译 ─────────────────────────────────────────────────────────

    private fun dispatch(event: Any?, blk: Any?, listener: Listener) {
        val name = event?.toString().orEmpty()
        // 传输层和「会话起来了」这两类事件跟识别文本无关，但它们是唯一能解释
        // 170002 / 100027 这类「句柄建好了却送不进音频」的证据来源。
        val dataType = if (blk != null) getField(blk, "dataType")?.toString().orEmpty() else ""
        if (dataType.contains("WebSocket_Connection_Event") || name.contains("WebSocketStateChanged")) {
            val ev = if (blk != null) (getField(blk, "audioData") as? Array<*>)?.firstOrNull() else null
            val state = (if (ev != null) getField(ev, "state") as? Int else null) ?: -1
            val url = (if (ev != null) getField(ev, "url") as? String else null).orEmpty()
            val msg = (if (ev != null) getField(ev, "textMsg") as? String else null).orEmpty()
            Log.i(TAG, "ws state=$state url=$url msg=$msg")
            appendNativeLog("ws state=$state url=$url msg=$msg\n")
            listener.onTransport(state, msg.ifEmpty { url })
        }
        if (name.contains("ASR_Started")) {
            Log.i(TAG, "asr started")
            appendNativeLog("asr started\n")
            listener.onReady()
        }
        val text = extractText(blk)
        when {
            name.contains("GetResulted") || name.contains("TaskResponse") -> {
                if (!text.isNullOrEmpty()) {
                    lastText = text
                    listener.onPartial(text)
                }
            }
            name.contains("Finished") -> {
                listener.onFinal(if (!text.isNullOrEmpty()) text else lastText)
                // 回调已经走到最后一帧，再给 native 线程 1s 退出回调栈后释放。
                releaseSoon()
            }
            name.contains("Failed") -> {
                listener.onError(-2, name)
                releaseSoon()
            }
        }
    }

    /**
     * ASR 的识别结果不在 `extra`，也不在 `data`：
     * `SAMICoreBlock.audioData` 是 `Object[]`，里面装 `SAMICoreAsrResult`，
     * 文本在这个对象的 `result` 字段里（JSON 或纯文本）。
     * 之前按 ByteArray 取，永远是空 —— 就算引擎跑通也出不来字。
     */
    private fun extractText(blk: Any?): String? {
        if (blk == null) return null
        val dataType = getField(blk, "dataType")?.toString().orEmpty()
        val array = getField(blk, "audioData") as? Array<*>
        val first = array?.firstOrNull()

        if (dataType.contains("ASR_Result") || first?.javaClass?.simpleName == "SAMICoreAsrResult") {
            val raw = getField(first!!, "result") as? String ?: return null
            return pickJsonText(raw) ?: raw.takeIf { !it.trimStart().startsWith("{") }
        }
        if (first is String) {
            return pickJsonText(first) ?: first
        }

        val extra = getField(blk, "extra") as? String
        if (!extra.isNullOrEmpty()) {
            pickJsonText(extra)?.let { return it }
        }
        val data = getField(blk, "data") as? ByteArray
        if (data != null && data.isNotEmpty()) {
            return String(data, StandardCharsets.UTF_8)
        }
        return null
    }

    private fun pickJsonText(json: String): String? {
        for (key in arrayOf("\"text\"", "\"result\"", "\"transcript\"", "\"rec_text\"")) {
            val i = json.indexOf(key)
            if (i < 0) continue
            val colon = json.indexOf(':', i + key.length)
            if (colon < 0) continue
            val q1 = json.indexOf('"', colon + 1)
            if (q1 < 0) continue
            val sb = StringBuilder()
            var j = q1 + 1
            while (j < json.length) {
                val ch = json[j]
                if (ch == '\\') {
                    j++
                    if (j < json.length) sb.append(json[j])
                } else if (ch == '"') {
                    break
                } else {
                    sb.append(ch)
                }
                j++
            }
            val s = sb.toString()
            if (s.isNotEmpty() && s != "null") return s
        }
        return null
    }

    // ── 参数 ────────────────────────────────────────────────────────────

    /**
     * TTNet 的 native 引擎要求一份全局 ApplicationContext：
     * `Cronet_Engine_StartWithParams` 拿不到就返回 -300（日志 `### NO global context`），
     * SDK 侧表现为 ServiceWrapper init failed = 185002。
     * `SAMICore.InitTTNetDynamicContext()` 传的是 null，所以只能我们自己补。
     * ContextUtils 的 native 方法由 libsscronet 的 JNI_OnLoad 注册（audioeffect 加载时已触发），
     * 这里只需要把 Java 侧的 context 塞进去。
     */
    private fun initTtnetContext(loader: ClassLoader) {
        // CronetLibraryLoader.a() 真正写的是 com.ttnet.org.chromium.base.b.a；
        // 我们的 ttnet.dex 没有 base/ContextUtils，反射 ContextUtils 必然失败，
        // 之前那句 "ttnet context ok" 从未打印过。直接写 b.a 才是有效上下文。
        try {
            val cls = loader.loadClass("com.ttnet.org.chromium.base.b")
            cls.getField("a").set(null, appContext)
            Log.i(TAG, "ttnet base context ok")
            return
        } catch (t: Throwable) {
            Log.e(TAG, "ttnet base context failed: ${t.javaClass.simpleName}: ${t.message}")
            appendNativeLog("ttnet-base-context-failed ${t.javaClass.simpleName}: ${t.message}\n")
        }
        try {
            val cls = loader.loadClass("com.ttnet.org.chromium.base.ContextUtils")
            cls.getMethod("initApplicationContext", Context::class.java).invoke(null, appContext)
            Log.i(TAG, "ttnet ContextUtils ok")
        } catch (t: Throwable) {
            Log.e(TAG, "ttnet ContextUtils failed: ${t.javaClass.simpleName}: ${t.message}")
            appendNativeLog("ttnet-context-failed ${t.javaClass.simpleName}: ${t.message}\n")
        }
    }

    private fun buildParam(loader: ClassLoader, token: String, did: String): Any {
        val cls = loader.loadClass("com.mammon.audiosdk.structures.SAMICoreAsrContextCreateParameter")
        val p = cls.getDeclaredConstructor().newInstance()
        val tokenType = loader.loadClass("com.mammon.audiosdk.enums.SAMICoreTokenType")

        // 输入法 SdkImpl 的真实写法（classes.dex 0x91a 段）：
        //   token = {"device_id": did, "aid": "401734"}
        //   header["x-tt-token"] = JWT
        // token 字段不是 JWT 本身；JWT 只放 header。把 JWT 塞进 token
        // 会让 native 的 initWebSocket 解析出一堆无用 query，服务端鉴权失败。
        val tokenJson = "{\"device_id\":\"$did\",\"aid\":\"401734\"}"
        Log.i(TAG, "token payload json chars=${tokenJson.length}")

        setField(p, "url", WS_URL)
        setField(p, "appKey", APP_KEY)
        setField(p, "token", tokenJson)
        setField(p, "tokenType", enumOf(tokenType, "TOKEN_TO_C_D"))
        // x-tt-token 为空时省略这个键：输入法 native 拼 header 也是这个规则，
        // 带一个空串反而更像「拿着无效票据来鉴权」。
        // 输入法拼这个头时是 did + "+W"（d6/e.java: str.concat("+W")），不是裸 did。
        val header = buildString {
            append("{\"proto-version\":\"v2\",\"sdk-version\":\"2\",\"x-tt-e-k\":\"")
            append(did)
            append("+W\"")
            if (token.isNotEmpty()) {
                append(",\"x-tt-token\":\"")
                append(token)
                append('"')
            }
            append('}')
        }
        setField(p, "header", header)
        setField(p, "taskId", UUID.randomUUID().toString())
        // 650/653 直接送 PCM；670（如果以后恢复）在候选循环里改成 speech_opus。
        setField(p, "format", "pcm")
        setField(p, "sampleRate", 16000)
        setField(p, "channel", 1)
        setField(p, "enable_punctuation", 1)
        setField(p, "enable_audio_cache", 1)
        setField(p, "audio_cache_size", 320000)
        setField(p, "retry_mode", 1)
        setField(p, "retry_count", 7)
        setField(p, "max_retry_time_ms", 9500)
        setField(p, "retry_interval_time_ms", intArrayOf(200, 400, 800, 1000))
        setField(p, "connect_timeout", 8000)
        setField(p, "finish_wait_timeout", 8000)
        setField(p, "max_buffer_count", 15000)
        setField(p, "enable_net_transport_compress", 1)
        // 输入法真机参数就是 10（AudioRecord 每次读 640 B = 20 ms，native 自己切成 10 ms 帧）。
        setField(p, "frame_time_ms", 10)
        setField(p, "enable_multi_connection", true)
        // 输入法把设备/版本信息放进 query；服务端会用它做风控和模型路由。
        setField(
            p, "query",
            "{\"uid\":0,\"aid\":\"401734\",\"app_name\":\"oime\",\"did\":\"$did\"," +
                "\"iid\":\"$did\",\"install_id\":\"$did\",\"version_code\":\"100508018\"," +
                "\"update_version_code\":\"100508018\",\"version_name\":\"1.5.8\"," +
                "\"device_platform\":\"android\"}",
        )
        setField(p, "extra", "{\"app_name\":\"oime\"}")
        // 输入法版（classes3.dex）比 App 版多 39 个字段，native 会直接按字段名反射读取，
        // 缺一个就抛 NoSuchFieldError 并把 createHandle 打成失败。这里补齐必填的几个：
        // 空串表示走服务端默认模型，work_mode 0 = 在线流式。
        // 注意：query 上面已经填了设备/版本 JSON，不能再覆盖成空串，
        // 否则 native 只能从 token 里拿到 device_id，服务端风控字段全丢。
        setField(p, "work_mode", 0)
        setField(p, "asr_model_path", "")
        setField(p, "language", "zh-CN")
        setField(p, "sessionId", UUID.randomUUID().toString())

        val appCommon = runCatching {
            loader.loadClass("com.mammon.audiosdk.structures.SAMICoreAppCommonParameter")
        }.getOrNull()
        if (appCommon != null) {
            val ap = appCommon.getDeclaredConstructor().newInstance()
            setField(ap, "appId", 401734)
            setField(ap, "appVersion", "1.5.8")
            setField(ap, "appUpdateVersion", "100508018")
            setField(ap, "appChannel", "")
            setField(ap, "deviceId", did)
            setField(ap, "devicePlatform", 1)
            setField(ap, "fpId", 0x435)
            setField(p, "appCommonParameter", ap)
        }
        return p
    }

    // ── 反射工具 ────────────────────────────────────────────────────────

    private fun setField(target: Any, name: String, value: Any?) {
        findField(target.javaClass, name)?.apply { isAccessible = true; set(target, value) }
    }

    private fun getField(target: Any, name: String): Any? =
        findField(target.javaClass, name)?.apply { isAccessible = true }?.get(target)

    private fun findField(cls: Class<*>, name: String): Field? {
        var c: Class<*>? = cls
        while (c != null) {
            try {
                return c.getDeclaredField(name)
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }

    private fun enumOf(cls: Class<*>, name: String): Any =
        cls.enumConstants.first { (it as Enum<*>).name == name }
}

/** token 短缓存：JWT 24h，进程内复用即可；跨进程靠 SharedPreferences。 */
internal object TokenCache {
    private const val PREF = "doubao_asr"
    private const val KEY_TOKEN = "token"
    private const val KEY_TOKEN_AT = "token_at"
    private const val KEY_DID = "did"
    private const val TTL_MS = 20L * 60 * 60 * 1000

    fun deviceId(context: Context): String {
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        sp.getString(KEY_DID, null)?.let { return it }
        val did = buildString {
            append("76")
            repeat(14) { append((0..9).random()) }
        }
        sp.edit().putString(KEY_DID, did).apply()
        return did
    }

    @Synchronized
    fun get(context: Context): String {
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val cached = sp.getString(KEY_TOKEN, null)
        val at = sp.getLong(KEY_TOKEN_AT, 0L)
        if (!cached.isNullOrEmpty() && System.currentTimeMillis() - at < TTL_MS) return cached
        val fresh = fetch(context)
        sp.edit().putString(KEY_TOKEN, fresh).putLong(KEY_TOKEN_AT, System.currentTimeMillis()).apply()
        return fresh
    }

    private fun fetch(context: Context): String {
        val did = deviceId(context)
        val body = """{"sami_app_key":"OrnqKvSSrs","uid":"","did":"$did",""" +
            """"app_name":"com.bytedance.android.doubaoime","app_version":"1.5.8",""" +
            """"sdk_version":"","platform":"android","experience_improve":false}"""
        val conn = URL("https://ime.doubao.com/api/v1/user/get_config").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("X-Api-App-Key", "OrnqKvSSrs")
        conn.setRequestProperty("app_id", "401734")
        conn.setRequestProperty("app_version", "1.5.8")
        conn.setRequestProperty("os_type", "Android")
        conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
        val code = conn.responseCode
        val text = (if (code >= 400) conn.errorStream else conn.inputStream)
            ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (code != 200) throw IllegalStateException("token http $code: $text")
        val marker = "\"sami_token\""
        val i = text.indexOf(marker)
        if (i < 0) throw IllegalStateException("no sami_token in response")
        val q1 = text.indexOf('"', text.indexOf(':', i) + 1)
        val q2 = text.indexOf('"', q1 + 1)
        if (q1 < 0 || q2 < 0) throw IllegalStateException("malformed token json")
        val token = text.substring(q1 + 1, q2)
        if (token.isEmpty()) throw IllegalStateException("empty token")
        return token
    }
}
