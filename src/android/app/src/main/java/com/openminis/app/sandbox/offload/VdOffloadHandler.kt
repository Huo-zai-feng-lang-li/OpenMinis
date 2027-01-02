package com.openminis.app.sandbox.offload

import android.content.Context
import android.os.SystemClock
import android.view.Display
import com.openminis.app.accessibility.MinisAccessibilityService
import com.openminis.app.display.AgentDisplayApi
import com.openminis.app.display.DISPLAY_GROUP_UNREADABLE
import com.openminis.app.display.MinisAgentDisplayManager
import com.openminis.app.display.MinisShellAgentDisplay
import com.openminis.app.display.VdCreateResult
import com.openminis.app.display.VdFlags
import com.openminis.app.display.VdReuseCandidate
import com.openminis.app.display.VdReusePolicy
import com.openminis.app.logging.AppLogger
import com.openminis.app.offload.ShizukuManager
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.NativeOffloadHandler
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.service.SessionActivityTracker
import com.openminis.app.shizuku.MinisShellClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * T-android-virtual-display-p0: `android-vd-cli` — the P0 in-process virtual
 * display surface.
 *
 * Creates a physically-invisible virtual display inside the Minis app
 * process ([MinisAgentDisplayManager], frame pipeline ported from Mika's
 * AgentDisplay), launches any app — including the dual-app / secondary user
 * (e.g. 999) — onto it via Shizuku `am start --user --display`, captures
 * frames from the app-side ImageReader as PNGs, and pokes the display with
 * Shizuku `input -d`. Reading the UI tree per display is the a11y side:
 * `android-a11y-cli ui displays | dump | find | info --display N`.
 *
 * P0 verification checklist (details: docs/virtual-display-P0.md). The
 * Shizuku shell-host display owner (trusted displays, uid 2000) is the M1
 * fallback wired into `create` — docs/virtual-display-M1.md.
 */
class VdOffloadHandler(private val context: Context) : NativeOffloadHandler {

    /**
     * Display ids the last [sweepIdleDisplays] released; read back by
     * `create`/`run` envelopes (keeps the sweep result next to the create
     * call that triggered it without threading it through signatures).
     */
    private var lastSweepReleased: List<Int> = emptyList()

    /**
     * MINOR ⑩: displays this handler released recently, so a second
     * `release <id>` is a no-op receipt (`released:false`) instead of
     * VD_NOT_FOUND. An id that was never ours still gets VD_NOT_FOUND — that
     * expected error is part of the contract (B5 report).
     */
    private val recentlyReleased = LinkedHashMap<Int, Long>()

