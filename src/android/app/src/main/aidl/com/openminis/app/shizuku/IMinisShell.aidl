/*
 * M1 Shizuku shell-host display service: binder interface for the privileged
 * user service that owns OpenMinis agent virtual displays (uid 2000 when
 * Shizuku was started via wireless debugging / USB debugging).
 *
 * Apache-2.0 attribution (Mika port):
 *
 * The subset of methods below and the `in Surface` parceling convention are
 * ported from wangzan101/Mika (Apache-2.0):
 *   - app/src/main/aidl/com/wangzan101/mika/shell/IMikaShell.aidl
 *     (createDisplay/releaseDisplay/injectTap/injectKey/runSystemCommand/
 *      identity/releaseAll, plus startAppInUser; trimmed to the display
 *     surface — no audio / clipboard / devtools / file policy).
 *
 * See THIRD_PARTY_LICENSES.md and docs/virtual-display-M1.md.
 */

package com.openminis.app.shizuku;

import android.os.Bundle;
import android.view.Surface;

/**
 * Implemented by {@code MinisShellHostService}, which Shizuku instantiates
 * (via reflection, in Shizuku's privileged app_process helper) and which the
 * Minis app reaches through {@code MinisShellClient}.
 *
 * <p>The {@code surface} parameter of {@code createDisplay} is a parceled
 * {@link Surface} — the app-side ImageReader surface — exactly as Mika does
 * in IMikaShell. The shell side hands it straight to
 * {@code DisplayManager.createVirtualDisplay}, so the app process must keep
 * the ImageReader alive for the whole lifetime of the display; frame pixels
 * land in the APP process, never on any physical screen.
 */
interface IMinisShell {
    /**
     * Create a PUBLIC virtual display owned by this service (shell uid).
     *
     * @param surface  parceled app-side ImageReader surface (kept open by caller)
     * @return the new displayId, or -1 when creation failed even after the
     *         trusted → untrusted downgrade retry
     */
    int createDisplay(in Surface surface, int width, int height, int dpi) = 1;

    /** Release one display created by {@link #createDisplay}. Idempotent. */
    void releaseDisplay(int displayId) = 2;

    /**
     * Launch an app component onto a display, in a (possibly secondary) user.
     *
     * @param component  "pkg/activity" or "pkg/.Activity"; a bare "pkg" means
     *                   "use the user's launcher intent". Cross-user
     *                   (secondary / dual-app) launches go through
     *                   ILauncherApps first, then IActivityTaskManager,
     *                   then `am start --user N --display D -n ...`.
     * @param userId     target user (0 = primary; 999-style = dual-app copy)
     * @return 0 = started · 1 = unknown/bad component · 2 = display is not
     *         ours (refused, e.g. the main display) · 3 = user not in the
     *         whitelist · 4 = all launch paths failed
     */
    int startAppInUser(int displayId, String component, int userId) = 3;

    /** Tap (x,y) on the display; falls back to `input -d <id> tap`. */
    boolean injectTap(int displayId, int x, int y) = 4;

    /**
     * Inject a key event on the display; falls back to
     * `input -d <id> keyevent <code>`. Device-level keys (power, volume,
     * home, ...) are refused by the host.
     */
    boolean injectKey(int displayId, int keyCode) = 5;

    /**
     * Type text on the display. ASCII goes through virtual-keyboard key
     * events (targeted at the launched app's uid on API 33+); characters
     * without a key mapping fall back to `input -d <id> text` (ASCII only —
     * CJK/Unicode text input is an M2 clipboard-paste path).
     */
    boolean injectText(int displayId, String text) = 6;

    /**
     * Run one shell command with shell privilege, optionally scoped to a
     * display. Returns a Bundle with `exitCode` (int) and `output` (String);
     * when {@code displayId >= 0} the command sees `MINIS_DISPLAY_ID` in its
     * environment. The display must be one this service created.
     */
    Bundle runSystemCommand(int displayId, String command) = 7;

