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
        private const val WS_URL = "wss://frontierx-audio-ime.doubao.com/api/v1/ws"
        private const val ASSET_DEX = "doubao-asr/sami-sdk.dex"

        private const val ASSET_LOADER2_DEX = "doubao-asr/sami-loader2.dex"

        /**
         * 输入法版 SDK 的 `createSAMICoreBridge()` 返回 `SAMICoreBridge` 接口，
         * 而 App 版返回 `SAMICoreHostBridge` 类；同名 Stub 不能混用，所以
         * loader2 单独放一份新版实现，dexPath 排第一，遮住下面旧 stub 里的同名类。
         * 旧 stub 仍要保留：里面的 `J.N` 是 libsscronet 的 JNI_OnLoad 必需的。
         */
        /**
         * mammon 的 `SAMICore` 静态块会调 `SpeechAudioLoader.load()` 和
         * `createSAMICoreBridge()`，但这两个类只被引用、没有定义在 sami-sdk.dex 里
         * （它们属于豆包 App 的另一份 dex，原版实现还拖进 librarian / mira / 日志一堆东西）。
         * 这里补一个同名的极简实现，只做 mammon 真正需要的事：加载 libaudioeffect.so，
         * 返回 SAMICoreHostBridge。必须和 sami-sdk.dex 进同一个 ClassLoader。
         *
         * 同一个 dex 里还塞了 `J.N`：libsscronet.so 的 JNI_OnLoad 会
         * FindClass("J/N") 并 RegisterNatives（209 个 Mxxx 方法名就写死在 so 里），
         * 找不到就直接 `FATAL Failed to find class J/N` → SIGTRAP 闪退。
         * J.N 在豆包 classes.dex 里只有 native 声明，照抄签名即可，无实现。
         */
        private const val ASSET_LOADER_DEX = "doubao-asr/sami-loader-stub.dex"

        /**
         * libsscronet.so 的 JNI_OnLoad 不止要 `J/N`，还会挨个 FindClass
         * `com.ttnet.org.chromium.net.impl.TTCompressManager` 这类 Cronet Java 类并注册
         * native 方法；缺失同样触发 `FATAL Failed to find class` → SIGTRAP。
         * 这些类有 37 个、横跨 base/net/url 多个包，逐个做桩不现实，
         * 直接把豆包 App 的 classes35.dex（Cronet/TTNet 的 Java 层，9.5 MB）搬过来。
         */
        private const val ASSET_TTNET_DEX = "doubao-asr/ttnet.dex"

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

        @Synchronized
        fun ensureInstalled(context: Context): Boolean {
            if (installed) return true
            if (installFailed) return false
            return try {
                val app = context.applicationContext
                val dir = File(app.codeCacheDir, "doubao-asr")
                mark(app, "install.copy")
                val loader2 = copyAsset(app, ASSET_LOADER2_DEX, File(dir, "sami-loader2.dex"))
                val stub = copyAsset(app, ASSET_LOADER_DEX, File(dir, "sami-loader-stub.dex"))
                val dex = copyAsset(app, ASSET_DEX, File(dir, "sami-sdk.dex"))
                val ttnet = copyAsset(app, ASSET_TTNET_DEX, File(dir, "ttnet.dex"))
                mark(app, "install.readonly")
                // Android 14 起禁止从可写位置加载 dex：
                // SecurityException: Writable dex file '...' is not allowed.
                // 把文件降成只读（0444）就满足校验；每次启动都调一次，防止
                // 老版本留下的可写拷贝继续挡路。
                loader2.setReadOnly()
                stub.setReadOnly()
                dex.setReadOnly()
                ttnet.setReadOnly()
                // 四条路径用 File.pathSeparator 拼成一个 dexPath，DexClassLoader 会在
                // 同一个 ClassLoader 里同时看到 loader2、stub、SDK 和 Cronet 的 Java 层。
                // loader2 必须排第一：它定义的新版 SpeechAudioLoader 返回 SAMICoreBridge
                // （输入法 SDK 的类型），旧 stub 里同名类会被它遮住，但 stub 里的 J.N 仍生效。
                sdkLoader = dalvik.system.DexClassLoader(
                    loader2.absolutePath + File.pathSeparator + stub.absolutePath +
                        File.pathSeparator + dex.absolutePath +
                        File.pathSeparator + ttnet.absolutePath,
                    null,
                    app.applicationInfo.nativeLibraryDir,
                    app.classLoader,
                )
                mark(app, "install.classloader")
                // 先触发 SDK 静态块：SpeechAudioLoader.load() + createSAMICoreBridge()。
                // 这一步会 System.loadLibrary("audioeffect")，由它的 DT_NEEDED
                // 连带加载 libsscronet.so；J.N 的 native 注册也在这时完成。
                Class.forName("com.mammon.audiosdk.SAMICore", true, sdkLoader)
                // 注意顺序：必须先让 sdkLoader 加载 libsscronet，再调 J.N.MyweRqSS()。
                // 反过来 J.N 还没注册，native 方法会直接 UnsatisfiedLinkError。
                ensureCronet(app, sdkLoader!!)
                mark(app, "install.samicore-ok")
                installed = true
                true
            } catch (t: Throwable) {
                installError = "${t.javaClass.simpleName}: ${t.message}"
                Log.e(TAG, "install failed", t)
                // 退一步：完全不落盘，从内存加载同样两份 dex（API 27+ 支持数组构造器）。
                return try {
                    val app = context.applicationContext
                    val buffers = arrayOf(
                        directBuffer(app.assets.open(ASSET_LOADER2_DEX).use { it.readBytes() }),
                        directBuffer(app.assets.open(ASSET_LOADER_DEX).use { it.readBytes() }),
                        directBuffer(app.assets.open(ASSET_DEX).use { it.readBytes() }),
                        directBuffer(app.assets.open(ASSET_TTNET_DEX).use { it.readBytes() }),
                    )
                    if (android.os.Build.VERSION.SDK_INT >= 27) {
                        sdkLoader = dalvik.system.InMemoryDexClassLoader(buffers, app.classLoader)
                    } else {
                        throw IllegalStateException("in-memory dex needs API 27")
                    }
                    Class.forName("com.mammon.audiosdk.SAMICore", true, sdkLoader)
                    ensureCronet(app, sdkLoader!!)
                    installError = null
                    installed = true
                    Log.w(TAG, "installed via in-memory dex loader")
                    true
                } catch (t2: Throwable) {
                    installError = "${t.javaClass.simpleName}: ${t.message} / " +
                        "${t2.javaClass.simpleName}: ${t2.message}"
                    Log.e(TAG, "install failed (fallback)", t2)
                    installFailed = true
                    false
                }
            }
        }

        /**
         * 绕开 `CronetLibraryLoader.a()` 的 Handler 链，直接跑它的 `b()`。
         *
         * 1.84 走 `a(Context, builder)` 时在 `Handler.post` 处加载 `ys0.c`，
         * 而 `ys0.c` 依赖 `ttnet.dex` 里缺失的 `ff.a`，整条初始化直接断了。
         * `a()` 里真正做事的只有最后 post 出去的 `b()`：初始化
         * `NetworkChangeNotifier`、等 `ConditionVariable e`、调
         * `J.N.MyweRqSS()`、把 `d` 置 true。这里自己起一个带 Looper 的线程
         * 直接调 `b()`，既满足 `NetworkChangeNotifier` 对 Looper 的要求，
         * 又不经过被 bytex 改写的 `us0.b`。
         */
        @Synchronized
        private fun ensureCronet(app: Context, loader: ClassLoader): Boolean {
            if (cronetReady) return true
            return try {
                val contextField = loader.loadClass("com.ttnet.org.chromium.base.b")
                    .getDeclaredField("a").apply { isAccessible = true }
                contextField.set(null, app)
                mark(app, "cronet.context")

                val loaderCls = loader.loadClass("com.ttnet.org.chromium.net.impl.CronetLibraryLoader")
                val readyField = loaderCls.getDeclaredField("d").apply { isAccessible = true }
                if (readyField.getBoolean(null)) {
                    if (contextField.get(null) != null) {
                        cronetReady = true
                        mark(app, "cronet.ready.already")
                        return true
                    }
                    // 旧进程可能已经把 d 置 true、但 native 侧并没有拿到 context。
                    // b() 开头会因 d=true 直接返回，所以先放回 false 逼它重跑。
                    readyField.setBoolean(null, false)
                    mark(app, "cronet.retry-null-context")
                }

                // 模拟 a() 成功加载 so 之后的状态：c=true、e 已打开，b() 里的
                // e.block() 才不会把初始化线程永久挂住。
                loaderCls.getDeclaredField("c").apply { isAccessible = true }
                    .setBoolean(null, true)
                (loaderCls.getDeclaredField("e").apply { isAccessible = true }.get(null)
                    as android.os.ConditionVariable).open()

                val initThread = loaderCls.getDeclaredField("b").apply { isAccessible = true }
                    .get(null) as android.os.HandlerThread
                if (!initThread.isAlive) initThread.start()
                val deadline = System.currentTimeMillis() + 3_000L
                while (initThread.looper == null && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10L)
                }
                val looper = initThread.looper ?: throw IllegalStateException("CronetInit looper null")

                val latch = java.util.concurrent.CountDownLatch(1)
                var failure: Throwable? = null
                android.os.Handler(looper).post {
                    try {
                        loaderCls.getMethod("b").invoke(null)
                    } catch (t: Throwable) {
                        failure = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
                failure?.let { throw it }

                cronetReady = readyField.getBoolean(null)
                mark(app, if (cronetReady) "cronet.ready" else "cronet.not-ready")
                Log.i(TAG, "cronet init done via CronetLibraryLoader.b, ready=$cronetReady")
                cronetReady
            } catch (t: Throwable) {
                val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                mark(app, "cronet.fail ${cause.javaClass.simpleName}: ${cause.message}")
                Log.e(TAG, "cronet init failed", cause)
                false
            }
        }

        private fun copyAsset(app: Context, asset: String, target: File): File {
            if (!target.exists() || target.length() == 0L) {
                target.parentFile?.mkdirs()
                app.assets.open(asset).use { input ->
                    FileOutputStream(target).use { out -> input.copyTo(out, 64 * 1024) }
                }
            }
            return target
        }

        private fun directBuffer(bytes: ByteArray): java.nio.ByteBuffer =
            java.nio.ByteBuffer.allocateDirect(bytes.size).apply {
                put(bytes)
                position(0)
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
            val token = TokenCache.get(appContext)
            val did = TokenCache.deviceId(appContext)

            mark(appContext, "start.classes")
            val clsCore = loader.loadClass("com.mammon.audiosdk.SAMICore")
            clsBlock = loader.loadClass("com.mammon.audiosdk.structures.SAMICoreBlock")
            val clsBin = loader.loadClass("com.mammon.audiosdk.structures.SAMICoreAudioBin")
            val clsIdentify = loader.loadClass("com.mammon.audiosdk.enums.SAMICoreIdentify")
            val clsDataType = loader.loadClass("com.mammon.audiosdk.enums.SAMICoreDataType")

            registerNativeLog(loader)
            // ensureInstalled 里已经跑过；这里只是兜底，正常会直接命中 cronetReady。
            if (!ensureCronet(appContext, loader)) initTtnetContext(loader)
            // v13：先不调 InitTTNetDynamicContext。它是 native 入口、参数又是 null，
            // v12 真机在这附近闪退；等 so/ttnet 全部对齐后再单独验证它。
            mark(appContext, "start.ttnet-context")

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

    @Synchronized
    private fun appendNativeLog(msg: String) {
        runCatching {
            val f = File(appContext.filesDir, NATIVE_LOG)
            if (f.length() > 128 * 1024) f.delete()
            f.appendText(msg.take(600) + "\n")
        }
    }

    fun bestText(): String = lastText

    // ── 回调翻译 ─────────────────────────────────────────────────────────

    private fun dispatch(event: Any?, blk: Any?, listener: Listener) {
        val name = event?.toString().orEmpty()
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
        setField(
            p, "header",
            "{\"proto-version\":\"v2\",\"sdk-version\":\"2\",\"x-tt-e-k\":\"$did\",\"x-tt-token\":\"$token\"}",
        )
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
        setField(p, "frame_time_ms", 20)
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
