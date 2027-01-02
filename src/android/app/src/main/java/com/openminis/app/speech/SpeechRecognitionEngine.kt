package com.openminis.app.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Adapter for a single speech-to-text backend.
 * Chat uses [SystemSpeechRecognitionEngine] for one utterance at a time.
 */
interface SpeechRecognitionEngine {

    /** Stable identifier persisted to preferences (e.g. "system", "provider:openai-whisper"). */
    val id: String

    /** Human-readable name shown in a picker (localized externally). */
    val displayName: String

    /**
     * Best-effort availability. Implementations should perform *cheap* checks
     * only (package visibility, service presence). A `true` result does not
     * guarantee that [start] will succeed — handle errors via [Listener.onError]
     * and downgrade through [markDegraded] if necessary.
     */
    val isAvailable: Boolean

    /**
     * Whether this engine streams interim ("partial") results. Used by the UI
     * to decide if it should show a live transcription caret.
     */
    val supportsPartialResults: Boolean

    /**
     * Locales the engine can transcribe. Can be expensive to compute (involves
     * a broadcast on Android) — implementations should cache.
     */
    val supportedLocales: List<Locale>

    /**
     * Whether audio capture is ACTUALLY running right now, as opposed to what
     * the manager's state machine believes.
     *
     * [T-doubao-voice-state-leak] The two can disagree after a failed session:
     * the manager is left in RECORDING while no AudioRecord is open, and every
     * later long-press is rejected forever. Defaults to `true` so engines that
     * cannot tell (system / provider) keep the old behaviour; the manager only
     * uses a `false` value as proof that RECORDING is stale.
     */
    val isCapturing: Boolean get() = true

    /**
     * Begin recognition. The engine is responsible for audio capture and will
     * invoke [listener] callbacks until [stop] or a terminal error fires.
     * Callers must ensure RECORD_AUDIO permission is granted before calling.
     */
    fun start(locale: Locale, listener: Listener)

    /** Stop capture; a final result (or error) is still delivered via [Listener]. */
    fun stop()

    /** Abort capture; no further callbacks will fire. */
    fun cancel()

    /**
     * Optional: called by [SpeechRecognitionManager] when a prior [start] ended
     * in an unrecoverable error so the engine can remember it and report
     * `isAvailable = false`.
     *
     * Degradation is PER-ENGINE by design: `refreshAvailability()` is
     * `engines.any { it.isAvailable }`, so a poisoned system engine must not
     * mask a working provider engine.
     */
    fun markDegraded() {}

    /**
     * [T-android-voice-entry-always-available] Undo [markDegraded].
     *
     * Degradation used to be permanent for the process lifetime with no reset
     * path, so a single transient failure (mic held by another app, permission
     * not yet granted, a provider that was misconfigured and has since been
     * fixed) disabled the engine until the app was restarted. The user
     * explicitly re-entering voice mode or picking this engine is the signal
     * that conditions may have changed — give it another chance.
     */
    fun clearDegraded() {}

    /**
     * [T-voice-asr-failure-retry-prompt] Re-transcribe audio kept from an
     * earlier failed take ([Listener.onRetainedAudio]). No capture: the result
     * arrives through [listener] exactly like a live take's terminal callback,
     * and a second failure hands the audio back again.
     *
     * [wav] is mono PCM16 with a 44-byte header, at whatever rate the SAME
     * engine handed it back with (retries always go to the engine that
     * produced the audio). The default reports an
     * error so an engine that cannot replay audio still ends in a terminal
     * callback.
     */
    fun transcribeRetained(wav: ByteArray, locale: Locale, listener: Listener) {
        listener.onError(RecognitionError.UNKNOWN, "This recognizer cannot re-transcribe saved audio.")
    }

    interface Listener {
        /** Incremental interim result. Only fires if [supportsPartialResults]. */
        fun onPartial(text: String)

        /** Terminal — capture has finished cleanly. */
        fun onFinal(text: String)

        /** Terminal — capture failed. */
        fun onError(error: RecognitionError, message: String? = null)

        /** Audio level in dB for UI animation; safe to ignore. */
        fun onRmsDb(rms: Float) {}

        /** Fires when the engine starts actually listening (after warmup). */
        fun onReadyForSpeech() {}

        /** Capture ended automatically; still waiting for the final result. */
        fun onEndOfSpeech() {}

        /**
         * [T-voice-asr-failure-retry-prompt] Called immediately BEFORE a
         * terminal [onError] when the engine still holds the audio of the
         * utterance that failed to transcribe (mono PCM16 WAV; the header
         * carries the sample rate). The
         * caller keeps it and offers a retry instead of the speech being
         * dropped — long dictation is hard to repeat.
         */
        fun onRetainedAudio(wav: ByteArray) {}
    }
}

/** One live mic per process. Acquire and close on main, alongside the read-aloud queues. */
internal class MicLease private constructor(private val reason: String) : Closeable {
    companion object {
        private val current = AtomicReference<MicLease?>(null)
        val busyReason: String? get() = current.get()?.reason

        fun tryAcquireForChat() = tryAcquire("The chat voice input is using the microphone.")
        fun tryAcquireForCommand() = tryAcquire("Another android-speech command is using the microphone.")

        private fun tryAcquire(reason: String): MicLease? {
            val lease = MicLease(reason)
            if (!current.compareAndSet(null, lease)) return null
            // Close the queue gate BEFORE stopping any player: stopping can wake its worker.
            try {
                VoiceOutputState.suspendAllForCapture()
            } catch (t: Throwable) {
                lease.close()
                throw t
            }
            return lease
        }
    }

    override fun close() {
        // A late cleanup from a previous take must never resume a newer take’s audio.
        if (current.compareAndSet(this, null)) VoiceOutputState.resumeAllAfterCapture()
    }
}