    /** {@code [uid, pid]} of the service process — uid 2000 when Shizuku
     *  runs in shell mode; the app uses it to verify it talks to the right
     *  helper (cf. IMikaShell.identity). */
    int[] identity() = 8;

    /** Release every display and stop all keep-awake loops. */
    void releaseAll() = 9;

    /**
     * IActivityTaskManager.moveRootTaskToDisplay on the shell's task manager;
     * falls back to `am display move-stack`. false when task unknown or
     * move failed.
     */
    boolean moveTask(int taskId, int displayId) = 10;

    /** The display holding task [taskId]; -1 when the task no longer exists. */
    int displayOfTask(int taskId) = 11;

    /** taskId of the most-recent task on [displayId]; -1 when the display has no tasks. */
    int topTaskId(int displayId) = 12;

    /** Package of the task's top activity (else base activity); null when unknown. */
    String packageOfTask(int taskId) = 13;

    /**
     * Every task on virtual display [displayId], most-recent first.
     * Bundle keys: taskIds=int[], packages=String[], visible=boolean[].
     * null when [displayId] is not one of our displays.
     */
    Bundle listTasksOn(int displayId) = 14;

    /**
     * Is [packageName] VISIBLE on the main screen? true = user has it in
     * front. fail-closed: true when main-screen task list unreadable.
     */
    boolean visibleOnMainScreen(String packageName, int userId) = 15;

    /**
     * Re-pin guard: if [packageName]'s task is not on [displayId], move it
     * back.
     * - task already on [displayId] → true
     * - task VISIBLE on main screen → false (user has it; don't steal)
     * - task hidden on main / anywhere → moveTask back → confirm → true/false
     * - task gone entirely → false
     */
    boolean repinIfNeeded(int displayId, String packageName) = 16;

    /**
     * The package name of the app most recently started on [displayId]
     * (via {@link #startAppInUser}), or null when nothing was launched
     * there yet.
     *
     * <p>Added after the M1 interface shipped: an older helper process
     * has no implementation for this transaction code; its Stub falls
     * through to the default unknown-transaction path and unparcels null, so callers treat null as "unknown" and
     * fall back to a package-less label.
     */
    String launchedApp(int displayId) = 17;

    /**
     * Why the last {@link #createDisplay} returned -1, or null after a
     * success. Added with the group-0 refusal: "SHELL_CREATION_FAILED" is
     * too coarse to tell a missing permission from a group-0 fallback.
     */
    String lastCreateError() = 18;

    /**
     * Remove every task on [displayId] (never display 0); returns the
     * number removed. Called by release and by the app before releasing an
     * in-process display, because DESTROY_CONTENT_ON_REMOVAL leaves task/
     * window rows behind on some ROMs.
     */
    int removeTasksOn(int displayId) = 19;

    /**
     * User id of the app most recently started on [displayId] via
     * {@link #startAppInUser}; -1 when nothing was launched there. Used to
     * return A11Y_CROSS_USER_BLIND instead of a misleading empty node tree.
     */
    int launchedUser(int displayId) = 20;

    /**
     * Record an `am start` performed outside {@link #startAppInUser}, so a
     * later `run` can prove the top task's user before reusing the display.
     * Ignored unless [displayId] is one this service created.
     */
    void noteLaunched(int displayId, String packageName, int userId) = 21;

    /**
     * The authoritative DisplayInfo.displayGroupId of a display this service
     * created, read as shell uid (hidden-API access, unlike the app process).
     *
     * <p>Added for B3: the app's own reflection returns the "unreadable"
     * sentinel -1 on many ROMs, which is indistinguishable from AOSP's
     * DEFAULT_DISPLAY_GROUP (-1) and made every private display look shared.
     *
     * @return the group id (>0 for a private group, -1 for the default group),
     *         or {@code Integer.MIN_VALUE} when the display is not ours or the
     *         field cannot be read.
     */
    int displayGroupId(int displayId) = 22;
}
