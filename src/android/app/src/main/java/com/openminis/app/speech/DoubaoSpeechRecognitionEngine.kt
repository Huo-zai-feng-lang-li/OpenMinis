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
 */
class DoubaoSpeechRecognitionEngine(private val appContext: Context) : SpeechRecognitionEngine {

    companion object {
        private const val TAG = "DoubaoASR"
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_BYTES = 640          // 20 ms
        private const val MAX_TAKE_SECONDS = 60
        private const val FINAL_WAIT_MS = 4_000L
    }

    override val id: String = "doubao"
    override val displayName: String = "豆包语音"

    override val supportsPartialResults: Boolean = true

    /** 豆包 ASR 目前只开中文；英文口令也走中文模型，能识别但会按中文标点断句。 */
    override val supportedLocales: List<Locale> = listOf(Locale.SIMPLIFIED_CHINESE)

    @Volatile private var degraded = false

    override val isAvailable: Boolean
        get() = !degraded && DoubaoAsr.isSupported()

    private val cancelled = AtomicBoolean(false)
    private val recording = AtomicBoolean(false)

    @Volatile private var worker: Thread? = null
    @Volatile private var active: DoubaoAsr? = null
    @Volatile private var activeListener: SpeechRecognitionEngine.Listener? = null
    @Volatile private var finalLatch: CountDownLatch? = null

    override fun start(locale: Locale, listener: SpeechRecognitionEngine.Listener) {
        if (recording.get()) return
        cancelled.set(false)
        recording.set(true)
        activeListener = listener
        finalLatch = CountDownLatch(1)

        worker = Thread({ runCapture(listener) }, "doubao-asr").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    override fun stop() {
        if (!recording.getAndSet(false)) return
        // 采集线程看到 recording=false 会退出循环并调 SDK 的 stop()（收尾）。
        // join/等待都在后台线程做：stopRecording() 是 UI 线程调的，不能在这里阻塞。
        Thread({
            runCatching { worker?.join(1_500) }
            val latch = finalLatch
            if (latch != null && !latch.await(FINAL_WAIT_MS, TimeUnit.MILLISECONDS)) {
                val l = activeListener
                val best = active?.bestText().orEmpty()
                if (best.isNotEmpty()) {
                    l?.onFinal(best)
                } else {
                    l?.onError(RecognitionError.TIMED_OUT, "no transcript before timeout")
                }
                cleanup()
            }
        }, "doubao-asr-stop").start()
    }

    override fun cancel() {
        cancelled.set(true)
        recording.set(false)
        active?.cancel()
        cleanup(notify = false)
    }

    override fun markDegraded() {
        degraded = true
    }

    override fun clearDegraded() {
        degraded = false
    }

    // ── 采集 ────────────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun runCapture(listener: SpeechRecognitionEngine.Listener) {
        var record: AudioRecord? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                listener.onError(RecognitionError.AUDIO_ERROR, "AudioRecord unavailable")
                cleanup()
                return
            }
            val bufSize = max(minBuf, FRAME_BYTES * 8)
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                listener.onError(RecognitionError.AUDIO_ERROR, "AudioRecord init failed")
                cleanup()
                return
            }

            val asr = DoubaoAsr(appContext)
            active = asr
            val rc = asr.start(object : DoubaoAsr.Listener {
                override fun onPartial(text: String) {
                    if (!cancelled.get()) listener.onPartial(text)
                }

                override fun onFinal(text: String) {
                    if (!cancelled.get()) listener.onFinal(text)
                    finalLatch?.countDown()
                }

                override fun onError(code: Int, message: String?) {
                    if (!cancelled.get()) {
                        listener.onError(mapError(code), message)
                    }
                    finalLatch?.countDown()
                }
            })
            if (rc != 0) {
                val detail = if (rc == -10) {
                    "sdk install failed: ${DoubaoAsr.lastInstallError() ?: "unknown"}"
                } else {
                    "createHandle=$rc @${DoubaoAsr.currentStage()}"
                }
                listener.onError(mapError(rc), detail + deathHint())
                cleanup()
                return
            }

            record.startRecording()
            listener.onReadyForSpeech()

            val frame = ByteArray(FRAME_BYTES)
            var carry = 0
            var totalBytes = 0L
            val maxBytes = MAX_TAKE_SECONDS * SAMPLE_RATE * 2L

            while (recording.get() && !cancelled.get()) {
                val n = record.read(frame, carry, FRAME_BYTES - carry)
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) {
                        listener.onError(RecognitionError.AUDIO_ERROR, "read=$n")
                        break
                    }
                    continue
                }
                carry += n
                if (carry < FRAME_BYTES) continue

                val pcm = frame.copyOf(FRAME_BYTES)
                carry = 0
                totalBytes += FRAME_BYTES
                listener.onRmsDb(rmsDb(pcm))
                val feedRc = asr.feed(pcm)
                if (feedRc != 0) {
                    // 上行断了就当场报错，别让用户对着「正在识别」等到超时。
                    // -3 只是「已经收尾」，属正常退出，不当错误。
                    if (feedRc != -3 && recording.get() && !cancelled.get()) {
                        listener.onError(mapError(feedRc), "feed=$feedRc")
                    }
                    break
                }
                if (totalBytes >= maxBytes) break
            }

            runCatching { record.stop() }
            recording.set(false)
            asr.stop()   // 触发收尾，最终结果走 onFinal
        } catch (t: Throwable) {
            Log.e(TAG, "capture failed", t)
            if (!cancelled.get()) {
                listener.onError(RecognitionError.UNKNOWN, t.message)
            }
            cleanup()
        } finally {
            runCatching { record?.release() }
        }
    }

    private fun cleanup(notify: Boolean = true) {
        // 句柄不在这里同步销毁：可能还有 SDK 回调在路上，交给 DoubaoAsr 延迟释放。
        active?.releaseSoon(500)
        activeListener = null
        active = null
        finalLatch = null
        if (notify) recording.set(false)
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
}