/** Main-thread only. Each take gets its own listener, including after cancel/restart. */
internal class SystemSpeechRecognitionEngine(private val context: Context) : SpeechRecognitionEngine {
    override val id = "system"
    override val displayName = "System"
    override val supportsPartialResults = true
    override val supportedLocales get() = RecognizerLocales.BUILTIN_TAGS.map { Locale.forLanguageTag(it) }
    override val isAvailable get() = runCatching {
        SpeechRecognizer.isRecognitionAvailable(context)
    }.getOrDefault(false)
    private var current: Take? = null
    override val isCapturing get() = current?.finishing == false

    override fun start(locale: Locale, listener: SpeechRecognitionEngine.Listener) {
        cancel()
        if (!isAvailable) return listener.onError(RecognitionError.OEM_NO_SERVICE)
        val mic = try {
            MicLease.tryAcquireForChat()
        } catch (_: RuntimeException) {
            return listener.onError(RecognitionError.AUDIO_ERROR)
        } ?: return listener.onError(RecognitionError.MIC_IN_USE)
        try {
            val take = Take(SpeechRecognizer.createSpeechRecognizer(context), listener, mic)
            current = take
            take.service.setRecognitionListener(take)
            take.service.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, RecognizerLocales.recognizerTag(locale))
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            })
        } catch (e: Throwable) {
            // Creation can fail before a Take exists. Never cancel a newer, reentrant start.
            current?.takeIf { it.mic === mic }?.release(abort = true) ?: mic.close()
            if (e !is RuntimeException) throw e
            listener.onError(if (e is SecurityException) RecognitionError.PERMISSION_DENIED else RecognitionError.OEM_NO_SERVICE)
        }
    }

    override fun stop() {
        val take = current ?: return
        if (take.finishing) return
        take.onEndOfSpeech()
        try {
            take.service.stopListening()
        } catch (_: RuntimeException) {
            take.fail(RecognitionError.AUDIO_ERROR)
        }
    }

    override fun cancel() {
        current?.release(abort = true)
    }

    private inner class Take(
        val service: SpeechRecognizer,
        private val listener: SpeechRecognitionEngine.Listener,
        val mic: MicLease,
    ) : RecognitionListener {
        var finishing = false

        fun release(abort: Boolean = false) {
            // Invalidate first: even a synchronous error from cancel must be ignored.
            if (current !== this) return
            current = null
            if (abort) runCatching { service.cancel() }
            runCatching { service.destroy() }
            mic.close()
        }

        fun fail(error: RecognitionError, message: String? = null) {
            if (current !== this) return
            release(abort = true)
            listener.onError(error, message)
        }

        override fun onError(error: Int) =
            fail(RecognizerErrorCodes.classify(error), RecognizerErrorCodes.describe(error))

        private fun best(results: Bundle?): String? = results
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull { !it.isNullOrBlank() }

        override fun onResults(results: Bundle?) {
            if (current !== this) return
            val text = best(results) ?: return fail(RecognitionError.NO_MATCH)
            release()
            listener.onFinal(text)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (current === this) best(partialResults)?.let(listener::onPartial)
        }

        override fun onReadyForSpeech(params: Bundle?) {
            if (current === this && !finishing) listener.onReadyForSpeech()
        }

        override fun onEndOfSpeech() {
            if (current !== this || finishing) return
            // stopListening is asynchronous. Keep ownership until result, failure or watchdog cancel.
            finishing = true
            listener.onEndOfSpeech()
        }

        override fun onBeginningOfSpeech() = onReadyForSpeech(null)
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}

enum class RecognitionError {
    /** No speech detected / silence. Recoverable — the user can try again. */
    NO_MATCH,

    /**
     * [T-android-asr-silent-failure] Speech WAS detected (our VAD saw a
     * voiced segment) but the recognizer produced no text. Distinct from
     * [NO_MATCH] because the UI deliberately swallows NO_MATCH — it means
     * "you didn't say anything", which is exactly the wrong message when the
     * user spoke for 30 s and got nothing. This one must be shown.
     */
    TRANSCRIPTION_FAILED,

    /** Engine reported network failure (cloud recognizers). */
    NETWORK,

    /** RECORD_AUDIO denied at runtime. */
    PERMISSION_DENIED,

    /**
     * The host OS / ROM ships no recognition service. Permanent for the
     * current process; the UI should hide the mic button.
     */
    OEM_NO_SERVICE,

    /** System recognizer is busy (multi-process contention). Retry later. */
    RECOGNIZER_BUSY,

    /** Requested locale not supported by this engine. */
    LANGUAGE_UNSUPPORTED,

    /** Audio capture failed (mic hardware / HAL). */
    AUDIO_ERROR,

    /**
     * [T-voice-mic-preempted] Another app holds the microphone (a call, a
     * voice recorder). Transient, and not this engine's fault: it must not
     * mark the engine degraded. See [MicInUse].
     */
    MIC_IN_USE,

    /**
     * [T-voice-asr-failure-retry-prompt] The recognizer produced no text
     * before its (audio-length-scaled) watchdog fired. A failure — the audio
     * is kept and the user asked to retry — not a "no speech" result.
     */
    TIMED_OUT,

    /** Any other failure. */
    UNKNOWN,
}

/** What the manager is currently doing. Mirrors iOS SpeechRecognitionManager.State. */
enum class RecognitionState {
    /** Not listening. Default. */
    IDLE,

    /** Permission request / engine warmup in flight. */
    STARTING,

    /** Capturing audio and delivering partial/final results. */
    RECORDING,

    /**
     * Capture stopped locally; waiting for the engine to flush the final
     * result. Brief; transitions to [IDLE].
     */
    FINISHING,
}
