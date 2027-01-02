package com.openminis.app.display

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import com.openminis.app.logging.AppLogger
import com.openminis.app.shizuku.IMinisShell
import com.openminis.app.shizuku.MinisShellClient
import java.io.ByteArrayOutputStream
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/*
 * Apache-2.0 attribution (Mika port):
 *
 * Frame pipeline, upright-frame geometry and the black-frame sampler in this
 * file are ported from wangzan101/Mika (Apache-2.0):
 *   - app/src/main/java/com/wangzan101/mika/cap/phone/display/AgentDisplay.kt
 *   - app/src/main/java/com/wangzan101/mika/cap/phone/display/DisplayFrameGeometry.kt
 *   - app/src/main/java/com/wangzan101/mika/cap/phone/display/DisplayFrame.kt
 *   - app/src/main/java/com/wangzan101/mika/cap/phone/display/FrameMath.kt (isBlack)
 *
 * Virtual-display flag handling, trusted-downgrade, post-create
 * windowing/IME configuration and the 4s keep-awake are ported from:
 *   - app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellService.kt
 *     (displayFlags, createDisplay's retryWithoutTrust catch branch,
 *      setFullscreenWindowingMode, setImePolicy, userActivity keep-awake)
 *   - app/src/main/java/com/wangzan101/mika/cap/phone/shell/DisplayAwake.kt
 *
 * Unlike Mika this runs in-process under the regular app uid instead of a
 * shell-uid helper: TRUSTED flag sets that the framework refuses are
 * downgraded once; if even the untrusted PUBLIC display is refused the
 * creation fails and reports CREATION_FAILED (the M1 Shizuku shell-host
 * route is the documented next step).
 *
 * The live-preview stream (`frames`, short side ≤360 px, ≤10 fps, black
 * frames publish null) is re-ported from Mika `AgentDisplay._frames` /
 * `previewWidth` (Apache-2.0) for the in-app capsule overlay.
 */

/**
 * Live-preview short side, ported from Mika `AgentDisplay.PREVIEW_SHORT_SIDE`.
 * File-level so both owners ([MinisAgentDisplay] and [MinisShellAgentDisplay])
 * share the constant.
 */
private const val PREVIEW_SHORT_SIDE = 360

/**
 * Two consecutive 16×16 luminance signatures within this mean absolute
 * difference (0-255 scale) count as "settled". 4 ignores PNG/AA noise and
 * a blinking caret while still rejecting a splash→content transition.
 */
private const val SETTLED_MAX_MEAN_DIFF = 4

/**
 * AOSP `Display.DEFAULT_DISPLAY_GROUP`. Displays in the phone's own group
 * sleep and lock with the main screen, so an agent display must never be in
 * it.
 */
internal const val DEFAULT_DISPLAY_GROUP = -1

/** Sentinel: the ROM would not tell us the group (hidden-API reflection). */
internal const val DISPLAY_GROUP_UNREADABLE = Int.MIN_VALUE

/** One producer reference, plus one per successful [tryRetain]. Never revive a stale sample. */
class SharedVdFrame internal constructor(val bitmap: Bitmap) {
    private var owners = 1

    @Synchronized
    fun tryRetain(): SharedVdFrame? {
        if (owners == 0) return null
        owners++
        return this
    }

    @Synchronized
    fun release() {
        check(owners > 0) { "Preview frame already released" }
        if (--owners == 0) bitmap.recycle()
    }
}

/** Always called under frameLock, including black frames and shutdown. */
private fun MutableStateFlow<SharedVdFrame?>.replacePreview(bitmap: Bitmap?) {
    val previous = value
    value = bitmap?.let(::SharedVdFrame)
    previous?.release()
}

/**
 * What the app sees from an agent virtual display, no matter who owns it:
 * the P0 in-process owner ([MinisAgentDisplay], uid = app) or the M1 Shizuku
 * shell host ([MinisShellAgentDisplay], uid 2000). `android-vd-cli` talks
 * to this shape, so the CREATION_FAILED fallback below is transparent to
 * the CLI surface.
 */
interface AgentDisplayApi : AutoCloseable {
    val displayId: Int
    val name: String
    val bufferWidth: Int
    val bufferHeight: Int
    val dpi: Int
    /** Flags the display was created with (the REQUESTED set, for shell-owned displays that may have downgraded). */
    val flags: Int
    /**
     * Whether the display is ACTUALLY trusted (DisplayInfo.FLAG_TRUSTED),
     * not whether the trusted flags were requested. A shell-host downgrade
     * keeps its own display group but loses TRUSTED; reporting the request
     * as the fact would hide that.
     */
    val trusted: Boolean
    /**
     * DisplayInfo.displayGroupId. A private group is > 0; [DEFAULT_DISPLAY_GROUP]
     * (-1) means it is shared with the main screen (would sleep/lock with it).
     * [DISPLAY_GROUP_UNREADABLE] when the ROM hides the field.
     */
    val displayGroupId: Int
    /** Display.STATE_* (ON/OFF/DOZE/…). */
    val displayState: Int
    /** Two consecutive frames are similar and non-black; false on the first frame. */
    val settled: Boolean
    val createdWallMs: Long
    /** Logical size at the current rotation. */
    val width: Int
    val height: Int
    val hasFrameNow: Boolean
    /** Borrowed preview (short side ≤360px, null on black). Retain before pixel access; release after use. */
    val frames: StateFlow<SharedVdFrame?>
    /**
     * Full-frame PNG of the FRESHEST frame. [vd-png-freshness] fresh-first
     * contract: a frame is acquired on the spot when the reader's queue
     * has one, so a screen the app has left reports BLACK immediately —
     * only an empty queue falls back to the retained last frame.
     */
    fun latestFramePng(): ByteArray?
    fun latestFrameBitmap(): Bitmap?
    fun lastFrameAt(): Long?
    fun isLastFrameBlack(): Boolean?
    /** Release the display and its frame pipeline. Idempotent. */
    fun release()
    override fun close()
}

/** Outcome of [MinisAgentDisplayManager.create]. */
sealed class VdCreateResult {
    data class Ok(val display: AgentDisplayApi) : VdCreateResult()
    data class Failed(val code: String, val message: String) : VdCreateResult()
}

/**
 * One in-process virtual display: a `DisplayManager.createVirtualDisplay`
 * whose surface is an [ImageReader] owned by this object, so every frame the
 * display composites lands in-process and can be exported as PNG without any
 * screenshot permission.
 *
 * Frames are processed on a dedicated [HandlerThread] at ≤10 fps (a frame
 * arriving within 100ms of the last processed one is deferred until the
 * interval; [ImageReader.acquireLatestImage] drops the stale ones in between).
 */
