/*
 * M1 — app-side bridge to the Shizuku shell-host display service
 * ([MinisShellHostService]).
 *
 * UserService access (technical notes, see docs/virtual-display-M1.md):
 *
 * OpenMinis depends on `dev.rikka.shizuku:api` + `:provider` (v13.1.5) — NOT
 * the legacy `com.schizukadev:shizuku` v10 library. In v13 the privileged
 * "user service" is a first-class part of `rikka.shizuku.Shizuku`:
 *
 *   1. Shizuku's server (started via wireless/USB debugging → shell uid
 *      2000; via root → system uid) spawns a privileged `app_process`
 *      helper that instantiates [MinisShellHostService] by class name from
 *      the Minis APK (dual @Keep constructors) and runs it in a process
 *      named `com.openminis.app:shizuku` with shell privilege.
 *   2. The app calls `Shizuku.bindUserService(UserServiceArgs, conn)`;
 *      Shizuku's `ShizukuServiceConnection` delivers the host binder to
 *      `conn.onServiceConnected`, where it is unwrapped with
 *      `IMinisShell.Stub.asInterface(...)`.
 *   3. NO `<service>` entry is required in AndroidManifest — the class is
 *      loaded by reflection inside Shizuku's own helper process, not
 *      started via ActivityManager. (The official Shizuku sample declares a
 *      manifest service only for its *legacy* helper path; the v13
 *      starter path used here does not.) What IS required: R8 must not
 *      rename/shrink [MinisShellHostService] or the generated
 *      `IMinisShell` — see `proguard-rules.pro`.
 *
 * User-side prerequisites are exactly P0's: Shizuku installed and started
 * (`android-shizuku-cli service status` → state READY, uid 2000 when
 * started via wireless/USB debugging) and the app authorized in Shizuku
 * (Settings → Shizuku permission). The user service reuses that same
 * grant — no extra permission request on first use. `Shizuku.requestPermission(...)`
 * is the app-level permission flow (same request codes as P0's
 * `ShizukuBackend`).
 */

package com.openminis.app.shizuku

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.view.Surface
import com.openminis.app.BuildConfig
import com.openminis.app.display.MinisAgentDisplayManager
import com.openminis.app.logging.AppLogger
import com.openminis.app.offload.ShizukuManager
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One-process registry of the shell-host binder. All access is
 * synchronized: Shizuku's `onServiceConnected` fires on the app's main
 * thread while CLI calls come in on binder/handler threads.
 */
object MinisShellClient {

    private const val TAG = "MinisShellClient"

    /**
     * Bump whenever the host's AIDL surface or flag behaviour changes:
     * Shizuku recreates user services whose version differs from the
     * running one (ShizukuUserServiceManager's apk-changed handling).
     */
    private const val HOST_VERSION = 5

    @Volatile
    private var shell: IMinisShell? = null
    @Volatile
    private var lastError: String? = null
    // Serialize bind attempts, but never hold the callback lock while waiting for the latch.
    private val bindLock = Any()
    private val lock = Any()
    private var connection: ServiceConnection? = null

    /**
     * True when a live [IMinisShell] binder is in hand (or can be reached
     * on demand). Cheap probe: an identity() round-trip — if the helper
     * process died, Shizuku has already nulled our [shell] via
     * onServiceDisconnected.
     */
    fun isUsable(): Boolean {
        if (shell != null) return true
        val snap = ShizukuManager.snapshot.value.state
        if (snap != ShizukuManager.State.READY) {
            lastError = "Shizuku not READY (state=$snap) — start it in the Shizuku app (wireless/USB debugging = shell uid 2000)"
            return false
        }
        return ensureShell(timeoutMs = 1_000) != null
    }

    /** Last failure reason for `isUsable()`/call paths — for CLI error envelopes. */
    fun lastError(): String? = lastError