    /**
     * R5/A: reuse is intentionally limited to displays a `run` created. A
     * display made by `create`/`launch` is owned by the app but has no run
     * target yet; this set makes the documented "run-owned" rule explicit and
     * keeps help text and behavior in sync.
     */
    private val runOwnedDisplays: MutableSet<Int> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Int, Boolean>())

    companion object {
        private const val TAG = "VdOffload"
        private const val TOOL = "android-vd-cli"

        /**
         * Same mount target as `android-a11y-cli ui screenshot`
         * (AccessibilityOffloadHandler): the session's
         * /var/minis/attachments dir bind-mounted into the guest, so the PNG
         * lands where `read_image` can open it.
         */
        private const val VAR_MINIS_ATTACHMENTS = "/var/minis/attachments"
        private const val VD_SHOT_SUBDIR = "screenshots"

        /** Idle-frame threshold for the pre-create sweep (see [sweepIdleDisplays]). */
        private const val IDLE_FRAME_LIMIT_MS = 10 * 60_000L
        /**
         * The ROM keeps at most 2 virtual displays alive at once; a third
         * `createVirtualDisplay` silently reclaims an older one. We refuse
         * with CAPACITY instead of letting the framework kill a display
         * another session is still using.
         */
        private const val MAX_ACTIVE_DISPLAYS = 2

        /**
         * M4: argument mistakes → exit 2. `VD_NOT_FOUND` intentionally stays
         * exit 1: the field contract and the acceptance script treat a
         * missing/stale display id as a runtime state, not a syntax error.
         */
        private val ARG_ERROR_CODES = setOf("INVALID_ARGS", "DISPLAY_NOT_FOUND")

        /** `run --wait` default: field-measured Alipay cold start is 41s,
         *  so the old 15s guarantee was false. `--wait` still overrides. */
        private const val RUN_DEFAULT_WAIT_MS = 45_000L
        /** Reuse is already showing a live frame; give it one short settle window. */
        private const val REUSE_SETTLE_WAIT_MS = 800L

        /** Window in which a repeated `release` is a receipt, not VD_NOT_FOUND. */
        private const val RELEASE_IDEMPOTENT_MS = 60_000L

        private const val HELP = """android-vd-cli — P0 in-process virtual display.

Builds a physically-invisible virtual display inside the Minis app process
(frames land in an app-side ImageReader, never on a physical screen), then
launches any app onto it (default user 0), screenshots its frames
and drives input — the full agent-loop backend, main screen untouched.

Usage:
  android-vd-cli <subcommand> [flags]

Subcommands:
  create [--w N] [--h N] [--dpi N]
                   Create a virtual display. Defaults to the main display's
                   physical size/density. A plain app uid cannot hold
                   ADD_TRUSTED_DISPLAY, so normally the display is owned by
                   the Shizuku shell host (uid 2000), with
                   TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED. A display in the
                   default group (displayGroupId<=0) is NEVER accepted: it
                   inherits the main screen's lock/power state and goes black
                   when the phone locks. The group is read by the host as
                   shell uid; when it cannot be read or is not private,
                   create fails with SHELL_CREATION_FAILED, releases the
                   display and puts the real reason in the message.
                   Envelope: trusted (ACTUAL, not requested), displayGroupId
                   (>0; -2147483648 = unreadable), displayState,
                   backgroundSafe, focusIsolated, released[].
                   Capacity: the ROM keeps at most 2 live virtual displays;
                   with 2 already active create fails with CAPACITY instead of
                   letting the framework reclaim one.
                   Leak guard: idle displays (no frame for >10 min, or no
                   frame and older than 60 s) are released first; displays
                   with a live frame are never killed here.
  list             Active displays (actual trusted/group/state/settled)
                   and the display ids visible to the a11y service.
  shot <displayId> PNG of the latest frame →
                   /var/minis/attachments/screenshots/vd_<ts>.png
                   (same session dir as a11y shots; `path` is ready for
                   read_image). NO_FRAME while the pipeline hasn't
                   produced a frame; `blackFrame=true` means the capture
                   path is broken on this ROM. `settled=false` means the
                   frame is still changing (splash/transition) — retry.
  launch <displayId> --user <u> <component>
                   Move <component> onto <displayId> as user <u> via
                   Shizuku: `am force-stop --user <u> <package>` FIRST,
                   then `am start --user <u> --display <displayId>
                   -n <component>`. The force-stop is load-bearing: when
                   the app is already running on the main display, a bare
                   `am start` only reports "delivered to currently
                   running top-most instance" (exit 0, never moves it) or
                   fails outright — killing the target's own instance is
                   how it actually lands on the virtual display. Needs
                   Shizuku READY (`android-shizuku-cli service status`).
                   The task is re-pinned after launch and again after a
                   1.2 s splash window. APP_VISIBLE_ON_MAIN means a VISIBLE
                   task on display 0 (not a background/recents row);
                   SHIZUKU_NOT_READY means the task list could not be read.
                   Envelope: pinned (bool), taskId (int).
  run <component> [--user <u>] [--w N --h N --dpi N] [--wait <ms>] [--fresh]
                   Fast path: if <component> is already the top task on a
                   private display that an earlier `run` created in this
                   process (same session, same user, fresh non-black frame),
                   reuse it — no create, no force-stop, no cold start — repin,
                   settle briefly, shot. A display created only by
                   `create`/`launch` is NOT run-owned: the first `run` after
                   it takes the cold path once; the next `run` reuses the
                   display that `run` then created. Otherwise cold path:
                   create the display (leak-sweep included),
                   move <component> onto it, wait up to 45s (field-measured
                   Alipay cold start 41s) for the first non-black frame,
                   then give it up to 2s to settle (two consecutive similar
                   frames), and save the frame. `--fresh` always takes the
                   cold path. Envelope: reused, coldStart, pinned, taskId,
                   settled, blackFrame, waitedMs, nudgeUsed
                   (tap-center|keyevent-back|cold-restart).
  tap <displayId> <x> <y>
                   Tap on the display via Shizuku: `input -d <displayId>
                   tap <x> <y>`.
  release <displayId>
                   Remove the display's tasks/windows, destroy the display,
                   stop its keep-awake, free the frame pipeline. Envelope:
                   released, alreadyReleased, removedTasks. Releasing the same
                   id again within 60s returns released:false (idempotent);
                   an id Minis never owned is VD_NOT_FOUND.
  selfcheck <displayId>
                   One-shot hardware truth: trusted/displayGroupId/state/
                   backgroundSafe, a11y visibility, task pinned, frame
                   black/settled. `pass` requires a private display group
                   (groupId>0), state ON and a non-black frame. Use after
                   create/launch to tell "not created" from "asleep" from
                   "app spilled".

P0 verification checklist (details: docs/virtual-display-P0.md):
  1. create  — a 1080x2520 PUBLIC display is created (trusted→untrusted
               downgrade path exercised when the ROM refuses TRUSTED);
  2. launch  — a dual-app instance (user 999) starts ON the virtual display;
  3. a11y    — `android-a11y-cli ui displays` lists the display with the
               target app's windows; `ui dump --display <id>` reads their
               nodes (the biggest open question: cross-user visibility);
  4. shot    — the frame is non-black and the UI elements are visible;
  5. tap     — tap/type land on the virtual display; note the HyperOS
               back-key caveat: `input -d <id> key 4` may not reach the
               virtual display (Mika issue #622) — node actions replace it;
  6. longrun — the display stays awake for 30+ minutes and the main
               display's focus is never stolen.

Text & UI:
  text <displayId> <text>
                   Type [text] on the display via the Shizuku shell host:
                   first tries KeyCharacterMap (virtual keyboard, supports
                   CJK/Unicode) and falls back to `input -d <displayId>
                   text` (ASCII only). Reports `method` ("keycharmap",
                   "input_text" or "unknown") and `ok`.
  find <displayId> <text> [--type node|image]
                   Search the display's a11y tree for [text]. node: matches
                   text/contentDescription containing [text]; image:
                   matches className containing "Image" or
                   contentDescription containing [text]. Up to 5 matches per
                   type; each returns {text, className, bounds{x,y,w,h},
                   clickX, clickY}. No matches → hint to fall back to shot
                   + visual. Requires the a11y service to be running and the
                   display to be visible to it; if the display's windows are
                   not in a11y getWindows() (untrusted displays may not be
                   visible), returns A11Y_DISPLAY_NOT_VISIBLE — do NOT
                   fabricate results, fall back to shot + visual.

Common flags: --compact / -q / --quiet.
"""
    }

    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        val argv = request.argv.drop(1)
        if (argv.isEmpty()) return NativeOffloadResult(2, HELP)
        if (argv[0] in setOf("--help", "-h", "help")) return NativeOffloadResult(0, HELP)
        // M11: --help is pure help wherever it appears; never execute the
        // subcommand it was attached to (`create --help` used to create one).
        if (argv.any { it == "--help" || it == "-h" }) return NativeOffloadResult(0, HELP)
        if (argv[0] == "--version") return NativeOffloadResult(0, "$TOOL 0.1 (P0)\n")

        val sub = argv[0]
        val args = OffloadArgs(argv.drop(1), booleanFlags = setOf("fresh"))

        // T330-style tri-state agent gate, same as the sibling a11y/shizuku
        // handlers: Settings → Permissions → Integrations.
        if (!OffloadGate.allow("display_cli", TOOL, request)) {
            return errEnvelope(
                "PERMISSION_DENIED",
                "Agent is not allowed to use android-vd-cli. Open Settings → Permissions → Integrations to change.",
                args,
            )
        }

        return try {
            when (sub) {
                "create"  -> create(args, request.sessionId)
                "list"    -> list(args)
                "shot"    -> shot(args, request.sessionId)
                "launch"  -> launch(args)
                "run"     -> run(args, request.sessionId)
                "tap"     -> tap(args)
                "text"    -> text(args)
                "find"    -> find(args)
                "release" -> release(args)
                "selfcheck" -> selfcheck(args)
                else      -> NativeOffloadResult(2, "$TOOL: unknown subcommand '$sub'\n$HELP")
            }
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "uncaught: ${t.javaClass.simpleName} ${t.message}")
            errEnvelope("INTERNAL", "${t.javaClass.simpleName}: ${t.message ?: ""}", args)
        }
    }

    // ── create / list / release ────────────────────────────────────────────

    private fun create(args: OffloadArgs, sessionId: String?): NativeOffloadResult {
        // Leak guard (field-measured: 7 consecutive attempts left displays
        // 194–200 unreleased): sweep idle displays BEFORE adding another
        // framebuffer. Idle = no active app ≈ no recent frame.
        return when (val r = createDisplay(args, sessionId)) {
            is VdCreateResult.Ok -> {
                val d = r.display
                okEnvelope(
                    JSONObject()
                        .put("displayId", d.displayId)
                        .put("name", d.name)
                        .put("width", d.bufferWidth)
                        .put("height", d.bufferHeight)
                        .put("dpi", d.dpi)
                        .put("trusted", d.trusted)
                        .put("displayGroupId", d.displayGroupId)
                        .put("displayState", stateName(d.displayState))
                        .put("backgroundSafe", d.displayGroupId > 0 && d.displayState == Display.STATE_ON)
                        .put("focusIsolated", d.trusted && (d.flags and VdFlags.FLAG_OWN_FOCUS) != 0)
                        .put("flags", "0x" + d.flags.toString(16))
                        .put("released", JSONArray(lastSweepReleased))
                        // Default user only: user 999 is Xiaomi's XSpace and
                        // must not be touched by agent automation.
                        .put("hint", "launch apps onto it: $TOOL launch ${d.displayId} <component>"),
                    args,
                )
            }
            is VdCreateResult.Failed -> errEnvelope(r.code, r.message, args)
        }
    }

    /**
     * Shared create path for `create` and `run`: the [sweepIdleDisplays]
     * leak guard, the ROM's active-display cap, then
     * [MinisAgentDisplayManager.create] — one place that owns the ordering,
     * so both commands can't drift apart.
     */
    private fun createDisplay(args: OffloadArgs, ownerSession: String? = null): VdCreateResult {
        lastSweepReleased = sweepIdleDisplays()
        val live = MinisAgentDisplayManager.list()
        if (live.size >= MAX_ACTIVE_DISPLAYS) {
            return VdCreateResult.Failed(
                "CAPACITY",
                "already ${live.size} live virtual displays (ids ${live.map { it.displayId }}, " +
                    "ROM max $MAX_ACTIVE_DISPLAYS); creating another would make the framework reclaim " +
                    "one of them. Release one with `$TOOL release <id>` (idle ones older than " +
                    "${IDLE_FRAME_LIMIT_MS / 60_000} min are swept automatically).",
            )
        }
        val result = MinisAgentDisplayManager.create(
            context,
            width = args.getInt("w", "width"),
            height = args.getInt("h", "height"),
            dpi = args.getInt("dpi"),
            // [vd-session-binding] tag the display with the creating chat
            // session so "one live display globally" can be enforced: when
            // another session becomes active, ChatScreen releases every
            // display owned by a *different* session (CapsulePreview's window
            // then auto-closes via the manager's change listener).
            ownerSession = ownerSession,
        )
        if (ownerSession == null && result is VdCreateResult.Ok) {
            SessionActivityTracker.onVirtualDisplayCreated()
        }
        return result
    }

    /**
     * Pre-create sweep: release displays with no active app, conservatively
     * judged by frame freshness — [AgentDisplayApi.lastFrameAt] is the
     * producer's monotonic timestamp in NANOseconds (`System.nanoTime()`), so
     * compare it against that same clock, not wall-clock millis and not
     * elapsedRealtime (BOOTTIME includes deep sleep). A display is
     * idle when it never produced a frame for >60s or its last frame is
     * > [IDLE_FRAME_LIMIT_MS] old.
     *
     * Only idle displays are swept. A display with a live frame belongs to
     * some session's running app; killing it to make room was M1's worst
     * failure (the CLI reported success while another agent's screen went
     * dark). When the cap is reached the caller gets CAPACITY instead.
     */
    private fun sweepIdleDisplays(): List<Int> {
        // ImageReader timestamps are `System.nanoTime()` (CLOCK_MONOTONIC).
        // elapsedRealtimeNanos() is CLOCK_BOOTTIME, which includes deep sleep:
        // after an overnight suspend the two differ by hours, so every fresh
        // frame looked stale and a live display was swept. Compare in the
        // producer's own timebase.
        val nowNanos = System.nanoTime()
        val nowWall = System.currentTimeMillis()
        val released = mutableListOf<Int>()
        MinisAgentDisplayManager.list()
            // A display that still hosts a launched app is pinned in practice
            // (the resident-island repin loop keeps it there). Never sweep it
            // on frame staleness alone: a static screen legitimately produces
            // no new frames, and killing it turned another session's screen
            // black while the CLI reported success. The cap below reports
            // CAPACITY instead, and `release` remains the explicit way out.
            .filter { MinisShellClient.launchedApp(it.displayId) == null }
            .filter { d ->
                VdIdlePolicy.isIdle(
                    createdWallMs = d.createdWallMs,
                    lastFrameNanos = d.lastFrameAt(),
                    nowWallMs = nowWall,
                    nowNanos = nowNanos,
                    limitMs = IDLE_FRAME_LIMIT_MS,
                )
            }
            .forEach { d ->
                if (MinisAgentDisplayManager.release(d.displayId)) {
                    released += d.displayId
                    runOwnedDisplays.remove(d.displayId)
                }
            }
        return released
    }

    private fun list(args: OffloadArgs): NativeOffloadResult {
        val arr = JSONArray()
        for (d in MinisAgentDisplayManager.list()) {
            arr.put(displayToJson(d))
        }
        val a11yVisible = runCatching {
            MinisAccessibilityService.getInstance()?.visibleDisplayIds()?.sorted() ?: emptyList()
        }.getOrDefault(emptyList())
        return okEnvelope(
            JSONObject()
                .put("activeDisplays", arr)
                .put("a11yVisibleDisplayIds", JSONArray(a11yVisible)),
            args,
        )
    }

    private fun release(args: OffloadArgs): NativeOffloadResult {
        val id = args.positional.getOrNull(0)?.toIntOrNull()
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL release <displayId>", args)
        // Remove the task/window rows first: DESTROY_CONTENT_ON_REMOVAL is
        // not honoured by every ROM, and a dead display id still showing in
        // `dumpsys` is exactly the residue the field report saw. Only do this
        // for a display WE track: `release 1` must not sweep a physical HDMI
        // display's tasks just because its id is not ours.
        val owned = MinisAgentDisplayManager.get(id) != null
        val removedTasks = if (owned) MinisShellClient.removeTasksOn(id) else 0
        if (!MinisAgentDisplayManager.release(id)) {
            val releasedAt = recentlyReleased[id]
            if (releasedAt != null && System.currentTimeMillis() - releasedAt <= RELEASE_IDEMPOTENT_MS) {
                runOwnedDisplays.remove(id)
                return okEnvelope(
                    JSONObject()
                        .put("displayId", id)
                        .put("released", false)
                        .put("alreadyReleased", true)
                        .put("removedTasks", removedTasks),
                    args,
                )
            }
            return vdNotFound(id, args, removedTasks)
        }
        recentlyReleased[id] = System.currentTimeMillis()
        runOwnedDisplays.remove(id)
        if (recentlyReleased.size > 32) recentlyReleased.remove(recentlyReleased.keys.first())
        return okEnvelope(
            JSONObject()
                .put("displayId", id)
                .put("released", true)
                .put("alreadyReleased", false)
                .put("removedTasks", removedTasks),
            args,
        )
    }

    /** One VD_NOT_FOUND shape for every subcommand (MINOR ⑩ wording). */
    private fun vdNotFound(id: Int, args: OffloadArgs, removedTasks: Int = 0): NativeOffloadResult =
        errEnvelope(
            "VD_NOT_FOUND",
            "no active virtual display $id owned by Minis; `$TOOL list` shows the active ids" +
                if (removedTasks > 0) " (removed $removedTasks orphan task(s) anyway)" else "",
            args,
        )

    private fun displayToJson(d: AgentDisplayApi): JSONObject = JSONObject()
        .put("displayId", d.displayId)
        .put("name", d.name)
        .put("width", d.bufferWidth)
        .put("height", d.bufferHeight)
        .put("dpi", d.dpi)
        .put("trusted", d.trusted)
        .put("displayGroupId", d.displayGroupId)
        .put("displayState", stateName(d.displayState))
        .put("backgroundSafe", d.displayGroupId > 0 && d.displayState == Display.STATE_ON)
        .put("flags", "0x" + d.flags.toString(16))
        .put("hasFrame", d.hasFrameNow)
        .put("blackFrame", d.isLastFrameBlack())
        .put("settled", d.settled)
        .put("createdWallMs", d.createdWallMs)

    private fun stateName(state: Int): String = when (state) {
        Display.STATE_ON -> "ON"
        Display.STATE_OFF -> "OFF"
        Display.STATE_DOZE -> "DOZE"
        Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
        Display.STATE_VR -> "VR"
        else -> "UNKNOWN"
    }

    // ── shot ───────────────────────────────────────────────────────────────

    private fun shot(args: OffloadArgs, sessionId: String?): NativeOffloadResult {
        val id = args.positional.getOrNull(0)?.toIntOrNull()
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL shot <displayId>", args)
        val d = MinisAgentDisplayManager.get(id)
            ?: return vdNotFound(id, args)

        // [vd-repair-spec 4d] stable hook before every frame: if the last
        // launched app escaped to the main screen after its splash, pull it
        // back BEFORE encoding, so `shot` does not silently capture a dead
        // or unrelated display. repinIfNeeded refuses to steal a task the
        // user has visible on the main screen.
        val pinned = if (d is MinisShellAgentDisplay) MinisShellClient.repinLaunched(id) else null

        val png = d.latestFramePng()
            ?: return errEnvelope(
                "NO_FRAME",
                "display $id has produced no frame yet — wait a few seconds " +
                    "(the pipeline is rate-limited to ≤10fps) and retry; a display " +
                    "group that fell asleep also stops producing frames",
                args,
            )

        return when (val w = writePng(d, png, sessionId)) {
            is PngWriteResult.Ok -> okEnvelope(
                JSONObject()
                    .put("displayId", id)
                    .put("path", w.path)
                    .put("minis_url", w.minisUrl)
                    .put("host_path", w.hostPath)
                    .put("sizeBytes", w.sizeBytes)
                    .put("blackFrame", d.isLastFrameBlack())
                    .put("settled", d.settled)
                    .put("trusted", d.trusted)
                    .put("displayGroupId", d.displayGroupId)
                    .put("displayState", stateName(d.displayState))
                    .put("pinned", pinned ?: JSONObject.NULL)
                    .put("width", d.width)
                    .put("height", d.height),
                args,
            )
            is PngWriteResult.Err -> errEnvelope(w.code, w.message, args)
        }
    }

    /**
     * Shared PNG-to-session-attachments write for `shot` and `run`:
     * /var/minis/attachments/screenshots/vd_<ts>.png under the session's
     * bind mount (same resolution as `android-a11y-cli ui screenshot` —
     * the per-session mount, not the process-global last-writer map).
     */
    private sealed class PngWriteResult {
        data class Ok(
            val path: String,
            val minisUrl: String,
            val hostPath: String,
            val sizeBytes: Int,
        ) : PngWriteResult()
        data class Err(val code: String, val message: String) : PngWriteResult()
    }

    private fun writePng(d: AgentDisplayApi, png: ByteArray, sessionId: String?): PngWriteResult {
        val mountedSession = sessionId?.let { ExecutionCoordinator.mountedSessionIdFor(it) }
        val attachmentsHostDir: java.io.File? = mountedSession
            ?.let { PRootKernel.resolveSessionHostPath(it, VAR_MINIS_ATTACHMENTS, context) }
            ?: PRootKernel.resolveHostPath(VAR_MINIS_ATTACHMENTS)
        if (attachmentsHostDir == null) {
            return PngWriteResult.Err("NO_ATTACHMENTS_MOUNT",
                "cannot resolve $VAR_MINIS_ATTACHMENTS; run from an agent shell")
        }

        val dir = java.io.File(attachmentsHostDir, VD_SHOT_SUBDIR)
        if (!dir.exists()) dir.mkdirs()
        val filename = "vd_${System.currentTimeMillis()}.png"
        val file = java.io.File(dir, filename)
        return try {
            java.io.FileOutputStream(file).use { it.write(png) }
            PngWriteResult.Ok(
                path = "$VAR_MINIS_ATTACHMENTS/$VD_SHOT_SUBDIR/$filename",
                minisUrl = "minis://attachments/$VD_SHOT_SUBDIR/$filename",
                hostPath = file.absolutePath,
                sizeBytes = png.size,
            )
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "vd shot write failed: ${t.message}")
            PngWriteResult.Err("WRITE_FAILED", "failed to write PNG: ${t.javaClass.simpleName}: ${t.message ?: ""}")
        }
    }

    // ── Shizuku-backed commands ────────────────────────────────────────────

    /**
     * Run a shell command via Shizuku (`ShizukuBackend.runProcess` through
     * the manager), returning null when Shizuku itself is not READY — the
     * manager reports that as exit code 126 — so callers can name the real
     * blocker instead of a shell error.
     */
    private fun shizukuRun(cmd: List<String>, timeoutMs: Long = 15_000): ShizukuManager.ProcessResult? {
        val r = ShizukuManager.runProcess(cmd.toTypedArray(), timeoutMs = timeoutMs)
        return r.takeIf { it.exitCode != 126 }
    }

    /**
     * Shared force-stop + am-start move onto [target] for `launch` (where
     * [target] was given explicitly) and `run` (where it is the freshly
     * created display) — one owner of the load-bearing stop-then-start
     * order.
     */
    private sealed class LaunchResult {
        data class Ok(val packageName: String, val stdout: String, val pinned: Boolean = false) : LaunchResult()
        data class Err(val code: String, val message: String) : LaunchResult()
    }

    private fun launchComponent(
        target: AgentDisplayApi,
        user: String,
        component: String,
    ): LaunchResult {
        val id = target.displayId
        // Field bug: when the app is already running on the main display
        // (display 0), a bare `am start` exits 0 with only "delivered to
        // currently running top-most instance" — the task NEVER moves to
        // the virtual display (or the start fails). Force-stop the
        // component's own package first (scoped to --user; it is being
        // killed on purpose, it has to restart onto this display), then
        // start it into the target display.
        val pkg = component.substringBefore('/')
        val uid = user.toIntOrNull() ?: 0

        // [vd-repair-spec 4b] never force-stop an app the user has on the
        // physical main screen in front of them — moving it would steal their
        // foreground. A binder that is not up yet is UNKNOWN, not "in use":
        // the old boolean path returned true before the first bind and made
        // every launch fail with APP_VISIBLE_ON_MAIN.
        when (MinisShellClient.mainScreenUse(pkg, uid)) {
            MinisShellClient.MainScreenUse.IN_USE -> return LaunchResult.Err(
                "APP_VISIBLE_ON_MAIN",
                "$pkg has a VISIBLE task on the main screen (user has it in front); not force-stopping " +
                    "to avoid disturbing the user. Close it on the main screen, or run on a " +
                    "secondary user where it is not in use.",
            )
            MinisShellClient.MainScreenUse.UNKNOWN -> return LaunchResult.Err(
                "SHIZUKU_NOT_READY",
                "cannot read the main-screen task list: ${MinisShellClient.lastError() ?: "Shizuku not READY"}. " +
                    "`launch` needs the Shizuku shell host for the visibility guard and `am start`.",
            )
            MinisShellClient.MainScreenUse.FREE -> Unit
        }

        val stop = shizukuRun(listOf("am", "force-stop", "--user", user, pkg))
        if (stop == null) {
            return LaunchResult.Err(
                "SHIZUKU_NOT_READY",
                "Shizuku is not READY; `launch` shells out `am force-stop --user $user $pkg` " +
                    "then `am start --user $user --display $id -n $component` with Shizuku " +
                    "privilege. Check `android-shizuku-cli service status`.",
            )
        }
        if (stop.exitCode != 0) {
            // Proceeding would just reproduce the original symptom (the old
            // instance is still on display 0 and am start won't move it).
            return LaunchResult.Err("OPERATION_FAILED", "am force-stop failed: ${stop.combined.take(300)}")
        }

        val r = shizukuRun(
            listOf("am", "start", "--user", user, "--display", id.toString(), "-n", component),
            timeoutMs = 15_000,
        )
        if (r == null) {
            return LaunchResult.Err(
                "SHIZUKU_NOT_READY",
                "Shizuku is not READY; `launch` shells out `am start --user $user --display $id -n $component` " +
                    "with Shizuku privilege. Check `android-shizuku-cli service status`.",
            )
        }
        return if (r.exitCode == 0) {
            // `am start` is outside startAppInUser, so teach the host which
            // user owns this display's task; otherwise launchedUser stays -1
            // and the fast-path policy cannot disambiguate a dual-app copy.
            MinisShellClient.noteLaunched(id, pkg, uid)
            // [vd-repair-spec 4b] post-launch repin: the app may pull its Task
            // back to display 0 during the launch→splash window (WeChat/JD
            // escape immediately, PDD escapes after its splash).
            // repinIfNeeded is the IActivityTaskManager moveRootTaskToDisplay
            // path (Mika ShellService:776-785) — it also refuses to steal a
            // task that is VISIBLE on the main screen (visibleTaskIdFor
            // guard), so a repin that returns false means "the app won".
            // PDD/淘宝 escape AFTER the splash, not necessarily at `am
            // start` time. Check once immediately, and once after a short
            // splash window; `run` then does the longer 2.5s recheck.
            var pinned = MinisShellClient.repinIfNeeded(id, pkg)
            if (!pinned) {
                Thread.sleep(1_200L)
                pinned = MinisShellClient.repinIfNeeded(id, pkg)
            }
            AppLogger.info(TAG, "launch: $pkg on display $id repin=$pinned")
            LaunchResult.Ok(pkg, r.stdout.trim().take(400), pinned)
        } else LaunchResult.Err("OPERATION_FAILED", "am start failed: ${r.combined.take(500)}")
    }

    private fun launch(args: OffloadArgs): NativeOffloadResult {
        val id = args.positional.getOrNull(0)?.toIntOrNull()
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL launch <displayId> --user <u> <component>", args)
        val user = args.get("user") ?: "0"
        val userOk = user.toIntOrNull() != null
        if (!userOk) return errEnvelope("INVALID_ARGS", "--user must be a numeric user id (got '$user')", args)
        val component = args.positional.getOrNull(1)
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL launch <displayId> --user <u> <component> " +
                "(component: pkg/activity or pkg/.MainActivity)", args)
        val target = MinisAgentDisplayManager.get(id)
            ?: return vdNotFound(id, args)

        return when (val r = launchComponent(target, user, component)) {
            is LaunchResult.Ok -> okEnvelope(
                JSONObject()
                    .put("displayId", id)
                    .put("user", user)
                    .put("component", component)
                    .put("package", r.packageName)
                    .put("forceStopped", true)
                    .put("pinned", r.pinned)
                    .put("taskId", MinisShellClient.topTaskId(id).takeIf { it >= 0 } ?: JSONObject.NULL)
                    .put("output", r.stdout),
                args,
            )
            is LaunchResult.Err -> errEnvelope(r.code, r.message, args)
        }
    }

    // ── run: create → launch → wait first frame → shot ─────────────────────

    private fun run(args: OffloadArgs, sessionId: String?): NativeOffloadResult {
        val component = args.positional.getOrNull(0)
            ?: return errEnvelope("INVALID_ARGS",
                "usage: $TOOL run <component> [--user <u>] [--w N --h N --dpi N] [--wait <ms>] [--fresh]", args)
        val user = args.get("user") ?: "0"
        if (user.toIntOrNull() == null) {
            return errEnvelope("INVALID_ARGS", "--user must be a numeric user id (got '$user')", args)
        }
        val waitMs = args.getLong("wait") ?: RUN_DEFAULT_WAIT_MS
        if (waitMs <= 0) return errEnvelope("INVALID_ARGS", "--wait must be > 0 ms", args)
        val pkg = component.substringBefore('/')
        val userId = user.toInt()
        val forceFresh = args.hasFlag("fresh")

        // Fast path: the target is already the top task on an owned private
        // display. Creating another display + force-stopping the app here is
        // pure latency (and destroys the user's app state). Reuse only when
        // every identity/visibility fact matches; otherwise fall through to
        // the proven cold path.
        if (!forceFresh) {
            val reusable = runCatching { findReusableDisplay(pkg, userId, sessionId) }
                .onFailure { AppLogger.warning(TAG, "run: reuse probe failed: ${it.message}") }
                .getOrNull()
            if (reusable != null) {
                val reuseT0 = SystemClock.elapsedRealtime()
                val pinned = MinisShellClient.repinIfNeeded(reusable.displayId, pkg)
                if (pinned && topPackageOn(reusable.displayId) == pkg) {
                    if (!reusable.settled) waitForSettled(reusable, REUSE_SETTLE_WAIT_MS)
                    return finishRun(
                        d = reusable,
                        args = args,
                        sessionId = sessionId,
                        user = user,
                        component = component,
                        pkg = pkg,
                        framed = true,
                        framedReason = "reused display ${reusable.displayId}: $pkg is already the top task",
                        waitedMs = SystemClock.elapsedRealtime() - reuseT0,
                        pinnedFinal = true,
                        taskIdNow = MinisShellClient.topTaskId(reusable.displayId),
                        nudgeUsed = "",
                        reused = true,
                        coldStart = false,
                    )
                }
                AppLogger.info(
                    TAG,
                    "run: reuse candidate ${reusable.displayId} failed repin/top check; cold path",
                )
            }
        }

        // 1. create — the sweep guard lives inside [createDisplay], so the
        //    one-shot command leaks exactly as little as a plain `create`.
        val created = createDisplay(args, sessionId)
        if (created is VdCreateResult.Failed) return errEnvelope(created.code, created.message, args)
        val d = (created as VdCreateResult.Ok).display
        runOwnedDisplays.add(d.displayId)
        val t0 = SystemClock.elapsedRealtime()

        // 2. launch — reuse the force-stop + am-start move so `run` and
        //    `launch` can never drift apart.
        val launchOutcome = launchComponent(d, user, component)
        if (launchOutcome is LaunchResult.Err) {
            // Nothing is using a display we just paid for; don't leave a
            // half-set framebuffer behind (leak guard, see the class KDoc).
            // `run` is the only caller that owns the display lifetime, so
            // cleanup lives here.
            val released = MinisAgentDisplayManager.release(d.displayId)
            runOwnedDisplays.remove(d.displayId)
            return errEnvelope(
                launchOutcome.code,
                launchOutcome.message + " (display ${d.displayId} released" +
                    (if (released) "" else " — release failed") + ")",
                args,
            )
        }

        // 2b. [vd-repair-spec 4d] post-launch repin BEFORE the frame wait:
        //     the app may escape during the launch→splash window (WeChat/JD
        //     immediately, PDD right after its splash). Give the splash a
        //     moment to finish (and possibly escape), then pull the task
        //     back with repinIfNeeded (IActivityTaskManager moveRootTaskTo
        //     Display; refuses to steal a task the user has visible on the
        //     main screen). If it still refuses, the display is useless —
        //     release it and report APP_ESCAPED so the agent can fall back
        //     to main-screen a11y instead of waiting on a black frame.
        //     Only shell-managed displays support repin (IActivityTaskManager
        //     path); in-process displays skip this check entirely.
        val shellManaged = d is MinisShellAgentDisplay
        val pinned0 = (launchOutcome as LaunchResult.Ok).pinned
        if (shellManaged) {
            // Always recheck, not only when the immediate repin failed:
            // PDD is pinned at launch and escapes right after its splash.
            // Two chances (2.5s + 1.5s) match the field-observed window.
            Thread.sleep(2_500L)
            var rePinned = MinisShellClient.repinIfNeeded(d.displayId, pkg)
            if (!rePinned) {
                Thread.sleep(1_500L)
                rePinned = MinisShellClient.repinIfNeeded(d.displayId, pkg)
            }
            if (!rePinned) {
                MinisAgentDisplayManager.release(d.displayId)
                runOwnedDisplays.remove(d.displayId)
                return errEnvelope(
                    "APP_ESCAPED",
                    "$pkg is not on display ${d.displayId} after launch + repin" +
                        (if (pinned0) "" else " (it never pinned)") +
                        "; the app likely detects non-default displays and resists the virtual screen " +
                        "(display released). Fall back to main-screen a11y or tell the user.", args)
            }
        }
        var taskIdNow = MinisShellClient.topTaskId(d.displayId)

        // 3. wait for the first real frame: skip null and black, keep
        //    waiting otherwise.
        var waited = waitForFirstFrame(d, waitMs)
        // A non-black frame can still be a half-initialised splash (the
        // field-reported Chrome half-black/half-white). Give it up to 2s to
        // become two-consecutive-similar-frames; on timeout the PNG is still
        // returned with settled=false instead of blocking the agent.
        if (waited.framed && !d.settled) waitForSettled(d, 2_000L)
        // [vd-repair-spec 4d + cascade] when the wait times out the display
        // is either stalled on a splash (PDD/淘宝 卡死型) or the app escaped
        // and the screen is black (逃逸型, repinIfNeeded already said so in
        // 2b — in that case we would have returned APP_ESCAPED above, so
        // here it is the stalled class). Nudge cascade: tap center → BACK →
        // cold restart on the display; the first nudge that yields a live
        // frame wins. Re-repinned after each nudge (the tap/BACK can itself
        // make the app move).
        var nudgeUsed = ""
        if (!waited.framed) {
            val cx = d.width / 2
            val cy = d.height / 2
            shizukuRun(listOf("input", "-d", d.displayId.toString(), "tap", cx.toString(), cy.toString()))
            MinisShellClient.repinIfNeeded(d.displayId, pkg)
            if (shortFrameWait(d, 5_000L)) nudgeUsed = "tap-center"
            if (nudgeUsed.isEmpty()) {
                shizukuRun(listOf("input", "-d", d.displayId.toString(), "keyevent", "4"))
                MinisShellClient.repinIfNeeded(d.displayId, pkg)
                if (shortFrameWait(d, 5_000L)) nudgeUsed = "keyevent-back"
            }
            if (nudgeUsed.isEmpty()) {
                // Guard: don't force-stop an app the user has visible on the main screen.
                // UNKNOWN (binder down) also skips the restart — `am` would fail anyway.
                if (MinisShellClient.mainScreenUse(pkg, user.toInt()) ==
                    MinisShellClient.MainScreenUse.FREE
                ) {
                    shizukuRun(listOf("am", "force-stop", "--user", user, pkg))
                    shizukuRun(listOf("am", "start", "--user", user, "--display", d.displayId.toString(), "-n", component))
                    MinisShellClient.repinIfNeeded(d.displayId, pkg)
                    if (shortFrameWait(d, 8_000L)) nudgeUsed = "cold-restart"
                }
            }
            if (nudgeUsed.isNotEmpty()) {
                waited = FrameWaitResult(true, "first frame via nudge: $nudgeUsed")
                taskIdNow = MinisShellClient.topTaskId(d.displayId)
            } else {
                waited = FrameWaitResult(false,
                    "SPLASH_STALLED: tap-center/BACK/cold-restart nudge all tried on display " +
                        "${d.displayId}; $pkg may not run on an untrusted virtual display " +
                        "(agent: report honestly, or operate it on the main screen instead)")
            }
        }
        if (waited.framed && !d.settled) waitForSettled(d, 2_000L)
        val framed = waited.framed
        val waitedMs = SystemClock.elapsedRealtime() - t0
        // In-process displays are not in the shell host's `displays` map,
        // so repinIfNeeded (ownDisplay guard) can never see them: report
        // "not-managed" instead of a meaningless false.
        val pinnedFinal: Any = if (shellManaged) {
            MinisShellClient.repinIfNeeded(d.displayId, pkg)
        } else {
            "not-managed"
        }
        AppLogger.info(TAG, "run: display ${d.displayId} $component framed=$framed nudge=$nudgeUsed pinned=$pinnedFinal waitedMs=$waitedMs")

        // 4. shot — write what we have. On timeout the frame may be
        //    missing or all-black; a partial PNG is still useful, so
        //    attempt the write and fold failures into the envelope
        //    instead of erroring out.
        return finishRun(
            d = d,
            args = args,
            sessionId = sessionId,
            user = user,
            component = component,
            pkg = pkg,
            framed = framed,
            framedReason = waited.reason,
            waitedMs = waitedMs,
            pinnedFinal = pinnedFinal,
            taskIdNow = taskIdNow,
            nudgeUsed = nudgeUsed,
            reused = false,
            coldStart = true,
        )
    }

    /**
     * Shared envelope/PNG writer for both `run` paths. `reused=true` means no
     * create/force-stop happened; `coldStart=true` means a new display and a
     * fresh app launch were paid for.
     */
    private fun finishRun(
        d: AgentDisplayApi,
        args: OffloadArgs,
        sessionId: String?,
        user: String,
        component: String,
        pkg: String,
        framed: Boolean,
        framedReason: String,
        waitedMs: Long,
        pinnedFinal: Any,
        taskIdNow: Int,
        nudgeUsed: String,
        reused: Boolean,
        coldStart: Boolean,
    ): NativeOffloadResult {
        val payload = JSONObject()
            .put("displayId", d.displayId)
            .put("user", user)
            .put("component", component)
            .put("package", pkg)
            .put("framed", framed)
            .put("framedReason", framedReason)
            .put("waitedMs", waitedMs)
            .put("reused", reused)
            .put("coldStart", coldStart)
            .put("settled", d.settled)
            .put("blackFrame", d.isLastFrameBlack())
            .put("trusted", d.trusted)
            .put("displayGroupId", d.displayGroupId)
            .put("displayState", stateName(d.displayState))
            .put("backgroundSafe", d.displayGroupId > 0 && d.displayState == Display.STATE_ON)
            // [vd-repair-spec 4d] `pinned` = the FINAL repin state (one more
            // repinIfNeeded as the authoritative answer: does the task sit
            // on the display now); `taskId` = the task `am display
            // move-stack` takes (topTaskId; JSON null when no task yet);
            // `nudgeUsed` names the nudge that un-stuck the splash (JSON
            // null when no nudge was needed).
            .put("pinned", pinnedFinal)
            .put("taskId", taskIdNow.takeIf { it >= 0 } ?: JSONObject.NULL)
            .put("nudgeUsed", if (nudgeUsed.isEmpty()) JSONObject.NULL else nudgeUsed)
        val png = d.latestFramePng()
        if (png != null) {
            when (val w = writePng(d, png, sessionId)) {
                is PngWriteResult.Ok -> {
                    payload.put("shotPath", w.path)
                    payload.put("shotMinisUrl", w.minisUrl)
                    payload.put("shotHostPath", w.hostPath)
                    payload.put("shotSizeBytes", w.sizeBytes)
                }
                is PngWriteResult.Err -> {
                    // A missing session mount (or write failure) is not
                    // worth hiding the launch/wait result over.
                    payload.put("shotError", w.code)
                }
            }
        } else {
            payload.put("shotError", "NO_FRAME")
        }
        return okEnvelope(payload, args)
    }

    /**
     * The display whose current top task is [pkg], if it is safe to reuse.
     * Every candidate fact comes from the Shizuku host task list; the pure
     * [VdReusePolicy] decides. Returns null whenever anything is uncertain
     * (no frame, black/unanalysed frame, different owner/user, non-private
     * group). `displayGroupId` is the value the shell host read, not the app's
     * reflection, so it is >0 exactly when the display really owns a group.
     */
    private fun findReusableDisplay(
        pkg: String,
        userId: Int,
        ownerSession: String?,
    ): AgentDisplayApi? {
        val candidates = MinisAgentDisplayManager.list()
            .filterIsInstance<MinisShellAgentDisplay>()
            .filter { it.displayId in runOwnedDisplays }
            .map { d ->
                val topId = MinisShellClient.topTaskId(d.displayId)
                VdReuseCandidate(
                    displayId = d.displayId,
                    ownerSession = MinisAgentDisplayManager.ownerSessions[d.displayId] ?: "",
                    displayGroupId = d.displayGroupId,
                    stateOn = d.displayState == Display.STATE_ON,
                    hasFrame = d.hasFrameNow,
                    blackFrame = d.isLastFrameBlack(),
                    topPackage = if (topId >= 0) MinisShellClient.packageOfTask(topId) else null,
                    launchedUser = MinisShellClient.launchedUser(d.displayId),
                )
            }
        val hit = VdReusePolicy.pick(candidates, pkg, userId, ownerSession) ?: return null
        return MinisAgentDisplayManager.get(hit.displayId)
    }

    private fun topPackageOn(displayId: Int): String? {
        val topId = MinisShellClient.topTaskId(displayId)
        return if (topId >= 0) MinisShellClient.packageOfTask(topId) else null
    }

    /** Result of the run frame-wait: `framed` says whether a usable first
     *  frame was captured, `reason` explains the failure for the envelope. */
    private data class FrameWaitResult(val framed: Boolean, val reason: String)

    /**
     * Brief blocking wait (up to [ms]) for a live frame after a nudge.
     * Returns true as soon as the display yields a non-black frame; false
     * on timeout. Used by the run nudge cascade to know which nudge
     * un-stuck a stalled splash.
     */
    private fun shortFrameWait(d: AgentDisplayApi, ms: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < deadline) {
            if (d.frames.value != null && d.isLastFrameBlack() != true) return true
            Thread.sleep(250L)
        }
        return d.frames.value != null && d.isLastFrameBlack() != true
    }

    /**
     * Block until two consecutive frames are similar ([AgentDisplayApi.settled])
     * or [ms] elapses. A splash→content transition clears `settled`; a static
     * splash never does, so this is a preference with a hard timeout, not a
     * gate that can hang the agent.
     */
    private fun waitForSettled(d: AgentDisplayApi, ms: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < deadline) {
            if (d.settled) return true
            Thread.sleep(100L)
        }
        return d.settled
    }

    /**
     * Subscribe to [d]'s [AgentDisplayApi.frames] until a usable frame
     * arrives. `frames` publishes BLACK frames as null and drops
     * near-black variants, so the only acceptance test that adds
     * information beyond "non-null" is [AgentDisplayApi.isLastFrameBlack]
     * on the full-res frame the preview stream may have downgraded away.
     * Never throws: timeout and all-black both come back as
     * `framed=false` + a reason.
     */
    private fun waitForFirstFrame(
        d: AgentDisplayApi,
        timeoutMs: Long,
    ): FrameWaitResult {
        val initial = d.frames.value
        if (initial != null && d.isLastFrameBlack() != true) {
            return FrameWaitResult(true, "frame already available before the wait window")
        }
        try {
            runBlocking {
                withTimeout(timeoutMs) {
                    // first{} on a StateFlow returns as soon as the CURRENT
                    // value matches (or a later emission does) and cancels the
                    // collection — so the wait ends at the first non-null
                    // frame, NOT after the full timeout window. The old
                    // collectLatest{...return@collectLatest} never stopped the
                    // collection (a StateFlow never completes), so run would
                    // always block the full [timeoutMs] even when the frame
                    // was ready in ~1s.
                    // null = no frame yet (or a black one the publisher's
                    // guard already nullified); the black double-check is
                    // done on the result below.
                    d.frames.first { it != null }
                }
            }
        } catch (t: Throwable) { // TimeoutCancellationException & co.
            AppLogger.info(TAG, "run: frame wait on ${d.displayId} ended: ${t.javaClass.simpleName}")
        }
        val final = d.frames.value
        return if (final != null && d.isLastFrameBlack() != true) {
            FrameWaitResult(true, "first non-black frame within ${timeoutMs}ms")
        } else if (d.latestFramePng() != null) {
            // A PNG exists but the preview stream says null/black — the
            // full-res capture is still a usable shot (the black guard
            // downgraded it); count it as framed, the PNG tells the truth.
            FrameWaitResult(true, "full-res frame present although preview stream is null/black")
        } else {
            // No frame within the window and no full-res fallback either.
            // (The escape vs. splash distinction is handled by the caller's
            // post-launch repin + nudge cascade, not here.)
            FrameWaitResult(false, "no non-black frame within ${timeoutMs}ms")
        }
    }


    private fun tap(args: OffloadArgs): NativeOffloadResult {
        val id = args.positional.getOrNull(0)?.toIntOrNull()
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL tap <displayId> <x> <y>", args)
        val x = args.positional.getOrNull(1)?.toIntOrNull()
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL tap <displayId> <x> <y>", args)
        val y = args.positional.getOrNull(2)?.toIntOrNull()
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL tap <displayId> <x> <y>", args)

        // Only our managed virtual displays: a wrong id (e.g. 0) must not route
        // input to the user's main screen.
        MinisAgentDisplayManager.get(id)
            ?: return vdNotFound(id, args)

        // [vd-repair-spec 4e] auto-repin before the tap: if the last-launched
        // app escaped to the main screen, pull it back first so this tap
        // lands on the task that is actually on this display (repinIfNeeded
        // refuses to steal a task the user has visible on the main screen).
        val topId = MinisShellClient.topTaskId(id)
        val topPkg = MinisShellClient.packageOfTask(topId)
        if (topPkg != null) MinisShellClient.repinIfNeeded(id, topPkg)

        val r = shizukuRun(listOf("input", "-d", id.toString(), "tap", x.toString(), y.toString()))
        if (r == null) {
            return errEnvelope("SHIZUKU_NOT_READY",
                "Shizuku is not READY; `tap` shells out `input -d $id tap $x $y`. " +
                    "Check `android-shizuku-cli service status`.", args)
        }
        return if (r.exitCode == 0) {
            okEnvelope(JSONObject().put("displayId", id).put("x", x).put("y", y), args)
        } else errEnvelope("OPERATION_FAILED", "input tap failed: ${r.combined.take(300)}", args)
    }

    // ── text / find: typed input + UI locating on a virtual display ────────

    /**
     * `text <displayId> <text>` — type [text] on the display. Routed to
     * the Shizuku shell host's dual path ([MinisShellClient.injectText]:
     * KeyCharacterMap virtual keyboard first — the CJK/Unicode answer —
     * then shell `input -d <displayId> text`, ASCII only). This entry is
     * the CLI front of that host method: no re-implementation of the
     * injection logic.
     *
     * Honest `method` field: the host's `injectText` returns a bare
     * Boolean, so which of the two paths actually ran is not reachable
     * here — the envelope reports `method: "unknown"` (the "keycharmap" /
     * "input_text" / "both" variants would need an AIDL return change,
     * which is deliberately out of scope for this P0 surface).
     */
    private fun text(args: OffloadArgs): NativeOffloadResult {
        val id = args.positional.getOrNull(0)?.toIntOrNull()
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL text <displayId> <text>", args)
        val text = args.positional.getOrNull(1)
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL text <displayId> <text>", args)
        if (text.isEmpty()) return errEnvelope("INVALID_ARGS", "<text> must not be empty", args)
        // Only managed virtual displays (same guard as `tap`): the host's
        // ownDisplay check would refuse the rest anyway, but naming the
        // real blocker up front is cheaper.
        MinisAgentDisplayManager.get(id)
            ?: return vdNotFound(id, args)
        // Same stable hook as `tap`: typing into a task that escaped to the
        // main screen would type into the user's real window.
        if (MinisShellClient.launchedApp(id) != null) MinisShellClient.repinLaunched(id)
        val ok = MinisShellClient.injectText(id, text)
        if (!ok) {
            // Injection failed on the host (Shizuku down, binder null, …):
            // report it honestly so the agent's exit-code read is right.
            return errEnvelope(
                "TEXT_INJECT_FAILED",
                "text injection on display $id failed: " +
                    (MinisShellClient.lastError() ?: "unknown (check `shizuku` subcommand)"),
                args,
            )
        }
        return okEnvelope(
            JSONObject()
                .put("displayId", id)
                .put("ok", true)
                .put("method", "unknown")
                .put("len", text.length),
            args,
        )
    }

    /**
     * `find <displayId> <text> [--type node|image]` — locate [text] in
     * the display's a11y tree. Display-scoped window access is
     * [MinisAccessibilityService.rootsForDisplay] (the P0 virtual-display
     * surface: `windowsOnAllDisplays[displayId]` on API 30+; the service
     * file needed no change — the accessor already exists, so `find` is
     * built on it, not around it).
     *
     * Match rules (DFS over every root, up to 5 matches per type):
     *   node  — the node's text OR contentDescription CONTAINS [text];
     *   image — the node's className contains "Image" OR its
     *           contentDescription CONTAINS [text].
     *
     * Honest boundary (front risk, measured behaviour): when the a11y
     * service is not running, OR the display has NO window in the
     * service's `getWindowsOnAllDisplays()` (untrusted virtual displays
     * may be invisible to the user-0 a11y service — UNMEASURED), this
     * returns `A11Y_DISPLAY_NOT_VISIBLE`. It never fabricates matches:
     * fall back to `shot` + visual locating.
     */
    private fun find(args: OffloadArgs): NativeOffloadResult {
        val id = args.positional.getOrNull(0)?.toIntOrNull()
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL find <displayId> <text> [--type node|image]", args)
        val text = args.positional.getOrNull(1)
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL find <displayId> <text> [--type node|image]", args)
        val type = args.get("type") ?: "node"
        if (type != "node" && type != "image") {
            return errEnvelope("INVALID_ARGS", "--type must be node or image (got '$type')", args)
        }
        val launchedUser = MinisShellClient.launchedUser(id)
        if (launchedUser > 0) {
            // The user-0 a11y service cannot read another user's windows on
            // most ROMs; returning an empty match list would look like "the
            // screen is blank". Name the boundary instead.
            return errEnvelope(
                "A11Y_CROSS_USER_BLIND",
                "display $id was launched as user $launchedUser; the Minis a11y service runs in user 0 " +
                    "and normally cannot read another user's window tree. Use `$TOOL shot $id` + visual " +
                    "coordinates (or `tap $id x y`) instead of node search.",
                args,
            )
        }
        val svc = MinisAccessibilityService.getInstance()
            ?: return errEnvelope(
                "A11Y_DISPLAY_NOT_VISIBLE",
                "the a11y service is not running, so no window of display $id is readable " +
                    "(该屏窗口对 a11y 不可见，退回 shot+视觉定位). Enable Settings → Accessibility " +
                    "→ Minis, or locate visually: $TOOL shot $id", args,
            )
        val roots = svc.rootsForDisplay(id)
        if (roots.isEmpty()) {
            return errEnvelope(
                "A11Y_DISPLAY_NOT_VISIBLE",
                "display $id has no window in the a11y service's getWindows() " +
                    "(an untrusted virtual display may be invisible to the user-0 a11y service — " +
                    "unmeasured ROM behaviour). 该屏窗口对 a11y 不可见，退回 shot+视觉定位: " +
                    "$TOOL shot $id", args,
            )
        }
        val matches = findNodes(roots, text, type)
        val payload = JSONObject()
            .put("displayId", id)
            .put("text", text)
            .put("type", type)
            .put("matches", matches)
        if (matches.length() == 0) {
            payload.put("hint", "text not found in a11y tree of display $id; try shot + visual")
        }
        return okEnvelope(payload, args)
    }

    /**
     * DFS over [roots] with the spec's match rules; at most 5 matches,
     * bounded depth (60) so a pathological tree can't wedge the call.
     * Iterative (explicit stack) — a11y trees can be deep on a busy app.
     */
    private fun findNodes(
        roots: List<android.view.accessibility.AccessibilityNodeInfo>,
        text: String,
        type: String,
    ): JSONArray {
        val out = JSONArray()
        // Iterative DFS (explicit node+depth stack) — a11y trees can be
        // deep on a busy app, and the depth bound (60) stops a
        // pathological tree from wedging the call.
        //
        // [a11y-recycle] Every node is recycled exactly once, at the
        // moment it is fully consumed: its match has been captured and
        // its children obtained via getChild(i) and queued. A child
        // obtained from getChild is a distinct AccessibilityNodeInfo,
        // so the parent no longer holds it — recycling the parent right
        // after queuing children is safe.
        val stack = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        val depthStack = ArrayDeque<Int>()
        // Roots belong to the caller (rootsForDisplay); they ride the
        // same stack and are recycled by the same pass — popped nodes in
        // the loop, unconsumed ones (incl. roots) in the drain below.
        for (r in roots) {
            stack.addLast(r)
            depthStack.addLast(0)
        }
        while (stack.isNotEmpty() && out.length() < 5) {
            val node = stack.removeLast()
            val d = depthStack.removeLast()
            if (d <= 60) {
                val matched = if (type == "node") {
                    node.text?.toString()?.contains(text) == true ||
                        node.contentDescription?.toString()?.contains(text) == true
                } else {
                    (node.className?.toString() ?: "").contains("Image", ignoreCase = true) ||
                        (node.contentDescription?.toString() ?: "").contains(text)
                }
                if (matched) out.put(nodeToMatchJson(node))
                // Queue this node's children first (they are separate
                // node objects, alive independent of the parent).
                for (i in 0 until node.childCount) {
                    runCatching { node.getChild(i) }.getOrNull()?.let { child ->
                        stack.addLast(child)
                        depthStack.addLast(d + 1)
                    }
                }
            }
            // Fully consumed: recycle (covers both children and depth-
            // bounded leaves; roots recycled here when popped).
            runCatching { node.recycle() }
        }
        // The 5-match cap can stop the walk early: drain whatever is
        // still queued (unconsumed children and unvisited roots) so
        // nothing from this traversal leaks.
        while (stack.isNotEmpty()) {
            runCatching { stack.removeLast().recycle() }
            depthStack.removeLast()
        }
        return out
    }

    /** The 5-field match shape: text, className, bounds{x,y,w,h}, clickX, clickY (center). */
    private fun nodeToMatchJson(n: android.view.accessibility.AccessibilityNodeInfo): JSONObject {
        val rect = android.graphics.Rect()
        n.getBoundsInScreen(rect)
        return JSONObject()
            .put("text", n.text?.toString() ?: n.contentDescription?.toString() ?: "")
            .put("className", n.className?.toString() ?: "")
            .put("bounds", JSONObject()
                .put("x", rect.left).put("y", rect.top)
                .put("w", rect.width()).put("h", rect.height()))
            .put("clickX", rect.centerX())
            .put("clickY", rect.centerY())
    }

    // ── selfcheck: the on-device truth table ──────────────────────────────

    /**
     * `selfcheck <displayId>` — the fastest honest answer to "is the
     * virtual screen actually usable?". It separates the three failures
     * that look identical in a screenshot: the display is not private
     * (displayGroupId<=0), it is asleep (state OFF), or the app spilled/never
     * produced a frame. `trusted=false` and `a11yVisible=false` are
     * warnings, not hard failures: a group-owning untrusted display can
     * still render in the background, and a11y can be restricted while
     * screenshots work. Group unreadable (ROM hides the field) is reported
     * as its own issue instead of being mistaken for a shared group.
     */
    private fun selfcheck(args: OffloadArgs): NativeOffloadResult {
        val id = args.positional.getOrNull(0)?.toIntOrNull()
            ?: return errEnvelope("INVALID_ARGS", "usage: $TOOL selfcheck <displayId>", args)
        val d = MinisAgentDisplayManager.get(id)
            ?: return vdNotFound(id, args)

        val pkg = MinisShellClient.launchedApp(id)
        val pinned: Boolean? = if (d is MinisShellAgentDisplay && pkg != null) {
            MinisShellClient.repinIfNeeded(id, pkg)
        } else null
        val black = d.isLastFrameBlack()
        val a11yVisible = runCatching {
            MinisAccessibilityService.getInstance()?.visibleDisplayIds()?.contains(id) ?: false
        }.getOrDefault(false)

        val issues = JSONArray()
        if (VdFlags.supportsOwnDisplayGroup(android.os.Build.VERSION.SDK_INT)) {
            when {
                d.displayGroupId == DISPLAY_GROUP_UNREADABLE -> issues.put("DISPLAY_GROUP_UNREADABLE")
                d.displayGroupId <= 0 -> issues.put("DISPLAY_GROUP_UNSHARED")
            }
        }
        if (d.displayState != Display.STATE_ON) issues.put("DISPLAY_ASLEEP")
        if (!d.hasFrameNow) issues.put("NO_FRAME")
        if (black == true) issues.put("BLACK_FRAME")
        if (pinned == false) issues.put("APP_SPILLED")

        return okEnvelope(
            JSONObject()
                .put("displayId", id)
                .put("exists", true)
                .put("trusted", d.trusted)
                .put("displayGroupId", d.displayGroupId)
                .put("displayState", stateName(d.displayState))
                .put("backgroundSafe", d.displayGroupId > 0 && d.displayState == Display.STATE_ON)
                .put("focusIsolated", d.trusted && (d.flags and VdFlags.FLAG_OWN_FOCUS) != 0)
                .put("hasFrame", d.hasFrameNow)
                .put("blackFrame", black)
                .put("settled", d.settled)
                .put("launchedApp", pkg ?: JSONObject.NULL)
                .put("pinned", pinned ?: JSONObject.NULL)
                .put("a11yVisible", a11yVisible)
                .put("issues", issues)
                .put("pass", issues.length() == 0),
            args,
        )
    }

    // ── envelope helpers (same shape as the sibling handlers) ─────────────

    private fun okEnvelope(payload: Any, args: OffloadArgs): NativeOffloadResult {
        val body = JSONObject().put("ok", true).put("data", payload).toString()
        return NativeOffloadResult(0, OffloadOutput.formatBody(body, args) + "\n")
    }

    private fun errEnvelope(code: String, message: String, args: OffloadArgs): NativeOffloadResult {
        val body = JSONObject().put("ok", false)
            .put("error", JSONObject().put("code", code).put("message", message)).toString()
        // M4: caller mistakes exit 2, runtime failures exit 1. CAPACITY and
        // SHELL_CREATION_FAILED are runtime states, so they stay 1.
        val exit = if (code in ARG_ERROR_CODES) 2 else 1
        return NativeOffloadResult(exit, OffloadOutput.formatBody(body, args) + "\n")
    }
}

/**
 * Leak-guard policy, separated from the Android calls so it is testable.
 *
 * The old rule treated `lastFrameAt() == null` as idle immediately. A
 * display created seconds ago (especially a long-running one whose app is
 * still starting) has no frame yet, so a concurrent `create` would release
 * it. A 60s creation grace makes "no frames yet" meaningfully different
 * from "used to produce frames, now dead".
 */
internal object VdIdlePolicy {
    const val CREATED_GRACE_MS = 60_000L

    fun isIdle(
        createdWallMs: Long,
        lastFrameNanos: Long?,
        nowWallMs: Long,
        /** Same clock as [lastFrameNanos]: `System.nanoTime()`. */
        nowNanos: Long,
        limitMs: Long,
    ): Boolean {
        val age = nowWallMs - createdWallMs
        if (lastFrameNanos == null) return age > CREATED_GRACE_MS
        return nowNanos - lastFrameNanos > limitMs * 1_000_000L
    }
}