class MinisAgentDisplay internal constructor(
    private val context: Context,
    private val displayManager: DisplayManager,
    private val virtualDisplay: VirtualDisplay,
    private val reader: ImageReader,
    private val thread: HandlerThread,
    override val name: String,
    override val bufferWidth: Int,
    override val bufferHeight: Int,
    override val dpi: Int,
    override val flags: Int,
    private val createdTrusted: Boolean,
) : AgentDisplayApi {

    override val displayId: Int = virtualDisplay.display.displayId
    override val trusted: Boolean get() = VdDisplayInfo.isTrusted(displayManager, displayId) ?: createdTrusted
    override val displayGroupId: Int get() = VdDisplayInfo.groupOf(displayId)
    override val displayState: Int get() = VdDisplayInfo.stateOf(displayManager, displayId)
    override val createdWallMs: Long = System.currentTimeMillis()

    private val handler = Handler(thread.looper)

    // The ImageReader is always the physical buffer size from creation time;
    // the app's logical coordinates rotate with the virtual display.
    private val geometry: VdFrameGeometry
        get() = VdFrameGeometry(
            bufferWidth, bufferHeight,
            runCatching { displayManager.getDisplay(displayId)?.rotation }.getOrNull() ?: Surface.ROTATION_0,
        )

    /** Logical width of the current orientation (buffer size swapped on 90/270). */
    override val width: Int get() = geometry.width
    /** Logical height of the current orientation. */
    override val height: Int get() = geometry.height

    private val frameLock = Any()
    private var fullFrame: Bitmap? = null // stride-padded full frame, width = rowStride / pixelStride
    private var hasFrame = false
    private var frameGeometry = VdFrameGeometry(bufferWidth, bufferHeight, Surface.ROTATION_0)
    private var lastProcessedAt = 0L
    private var pending = false
    /** Monotonic-clock nanoseconds of the virtual display producer; published under [frameLock]. */
    private var frameTimestampNanos = 0L
    /** 16×16 luminance signature of the previous frame, for [settled]. */
    private var lastSignature: IntArray? = null
    private var settledNow = false
    @Volatile
    private var released = false

    /**
     * Live preview stream, re-ported from Mika `AgentDisplay.frames`
     * (Apache-2.0): a StateFlow of upright frames scaled to short side
     * ≤ [PREVIEW_SHORT_SIDE] px, refreshed at most as fast as the frame
     * pipeline runs (≤10 fps). Black frames are published as null
     * (black-frame guard: secure capture paths and GPU failures yield
     * near-black frames; showing them is pure noise — consumers fall
     * back to their placeholder instead).
     */
    private val _frames = MutableStateFlow<SharedVdFrame?>(null)
    override val frames: StateFlow<SharedVdFrame?> = _frames.asStateFlow()

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val process = Runnable {
        pending = false
        lastProcessedAt = SystemClock.uptimeMillis()
        processLatest()
    }

    init {
        reader.setOnImageAvailableListener({ schedule() }, handler)
        // Frames may have been queued while the display was still being created;
        // drain them once the pipeline has a valid display id.
        handler.post { schedule() }
    }

    private fun schedule() {
        if (pending || released) return
        pending = true
        val wait = lastProcessedAt + FRAME_INTERVAL_MS - SystemClock.uptimeMillis()
        if (wait > 0) handler.postDelayed(process, wait) else handler.post(process)
    }

    private fun processLatest() {
        if (released) return
        val image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            // No fresh frame: keep the existing null/freshness protection, log the failure,
            // do not pass a stale frame off as a new one.
            AppLogger.warning(TAG, "acquireLatestImage failed: ${t.javaClass.simpleName}")
            null
        } ?: return
        try {
            val plane = image.planes[0]
            val strideWidth = plane.rowStride / plane.pixelStride
            val capturedGeometry = geometry
            synchronized(frameLock) {
                if (released) return
                var bmp = fullFrame
                if (bmp == null || bmp.width != strideWidth) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(strideWidth, bufferHeight, Bitmap.Config.ARGB_8888)
                    fullFrame = bmp
                }
                bmp!!.copyPixelsFromBuffer(plane.buffer.rewind())
                hasFrame = true
                // Rate-limiting or thread scheduling delays the consumer; the frame's moment
                // must be the producer's timestamp, not the copy's.
                frameTimestampNanos = image.timestamp
                frameGeometry = capturedGeometry
                val black = updateFrameInsight(bmp!!)
                // Publish the preview copy (Mika `AgentDisplay.frames`): upright frame with the
                // short side ≤ PREVIEW_SHORT_SIDE. Black frames (black-frame guard) publish
                // null — showing them would be pure noise; consumers fall back to their
                // placeholder.
                _frames.replacePreview(if (black) null else vdUprightFrame(
                    bmp, capturedGeometry, capturedGeometry.previewWidth(PREVIEW_SHORT_SIDE), paint,
                ))
            }
        } finally {
            image.close()
        }
    }

    /**
     * Full-frame PNG of the FRESHEST frame. [vd-png-freshness]
     * Fresh-frame-first contract: `acquireLatestImage()` is called ON THE
     * SPOT under [frameLock] — when the producer (SurfaceFlinger) has a
     * frame in the reader's queue, THAT frame is encoded, not the retained
     * copy. This is what makes an off-screen app show as BLACK immediately:
     * while the screen is empty the compositor keeps producing fresh black
     * frames, so the PNG reflects the current (black) screen instead of
     * replaying the last non-black frame forever — the stale-splash
     * symptom (the frame pipeline was fine, the screen just went black).
     * Only when acquire returns null (queue empty — nothing has been
     * produced yet, or the reader is shutting down) do we fall back to
     * the retained last frame.
     *
     * The acquire lives inside the lock (the frame thread's
     * [processLatest] copies under [frameLock] too) and the image is
     * closed right here — the reader hands out distinct Image objects per
     * acquirer, so there is no double-close with [processLatest]'s own
     * acquire. The preview stream ([frames]) is left to the frame
     * thread's ≤10fps cadence; this path updates the retained full-frame
     * state only.
     */
    override fun latestFramePng(): ByteArray? {
        // Read the geometry OUTSIDE the lock, exactly like processLatest:
        // the getter is a DisplayManager binder call, not worth holding
        // [frameLock] across.
        val capturedGeometry = geometry
        val crop = synchronized(frameLock) {
            val fresh = try {
                reader.acquireLatestImage()
            } catch (t: Throwable) {
                // Closed reader (release in flight) or a flaky acquire:
                // fall through to the retained frame below.
                AppLogger.warning(TAG, "latestFramePng: acquireLatestImage failed: ${t.javaClass.simpleName}")
                null
            }
            if (fresh != null) {
                try {
                    // Same buffer setup as processLatest: stride-padded
                    // full frame (width = rowStride / pixelStride), then
                    // the shared crop/upright logic.
                    val plane = fresh.planes[0]
                    val strideWidth = plane.rowStride / plane.pixelStride
                    var bmp = fullFrame
                    if (bmp == null || bmp.width != strideWidth) {
                        bmp?.recycle()
                        bmp = Bitmap.createBitmap(strideWidth, bufferHeight, Bitmap.Config.ARGB_8888)
                        fullFrame = bmp
                    }
                    bmp!!.copyPixelsFromBuffer(plane.buffer.rewind())
                    hasFrame = true
                    // The frame's moment is the producer's timestamp, and
                    // lastFrameAt()/the idle sweep see a genuinely fresh
                    // frame — this display's pipeline is alive.
                    frameTimestampNanos = fresh.timestamp
                    frameGeometry = capturedGeometry
                    updateFrameInsight(bmp!!)
                    vdUprightFrame(bmp, capturedGeometry, paint = paint)
                } finally {
                    fresh.close()
                }
            } else {
                // Queue empty: fall back to the retained last frame.
                val bmp = fullFrame
                if (!hasFrame || bmp == null) null else vdUprightFrame(bmp, frameGeometry, paint = paint)
            }
        } ?: return null
        return try {
            ByteArrayOutputStream().also { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            crop.recycle()
        }
    }

    /** Upright (rotated) copy of the latest frame at original resolution; caller recycles. */
    override fun latestFrameBitmap(): Bitmap? = synchronized(frameLock) {
        val bmp = fullFrame
        if (!hasFrame || bmp == null) null else vdUprightFrame(bmp, frameGeometry, paint = paint)
    }

    /** Producer timestamp (monotonic ns) of the latest published frame, or null. */
    override fun lastFrameAt(): Long? = synchronized(frameLock) {
        frameTimestampNanos.takeIf { !released && it > 0 }
    }

    override val hasFrameNow: Boolean get() = synchronized(frameLock) { hasFrame && !released }

    override val settled: Boolean get() = synchronized(frameLock) { settledNow && !released }

    /**
     * Black-frame guard (ported from Mika `FrameMath.isBlack`): sample a
     * 24×24 grid over the frame; ≥99.5% of the samples with all RGB channels
     * ≤ 8 means "no real content" (secure-window capture path, GPU failure,
     * or a display group that fell asleep).
     */
    override fun isLastFrameBlack(): Boolean? = synchronized(frameLock) {
        val bmp = fullFrame
        if (!hasFrame || bmp == null) null else VdFrameMath.isBlack(bmp, bufferWidth)
    }

    /**
     * Update the black/settled insight for the stride-padded [bmp].
     * Content width is [bufferWidth], not `bmp.width`: the right edge of a
     * row-stride-padded buffer is padding, and sampling it can turn a pure
     * black frame into a false "not black" when the padding is not black.
     */
    private fun updateFrameInsight(bmp: Bitmap): Boolean {
        val black = VdFrameMath.isBlack(bmp, bufferWidth)
        val sig = VdFrameMath.signature(bmp, bufferWidth)
        val prev = lastSignature
        settledNow = !black && prev != null &&
            VdFrameMath.meanAbsDiff(prev, sig) <= SETTLED_MAX_MEAN_DIFF
        lastSignature = sig
        return black
    }

    /**
     * Post-create configuration, ported from Mika `ShellService`:
     *  - fullscreen windowing mode (some ROMs default new virtual displays to
     *    freeform, shrinking apps to small windows and skewing a11y coords);
     *  - IME policy LOCAL so keyboards open on this display, not the user's.
     * All best-effort: failures are logged, never fatal (Mika semantics).
     */
    fun setupDisplayConfiguration() {
        setFullscreenWindowingMode()
        setImePolicyLocal()
    }

    private fun windowManagerService(): Any? = runCatching {
        // Hidden framework bridge; may be refused by the hidden-API
        // enforcement list on some ROMs — that just disables both tweaks.
        Class.forName("android.view.WindowManagerGlobal")
            .getMethod("getWindowManagerService").invoke(null)!!
    }.onFailure {
        AppLogger.warning(TAG, "WindowManagerGlobal unavailable, skipping display tweaks: ${it.message}")
    }.getOrNull()

    private fun setFullscreenWindowingMode() = runCatching {
        val wm = windowManagerService() ?: error("no window manager service")
        // WindowConfiguration.WINDOWING_MODE_FULLSCREEN == 1 (hidden constant)
        wm.javaClass.getMethod("setWindowingMode", Int::class.java, Int::class.java)
            .invoke(wm, displayId, 1)
    }.onFailure {
        AppLogger.warning(TAG, "setWindowingMode($displayId) failed; apps may open in freeform: ${it.message}")
    }.isSuccess

    private fun setImePolicyLocal() = runCatching {
        val wm = windowManagerService() ?: error("no window manager service")
        // IME_POLICY_LOCAL == 0: the IME opens on this display.
        wm.javaClass.getMethod("setDisplayImePolicy", Int::class.java, Int::class.java)
            .invoke(wm, displayId, 0)
    }.onFailure {
        AppLogger.warning(TAG, "setDisplayImePolicy($displayId) failed: ${it.message}")
    }.isSuccess

    /** Release the display, its reader and the frame thread. Idempotent. */
    override fun release() {
        synchronized(frameLock) {
            if (released) return
            released = true
            _frames.replacePreview(null)
        }
        handler.removeCallbacksAndMessages(null)
        // Finish on the frame thread to avoid racing a frame in flight.
        handler.post {
            runCatching { reader.close() }
            synchronized(frameLock) {
                fullFrame?.recycle()
                fullFrame = null
                hasFrame = false
            }
        }
        thread.quitSafely()
        runCatching { virtualDisplay.release() }
            .onFailure { AppLogger.warning(TAG, "virtualDisplay.release($displayId) failed: ${it.message}") }
    }

    override fun close() = release()

    private companion object {
        const val TAG = "MinisAgentDisplay"
        const val FRAME_INTERVAL_MS = 100L
        /** Live-preview short side, ported from Mika `AgentDisplay.PREVIEW_SHORT_SIDE`. */
        const val PREVIEW_SHORT_SIDE = 360
    }
}

