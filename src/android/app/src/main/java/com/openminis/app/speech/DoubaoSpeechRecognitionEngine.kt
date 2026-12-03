package com.openminis.app.speech

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.openminis.app.speech.doubao.DoubaoAsr
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 豆包流式 ASR 引擎。
 *
 * 与 [ProviderSpeechRecognitionEngine] 的区别：这里的识别不是「录完再传」，
 * 而是边录边传 —— 豆包的 SAMI 引擎自己做 VAD、Opus 编码和上行，所以能返回
 * 中间结果（`supportsPartialResults = true`），中文识别质量也明显好于
 * 多数 ROM 自带的离线识别。
 *
 * 采集参数写死 16 kHz / 单声道 / PCM16：SDK 只吃这一种。
 *
 * [T-doubao-voice-latency] 麦克风必须**先开**，ASR 在后台并行建连。
 * 旧实现把 `asr.start()`（取 token + createHandle，首次要 3–8 s）放在
 * `record.startRecording()` 之前，长按 3 s 的用户在抬手时麦克风还没开，
 * 结果只录到 20 ms 静音，必然 `no transcript before timeout`。现在按下即开麦、
 * 立刻回调 ready（波形有数据），PCM 先进本地环形缓冲，连上后补发。
 */
class DoubaoSpeechRecognitionEngine(private val appContext: Context) : SpeechRecognitionEngine {

    companion object {
        private const val TAG = "DoubaoASR"
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_BYTES = 640          // 20 ms
        private const val MAX_TAKE_SECONDS = 60

        /** 松手后等 ASR 建连的上限；第一次取 token 可能慢，但再久用户也等不了。 */
        private const val CONNECT_WAIT_MS = 5_000L

        /** 建连完成后等最终结果的上限。 */
        private const val FINAL_WAIT_MS = 6_000L

        /** 未连上时最多缓存整段音频（60 s），超了丢最旧的，保证内存有界。 */
        private const val MAX_BACKLOG_BYTES = SAMPLE_RATE * 2 * MAX_TAKE_SECONDS

        /**
         * 送音频被 native 拒（如 170002）时先忍这么久。句柄建好 → native 允许送音频
         * 之间有一个很短的窗口，落在窗口里会瞬时报错；超过这个时长才算真的坏。
         */
        private const val FEED_TOLERANCE_MS = 1_500L

        /**
         * 等 ASR_Started 的探测窗口。过了这个点还没等到，就先送一帧试试 ——
         * 有的实现要收到首帧才真正 start，不能死等回调。
         */
        private const val READY_PROBE_MS = 1_200L
    }

    override val id: String = "doubao"
    override val displayName: String = "豆包语音"

    override val supportsPartialResults: Boolean = true

    /** 豆包 ASR 目前只开中文；英文口令也走中文模型，能识别但会按中文标点断句。 */
    override val supportedLocales: List<Locale> = listOf(Locale.SIMPLIFIED_CHINESE)

    @Volatile private var degraded = false

    /**
     * 只有「arm64 + 输入法装着且 APK 可读」才允许被自动选中。否则在没装
     * 输入法的机器上 pickDefaultEngineId() 会挑中它，每次长按都以
     * install failed 收场。
     */
    override val isAvailable: Boolean
        get() = !degraded && DoubaoAsr.isSupported() &&
            com.openminis.app.speech.doubao.DoubaoKit.isImeInstalled(appContext)

    private val cancelled = AtomicBoolean(false)
    private val recording = AtomicBoolean(false)

    /**
     * [T-doubao-voice-state-leak] 每次 start/cancel 自增；所有回调先比对
     * generation。旧会话迟到的 ready/final 不能再改新会话的状态 ——
     * 上一版就是抬手 5 s 后迟到的 `onReadyForSpeech` 把 FINISHING 翻回
     * RECORDING，之后每次长按都被状态机拒掉。
     */
    @Volatile private var generation = 0L

    @Volatile private var worker: Thread? = null
    @Volatile private var active: DoubaoAsr? = null
    @Volatile private var currentSignals: Signals? = null
    @Volatile private var audioRecord: AudioRecord? = null

    /** 给管理器判断「状态说在录，麦克风到底有没有开」。 */
    override val isCapturing: Boolean
        get() = audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING

    override fun start(locale: Locale, listener: SpeechRecognitionEngine.Listener) {
        if (recording.get()) return
        val gen = ++generation
        cancelled.set(false)
        recording.set(true)
        val signals = Signals(gen, listener)
        currentSignals = signals

        worker = Thread({ runCapture(gen, signals) }, "doubao-asr").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    override fun stop() {
        if (!recording.getAndSet(false)) return
        val signals = currentSignals ?: return
        val w = worker
        // 采集线程看到 recording=false 会退出循环并调 SDK 的 stop()（收尾）。
        // join/等待都在后台线程做：stopRecording() 是 UI 线程调的，不能在这里阻塞。
        Thread({
            runCatching { w?.join(CONNECT_WAIT_MS + 1_000) }
            if (!signals.latch.await(FINAL_WAIT_MS, TimeUnit.MILLISECONDS)) {
                val best = if (signals.gen == generation) active?.bestText().orEmpty() else ""
                if (best.isNotEmpty()) {
                    signals.final(best)
                } else {
                    val detail = active?.summary().orEmpty()
                    signals.error(
                        RecognitionError.TIMED_OUT,
                        if (detail.isEmpty()) "no transcript before timeout"
                        else "no transcript before timeout ($detail)",
                    )
                }
                cleanup(signals.gen)
            }
        }, "doubao-asr-stop").start()
    }

    override fun cancel() {
        cancelled.set(true)
        recording.set(false)
        // 先让旧会话的回调全部过期，再 cancel 句柄。
        generation++
        active?.cancel()
        cleanup(generation)
    }

    override fun markDegraded() {
        degraded = true
    }

    override fun clearDegraded() {
        degraded = false
    }

    // ── 采集 ────────────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun runCapture(gen: Long, signals: Signals) {
        var record: AudioRecord? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                signals.error(RecognitionError.AUDIO_ERROR, "AudioRecord unavailable")
                return
            }
            val bufSize = max(minBuf, FRAME_BYTES * 8)
            // 与豆包输入法逐字节对齐：它的 AudioRecord 用 inputSource 1（MIC），
            // 不是 VOICE_RECOGNITION(6)。后者的平台降噪/AGC 会把轻声压掉，
            // 而「轻声识别」正是我们最在意的那一档。
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
            )
            record = rec
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                signals.error(RecognitionError.AUDIO_ERROR, "AudioRecord init failed")
                return
            }

            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                signals.error(RecognitionError.AUDIO_ERROR, "AudioRecord did not start")
                return
            }
            if (gen != generation || cancelled.get()) {
                // 开麦期间用户已经取消/重开：这一路直接退出，别去改新会话的字段。
                runCatching { rec.stop() }
                return
            }
            audioRecord = rec

            // 先告诉 UI「已经在听」：波形从现在开始有真实振幅，
            // 而不是等 ASR 连上（那可能是几秒之后）。
            signals.ready()

            val asr = DoubaoAsr(appContext)
            if (gen != generation) {
                asr.cancel()
                return
            }
            active = asr
            // 豆包输入法的做法（SdkImpl + a6.b）：start() 返回 0 只代表句柄建好，
            // 音频一律先入队，native 回调 ASR_Started 之后才开始 SAMICoreProcess。
            // 在这之前送帧，native 会直接回 170002（asr_processor.cpp:
            // "asr engine start failed, don't send audio"）。
            val started = AtomicBoolean(false)
            val ready = AtomicBoolean(false)
            val connectError = AtomicReference<String?>(null)
            // native 报的 WS 状态 / 断开原因，用来解释「明明句柄建好了却送不进音频」。
            val lastTransport = AtomicReference<String?>(null)

            // PCM 缓冲：未连上时先攒着，连上后一次性补发。
            val backlog = ArrayDeque<ByteArray>()
            var backlogBytes = 0
            var feedError = 0
            var firstFeedErrAt = 0L

            val connector = Thread({
                val rc = try {
                    asr.start(object : DoubaoAsr.Listener {
                        override fun onPartial(text: String) = signals.partial(text)

                        override fun onFinal(text: String) = signals.final(text)

                        override fun onError(code: Int, message: String?) {
                            val detail = describeStartError(code, message)
                            connectError.compareAndSet(null, detail)
                            if (ready.get()) signals.error(mapError(code), detail + tailOf(asr))
                        }

                        // 这才是「可以送音频」的信号，与 start() 的返回值不是一回事。
                        override fun onReady() {
                            ready.set(true)
                            Log.i(TAG, "asr ready (ASR_Started)")
                        }

                        override fun onTransport(state: Int, detail: String) {
                            lastTransport.set("ws=$state${if (detail.isBlank()) "" else " $detail"}")
                        }
                    })
                } catch (t: Throwable) {
                    connectError.compareAndSet(null, "${t.javaClass.simpleName}: ${t.message}")
                    -11
                }
                if (rc == 0) {
                    started.set(true)
                    Log.i(TAG, "asr handle created, waiting for ASR_Started")
                } else {
                    connectError.compareAndSet(null, describeStartError(rc, null))
                    Log.w(TAG, "asr connect failed rc=$rc ${connectError.get()}")
                }
            }, "doubao-asr-connect")
            connector.start()

            val frame = ByteArray(FRAME_BYTES)
            val startedAt = System.currentTimeMillis()
            var carry = 0
            var totalBytes = 0L
            val maxBytes = MAX_TAKE_SECONDS * SAMPLE_RATE * 2L

            while (recording.get() && !cancelled.get() && connectError.get() == null) {
                val n = rec.read(frame, carry, FRAME_BYTES - carry)
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) {
                        signals.error(RecognitionError.AUDIO_ERROR, "read=$n")
                        break
                    }
                    continue
                }
                carry += n
                if (carry < FRAME_BYTES) continue

                val pcm = frame.copyOf(FRAME_BYTES)
                carry = 0
                totalBytes += FRAME_BYTES
                signals.rms(rmsDb(pcm))

                val now = System.currentTimeMillis()
                synchronized(backlog) {
                    backlog.addLast(pcm)
                    backlogBytes += pcm.size
                    while (backlogBytes > MAX_BACKLOG_BYTES && backlog.isNotEmpty()) {
                        backlogBytes -= backlog.removeFirst().size
                    }
                    // ASR_Started 之前一帧都不送；等不到就自己探一帧，
                    // 免得「native 收到音频才 start」这种实现整场哑掉。
                    val probing = !ready.get() && started.get() && now - startedAt >= READY_PROBE_MS
                    if (ready.get() || probing) {
                        while (backlog.isNotEmpty()) {
                            val queued = backlog.removeFirst()
                            backlogBytes -= queued.size
                            val rc = asr.feed(queued)
                            if (rc == 0 || rc == -3) {
                                if (!ready.get()) {
                                    ready.set(true)
                                    Log.i(TAG, "feed accepted before ASR_Started, treat as ready")
                                }
                                feedError = 0
                            } else {
                                // native 没收下这帧，塞回队列下次再试，音频不丢。
                                backlog.addFirst(queued)
                                backlogBytes += queued.size
                                feedError = rc
                                break
                            }
                        }
                    }
                }

                // ready 之后还一直拒才是真的坏；探测期的失败只记账，继续等 ASR_Started。
                if (feedError != 0 && feedError != -3 && ready.get()) {
                    if (firstFeedErrAt == 0L) firstFeedErrAt = now
                    if (now - firstFeedErrAt >= FEED_TOLERANCE_MS) {
                        if (recording.get() && !cancelled.get()) {
                            val ws = lastTransport.get()
                            signals.error(
                                mapError(feedError),
                                "feed=$feedError" + if (ws.isNullOrEmpty()) "" else " · $ws" + tailOf(asr),
                            )
                        }
                        break
                    }
                } else if (feedError == 0) {
                    firstFeedErrAt = 0L
                }
                if (totalBytes >= maxBytes) break
            }

            runCatching { rec.stop() }
            audioRecord = null
            recording.set(false)

            // 抬手时若还在建连，给它一个上限：连上就把缓冲补发再收尾，
            // 连不上立即报真实原因，而不是让用户等 5 s 超时。
            connector.join(CONNECT_WAIT_MS)
            if (ready.get()) {
                synchronized(backlog) {
                    while (backlog.isNotEmpty()) {
                        val queued = backlog.removeFirst()
                        if (asr.feed(queued) == -3) break
                    }
                }
                asr.stop()   // 触发收尾，最终结果走 onFinal
            } else {
                val detail = connectError.get()
                if (detail != null) {
                    signals.error(mapError(-1), detail + deathHint())
                } else {
                    // 建连线程还卡着：取消掉，避免它连上后对着已经结束的会话送数据。
                    asr.cancel()
                    val ws = lastTransport.get()
                    val head = if (started.get()) "语音服务未就绪（ASR_Started 未到）" else "语音服务连接超时"
                    signals.error(
                        RecognitionError.TIMED_OUT,
                        head + if (ws.isNullOrEmpty()) "" else " · $ws" + tailOf(asr),
                    )
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "capture failed", t)
            signals.error(RecognitionError.UNKNOWN, t.message)
        } finally {
            // 旧会话的收尾线程可能晚于新会话启动：只有自己还是当前世代时
            // 才能清字段，否则会把新会话的 AudioRecord/asr 置空。
            if (gen == generation) {
                audioRecord = null
                active = null
                recording.set(false)
            }
            runCatching { record?.release() }
        }
    }

    private fun cleanup(gen: Long = generation) {
        if (gen != generation) return
        // 句柄不在这里同步销毁：可能还有 SDK 回调在路上，交给 DoubaoAsr 延迟释放。
        active?.cancel()
        active?.releaseSoon(500)
        currentSignals = null
        active = null
        recording.set(false)
    }

    private fun describeStartError(code: Int, message: String?): String {
        if (!message.isNullOrBlank()) return message
        return if (code == -10) {
            "sdk install failed: ${DoubaoAsr.lastInstallError() ?: "unknown"}"
        } else {
            "createHandle=$code @${DoubaoAsr.currentStage()}"
        }
    }

    /** native 最后几行日志：失败文案里带上，用户截一张图就能定位。 */
    private fun tailOf(asr: DoubaoAsr): String {
        val tail = runCatching { asr.nativeTail() }.getOrDefault("")
        return if (tail.isBlank()) "" else "\n" + tail
    }

    /**
     * 上一次进程是不是死在 SDK 里。native 段崩溃来不及抛异常，
     * 只留下 breadcrumb；把它带进错误文案，用户截一张图就能定位。
     */
    private fun deathHint(): String {
        val last = DoubaoAsr.lastStageFromDisk(appContext)?.substringAfterLast('\n')
            ?.substringAfter(' ')?.trim().orEmpty()
        if (last.isEmpty() || last == "start.ready" || last.startsWith("start.fail")) return ""
        return " [上次中断于 $last]"
    }

    private fun mapError(code: Int): RecognitionError = when (code) {
        -10, -11 -> RecognitionError.UNKNOWN
        40100003, 40200001, 3003 -> RecognitionError.UNKNOWN
        else -> RecognitionError.TRANSCRIPTION_FAILED
    }

    private fun rmsDb(pcm: ByteArray): Float {
        var sum = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            sum += (s * s).toDouble()
            i += 2
        }
        val samples = pcm.size / 2
        if (samples == 0) return -120f
        val rms = sqrt(sum / samples)
        if (rms < 1.0) return -120f
        return (20.0 * log10(rms / 32767.0)).toFloat().coerceIn(-120f, 0f)
    }

    /**
     * 一次采集会话的事件出口：generation 过期或已经终态的事件全部丢掉。
     * 保证 manager 只会收到「当前这次」且最多一个 final / error。
     */
    private inner class Signals(
        val gen: Long,
        private val listener: SpeechRecognitionEngine.Listener,
    ) {
        val latch = CountDownLatch(1)
        private val terminal = AtomicBoolean(false)

        private fun current(): Boolean = gen == generation && !cancelled.get()

        fun ready() {
            if (current()) listener.onReadyForSpeech()
        }

        fun partial(text: String) {
            if (current()) listener.onPartial(text)
        }

        fun rms(db: Float) {
            if (current()) listener.onRmsDb(db)
        }

        fun final(text: String) {
            if (!terminal.compareAndSet(false, true)) return
            latch.countDown()
            if (current()) listener.onFinal(text)
        }

        fun error(error: RecognitionError, message: String?) {
            if (!terminal.compareAndSet(false, true)) return
            latch.countDown()
            if (current()) listener.onError(error, message)
        }
    }
}