    /**
     * Ensure a live host binder. Blocks up to [timeoutMs] waiting for
     * Shizuku's onServiceConnected (first start spawns the helper
     * process: slow). Returns the interface or null (see [lastError]).
     */
    fun ensureShell(timeoutMs: Long = 10_000): IMinisShell? = synchronized(bindLock) {
        shell?.let {
            lastError = null
            return@synchronized it
        }
        if (!ShizukuManager.isReady()) {
            lastError = "Shizuku not READY (state=${ShizukuManager.snapshot.value.state})"
            return@synchronized null
        }
        // Shizuku < v12 has no user-service support.
        val shizukuVersion = runCatching { Shizuku.getVersion() }.getOrDefault(0)
        if (shizukuVersion < 12) {
            lastError = "Shizuku v$shizukuVersion is too old for user services (need >= 12)"
            return@synchronized null
        }
        val args = userServiceArgs()
        val latch = CountDownLatch(1)
        val conn = object : ServiceConnection {
            private var boundHost: IMinisShell? = null

            private fun disconnected(host: IMinisShell) {
                synchronized(lock) {
                    if (boundHost === host) boundHost = null
                    // An old death recipient must not clear a newer connection.
                    if (shell === host) {
                        shell = null
                        lastError = "shell-host disconnected"
                    }
                }
                MinisAgentDisplayManager.onShellDisconnected(host)
            }

            override fun onServiceConnected(name: ComponentName?, service: IBinder) {
                try {
                    val host = IMinisShell.Stub.asInterface(service) ?: return
                    synchronized(lock) {
                        if (connection !== this) return
                        service.linkToDeath(object : IBinder.DeathRecipient {
                            override fun binderDied() = disconnected(host)
                        }, 0)
                        boundHost = host
                        shell = host
                        lastError = null
                    }
                } catch (e: RemoteException) {
                    AppLogger.warning(TAG, "shell host died during bind: ${e.message}")
                } finally {
                    latch.countDown()
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(lock) { boundHost }?.let(::disconnected)
            }
        }
        synchronized(lock) { connection = conn }
        val failure = runCatching { Shizuku.bindUserService(args, conn) }.exceptionOrNull()
        if (failure != null) {
            lastError = "Shizuku.bindUserService failed: ${failure.message}"
            AppLogger.warning(TAG, "bindUserService failed: ${lastError}")
            return@synchronized null
        }
        // bindUserService starts (or reuses) the user service and reports
        // "connected" asynchronously on the main thread.
        val delivered = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        val result = shell
        if (result == null) {
            val msg = if (delivered) "binder received but not an IMinisShell"
                else "timed out (${timeoutMs}ms) waiting for the shell host to come up"
            lastError = msg
            AppLogger.warning(TAG, msg)
            return@synchronized null
        }
        val identity = runCatching { result.identity() }.getOrNull()
        AppLogger.info(
            TAG,
            "shell host connected: uid=${identity?.get(0)} pid=${identity?.get(1)} shizuku=$shizukuVersion",
        )
        result
    }

    // ── display surface (each: -1 / false / null when unreachable) ───────

    internal fun isCurrentHost(host: IMinisShell): Boolean = shell === host && host.asBinder().isBinderAlive

    internal fun createDisplay(s: IMinisShell, surface: Surface, width: Int, height: Int, dpi: Int): Int {
        val id = runCatching { s.createDisplay(surface, width, height, dpi) }
            .onFailure { lastError = "createDisplay binder call failed: ${it.message}" }
            .getOrDefault(-1)
        if (id < 0) {
            // The host knows WHY (missing permission vs group-0 refusal);
            // "SHELL_CREATION_FAILED" alone sends users to the wrong fix.
            runCatching { s.lastCreateError() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { lastError = it }
        }
        return id
    }

    internal fun releaseDisplay(s: IMinisShell, displayId: Int) {
        // Never rebind on release: another host may already own this recycled id.
        if (!s.asBinder().isBinderAlive) return
        runCatching { s.releaseDisplay(displayId) }
            .onFailure { AppLogger.warning(TAG, "releaseDisplay($displayId) failed: ${it.message}") }
    }

    fun startAppInUser(displayId: Int, component: String, userId: Int): Int {
        val s = ensureShell() ?: return -1
        return runCatching { s.startAppInUser(displayId, component, userId) }
            .onFailure { lastError = "startAppInUser binder call failed: ${it.message}" }
            .getOrDefault(-1)
    }

    fun injectTap(displayId: Int, x: Int, y: Int): Boolean {
        val s = ensureShell() ?: return false
        return runCatching { s.injectTap(displayId, x, y) }
            .onFailure { AppLogger.warning(TAG, "injectTap binder call failed: ${it.message}") }
            .getOrDefault(false)
    }

    fun injectKey(displayId: Int, keyCode: Int): Boolean {
        val s = ensureShell() ?: return false
        return runCatching { s.injectKey(displayId, keyCode) }
            .onFailure { AppLogger.warning(TAG, "injectKey binder call failed: ${it.message}") }
            .getOrDefault(false)
    }

    fun injectText(displayId: Int, text: String): Boolean {
        val s = ensureShell() ?: return false
        return runCatching { s.injectText(displayId, text) }
            .onFailure { AppLogger.warning(TAG, "injectText binder call failed: ${it.message}") }
            .getOrDefault(false)
    }

    fun runSystemCommand(displayId: Int, command: String): Bundle? {
        val s = ensureShell() ?: return null
        return runCatching { s.runSystemCommand(displayId, command) }
            .onFailure { AppLogger.warning(TAG, "runSystemCommand binder call failed: ${it.message}") }
            .getOrNull()
    }

    // ── task repin surface (HOST_VERSION 2; older helpers lack these) ────

    /** Move [taskId] onto [displayId]; false when unreachable or moved back nowhere. */
    fun moveTask(taskId: Int, displayId: Int): Boolean {
        val s = shell ?: return false
        return runCatching { s.moveTask(taskId, displayId) }
            .onFailure { lastError = "moveTask binder call failed: ${it.message}" }
            .getOrDefault(false)
    }

    /** Which display holds [taskId]; -1 when gone or unreachable. */
    fun displayOfTask(taskId: Int): Int {
        val s = shell ?: return -1
        return runCatching { s.displayOfTask(taskId) }
            .onFailure { lastError = "displayOfTask binder call failed: ${it.message}" }
            .getOrDefault(-1)
    }

    /** Most-recent taskId on [displayId]; -1 when empty or unreachable. */
    fun topTaskId(displayId: Int): Int {
        val s = shell ?: return -1
        return runCatching { s.topTaskId(displayId) }
            .onFailure { lastError = "topTaskId binder call failed: ${it.message}" }
            .getOrDefault(-1)
    }

    /** Package owning [taskId]; null when unknown or unreachable. */
    fun packageOfTask(taskId: Int): String? {
        val s = shell ?: return null
        return runCatching { s.packageOfTask(taskId) }
            .onFailure { lastError = "packageOfTask binder call failed: ${it.message}" }
            .getOrNull()
    }

    /** Task list on [displayId] (taskIds/packages/visible arrays); null when not ours. */
    fun listTasksOn(displayId: Int): Bundle? {
        val s = shell ?: return null
        return runCatching { s.listTasksOn(displayId) }
            .onFailure { lastError = "listTasksOn binder call failed: ${it.message}" }
            .getOrNull()
    }

    /** Tri-state so the caller can name SHIZUKU_NOT_READY instead of a false APP_VISIBLE_ON_MAIN. */
    enum class MainScreenUse { IN_USE, FREE, UNKNOWN }

    /**
     * Whether [packageName] is VISIBLE on the main screen. Unlike the old
     * `visibleOnMainScreen` boolean, UNKNOWN is distinct from IN_USE: a
     * missing binder is not evidence that the user has the app open, and
     * turning it into APP_VISIBLE_ON_MAIN hid the real blocker.
     */
    fun mainScreenUse(packageName: String, userId: Int): MainScreenUse {
        // Bind on demand: the first `launch` of a session arrives before
        // anything else has started the shell host, and the old `shell ?:
        // return true` made every such launch fail 100% of the time.
        val s = ensureShell(timeoutMs = 2_000) ?: return MainScreenUse.UNKNOWN
        return runCatching {
            if (s.visibleOnMainScreen(packageName, userId)) MainScreenUse.IN_USE else MainScreenUse.FREE
        }.onFailure {
            lastError = "visibleOnMainScreen binder call failed: ${it.message}"
        }.getOrDefault(MainScreenUse.UNKNOWN)
    }

    /**
     * Boolean compatibility wrapper. fail-closed: UNKNOWN counts as true
     * (do not force-stop a package when the task list is unreadable).
     */
    fun visibleOnMainScreen(packageName: String, userId: Int): Boolean =
        mainScreenUse(packageName, userId) != MainScreenUse.FREE

    /** Re-pin [packageName]'s task back onto [displayId]; false when unreachable. */
    fun repinIfNeeded(displayId: Int, packageName: String): Boolean {
        val s = ensureShell(timeoutMs = 2_000) ?: return false
        return runCatching { s.repinIfNeeded(displayId, packageName) }
            .onFailure { lastError = "repinIfNeeded binder call failed: ${it.message}" }
            .getOrDefault(false)
    }

    /**
     * [T-vd-island-resident] The package most recently launched on
     * [displayId] (the resident island's subtitle), or null when the
     * display is unknown, no app was started on it, the host is not
     * bound, or the running helper predates the method. Deliberately
     * does NOT [ensureShell] a fresh 10 s bind just to read a label.
     */
    fun launchedApp(displayId: Int): String? {
        val s = shell ?: return null
        return runCatching { s.launchedApp(displayId) }
            .onFailure { AppLogger.warning(TAG, "launchedApp($displayId) binder call failed: ${it.message}") }
            .getOrNull()
    }

    /** User id of the app last launched on [displayId]; -1 when unknown/unreachable. */
    fun launchedUser(displayId: Int): Int {
        val s = shell ?: return -1
        return runCatching { s.launchedUser(displayId) }
            .onFailure { AppLogger.warning(TAG, "launchedUser($displayId) binder call failed: ${it.message}") }
            .getOrDefault(-1)
    }

    /**
     * B3: authoritative displayGroupId for a display the host created.
     * Null when the helper is unreachable, the AIDL method is missing
     * (HOST_VERSION < 5) or the ROM hides the field from shell uid too.
     */
    internal fun displayGroupId(s: IMinisShell, displayId: Int): Int? {
        return runCatching { s.displayGroupId(displayId) }
            .onFailure { AppLogger.warning(TAG, "displayGroupId($displayId) binder call failed: ${it.message}") }
            .getOrNull()
            ?.takeUnless { it == Int.MIN_VALUE }
    }

    /**
     * Record an `am start` done through the Shizuku shell so a later `run`
     * can prove which user owns the top task before reusing the display.
     * Best-effort: an older helper without transaction 21 just leaves
     * launchedUser at -1, and the reuse policy refuses the display.
     */
    fun noteLaunched(displayId: Int, packageName: String, userId: Int) {
        val s = shell ?: return
        runCatching { s.noteLaunched(displayId, packageName, userId) }
            .onFailure { AppLogger.warning(TAG, "noteLaunched($displayId) binder call failed: ${it.message}") }
    }

    /** Re-pin the last app launched on [displayId]; null when there is none / unreachable. */
    fun repinLaunched(displayId: Int): Boolean? {
        val pkg = launchedApp(displayId) ?: return null
        return repinIfNeeded(displayId, pkg)
    }

    /**
     * Remove every task left on [displayId]; returns the count (0 when the
     * host is unreachable or nothing was there). Never touches display 0.
     */
    fun removeTasksOn(displayId: Int): Int {
        val s = shell ?: return 0
        return runCatching { s.removeTasksOn(displayId) }
            .onFailure { AppLogger.warning(TAG, "removeTasksOn($displayId) binder call failed: ${it.message}") }
            .getOrDefault(0)
    }

    /** Release every shell-host display (call on app teardown). */
    fun releaseAllDisplays() {
        val s = shell ?: return
        runCatching { s.releaseAll() }
            .onFailure { AppLogger.warning(TAG, "releaseAll binder call failed: ${it.message}") }
    }

    /**
     * Stop tracking the binder (unbinds the connection WITHOUT killing
     * the helper: `remove = false`, so the displays stay alive for the
     * next bind; use [releaseAllDisplays] first if they should die).
     */
    fun detach() {
        synchronized(lock) {
            connection?.let { conn ->
                runCatching { Shizuku.unbindUserService(userServiceArgs(), conn, false) }
                    .onFailure { t -> AppLogger.warning(TAG, "unbindUserService failed: ${t.message}") }
            }
            shell = null
            connection = null
        }
    }

    private fun userServiceArgs(): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, MinisShellHostService::class.java.name),
        )
            // daemon(false): the helper stops when the app process dies,
            // so no orphan display owner survives app restarts (Mika's
            // choice; its own restore-wish machinery is intentionally not
            // ported).
            .daemon(false)
            .processNameSuffix("shizuku")
            .version(HOST_VERSION)
}