/**
 * M1 — a virtual display whose *owner* is the Shizuku shell host (uid 2000),
 * reached through [MinisShellClient], while the app process still owns the
 * [ImageReader] the host was handed. The frame pipeline is identical to
 * [MinisAgentDisplay] (≤10fps, stride handling, upright rotation, black-frame
 * guard); only the creation/release of the [VirtualDisplay] moves to the
 * privileged helper. This is what [MinisAgentDisplayManager.shellFallback]
 * returns when in-process creation is refused.
 *
 * Unlike [MinisAgentDisplay] the local process does NOT hold a
 * [VirtualDisplay] handle (it never called `createVirtualDisplay`), so there
 * is no local `virtualDisplay.release()`; `release()` tells the host to free
 * its side and shuts down the app-side reader/thread.
 */
class MinisShellAgentDisplay internal constructor(
    private val context: Context,
    private val reader: ImageReader,
    override val displayId: Int,
    override val name: String,
    override val bufferWidth: Int,
    override val bufferHeight: Int,
    override val dpi: Int,
    internal val host: IMinisShell,
    /** Group the shell host read for this display; see [DISPLAY_GROUP_UNREADABLE]. */
    private val authoritativeGroup: Int = DISPLAY_GROUP_UNREADABLE,
) : AgentDisplayApi {

    override val flags: Int = VdFlags.displayFlags(Build.VERSION.SDK_INT, trusted = true)
    /**
     * The host may downgrade a requested TRUSTED display (and the app cannot
     * see that from the AIDL return, which is only the displayId). Read the
     * FACT from the system's DisplayInfo instead of echoing the request.
     */
    override val trusted: Boolean
        get() = VdDisplayInfo.isTrusted(displayManager, displayId) ?: false
    // Read by the shell host (shell uid), where the hidden field is visible.
    // Falling back to our own reflection would resurrect the B3 sentinel
    // collision: -1 (default group) vs "unreadable".
    override val displayGroupId: Int
        get() = authoritativeGroup.takeUnless { it == DISPLAY_GROUP_UNREADABLE }
            ?: VdDisplayInfo.groupOf(displayId)
    override val displayState: Int get() = VdDisplayInfo.stateOf(displayManager, displayId)
    override val createdWallMs: Long = System.currentTimeMillis()

    private val displayManager: DisplayManager? =
        context.getSystemService(DisplayManager::class.java) as? DisplayManager

    private val thread = HandlerThread(name).apply { start() }
    private val handler = Handler(thread.looper)

    // Same fixed physical buffer; logical size rotates with the display.
    // The display is owned by the shell host, so rotation is read from the
    // app-visible Display object (not a local VirtualDisplay handle).
    private val geometry: VdFrameGeometry
        get() = VdFrameGeometry(
            bufferWidth, bufferHeight,
            runCatching {
                (context.getSystemService(DisplayManager::class.java) as? DisplayManager)
                    ?.getDisplay(displayId)?.rotation
            }.getOrNull() ?: Surface.ROTATION_0,
        )

    override val width: Int get() = geometry.width
    override val height: Int get() = geometry.height

    private val frameLock = Any()
    private var fullFrame: Bitmap? = null
    private var hasFrame = false
    private var frameGeometry = VdFrameGeometry(bufferWidth, bufferHeight, Surface.ROTATION_0)
    private var lastProcessedAt = 0L
    private var pending = false
    private var frameTimestampNanos = 0L
    private var lastSignature: IntArray? = null
    private var settledNow = false
    @Volatile
    private var released = false

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val _frames = MutableStateFlow<SharedVdFrame?>(null)
    override val frames: StateFlow<SharedVdFrame?> = _frames.asStateFlow()

    private val process = Runnable {
        pending = false
        lastProcessedAt = SystemClock.uptimeMillis()
        processLatest()
    }

    init {
        reader.setOnImageAvailableListener({ schedule() }, handler)
        handler.post { schedule() }
    }

    private fun schedule() {
        if (pending || released) return
        pending = true
        val wait = lastProcessedAt + FRAME_INTERVAL_MS - SystemClock.uptimeMillis()
        if (wait > 0) handler.postDelayed(process, wait) else handler.post(process)
    }

    private fun processLatest() {
        if (released) return
        val image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            AppLogger.warning(SHELL_TAG, "acquireLatestImage failed: ${t.javaClass.simpleName}")
            null
        } ?: return
        try {
            val plane = image.planes[0]
            val strideWidth = plane.rowStride / plane.pixelStride
            val capturedGeometry = geometry
            synchronized(frameLock) {
                if (released) return
                var bmp = fullFrame
                if (bmp == null || bmp.width != strideWidth) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(strideWidth, bufferHeight, Bitmap.Config.ARGB_8888)
                    fullFrame = bmp
                }
                bmp!!.copyPixelsFromBuffer(plane.buffer.rewind())
                hasFrame = true
                frameTimestampNanos = image.timestamp
                frameGeometry = capturedGeometry
                val black = updateFrameInsight(bmp!!)
                // Black-frame guard mirrors P0: near-black frames publish null.
                _frames.replacePreview(if (black) null else vdUprightFrame(
                    bmp, capturedGeometry, capturedGeometry.previewWidth(PREVIEW_SHORT_SIDE), paint,
                ))
            }
        } finally {
            image.close()
        }
    }

    /**
     * Full-frame PNG of the FRESHEST frame. [vd-png-freshness]
     * Fresh-frame-first contract (M1 twin of [MinisAgentDisplay]):
     * `acquireLatestImage()` ON THE SPOT under [frameLock] — when the
     * producer has a frame queued, THAT frame is encoded, not the
     * retained copy, so an off-screen app shows as BLACK immediately
     * instead of the stale-splash replay. acquire null → fall back to
     * the retained last frame. The acquire + close happen inside the
     * lock and close the image we acquired (no double-close with
     * [processLatest], the reader hands out distinct Images per
     * acquirer).
     */
    override fun latestFramePng(): ByteArray? {
        val capturedGeometry = geometry // outside the lock, like processLatest
        val crop = synchronized(frameLock) {
            val fresh = try {
                reader.acquireLatestImage()
            } catch (t: Throwable) {
                AppLogger.warning(SHELL_TAG, "latestFramePng: acquireLatestImage failed: ${t.javaClass.simpleName}")
                null
            }
            if (fresh != null) {
                try {
                    val plane = fresh.planes[0]
                    val strideWidth = plane.rowStride / plane.pixelStride
                    var bmp = fullFrame
                    if (bmp == null || bmp.width != strideWidth) {
                        bmp?.recycle()
                        bmp = Bitmap.createBitmap(strideWidth, bufferHeight, Bitmap.Config.ARGB_8888)
                        fullFrame = bmp
                    }
                    bmp!!.copyPixelsFromBuffer(plane.buffer.rewind())
                    hasFrame = true
                    frameTimestampNanos = fresh.timestamp
                    frameGeometry = capturedGeometry
                    updateFrameInsight(bmp!!)
                    vdUprightFrame(bmp, capturedGeometry, paint = paint)
                } finally {
                    fresh.close()
                }
            } else {
                // Queue empty: fall back to the retained last frame.
                val bmp = fullFrame
                if (!hasFrame || bmp == null) null else vdUprightFrame(bmp, frameGeometry, paint = paint)
            }
        } ?: return null
        return try {
            ByteArrayOutputStream().also { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            crop.recycle()
        }
    }

    override fun latestFrameBitmap(): Bitmap? = synchronized(frameLock) {
        val bmp = fullFrame
        if (!hasFrame || bmp == null) null else vdUprightFrame(bmp, frameGeometry, paint = paint)
    }

    override fun lastFrameAt(): Long? = synchronized(frameLock) {
        frameTimestampNanos.takeIf { !released && it > 0 }
    }

    override val hasFrameNow: Boolean get() = synchronized(frameLock) { hasFrame && !released }

    override val settled: Boolean get() = synchronized(frameLock) { settledNow && !released }

    override fun isLastFrameBlack(): Boolean? = synchronized(frameLock) {
        val bmp = fullFrame
        if (!hasFrame || bmp == null) null else VdFrameMath.isBlack(bmp, bufferWidth)
    }

    private fun updateFrameInsight(bmp: Bitmap): Boolean {
        val black = VdFrameMath.isBlack(bmp, bufferWidth)
        val sig = VdFrameMath.signature(bmp, bufferWidth)
        val prev = lastSignature
        settledNow = !black && prev != null &&
            VdFrameMath.meanAbsDiff(prev, sig) <= SETTLED_MAX_MEAN_DIFF
        lastSignature = sig
        return black
    }

    /**
     * Release the app-side pipeline and ask the shell host to free its
     * display. Idempotent. (Keep-awake for this display runs inside the host
     * process — see [MinisAgentDisplayManager.shellFallback].)
     */
    override fun release() {
        if (releaseLocal()) MinisShellClient.releaseDisplay(host, displayId)
    }

    /** A disconnected host needs no IPC, but the app still owns the whole frame pipeline. */
    internal fun releaseLocal(): Boolean {
        synchronized(frameLock) {
            if (released) return false
            released = true
            _frames.replacePreview(null)
        }
        handler.removeCallbacksAndMessages(null)
        handler.post {
            runCatching { reader.close() }
            synchronized(frameLock) {
                fullFrame?.recycle()
                fullFrame = null
                hasFrame = false
            }
        }
        thread.quitSafely()
        AppLogger.info(SHELL_TAG, "released shell-owned display $displayId")
        return true
    }

    override fun close() = release()

    private companion object {
        const val SHELL_TAG = "MinisShellAgentDisplay"
        const val FRAME_INTERVAL_MS = 100L
    }
}

/**
 * Black-frame guard (ported from Mika `FrameMath.isBlack`, Apache-2.0):
 * sample a 24×24 grid over the frame; ≥99.5% of the samples with all RGB
 * channels ≤ [BLACK_LEVEL] means "no real content".
 *
 * [contentWidth] exists because ImageReader buffers are row-stride padded:
 * `Bitmap.width` may be larger than the display's pixel width, and the
 * padding columns must not be sampled (a pure-black frame with white padding
 * used to read as "not black").
 */
internal object VdFrameMath {
    const val BLACK_SAMPLES = 24
    const val BLACK_LEVEL = 8
    const val SIGNATURE_SIDE = 16

    fun isBlack(bmp: Bitmap, contentWidth: Int = bmp.width): Boolean =
        isBlack(bmp.width, bmp.height, contentWidth) { x, y -> bmp.getPixel(x, y) }

    fun isBlack(
        width: Int,
        height: Int,
        contentWidth: Int = width,
        pixel: (Int, Int) -> Int,
    ): Boolean {
        if (width <= 1 || height <= 1 || contentWidth <= 1) return false
        val w = contentWidth.coerceAtMost(width)
        var dark = 0
        val total = BLACK_SAMPLES * BLACK_SAMPLES
        for (gy in 0 until BLACK_SAMPLES) for (gx in 0 until BLACK_SAMPLES) {
            val p = pixel(gx * (w - 1) / (BLACK_SAMPLES - 1), gy * (height - 1) / (BLACK_SAMPLES - 1))
            if ((p shr 16 and 0xff) <= BLACK_LEVEL &&
                (p shr 8 and 0xff) <= BLACK_LEVEL &&
                (p and 0xff) <= BLACK_LEVEL
            ) dark++
        }
        return dark * 1000 >= total * 995
    }

    /** 16×16 luminance signature (0-255), ignoring stride padding. */
    fun signature(bmp: Bitmap, contentWidth: Int = bmp.width): IntArray =
        signature(bmp.width, bmp.height, contentWidth) { x, y -> bmp.getPixel(x, y) }

    fun signature(
        width: Int,
        height: Int,
        contentWidth: Int = width,
        pixel: (Int, Int) -> Int,
    ): IntArray {
        val w = contentWidth.coerceIn(1, width)
        val out = IntArray(SIGNATURE_SIDE * SIGNATURE_SIDE)
        for (gy in 0 until SIGNATURE_SIDE) for (gx in 0 until SIGNATURE_SIDE) {
            val p = pixel(gx * (w - 1) / (SIGNATURE_SIDE - 1), gy * (height - 1) / (SIGNATURE_SIDE - 1))
            out[gy * SIGNATURE_SIDE + gx] =
                (((p shr 16 and 0xff) * 299 + (p shr 8 and 0xff) * 587 + (p and 0xff) * 114) / 1000)
        }
        return out
    }

    /** Mean absolute difference between two signatures, 0-255. */
    fun meanAbsDiff(a: IntArray, b: IntArray): Int {
        if (a.isEmpty() || a.size != b.size) return 255
        var sum = 0L
        for (i in a.indices) sum += kotlin.math.abs(a[i] - b[i])
        return (sum / a.size).toInt()
    }
}

/**
 * Read-only, best-effort view of the system's display facts. Kept in one
 * place so both owners report the same thing: the REQUESTED flags are not
 * the truth after a trusted downgrade.
 */
internal object VdDisplayInfo {
    /** DisplayInfo.FLAG_TRUSTED (the public Display.getFlags() bit); null when the display is gone. */
    fun isTrusted(dm: DisplayManager?, displayId: Int): Boolean? {
        val d = runCatching { dm?.getDisplay(displayId) }.getOrNull() ?: return null
        return (d.flags and VdFlags.DISPLAY_FLAG_TRUSTED) != 0
    }

    /**
     * DisplayInfo.displayGroupId (hidden field). Null when the field cannot
     * be read. -1 is NOT "unreadable" — AOSP's DEFAULT_DISPLAY_GROUP is -1,
     * so collapsing both into -1 made every private display look shared.
     */
    fun groupOfOrNull(displayId: Int): Int? = runCatching {
        val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
            .getMethod("getInstance").invoke(null)!!
        val info = global.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType!!)
            .invoke(global, displayId)!!
        info.javaClass.getField("displayGroupId").getInt(info)
    }.getOrNull()

    /** Legacy callers that only need "shared vs not"; see [groupOfOrNull]. */
    fun groupOf(displayId: Int): Int = groupOfOrNull(displayId) ?: DISPLAY_GROUP_UNREADABLE

    fun stateOf(dm: DisplayManager?, displayId: Int): Int =
        runCatching { dm?.getDisplay(displayId)?.state }.getOrNull() ?: Display.STATE_UNKNOWN
}

/**
 * Process-wide registry of the in-process virtual displays. Follows the app's
 * existing singleton-holder pattern (cf. `MinisAccessibilityService._instance`):
 * a single object managing all live displays for the lifetime of the process.
 */
object MinisAgentDisplayManager {

    private const val TAG = "VdDisplay"
    private const val NAME_PREFIX = "minis-vd"

    // MINOR ⑨: surface bounds, enforced before any framebuffer allocation.
    private const val MIN_SIDE_PX = 320
    private const val MAX_SIDE_PX = 4096
    private const val MAX_PIXELS = 8_294_400L // 3840x2160
    private const val MIN_DPI = 120
    private const val MAX_DPI = 640

    /**
     * AOSP guards OWN_DISPLAY_GROUP with this permission (see
     * DisplayManagerService.createVirtualDisplayInternal), so its absence
     * means an in-process display cannot get a private display group.
     */
    private const val PERM_ADD_TRUSTED_DISPLAY = "android.permission.ADD_TRUSTED_DISPLAY"

    private val lock = Any()
    private val active = LinkedHashMap<Int, AgentDisplayApi>()
    /**
     * Session binding (displayId → owning chat session id): every display in
     * [active] — in-process `MinisAgentDisplay` AND the Shizuku shell-host
     * `MinisShellAgentDisplay`, which share this map — is recorded with the
     * session that created it (a null owner is stored as "", i.e. "no
     * owner").
     *
     * A session switch only changes which display the capsule follows;
     * other sessions keep their displays and frame pipelines alive.
     * The map is a thread-safe [java.util.concurrent.ConcurrentHashMap]
     * because the offload handler and the UI may read it without holding
     * [lock]; every mutation still happens under [lock].
     */
    val ownerSessions: MutableMap<Int, String> =
        java.util.concurrent.ConcurrentHashMap()
    private val awake = VdAwake(::pokeDisplay)
    private var userActivity: Pair<Any, Method>? = null
    private var userActivityResolved = false

    /**
     * Create a virtual display. [width]/[height]/[dpi] default to the main
     * display's physical size/density (Mika creates agent displays 1:1 with
     * the main screen).
     *
     * [ownerSession] — session binding: the chat session id that owns this
     * display, recorded in [ownerSessions] (null = unowned, stored as "").
     * The capsule follows the active owner via [setCurrentSession].
     *
     * Creation never accepts a display in the default group. A plain app
     * uid cannot hold ADD_TRUSTED_DISPLAY (which gates OWN_DISPLAY_GROUP),
     * so the in-process branch is skipped unless the build is privileged;
     * otherwise the display is owned by the Shizuku shell host (uid 2000).
     * The shell host tries TRUSTED + OWN_DISPLAY_GROUP + ALWAYS_UNLOCKED and
     * may downgrade only the TRUSTED/OWN_FOCUS bits — never the group. A
     * non-private result is released and reported as SHELL_CREATION_FAILED
     * instead of being registered (it would sleep with the main screen).
     */
    fun create(
        context: Context,
        width: Int? = null,
        height: Int? = null,
        dpi: Int? = null,
        ownerSession: String? = null,
    ): VdCreateResult {
        val dm = context.getSystemService(DisplayManager::class.java)
        val main = dm.displays.firstOrNull { it.displayId == Display.DEFAULT_DISPLAY }
            ?: dm.displays.firstOrNull()
        val metrics = android.util.DisplayMetrics()
        main?.let { it.getRealMetrics(metrics) } // deprecated API-33+; still the all-version answer
        val w = width ?: metrics.widthPixels.takeIf { it > 0 } ?: 1080
        val h = height ?: metrics.heightPixels.takeIf { it > 0 } ?: 2340
        val d = dpi ?: metrics.densityDpi.takeIf { it > 0 } ?: 420
        // MINOR ⑨: an upper bound is as necessary as the lower one — a
        // 40000x10000 request used to allocate a 1.6 GB framebuffer pair and
        // fail somewhere deep in the graphics stack. Keep both messages
        // explicit; `create 100x100` must keep failing with INVALID_ARGS.
        if (w < MIN_SIDE_PX || h < MIN_SIDE_PX) {
            return VdCreateResult.Failed(
                "INVALID_ARGS",
                "width/height must be at least ${MIN_SIDE_PX}px (got ${w}x$h)",
            )
        }
        if (w > MAX_SIDE_PX || h > MAX_SIDE_PX || w.toLong() * h.toLong() > MAX_PIXELS) {
            return VdCreateResult.Failed(
                "INVALID_ARGS",
                "width/height too large: ${w}x$h (max ${MAX_SIDE_PX}px per side, " +
                    "${MAX_PIXELS / 1_000_000} MP total; got ${w.toLong() * h / 1_000_000} MP)",
            )
        }
        if (d < MIN_DPI || d > MAX_DPI) {
            return VdCreateResult.Failed(
                "INVALID_ARGS",
                "dpi must be between $MIN_DPI and $MAX_DPI (got $d)",
            )
        }

        val name = "$NAME_PREFIX-${System.currentTimeMillis()}"
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)

        // A plain app uid cannot hold ADD_TRUSTED_DISPLAY, and
        // OWN_DISPLAY_GROUP is gated by that same permission. Creating an
        // untrusted display here would land in the default display group and
        // then silently inherit the main screen's power/lock state — the
        // observed B8 failure. Do not create that display at all: go
        // straight to the shell host, which can own a real group.
        //
        // API < 33 is the one exception: OWN_DISPLAY_GROUP does not exist
        // there, so the default group is the only thing the framework can
        // produce. Keep the legacy in-process display (foreground-only; the
        // envelope reports backgroundSafe=false) instead of breaking those
        // devices.
        val sdk = Build.VERSION.SDK_INT
        val canOwnGroup = VdFlags.supportsOwnDisplayGroup(sdk)
        val canTrust = context.checkSelfPermission(PERM_ADD_TRUSTED_DISPLAY) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (canOwnGroup && !canTrust) {
            return shellFallback(
                context, name, reader, w, h, d, ownerSession,
                "app uid ${android.os.Process.myUid()} lacks $PERM_ADD_TRUSTED_DISPLAY; " +
                    "an in-process display would land in the default display group and sleep with the main screen",
            )
        }

        val flags = VdFlags.displayFlags(sdk, trusted = canTrust)
        val virtualDisplay: VirtualDisplay = try {
            dm.createVirtualDisplay(name, w, h, d, reader.surface, flags)
        } catch (e: Throwable) {
            // Privileged/app builds can hold ADD_TRUSTED_DISPLAY and still be
            // refused by a ROM. The shell host has the same permission plus a
            // different uid; try it rather than downgrading to group 0.
            return shellFallback(context, name, reader, w, h, d, ownerSession,
                "${e.javaClass.simpleName}: ${e.message ?: "unknown"}")
        }

        val createdGroup = VdDisplayInfo.groupOf(virtualDisplay.display.displayId)
        // A readable non-positive group means the framework put us in the
        // default (phone) group, so the display would sleep/lock with the
        // main screen. UNREADABLE is not evidence either way: keep it and
        // let the envelope report the sentinel.
        if (canOwnGroup && createdGroup != DISPLAY_GROUP_UNREADABLE && createdGroup <= 0) {
            virtualDisplay.release()
            drainReader(reader)
            return shellFallback(
                context, name, reader, w, h, d, ownerSession,
                "in-process display landed in displayGroupId=$createdGroup " +
                    "(must be >0; the default group shares the main screen's power/lock state)",
            )
        }
        if (canOwnGroup && createdGroup == DISPLAY_GROUP_UNREADABLE) {
            AppLogger.warning(TAG, "displayGroupId unreadable; keeping the display")
        } else if (!canOwnGroup) {
            AppLogger.info(TAG, "API $sdk has no OWN_DISPLAY_GROUP; display is foreground-only")
        }

        val thread = HandlerThread("$name").apply { start() }
        val display = MinisAgentDisplay(
            context, dm, virtualDisplay, reader, thread,
            name, w, h, d, flags, createdTrusted = canTrust && canOwnGroup,
        )
        display.setupDisplayConfiguration()
        if (awakeNeeded(display.flags, display.displayId)) awake.start(display.displayId)
        register(display, ownerSession)
        AppLogger.info(
            TAG,
            "created $name: displayId=${display.displayId} trusted=${display.trusted} " +
                "group=$createdGroup flags=0x${flags.toString(16)}",
        )
        return VdCreateResult.Ok(display)
    }

    /**
     * M1 fallback, entered from [create] on ANY in-process CREATION_FAILED.
     *
     * The app still owns the ImageReader (frames keep landing in-process);
     * only the display owner moves to the Shizuku shell host (uid 2000),
     * which is the only identity that can create PUBLIC + TRUSTED displays
     * and start apps into secondary users. The resulting
     * [MinisShellAgentDisplay] is registered like an in-process one, so
     * `android-vd-cli` (create/shot/release) is transparent to the switch.
     *
     * Fails (code `SHELL_CREATION_FAILED`) when the host is unreachable
     * (Shizuku not READY / helper too old) or the host itself refuses —
     * in which case the reader is closed and the caller sees the reason
     * from [MinisShellClient.lastError].
     */
    private fun shellFallback(
        context: Context,
        name: String,
        reader: ImageReader,
        w: Int,
        h: Int,
        d: Int,
        ownerSession: String?,
        inProcessError: String,
    ): VdCreateResult {
        AppLogger.info(TAG, "in-process creation failed ($inProcessError); trying Shizuku shell host")
        val host = MinisShellClient.ensureShell()
        val shellId = host?.let { MinisShellClient.createDisplay(it, reader.surface, w, h, d) } ?: -1
        if (host == null || shellId < 0) {
            reader.close()
            return VdCreateResult.Failed(
                "SHELL_CREATION_FAILED",
                "In-process createVirtualDisplay was refused ($inProcessError) and the Shizuku shell host " +
                    "could not create the display either: ${MinisShellClient.lastError() ?: "unknown"}. " +
                    "Prerequisites: Shizuku installed + started (wireless/USB debugging, shell uid 2000) " +
                    "+ Minis authorized in Shizuku — see docs/virtual-display-M1.md.",
            )
        }
        // B3: judge the group by what the HOST read, not by our reflection.
        // DisplayInfo.displayGroupId is a hidden field; the app process gets
        // "unreadable" on many ROMs and that sentinel used to collide with
        // AOSP DEFAULT_DISPLAY_GROUP (-1), so every private display looked
        // shared. The host runs as shell uid, where the field is readable.
        // API < 33 has no OWN_DISPLAY_GROUP at all, so a shared group is
        // expected there (foreground-only) and is not grounds for refusing.
        val group = MinisShellClient.displayGroupId(host, shellId)
        if (VdFlags.supportsOwnDisplayGroup(Build.VERSION.SDK_INT) && (group == null || group <= 0)) {
            MinisShellClient.releaseDisplay(host, shellId)
            reader.close()
            val observed = group?.let { "displayGroupId=$it" } ?: "displayGroupId unreadable"
            return VdCreateResult.Failed(
                "SHELL_CREATION_FAILED",
                "The shell host created display $shellId but its display group is not private " +
                    "($observed). Displays in the default group share the main screen's power/lock " +
                    "state and cannot render in the background, so it was released instead of " +
                    "registered. The host refuses primary-group displays before returning an id; " +
                    "if this persists the ROM is downgrading the request — check that Shizuku runs " +
                    "as shell uid 2000 and holds ADD_TRUSTED_DISPLAY.",
            )
        }
        if (group == null) AppLogger.warning(TAG, "shell displayGroupId unreadable; host already checked it")
        val display = MinisShellAgentDisplay(
            context, reader, shellId, name, w, h, d, host,
            authoritativeGroup = group ?: DISPLAY_GROUP_UNREADABLE,
        )
        // Keep-awake for a shell-owned OWN_DISPLAY_GROUP display lives INSIDE
        // the host process (its own DisplayAwake port); the local one would
        // report user activity for a display it does not own.
        if (!register(display, ownerSession)) {
            display.release()
            return VdCreateResult.Failed("SHELL_CREATION_FAILED", "Shell host disconnected during display creation")
        }
        AppLogger.info(
            TAG,
            "shell host created display $shellId for $name (group=$group trusted=${display.trusted}; " +
                "in-process: $inProcessError)",
        )
        return VdCreateResult.Ok(display)
    }

    private fun register(display: AgentDisplayApi, ownerSession: String?): Boolean {
        val previous = synchronized(lock) {
            // Serialize registration with the disconnect sweep, including death during createDisplay.
            if (display is MinisShellAgentDisplay && !MinisShellClient.isCurrentHost(display.host)) return false
            ownerSessions[display.displayId] = ownerSession ?: ""
            active.put(display.displayId, display)
        }
        // A new display can reuse an id before the old host's death callback arrives.
        (previous as? MinisShellAgentDisplay)?.releaseLocal()
        notifyChanged()
        return true
    }

    internal fun onShellDisconnected(host: IMinisShell) {
        val removed = synchronized(lock) {
            val lost = active.values.filterIsInstance<MinisShellAgentDisplay>().filter { it.host === host }
            for (display in lost) {
                active.remove(display.displayId)
                ownerSessions.remove(display.displayId)
            }
            lost
        }
        if (removed.isEmpty()) return
        removed.forEach { it.releaseLocal() }
        notifyChanged()
    }

    /** A task-removal/start decision may precede delivery of binderDied. */
    internal fun hasLiveDisplay(): Boolean = synchronized(lock) {
        active.values.any { it !is MinisShellAgentDisplay || it.host.asBinder().isBinderAlive }
    }

    /**
     * Drop frames queued by a display we just released, so the shell host's
     * first frame is not a stale leftover from the in-process attempt. Bounded
     * (4) — the reader is about to be handed to the new owner, not drained
     * forever.
     */
    private fun drainReader(reader: ImageReader) {
        repeat(4) {
            val img = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
            runCatching { img.close() }
        }
    }

    fun get(displayId: Int): AgentDisplayApi? = synchronized(lock) { active[displayId] }
    fun list(): List<AgentDisplayApi> = synchronized(lock) { active.values.toList() }

    /**
     * The chat session currently on screen — the ONLY session whose virtual
     * display the capsule overlay (MinisCapsule) may show. Displays are
     * per-session and SURVIVE session switches (the owning agent keeps
     * working in the background), so "which display does the capsule point
     * at" is decided by the ACTIVE session, not by "the newest display".
     * Kept in the manager (not in the capsule) so any consumer — capsule,
     * island, tooling — resolves the same binding.
     */
    private var currentSession: String = ""

    /**
     * Set the active chat session (called by ChatScreen's
     * LaunchedEffect(sessionId) on every session switch / first composition)
     * and kick a capsule refresh ([notifyChanged]), so the capsule mounts
     * when the new session owns a display and closes when it owns none.
     * Backgrounding the app changes nothing: currentSession stays put and
     * the a11y overlay keeps showing that session's display.
     */
    fun setCurrentSession(sessionId: String) {
        synchronized(lock) {
            if (currentSession == sessionId) return
            currentSession = sessionId
        }
        notifyChanged()
    }

    /**
     * The displayId owned by the current session, or null when the session
     * owns no live display. MinisCapsule.refresh() shows exactly this
     * display; unowned displays ("" owner — created from Settings or by a
     * caller that did not pass an ownerSession) match only the pre-chat
     * empty-session state and are never re-shown by a named session.
     */
    fun currentSessionDisplayId(): Int? = currentSessionDisplay()?.displayId

    /** Resolve the owner and live instance together, even when a display ID is reused. */
    internal fun currentSessionDisplay(): AgentDisplayApi? = synchronized(lock) {
        active.values.firstOrNull { ownerSessions[it.displayId] == currentSession }
    }

    /**
     * Main-thread notifications after display creation, release or session switch —
     * the capsule overlay (com.openminis.app.capsule.MinisCapsule) uses this
     * to mount/unmount itself lazily. Kept on the manager rather than in the
     * display object so the frame pipeline itself stays untouched.
     */
    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()

    fun addChangeListener(listener: () -> Unit) {
        changeListeners.add(listener)
    }

    fun removeChangeListener(listener: () -> Unit) {
        changeListeners.remove(listener)
    }

    private fun notifyChanged() {
        val listeners = changeListeners.toList()
        if (listeners.isEmpty()) return
        Handler(Looper.getMainLooper()).post {
            for (l in listeners) runCatching { l() }
        }
    }

    /** Destroy one display and stop its keep-awake. True if it was tracked. */
    fun release(displayId: Int): Boolean {
        val d = synchronized(lock) {
            val removed = active.remove(displayId)
            // Clear the owner binding together with the display so a later
            // session that reuses a recycled display id never inherits a
            // stale owner.
            ownerSessions.remove(displayId)
            removed
        } ?: return false
        awake.stop(displayId)
        d.release()
        AppLogger.info(TAG, "released display $displayId")
        notifyChanged()
        return true
    }

    /** Destroy every display (in-process and shell-owned), e.g. on application teardown. */
    fun releaseAll() {
        val removed = synchronized(lock) {
            val v = active.values.toList()
            active.clear()
            ownerSessions.clear()
            v
        }
        if (removed.isEmpty()) return
        removed.forEach { awake.stop(it.displayId); it.release() }
        notifyChanged()
    }

    /**
     * "同屏全局只活 1 块" — when the [owner] chat session becomes active
     * (session switch), free every display that belongs to a DIFFERENT
     * session, keeping only [owner]'s.
     *
     * NOTE (vd-session-binding v2): ChatScreen no longer calls this on
     * switch-in — displays now SURVIVE session switches and the capsule is
     * bound to the active session instead ([setCurrentSession] /
     * [currentSessionDisplayId]). Kept for session-teardown-style callers
     * that still want hard release semantics.
     *
     * Why: displays follow their chat session. The capsule overlay
     * (MinisCapsule) is bound to the display change listener, so once another
     * session's display is released its capsule disappears on its own — the
     * caller only has to stop opening a new session's display while the old
     * one is still live.
     *
     * Semantics:
     *  - [owner] non-blank: keep the same-owner displays, release every
     *    other display. Displays with no recorded owner ("" — created before
     *    session binding, or by a caller that did not pass [ownerSession])
     *    are released too, since they are not owned by [owner].
     *  - [owner] blank (""): the caller itself has no session → release ALL
     *    active displays.
     *
     * @return the list of displayIds actually released (empty when nothing
     * had to be freed).
     */
    fun releaseOtherSessions(owner: String): List<Int> {
        val targets = synchronized(lock) {
            active.keys.filter { id -> owner.isBlank() || ownerSessions[id] != owner }
        }
        targets.forEach { release(it) }
        return targets
    }

    /**
     * Session-teardown cleanup: free every display owned by [owner] itself,
     * so a finished task never leaves its display (and capsule) alive past
     * the session. Switching sessions alone does not trigger teardown.
     *
     * @return the list of displayIds actually released.
     */
    fun releaseSession(owner: String): List<Int> {
        val targets = synchronized(lock) {
            active.keys.filter { id -> ownerSessions[id] == owner }
        }
        targets.forEach { release(it) }
        return targets
    }

    // ── keep-awake (Mika DisplayAwake semantics) ─────────────────────────────
    // A display created with OWN_DISPLAY_GROUP forms its own display group
    // with its own doze timer; injected input does not count as user
    // activity, so after the doze timeout the group sleeps: no more frames,
    // no input responses. While such a display is alive, report user
    // activity for it every 4s via IPowerManager.userActivity(display, ...).

    private fun awakeNeeded(flags: Int, displayId: Int): Boolean {
        if (flags and VdFlags.FLAG_OWN_DISPLAY_GROUP == 0) return false
        // Reports to the default group (the user's main screen) would keep the
        // user's screen alive too — only screens that truly own a group.
        // Unreadable (null) is not evidence of a private group: poking a
        // wrong display is worse than one that sleeps, so refuse.
        val group = displayGroup(displayId) ?: return false
        return group > 0
    }

    /** DisplayInfo.displayGroupId (hidden field); null when unreadable (never "own group"). */
    private fun displayGroup(displayId: Int): Int? = runCatching {
        val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
            .getMethod("getInstance").invoke(null)!!
        val info = global.javaClass.getMethod("getDisplayInfo", Int::class.java).invoke(global, displayId)!!
        info.javaClass.getField("displayGroupId").getInt(info)
    }.getOrNull()

    private fun resolveUserActivity(): Pair<Any, Method>? = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, "power") ?: error("no power binder")
        val power = Class.forName("android.os.IPowerManager\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)!!
        val method = VdAwake.userActivityMethod(power.javaClass) ?: error("no per-display userActivity")
        power to method
    }.onFailure {
        AppLogger.warning(TAG, "display keep-awake unavailable: ${it.message}")
    }.getOrNull()

    private fun pokeDisplay(displayId: Int): Boolean {
        if (userActivity == null) {
            synchronized(lock) {
                if (!userActivityResolved) {
                    userActivity = resolveUserActivity()
                    userActivityResolved = true
                }
            }
        }
        val pair = userActivity ?: return false
        return try {
            pair.second.invoke(pair.first, displayId, SystemClock.uptimeMillis(), VdAwake.EVENT_TOUCH, 0)
            true
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "userActivity($displayId) failed; display keep-awake off")
            false
        }
    }
}

/**
 * DisplayManager.VIRTUAL_DISPLAY_FLAG_* — the values are hand-written bits
 * (part of them are hidden constants), ported verbatim from Mika
 * `ShellService.kt` `displayFlags`.
 */
object VdFlags {
    const val FLAG_PUBLIC = 1 shl 0
    const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
    const val FLAG_SUPPORTS_TOUCH = 1 shl 6
    const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
    const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    const val FLAG_TRUSTED = 1 shl 10
    const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
    const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
    const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
    const val FLAG_OWN_FOCUS = 1 shl 14
    const val FLAG_STEAL_TOP_FOCUS_DISABLED = 1 shl 16

    // DisplayInfo / Display.getFlags() bits (NOT the VirtualDisplay bits above).
    const val DISPLAY_FLAG_TRUSTED = 1 shl 7
    const val DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 shl 8
    const val DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 shl 9

    /** OWN_DISPLAY_GROUP only exists from API 33; older frameworks cannot give a private group. */
    fun supportsOwnDisplayGroup(sdk: Int): Boolean = sdk >= Build.VERSION_CODES.TIRAMISU

    /**
     * Flags for an agent virtual display.
     *
     * [ownDisplayGroup] keeps the display out of display group 0. That is
     * the load-bearing bit for background work: without it the display
     * inherits the main screen's power state and stops producing frames the
     * moment the user locks the phone. It requires ADD_TRUSTED_DISPLAY
     * (AOSP DisplayManagerService checks the permission even when the
     * TRUSTED flag itself is not set).
     *
     * [trusted] adds TRUSTED plus, on API 34+, OWN_FOCUS /
     * STEAL_TOP_FOCUS_DISABLED so the virtual display never steals the main
     * display's focused window. A shell that lacks ADD_TRUSTED_DISPLAY can
     * still take the own-group + always-unlocked fallback (the host does
     * that explicitly), but it must never fall back to group 0.
     *
     * ALWAYS_UNLOCKED requires ADD_ALWAYS_UNLOCKED_DISPLAY and is only
     * valid when the display is not in the default group. It is optional:
     * a shell that has ADD_TRUSTED_DISPLAY but not the always-unlocked one
     * still gets a private, background-safe group, just with the keyguard
     * allowed on it — so [alwaysUnlocked] can be turned off without losing
     * the load-bearing OWN_DISPLAY_GROUP bit.
     */
    fun displayFlags(
        sdk: Int,
        trusted: Boolean,
        ownDisplayGroup: Boolean = trusted,
        alwaysUnlocked: Boolean = ownDisplayGroup,
    ): Int {
        var flags = FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
            FLAG_ROTATES_WITH_CONTENT or FLAG_DESTROY_CONTENT_ON_REMOVAL
        if (sdk >= Build.VERSION_CODES.TIRAMISU) {
            flags = flags or FLAG_TOUCH_FEEDBACK_DISABLED
            if (ownDisplayGroup) {
                flags = flags or FLAG_OWN_DISPLAY_GROUP
                if (alwaysUnlocked) flags = flags or FLAG_ALWAYS_UNLOCKED
            }
            if (trusted) flags = flags or FLAG_TRUSTED
        }
        // With OWN_FOCUS alone, starting an app on the virtual display (or the
        // app opening a new page itself) makes it the top focus display and
        // the main display's focused window is cleared;
        // STEAL_TOP_FOCUS_DISABLED (needs OWN_FOCUS + TRUSTED) stops it
        // stealing the main display's focus.
        if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && trusted && ownDisplayGroup) {
            flags = flags or FLAG_OWN_FOCUS or FLAG_STEAL_TOP_FOCUS_DISABLED
        }
        return flags
    }
}

/**
 * Port of Mika `DisplayAwake`: run the poke immediately, then every 4s;
 * stop it when the poke cannot report user activity (the display still
 * works normally, it just falls asleep on its own timer).
 */
private class VdAwake(private val poke: (Int) -> Boolean) {
    private val timer = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "minis-vd-awake").apply { isDaemon = true }
    }
    private val running = HashMap<Int, () -> Unit>()
    @Volatile
    private var unavailable = false

    fun start(displayId: Int) {
        if (unavailable) return
        val cancel = timer.scheduleWithFixedDelay({
            if (!poke(displayId)) giveUp()
        }, 0, PERIOD_MS, TimeUnit.MILLISECONDS)
        synchronized(running) {
            running[displayId]?.invoke()
            running[displayId] = { cancel.cancel(false) }
        }
        // The first poke can fail (giveUp) before the registration above finished.
        if (unavailable) stopAll()
    }

    fun stop(displayId: Int) {
        synchronized(running) { running.remove(displayId) }?.invoke()
    }

    fun stopAll() {
        synchronized(running) {
            running.values.toList().also { running.clear() }
        }.forEach { it() }
    }

    private fun giveUp() {
        unavailable = true
        stopAll()
    }

    companion object {
        const val PERIOD_MS = 4_000L
        // PowerManager.USER_ACTIVITY_EVENT_TOUCH
        const val EVENT_TOUCH = 2
        // NOTE: AOSP Display.DEFAULT_DISPLAY_GROUP is -1, not 0. We never
        // compare against it: only >0 means "truly a private group".

        /**
         * The per-display `userActivity(int displayId, long time, int event, int flags)`
         * overload on IPowerManager (Android 12+); the old overload without a
         * display id reports into the default group and would keep the user's
         * main screen alive — we only use the per-display one.
         */
        fun userActivityMethod(cls: Class<*>): Method? = cls.methods.firstOrNull {
            it.name == "userActivity" && it.parameterTypes.contentEquals(
                arrayOf(
                    Int::class.javaPrimitiveType!!,
                    Long::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                )
            )
        }
    }
}

/**
 * ROTATION_0/90/180/270 are 0/1/2/3; the physical buffer is fixed, the
 * logical screen swaps width/height on a quarter turn.
 * Ported from Mika `DisplayFrameGeometry` (Apache-2.0).
 */
private data class VdFrameGeometry(val bufferWidth: Int, val bufferHeight: Int, val rotation: Int) {
    private val sideways get() = rotation == 1 || rotation == 3
    val width: Int get() = if (sideways) bufferHeight else bufferWidth
    val height: Int get() = if (sideways) bufferWidth else bufferHeight

    /**
     * Logical width that keeps the shorter side at ≤ [shortSide] px (Mika
     * `DisplayFrameGeometry.previewWidth`): the upright frame is scaled to
     * this width for live previews.
     */
    fun previewWidth(shortSide: Int): Int {
        val s = minOf(width, height)
        return if (s <= shortSide || s <= 0) width else ((width.toLong() * shortSide) / s).toInt().coerceAtLeast(1)
    }
}

/**
 * The system rotates the logical picture clockwise into the fixed physical
 * buffer; rotate it back so screenshots use the app's logical coordinates.
 * Ported from Mika `DisplayFrame.uprightDisplayFrame` (Apache-2.0).
 */
private fun vdUprightFrame(
    buffer: Bitmap,
    geometry: VdFrameGeometry,
    maxWidth: Int = geometry.width,
    paint: Paint,
): Bitmap {
    val w = minOf(maxWidth, geometry.width)
    val h = maxOf(1, (geometry.height.toLong() * w / geometry.width).toInt())
    val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    Canvas(result).apply {
        scale(w.toFloat() / geometry.width, h.toFloat() / geometry.height)
        when (geometry.rotation) {
            1 -> { translate(0f, geometry.bufferWidth.toFloat()); rotate(-90f) }
            2 -> { translate(geometry.bufferWidth.toFloat(), geometry.bufferHeight.toFloat()); rotate(180f) }
            3 -> { translate(geometry.bufferHeight.toFloat(), 0f); rotate(90f) }
        }
        val content = Rect(0, 0, geometry.bufferWidth, geometry.bufferHeight)
        drawBitmap(buffer, content, content, paint)
    }
    return result
}
