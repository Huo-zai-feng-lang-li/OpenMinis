package com.openminis.app.sandbox.offload

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import com.openminis.app.display.MinisAgentDisplayManager
import com.openminis.app.logging.AppLogger
import com.openminis.app.offload.ShizukuManager
import com.openminis.app.sandbox.NativeOffloadHandler
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import org.json.JSONArray
import org.json.JSONObject

/**
 * T322: `android-shizuku-cli` — full CLI surface from the design doc.
 *
 * Routes argv through [ShizukuManager.runProcess], which executes
 * privileged shell tools (`pm`, `am`, `cmd`, `settings`, `dumpsys`,
 * `input`, `wm`, `appops`) inside the Shizuku service's process (uid
 * 2000 with adb-startup, uid 0 with root-startup). This is exactly the
 * same surface area `adb shell` provides — so any subcommand a developer
 * could run from a USB-tethered laptop is now reachable from inside the
 * agent's sandboxed shell, without launching the device's settings UI.
 *
 * Subcommand groups (12, per design doc):
 *   package      list / info / install / uninstall / enable / disable / clear / path
 *   permission   list / grant / revoke / appops
 *   activity     start / force-stop / kill / broadcast / top
 *   display      list / set / reset
 *   settings     get / set / delete / list
 *   user         list / create / remove / switch / start / stop
 *   network      restrict / allow / stats
 *   input        tap / swipe / key / text
 *   notification list / dismiss / channel
 *   file         ls / pull / push / rm
 *   device       info / battery / usage
 *   service      status / ping
 *
 * All subcommands honor the project-wide `--compact` / `-q` / `--quiet`
 * flags via [OffloadOutput.formatBody], and `--format json|text|csv`
 * (text is the default; csv is wired only on `package list`).
 */
class ShizukuOffloadHandler(private val context: Context) : NativeOffloadHandler {

    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        val argv = request.argv.drop(1)
        // Top-level help / version short-circuits — no Shizuku dependency.
        // A bare invocation is a usage error (M4: 2 = bad arguments); only an
        // explicit `--help` / `help` is a successful help request.
        if (argv.isEmpty()) return NativeOffloadResult(EXIT_INVALID_ARGS, HELP)
        if (argv[0] == "--help" || argv[0] == "-h" || argv[0] == "help") {
            return ok(HELP)
        }
        if (argv[0] == "--version") return ok("android-shizuku-cli 1.0 (T322)")

        val group = argv[0]
        val rest = argv.drop(1)
        val args = OffloadArgs(rest, shortValueFlags = SHORT_VALUE_FLAGS)

        // M11: `--help` is pure help at any position. `display set --help`
        // used to run `wm` (with no size it silently did nothing), and
        // `device usage --help` ran a full dumpsys. `exec` is a raw
        // passthrough and must keep `ls --help` meaning the real ls.
        if (group != "exec" && args.hasFlag("help", "h")) {
            return ok(groupHelp(group, rest))
        }

        if (group != "exec") {
            // M3: reject flags this CLI never documents instead of silently
            // ignoring them (`display list --bogus` used to succeed).
            val unknown = args.flagNames - KNOWN_FLAGS
            if (unknown.isNotEmpty()) {
                return errEnvelope(
                    "INVALID_ARGS",
                    "unknown flag${if (unknown.size > 1) "s" else ""}: " +
                        unknown.sorted().joinToString(", ") { "--$it" } +
                        ". Run `android-shizuku-cli $group --help`.",
                    args,
                )
            }
            // M3: `--user` / `--display` must name something that exists.
            args.get("user")?.let { raw ->
                val id = raw.toIntOrNull()
                    ?: return errEnvelope("INVALID_ARGS", "--user expects a numeric user id (got '$raw')", args)
                if (id < 0) return errEnvelope("INVALID_ARGS", "--user must be >= 0 (got $id)", args)
                if (!userExists(id)) return errEnvelope("USER_NOT_FOUND", "no Android user with id $id", args)
            }
            args.get("display")?.let { raw ->
                val id = raw.toIntOrNull()
                    ?: return errEnvelope("INVALID_ARGS", "--display expects a numeric display id (got '$raw')", args)
                if (id < 0) return errEnvelope("INVALID_ARGS", "--display must be >= 0 (got $id)", args)
                if (!displayExists(id)) return errEnvelope("DISPLAY_NOT_FOUND", "no display $id", args)
            }
        }

        // `service ping/status` reports state without requiring READY.
        if (group == "service") return handleService(rest, args)

        // T330: tri-state agent gate via OffloadPermissionManager. ASK_ONCE
        // pops a UI dialog and resumes when the user responds; "Always
        // Allow" upgrades the stored level to BYPASS for next time. See
        // OffloadGate for the sync→suspend rationale (handler interface
        // is sync, manager API is suspend).
        if (!OffloadGate.allow("shizuku_cli", "android-shizuku-cli", request)) {
            return errEnvelope(
                "PERMISSION_DENIED",
                "Agent is not allowed to use android-shizuku-cli. Open Settings → Permissions → Integrations to change.",
                args,
            )
        }

        // Every other group needs binder + permission.
        ShizukuManager.refresh()
        when (val st = ShizukuManager.snapshot.value.state) {
            ShizukuManager.State.NOT_INSTALLED ->
                return errEnvelope("SERVICE_NOT_RUNNING", "Shizuku is not installed. Open Settings → Permissions → Shizuku.", args)
            ShizukuManager.State.NOT_RUNNING ->
                return errEnvelope("SERVICE_NOT_RUNNING", "Shizuku service is not running. Start it via adb or root, then retry.", args)
            ShizukuManager.State.NEED_PERMISSION ->
                return errEnvelope("PERMISSION_DENIED", "Minis is not authorized for Shizuku. Grant permission in Settings → Permissions → Shizuku.", args)
            ShizukuManager.State.READY -> { /* fall through */ }
        }

        return try {
            when (group) {
                "package" -> handlePackage(rest, args)
                "permission" -> handlePermission(rest, args)
                "activity" -> handleActivity(rest, args)
                "display" -> handleDisplay(rest, args)
                "settings" -> handleSettings(rest, args)
                "user" -> handleUser(rest, args)
                "network" -> handleNetwork(rest, args)
                "input" -> handleInput(rest, args)
                "notification" -> handleNotification(rest, args)
                "file" -> handleFile(rest, args)
                "device" -> handleDevice(rest, args)
                "exec" -> handleExec(rest, args)
                else -> errEnvelope(
                    "INVALID_ARGS",
                    "android-shizuku-cli: unknown subcommand '$group'.\n" +
                        "  - Try `android-shizuku-cli exec $group ${rest.joinToString(" ")}` to run as a raw shell command.\n" +
                        "  - Run `android-shizuku-cli --help` to see available subcommands.",
                    args,
                )
            }
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "group=$group failed: ${t.message}")
            errEnvelope("OPERATION_FAILED", t.message ?: "unknown", args)
        }
    }

    /** M11: `--help` at any position prints this group's (and subcommand's) help. */
    private fun groupHelp(group: String, rest: List<String>): String {
        val base = when (group) {
            "package" -> PACKAGE_HELP
            "permission" -> PERMISSION_HELP
            "activity" -> ACTIVITY_HELP
            "display" -> DISPLAY_HELP
            "settings" -> SETTINGS_HELP
            "user" -> USER_HELP
            "network" -> NETWORK_HELP
            "input" -> INPUT_HELP
            "notification" -> NOTIFICATION_HELP
            "file" -> FILE_HELP
            "device" -> DEVICE_HELP
            "service" -> SERVICE_HELP
            else -> HELP
        }
        val sub = rest.firstOrNull { !it.startsWith("-") }
        val extra = when ("$group:$sub") {
            "activity:start" -> ACTIVITY_START_USAGE
            "display:set", "display:reset" -> DISPLAY_SET_USAGE
            else -> null
        }
        return if (extra == null) base else base.trimEnd() + "\n" + extra
    }

    // ─── Group: service ────────────────────────────────────────────────────
    private fun handleService(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: "status"
        val snap = ShizukuManager.snapshot.value
        return when (sub) {
            "status" -> {
                val data = JSONObject()
                    .put("state", snap.state.name)
                    .put("running", snap.state == ShizukuManager.State.READY ||
                        snap.state == ShizukuManager.State.NEED_PERMISSION)
                    .put("authorized", snap.state == ShizukuManager.State.READY)
                    .put("version", snap.version)
                    .put("uid", snap.uid)
                    .put("startup_type", when (snap.uid) { 0 -> "root"; 2000 -> "adb"; else -> "unknown" })
                okEnvelope(data, args)
            }
            "ping" -> {
                if (snap.state == ShizukuManager.State.READY) {
                    ok("OK Shizuku service is running (uid=${snap.uid}, version=${snap.version})\n")
                } else {
                    NativeOffloadResult(1, "FAIL Shizuku service is not READY (state=${snap.state})\n")
                }
            }
            "help", "--help", "-h" -> ok(SERVICE_HELP)
            else -> unknownSubcommand("service", sub, args)
        }
    }

    // ─── Group: package ────────────────────────────────────────────────────
    private fun handlePackage(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(PACKAGE_HELP)
        return when (sub) {
            "list" -> packageList(args)
            "info" -> packageInfo(args.positional.getOrNull(1), args)
            "install" -> packageInstall(args.positional.getOrNull(1), args)
            "uninstall" -> packageUninstall(args.positional.getOrNull(1), args)
            "enable" -> packageEnableDisable(args.positional.getOrNull(1), args, enable = true)
            "disable" -> packageEnableDisable(args.positional.getOrNull(1), args, enable = false)
            "clear" -> packageClear(args.positional.getOrNull(1), args)
            "path" -> packagePath(args.positional.getOrNull(1), args)
            "help", "--help", "-h" -> ok(PACKAGE_HELP)
            else -> unknownSubcommand("package", sub, args)
        }
    }

    private fun packageList(args: OffloadArgs): NativeOffloadResult {
        val cmd = mutableListOf("pm", "list", "packages")
        if (args.hasFlag("system")) cmd.add("-s")
        if (args.hasFlag("third-party", "3")) cmd.add("-3")
        if (args.hasFlag("disabled")) cmd.add("-d")
        args.get("user")?.let { cmd.addAll(listOf("--user", it)) }
        args.get("filter")?.let { cmd.add(it) }
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        if (r.exitCode != 0) return errEnvelope("OPERATION_FAILED", failMessage(r), args)
        val pkgs = r.stdout.lineSequence()
            .map { it.removePrefix("package:") }
            .filter { it.isNotBlank() }
            .toList()
        if (args.get("format") == "json") {
            val arr = JSONArray()
            for (p in pkgs) arr.put(JSONObject().put("packageName", p))
            return okEnvelope(arr, args)
        }
        if (args.get("format") == "csv") {
            val csv = "packageName\n" + pkgs.joinToString("\n")
            return ok(csv + "\n")
        }
        return ok(pkgs.joinToString("\n") + if (pkgs.isEmpty()) "" else "\n")
    }

    private fun packageInfo(pkg: String?, args: OffloadArgs): NativeOffloadResult {
        if (pkg.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "package info <packageName>", args)
        val cmd = mutableListOf("dumpsys", "package", pkg)
        val r = ShizukuManager.runProcess(cmd.toTypedArray(), timeoutMs = 10_000)
        // `dumpsys package <unknown>` exits 0 with "Unable to find package: …"
        // — the old code passed that through as packageName-only success.
        if (r.exitCode != 0 || r.stdout.contains("Unable to find package")) {
            return errEnvelope("PACKAGE_NOT_FOUND", failMessage(r, "dumpsys package $pkg"), args)
        }
        val d = parseDumpsysPackage(r.stdout, pkg)
        return okEnvelope(d, args)
    }

    private fun packageInstall(apk: String?, args: OffloadArgs): NativeOffloadResult {
        if (apk.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "package install <apkPath>", args)
        val cmd = mutableListOf("pm", "install")
        if (args.hasFlag("replace", "r")) cmd.add("-r") else cmd.add("-r")  // default -r
        if (args.hasFlag("downgrade")) cmd.add("-d")
        if (args.hasFlag("grant-permissions")) cmd.add("-g")
        args.get("user")?.let { cmd.addAll(listOf("--user", it)) }
        cmd.add(apk)
        val r = ShizukuManager.runProcess(cmd.toTypedArray(), timeoutMs = 60_000)
        return if (r.exitCode == 0 && r.stdout.contains("Success")) {
            okEnvelope(JSONObject().put("installed", apk), args)
        } else {
            errEnvelope("OPERATION_FAILED", r.combined.ifBlank { "install failed" }, args)
        }
    }

    private fun packageUninstall(pkg: String?, args: OffloadArgs): NativeOffloadResult {
        if (pkg.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "package uninstall <packageName>", args)
        val cmd = mutableListOf("pm", "uninstall")
        if (args.hasFlag("keep-data", "k")) cmd.add("-k")
        args.get("user")?.let { cmd.addAll(listOf("--user", it)) }
        cmd.add(pkg)
        val r = ShizukuManager.runProcess(cmd.toTypedArray(), timeoutMs = 30_000)
        return if (r.exitCode == 0 && r.stdout.contains("Success")) {
            okEnvelope(JSONObject().put("uninstalled", pkg), args)
        } else {
            errEnvelope("OPERATION_FAILED", r.combined.ifBlank { "uninstall failed" }, args)
        }
    }

    private fun packageEnableDisable(pkg: String?, args: OffloadArgs, enable: Boolean): NativeOffloadResult {
        if (pkg.isNullOrBlank()) {
            return errEnvelope("INVALID_ARGS", "package ${if (enable) "enable" else "disable"} <packageName>", args)
        }
        val verb = if (enable) "enable" else "disable-user"
        val cmd = mutableListOf("pm", verb)
        args.get("user")?.let { cmd.addAll(listOf("--user", it)) }
        cmd.add(pkg)
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        return if (r.exitCode == 0) {
            okEnvelope(JSONObject().put("package", pkg).put("state", if (enable) "enabled" else "disabled"), args)
        } else {
            errEnvelope("OPERATION_FAILED", failMessage(r), args)
        }
    }

    private fun packageClear(pkg: String?, args: OffloadArgs): NativeOffloadResult {
        if (pkg.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "package clear <packageName>", args)
        val cmd: MutableList<String> = if (args.hasFlag("cache-only")) {
            mutableListOf("pm", "trim-caches", "1G")
        } else {
            mutableListOf("pm", "clear").apply {
                args.get("user")?.let { addAll(listOf("--user", it)) }
                add(pkg)
            }
        }
        val r = ShizukuManager.runProcess(cmd.toTypedArray(), timeoutMs = 15_000)
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("cleared", pkg), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun packagePath(pkg: String?, args: OffloadArgs): NativeOffloadResult {
        if (pkg.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "package path <packageName>", args)
        val r = ShizukuManager.runProcess(arrayOf("pm", "path", pkg))
        if (r.exitCode != 0) return errEnvelope("PACKAGE_NOT_FOUND", failMessage(r, "pm path $pkg"), args)
        val paths = r.stdout.lineSequence()
            .map { it.removePrefix("package:") }
            .filter { it.isNotBlank() }
            .toList()
        // `pm path` prints nothing and exits 0 when the package is absent.
        if (paths.isEmpty()) {
            return errEnvelope("PACKAGE_NOT_FOUND", "$pkg is not installed for the current user (pm path returned no APK)", args)
        }
        return if (args.get("format") == "json") okEnvelope(JSONArray(paths), args)
        else ok(paths.joinToString("\n") + "\n")
    }

    // ─── Group: permission ────────────────────────────────────────────────
    private fun handlePermission(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(PERMISSION_HELP)
        return when (sub) {
            "list" -> permissionList(args.positional.getOrNull(1), args)
            "grant" -> permissionGrantRevoke(args.positional.getOrNull(1), args.positional.getOrNull(2), args, grant = true)
            "revoke" -> permissionGrantRevoke(args.positional.getOrNull(1), args.positional.getOrNull(2), args, grant = false)
            "appops" -> permissionAppops(args.positional.drop(1), args)
            "help", "--help", "-h" -> ok(PERMISSION_HELP)
            else -> unknownSubcommand("permission", sub, args)
        }
    }

    private fun permissionList(pkg: String?, args: OffloadArgs): NativeOffloadResult {
        if (pkg.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "permission list <packageName>", args)
        val cmd = mutableListOf("dumpsys", "package", pkg)
        val r = ShizukuManager.runProcess(cmd.toTypedArray(), timeoutMs = 10_000)
        if (r.exitCode != 0) return errEnvelope("PACKAGE_NOT_FOUND", r.combined, args)
        val perms = parseDumpsysPermissions(r.stdout)
        val onlyGranted = args.hasFlag("granted")
        val onlyDenied = args.hasFlag("denied")
        val onlyDangerous = args.hasFlag("dangerous")
        val filtered = perms.filter { p ->
            (!onlyGranted || p.granted) &&
                (!onlyDenied || !p.granted) &&
                (!onlyDangerous || p.dangerous)
        }
        if (args.hasFlag("plain")) {
            val text = filtered.joinToString("\n") { "${if (it.granted) "✓" else "✗"} ${it.name}" }
            return ok(text + if (text.isNotEmpty()) "\n" else "")
        }
        // P2: default to a JSON envelope; --plain keeps the old human text.
        val granted = JSONArray()
        val denied = JSONArray()
        for (p in filtered) {
            if (p.granted) granted.put(p.name) else denied.put(p.name)
        }
        return okEnvelope(JSONObject().put("granted", granted).put("denied", denied), args)
    }

    private fun permissionGrantRevoke(pkg: String?, perm: String?, args: OffloadArgs, grant: Boolean): NativeOffloadResult {
        if (pkg.isNullOrBlank() || perm.isNullOrBlank()) {
            return errEnvelope("INVALID_ARGS", "permission ${if (grant) "grant" else "revoke"} <pkg> <permission>", args)
        }
        val cmd = mutableListOf("pm", if (grant) "grant" else "revoke")
        args.get("user")?.let { cmd.addAll(listOf("--user", it)) }
        cmd.add(pkg); cmd.add(perm)
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        return if (r.exitCode == 0) {
            okEnvelope(JSONObject().put("package", pkg).put("permission", perm).put("granted", grant), args)
        } else {
            errEnvelope("OPERATION_FAILED", failMessage(r), args)
        }
    }

    private fun permissionAppops(pos: List<String>, args: OffloadArgs): NativeOffloadResult {
        if (pos.size < 3) return errEnvelope("INVALID_ARGS", "permission appops <pkg> <op> <mode>", args)
        val (pkg, op, mode) = Triple(pos[0], pos[1], pos[2])
        val r = ShizukuManager.runProcess(arrayOf("appops", "set", pkg, op, mode))
        return if (r.exitCode == 0) {
            okEnvelope(JSONObject().put("package", pkg).put("op", op).put("mode", mode), args)
        } else {
            errEnvelope("OPERATION_FAILED", failMessage(r), args)
        }
    }

    // ─── Group: activity ──────────────────────────────────────────────────
    private fun handleActivity(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(ACTIVITY_HELP)
        return when (sub) {
            "start" -> activityStart(args)
            "force-stop" -> activityForceStop(args.positional.getOrNull(1), args)
            "kill" -> activityKill(args.positional.getOrNull(1), args)
            "broadcast" -> activityBroadcast(args.positional.getOrNull(1), args)
            "top" -> activityTop(args)
            "help", "--help", "-h" -> ok(ACTIVITY_HELP)
            else -> unknownSubcommand("activity", sub, args)
        }
    }

    private fun activityStart(args: OffloadArgs): NativeOffloadResult {
        // B1: accept both `am` short options (`-a`, `-n`, `-d`, `-c`, `-p`)
        // and the long spellings. `-c` is a CATEGORY in am; the component is
        // `-n`. The old code mapped `-c`/`--component` onto `-n`, which made
        // `-c android.intent.category.LAUNCHER` start a component named after
        // the category and fail with "No intent supplied".
        val action = args.get("action", "a")
        val data = args.get("data", "d")
        val pkg = args.get("package", "p")
        val component = args.get("component", "n")
        val category = args.get("category", "c")
        if (action == null && data == null && pkg == null && component == null) {
            return errEnvelope(
                "INVALID_ARGS",
                "activity start needs an intent: -a/--action, -n/--component, " +
                    "-d/--data or -p/--package.\n$ACTIVITY_START_USAGE",
                args,
            )
        }
        val cmd = mutableListOf("am", "start", "-W")
        action?.let { cmd.addAll(listOf("-a", it)) }
        data?.let { cmd.addAll(listOf("-d", it)) }
        category?.let { cmd.addAll(listOf("-c", it)) }
        pkg?.let { cmd.addAll(listOf("-p", it)) }
        component?.let { cmd.addAll(listOf("-n", it)) }
        args.get("user")?.let { cmd.addAll(listOf("--user", it)) }
        // P0 virtual display: `am start` natively accepts --display <id>
        // (the virtual display id from `android-vd-cli create`).
        args.get("display")?.let { cmd.addAll(listOf("--display", it)) }
        // Extras: --extra-string key=value (parser surfaces as values)
        for ((k, v) in extras(args, "extra-string")) {
            cmd.addAll(listOf("--es", k, v))
        }
        for ((k, v) in extras(args, "extra-int")) {
            cmd.addAll(listOf("--ei", k, v))
        }
        for ((k, v) in extras(args, "extra-bool")) {
            cmd.addAll(listOf("--ez", k, v))
        }
        val r = ShizukuManager.runProcess(cmd.toTypedArray(), timeoutMs = 15_000)
        return if (r.exitCode == 0) {
            // `am start -W` prints "Status: ok" / "Error: ..." and some
            // failures land on stderr while exit stays 0 — check both streams.
            if (r.combined.contains("Error:")) {
                errEnvelope("OPERATION_FAILED", sanitizeShellMessage(r.combined.ifBlank { r.stdout }), args)
            } else {
                okEnvelope(
                    JSONObject()
                        .put("status", "started")
                        .put("action", action)
                        .put("component", component)
                        .put("displayId", args.getInt("display") ?: 0)
                        .put("output", r.stdout.trim()),
                    args,
                )
            }
        } else {
            errEnvelope("OPERATION_FAILED", failMessage(r, "am start"), args)
        }
    }

    private fun activityForceStop(pkg: String?, args: OffloadArgs): NativeOffloadResult {
        if (pkg.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "activity force-stop <pkg>", args)
        val cmd = mutableListOf("am", "force-stop")
        args.get("user")?.let { cmd.addAll(listOf("--user", it)) }
        cmd.add(pkg)
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("stopped", pkg), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun activityKill(pkg: String?, args: OffloadArgs): NativeOffloadResult {
        if (pkg.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "activity kill <pkg>", args)
        val r = ShizukuManager.runProcess(arrayOf("am", "kill", pkg))
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("killed", pkg), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun activityBroadcast(action: String?, args: OffloadArgs): NativeOffloadResult {
        if (action.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "activity broadcast <action>", args)
        val cmd = mutableListOf("am", "broadcast", "-a", action)
        args.get("package")?.let { cmd.addAll(listOf("-p", it)) }
        args.get("component")?.let { cmd.addAll(listOf("-n", it)) }
        args.get("user")?.let { cmd.addAll(listOf("--user", it)) }
        for ((k, v) in extras(args, "extra-string")) cmd.addAll(listOf("--es", k, v))
        for ((k, v) in extras(args, "extra-int")) cmd.addAll(listOf("--ei", k, v))
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("broadcast", action).put("output", r.stdout), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun activityTop(args: OffloadArgs): NativeOffloadResult {
        val r = ShizukuManager.runProcess(arrayOf("dumpsys", "activity", "activities"), timeoutMs = 6_000)
        if (r.exitCode != 0) return errEnvelope("OPERATION_FAILED", failMessage(r), args)
        // M6: the record is `ActivityRecord{<hash> u<userId> pkg/cls t<task>}`.
        // The old regex required a bare integer where `u0` sits, so it never
        // matched on Android 12+ and always returned packageName=unknown.
        val m = TOP_RESUMED_ACTIVITY.find(r.stdout) ?: RESUMED_ACTIVITY.find(r.stdout)
            ?: return errEnvelope("NOT_FOUND", "no resumed activity (screen off, or no foreground app)", args)
        val obj = JSONObject()
            .put("packageName", m.groupValues[2])
            .put("activityName", m.groupValues[3])
            .put("userId", m.groupValues[1].toIntOrNull() ?: -1)
            .put("source", if (m.groups[0]?.value?.startsWith("topResumed") == true) "topResumedActivity" else "mResumedActivity")
        return okEnvelope(obj, args)
    }

    // ─── Group: display ───────────────────────────────────────────────────
    private fun handleDisplay(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(DISPLAY_HELP)
        return when (sub) {
            "list" -> displayList(args)
            "set" -> displaySet(args)
            "reset" -> displayReset(args)
            "help", "--help", "-h" -> ok(DISPLAY_HELP)
            else -> unknownSubcommand("display", sub, args)
        }
    }

    private fun displayList(args: OffloadArgs): NativeOffloadResult {
        val r = ShizukuManager.runProcess(arrayOf("dumpsys", "display"), timeoutMs = 6_000)
        if (r.exitCode != 0) return errEnvelope("OPERATION_FAILED", failMessage(r), args)
        // Parse "DisplayDeviceInfo" blocks; each contains "<id>" + width/height/density/refresh.
        val displays = JSONArray()
        val ids = displayIdsByName(r.stdout)
        val blockRegex = Regex("""DisplayDeviceInfo\{"[^"]*"[^}]*\}""")
        for (block in blockRegex.findAll(r.stdout)) {
            val text = block.value
            val w = Regex("""(\d+) x (\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
            val h = Regex("""(\d+) x (\d+)""").find(text)?.groupValues?.get(2)?.toIntOrNull()
            val dpi = Regex("""density (\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
            val rate = Regex("""(\d+(?:\.\d+)?) fps""").find(text)?.groupValues?.get(1)?.toDoubleOrNull()
            val rotation = Regex("""rotation (\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
            val name = Regex("""DisplayDeviceInfo\{"([^"]*)"""").find(text)?.groupValues?.get(1)
            val unique = Regex("""uniqueId="([^"]*)"""").find(text)?.groupValues?.get(1)
            // DisplayDeviceInfo itself has no id; the sibling DisplayInfo
            // block carries {name, uniqueId, displayId}. Match either key.
            val displayId = unique?.let { ids[it] }
                ?: name?.let { ids[it] }
                ?: Regex("""displayId[= ]+(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: -1
            displays.put(JSONObject()
                .put("displayId", displayId)
                .put("width", w ?: -1)
                .put("height", h ?: -1)
                .put("density", dpi ?: -1)
                .put("refreshRate", rate ?: -1.0)
                .put("rotation", rotation ?: 0))
        }
        return okEnvelope(displays, args)
    }

    /** Map DisplayInfo name / uniqueId to its displayId for [displayList]. */
    private fun displayIdsByName(dump: String): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (block in Regex("""DisplayInfo\{[^}]*\}""").findAll(dump)) {
            val text = block.value
            val id = Regex("""displayId[= ]+(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            Regex("""DisplayInfo\{"([^"]*)"""").find(text)?.groupValues?.get(1)?.let { out[it] = id }
            Regex("""uniqueId[= ]+"?([^",]+)"?""").find(text)?.groupValues?.get(1)?.let { out[it] = id }
        }
        return out
    }

    private fun displaySet(args: OffloadArgs): NativeOffloadResult {
        val target = resolveDisplayTarget(args, requireForce = true) ?: return displayTargetError(args)
        val w = args.getInt("width")
        val h = args.getInt("height")
        val density = args.getInt("density")
        if (density == null && (w == null || h == null)) {
            return errEnvelope("INVALID_ARGS", "display set needs --density and/or --width+--height.\n$DISPLAY_SET_USAGE", args)
        }
        if ((w == null) != (h == null)) {
            return errEnvelope("INVALID_ARGS", "display set --width and --height must be given together", args)
        }
        if ((w != null && w <= 0) || (h != null && h <= 0)) {
            return errEnvelope("INVALID_ARGS", "display set: width/height must be positive (got ${w}x${h})", args)
        }
        if (density != null && density <= 0) {
            return errEnvelope("INVALID_ARGS", "display set: density must be positive (got $density)", args)
        }
        val before = readDisplayMetrics(target)
        val changes = JSONArray()
        var failure: String? = null
        if (density != null) {
            val r = ShizukuManager.runProcess(arrayOf("wm", "density", "-d", target.toString(), density.toString()))
            if (r.exitCode == 0) {
                changes.put(JSONObject().put("field", "density").put("from", before.opt("density")).put("to", density))
            } else {
                failure = "density: ${sanitizeShellMessage(failMessage(r))}"
            }
        }
        if (w != null && h != null) {
            val r = ShizukuManager.runProcess(arrayOf("wm", "size", "-d", target.toString(), "${w}x$h"))
            if (r.exitCode == 0) {
                changes.put(JSONObject().put("field", "size").put("from", before.opt("size")).put("to", "${w}x$h"))
            } else {
                failure = listOfNotNull(failure, "size: ${sanitizeShellMessage(failMessage(r))}").joinToString("; ")
            }
        }
        if (failure != null) return errEnvelope("OPERATION_FAILED", failure, args)

        // R2: `wm size -d` returns 0 even when the ROM ignores the override
        // for a virtual display. Reporting the REQUESTED values as `after`
        // made this a fake success (before == after in the same payload).
        // Verify against the live DisplayInfo and refuse to claim a change we
        // cannot observe. A display that really resized passes immediately;
        // the short retry covers the async wm/display-config round trip.
        val afterWm = readDisplayMetrics(target)
        var actual = actualDisplayMetrics(target)
        var tries = 0
        while (tries < 4 && !metricsMatch(actual, w, h, density)) {
            Thread.sleep(100)
            actual = actualDisplayMetrics(target)
            tries++
        }
        if (!metricsMatch(actual, w, h, density)) {
            val observed = actual?.let { "${it.first} @ ${it.second}dpi" }
                ?: "unreadable"
            return errEnvelope(
                "NOT_SUPPORTED",
                "display $target did not change (still $observed). This ROM accepts " +
                    "`wm size/density -d` but ignores it for this display; recreate the " +
                    "virtual display with the requested size (`android-vd-cli create --w ... --h ...`) " +
                    "instead of reporting a change that did not happen.",
                args,
            )
        }
        val after = JSONObject(afterWm.toString())
        actual?.let {
            after.put("size", it.first)
            if (it.second > 0) after.put("density", it.second)
        }
        return okEnvelope(
            JSONObject()
                .put("displayId", target)
                .put("changes", changes)
                .put("before", before)
                .put("after", after),
            args,
        )
    }

    private fun displayReset(args: OffloadArgs): NativeOffloadResult {
        val target = resolveDisplayTarget(args) ?: return displayTargetError(args)
        val before = readDisplayMetrics(target)
        val r1 = ShizukuManager.runProcess(arrayOf("wm", "size", "-d", target.toString(), "reset"))
        val r2 = ShizukuManager.runProcess(arrayOf("wm", "density", "-d", target.toString(), "reset"))
        return if (r1.exitCode == 0 && r2.exitCode == 0) {
            okEnvelope(
                JSONObject()
                    .put("displayId", target)
                    .put("reset", true)
                    .put("before", before)
                    .put("after", readDisplayMetrics(target)),
                args,
            )
        } else {
            errEnvelope("OPERATION_FAILED", "size:${sanitizeShellMessage(failMessage(r1))} density:${sanitizeShellMessage(failMessage(r2))}", args)
        }
    }

    /**
     * M2: `wm size` / `wm density` without `-d` always rewrite display 0 —
     * the phone's own panel. Resizing the main screen from an agent command
     * can leave the UI unusable, so display 0 now needs an explicit --force.
     */
    private fun resolveDisplayTarget(args: OffloadArgs, requireForce: Boolean = false): Int? {
        val target = args.getInt("display") ?: DEFAULT_DISPLAY_ID
        if (target < 0) return null
        if (!displayExists(target)) return null
        // Only `set` needs the confirmation: `reset` is the recovery path for
        // a bad override and must stay usable without --force.
        if (requireForce && target == DEFAULT_DISPLAY_ID && !args.hasFlag("force")) return null
        return target
    }

    private fun displayTargetError(args: OffloadArgs): NativeOffloadResult {
        val target = args.getInt("display") ?: DEFAULT_DISPLAY_ID
        if (target < 0) {
            return errEnvelope("INVALID_ARGS", "--display must be >= 0 (got $target)", args)
        }
        if (!displayExists(target)) {
            return errEnvelope("DISPLAY_NOT_FOUND", "no display $target", args)
        }
        return errEnvelope(
            "CONFIRMATION_REQUIRED",
            "refusing to change display 0 (the phone's own screen) without --force. " +
                "Pass --display <vd-id> to target a virtual display, or --force to accept the risk.",
            args,
        )
    }

    private fun displayExists(id: Int): Boolean {
        if (id == DEFAULT_DISPLAY_ID) return true
        if (MinisAgentDisplayManager.get(id) != null) return true
        val dump = ShizukuManager.runProcess(arrayOf("dumpsys", "display"), timeoutMs = 6_000)
        if (dump.exitCode == 0 && Regex("""(?:mDisplayId=|displayId=)\s*$id\b""").containsMatchIn(dump.stdout)) {
            return true
        }
        // `wm size -d <id>` is read-only and prints a size for a real display.
        // Some builds still exit 0 with empty output for an unknown id, so
        // require the size line instead of trusting the exit code alone.
        val probe = ShizukuManager.runProcess(arrayOf("wm", "size", "-d", id.toString()), timeoutMs = 5_000)
        return probe.exitCode == 0 && probe.stdout.contains("size:")
    }

    /** `pm list users` is the authority here (names are not accepted by pm). */
    private fun userExists(id: Int): Boolean {
        val r = ShizukuManager.runProcess(arrayOf("pm", "list", "users"), timeoutMs = 6_000)
        if (r.exitCode != 0) {
            AppLogger.warning(TAG, "pm list users failed; skipping user check")
            return true
        }
        return Regex("""UserInfo\{(\d+):""").findAll(r.stdout)
            .any { it.groupValues[1].toIntOrNull() == id }
    }

    private fun readDisplayMetrics(id: Int): JSONObject {
        val out = JSONObject()
        val size = ShizukuManager.runProcess(arrayOf("wm", "size", "-d", id.toString()), timeoutMs = 5_000)
        if (size.exitCode == 0) {
            val override = Regex("""Override size:\s*(\d+x\d+)""").find(size.stdout)?.groupValues?.get(1)
            val physical = Regex("""Physical size:\s*(\d+x\d+)""").find(size.stdout)?.groupValues?.get(1)
            out.put("size", override ?: physical ?: JSONObject.NULL)
        }
        val density = ShizukuManager.runProcess(arrayOf("wm", "density", "-d", id.toString()), timeoutMs = 5_000)
        if (density.exitCode == 0) {
            val override = Regex("""Override density:\s*(\d+)""").find(density.stdout)?.groupValues?.get(1)
            val physical = Regex("""Physical density:\s*(\d+)""").find(density.stdout)?.groupValues?.get(1)
            out.put("density", (override ?: physical)?.toIntOrNull() ?: JSONObject.NULL)
        }
        return out
    }

    /**
     * The size/density the display is ACTUALLY running at.
     *
     * For `android-vd-cli` displays the authoritative size is the ImageReader
     * buffer owned by [MinisAgentDisplayManager]: `wm size -d` can update
     * DisplayInfo (and even `dumpsys display`) while the compositor keeps the
     * original buffer, which is exactly the field-reported fake success. The
     * buffer only changes when the display is recreated, so a resize that
     * claims success without a new buffer is rejected.
     *
     * The main display / non-managed ids fall back to the logical display
     * metrics; `getRealMetrics()` would report the physical panel and ignore
     * a legitimate `wm size --force` override on display 0.
     */
    private fun actualDisplayMetrics(id: Int): Pair<String, Int>? {
        val managed = MinisAgentDisplayManager.get(id)
        val liveDensity = try {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(id)
            if (display == null) -1 else {
                val metrics = DisplayMetrics()
                display.getMetrics(metrics)
                metrics.densityDpi
            }
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "display $id density unavailable: ${t.message}")
            -1
        }
        if (managed != null) {
            return "${managed.bufferWidth}x${managed.bufferHeight}" to liveDensity
        }
        return try {
            val dm = context.getSystemService(DisplayManager::class.java) ?: return null
            val display = dm.getDisplay(id) ?: return null
            val metrics = DisplayMetrics()
            display.getMetrics(metrics)
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return null
            "${metrics.widthPixels}x${metrics.heightPixels}" to metrics.densityDpi
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "display $id metrics unavailable: ${t.message}")
            null
        }
    }

    /** R2 verification: requested size may be swapped by rotation. */
    private fun metricsMatch(
        actual: Pair<String, Int>?,
        wantW: Int?,
        wantH: Int?,
        wantDensity: Int?,
    ): Boolean {
        if (actual == null) return false
        return DisplayMetricsMatch.matches(actual.first, actual.second, wantW, wantH, wantDensity)
    }

    // ─── Group: settings ──────────────────────────────────────────────────
    private fun handleSettings(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(SETTINGS_HELP)
        val ns = args.positional.getOrNull(1)
        return when (sub) {
            "get" -> settingsGet(ns, args.positional.getOrNull(2), args)
            "set" -> settingsSet(ns, args.positional.getOrNull(2), args.positional.getOrNull(3), args)
            "delete" -> settingsDelete(ns, args.positional.getOrNull(2), args)
            "list" -> settingsList(ns, args)
            "help", "--help", "-h" -> ok(SETTINGS_HELP)
            else -> unknownSubcommand("settings", sub, args)
        }
    }

    private fun validNs(ns: String?): Boolean = ns in listOf("global", "secure", "system")

    private fun settingsGet(ns: String?, key: String?, args: OffloadArgs): NativeOffloadResult {
        if (!validNs(ns) || key.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "settings get <global|secure|system> <key>", args)
        val r = ShizukuManager.runProcess(arrayOf("settings", "get", ns!!, key))
        // T339: `settings get` returns exitCode=1 with empty stdout/stderr when the key
        // is missing from the namespace database. Don't pass an empty message through —
        // synthesize a useful one so callers see what went wrong.
        if (r.exitCode == 0) {
            val raw = r.stdout.trim()
            // `settings get` prints the literal string "null" for a missing
            // key and still exits 0. Surface it as a real JSON null so
            // `jq .value` sees null instead of the string "null".
            if (raw == "null") {
                return okEnvelope(JSONObject().put("key", key).put("value", JSONObject.NULL).put("exists", false), args)
            }
            return okEnvelope(JSONObject().put("key", key).put("value", raw).put("exists", true), args)
        }
        // T343: branch the synthesized hint by exitCode — `settings` returns 1
        // for missing keys, 124 for our local timeout, 143 when something
        // SIGTERM'd the child, anything else is a generic privileged-shell
        // failure.
        val hint = r.combined.ifBlank {
            when (r.exitCode) {
                1 -> "settings $ns key='$key' does not exist or is not readable (exitCode=1). " +
                    "Try `android-shizuku-cli settings list $ns` to see available keys."
                124 -> "settings get $ns $key timed out (exitCode=124); raise --timeout-ms or check Shizuku service health."
                143 -> "settings get $ns $key was killed mid-flight (SIGTERM/exitCode=143); " +
                    "the privileged process was destroyed before it could finish."
                else -> "settings get $ns $key failed (exitCode=${r.exitCode})"
            }
        }
        return errEnvelope("OPERATION_FAILED", hint, args)
    }

    private fun settingsSet(ns: String?, key: String?, value: String?, args: OffloadArgs): NativeOffloadResult {
        if (!validNs(ns) || key.isNullOrBlank() || value == null) {
            return errEnvelope("INVALID_ARGS", "settings set <ns> <key> <value>", args)
        }
        val r = ShizukuManager.runProcess(arrayOf("settings", "put", ns!!, key, value))
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("key", key).put("value", value), args)
        else errEnvelope(
            "OPERATION_FAILED",
            r.combined.ifBlank { "settings put $ns $key failed (exitCode=${r.exitCode})" },
            args,
        )
    }

    private fun settingsDelete(ns: String?, key: String?, args: OffloadArgs): NativeOffloadResult {
        if (!validNs(ns) || key.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "settings delete <ns> <key>", args)
        val r = ShizukuManager.runProcess(arrayOf("settings", "delete", ns!!, key))
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("deleted", key), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r, "settings delete $ns $key"), args)
    }

    private fun settingsList(ns: String?, args: OffloadArgs): NativeOffloadResult {
        if (!validNs(ns)) return errEnvelope("INVALID_ARGS", "settings list <global|secure|system>", args)
        val r = ShizukuManager.runProcess(arrayOf("settings", "list", ns!!), timeoutMs = 8_000)
        if (r.exitCode != 0) return errEnvelope("OPERATION_FAILED", failMessage(r, "settings list $ns"), args)
        val filter = args.get("filter")
        val obj = JSONObject()
        for (line in r.stdout.lineSequence()) {
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val k = line.substring(0, eq); val v = line.substring(eq + 1)
            if (filter != null && !k.contains(filter)) continue
            obj.put(k, v)
        }
        return okEnvelope(obj, args)
    }

    // ─── Group: user ──────────────────────────────────────────────────────
    private fun handleUser(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(USER_HELP)
        return when (sub) {
            "list" -> userList(args)
            "create" -> userCreate(args.positional.getOrNull(1), args)
            "remove" -> userRemove(args.positional.getOrNull(1), args)
            "switch" -> userSwitch(args.positional.getOrNull(1), args)
            "start" -> userStartStop(args.positional.getOrNull(1), args, start = true)
            "stop" -> userStartStop(args.positional.getOrNull(1), args, start = false)
            "help", "--help", "-h" -> ok(USER_HELP)
            else -> unknownSubcommand("user", sub, args)
        }
    }

    private fun userList(args: OffloadArgs): NativeOffloadResult {
        val r = ShizukuManager.runProcess(arrayOf("pm", "list", "users"))
        if (r.exitCode != 0) return errEnvelope("OPERATION_FAILED", failMessage(r), args)
        val users = JSONArray()
        // Format: "UserInfo{<id>:<name>:<flags>} running"
        val regex = Regex("""UserInfo\{(\d+):([^:}]*):([\da-fA-Fx]+)\}\s*(running)?""")
        for (m in regex.findAll(r.stdout)) {
            users.put(JSONObject()
                .put("userId", m.groupValues[1].toIntOrNull() ?: -1)
                .put("name", m.groupValues[2])
                .put("flags", m.groupValues[3])
                .put("isRunning", m.groupValues[4] == "running"))
        }
        return okEnvelope(users, args)
    }

    private fun userCreate(name: String?, args: OffloadArgs): NativeOffloadResult {
        if (name.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "user create <name>", args)
        val cmd = mutableListOf("pm", "create-user")
        if (args.hasFlag("managed-profile")) cmd.add("--profileOf")
        if (args.hasFlag("guest")) cmd.add("--guest")
        cmd.add(name)
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("created", r.stdout.trim()), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun userRemove(id: String?, args: OffloadArgs): NativeOffloadResult {
        if (id.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "user remove <userId>", args)
        val r = ShizukuManager.runProcess(arrayOf("pm", "remove-user", id))
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("removed", id), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun userSwitch(id: String?, args: OffloadArgs): NativeOffloadResult {
        if (id.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "user switch <userId>", args)
        val r = ShizukuManager.runProcess(arrayOf("am", "switch-user", id))
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("switched", id), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun userStartStop(id: String?, args: OffloadArgs, start: Boolean): NativeOffloadResult {
        if (id.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "user ${if (start) "start" else "stop"} <userId>", args)
        val r = ShizukuManager.runProcess(arrayOf("am", if (start) "start-user" else "stop-user", id))
        return if (r.exitCode == 0) okEnvelope(JSONObject().put(if (start) "started" else "stopped", id), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    // ─── Group: network ───────────────────────────────────────────────────
    private fun handleNetwork(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(NETWORK_HELP)
        return when (sub) {
            "restrict" -> networkRestrict(args.positional.getOrNull(1), args, restrict = true)
            "allow" -> networkRestrict(args.positional.getOrNull(1), args, restrict = false)
            "stats" -> networkStats(args.positional.getOrNull(1), args)
            "help", "--help", "-h" -> ok(NETWORK_HELP)
            else -> unknownSubcommand("network", sub, args)
        }
    }

    private fun networkRestrict(pkg: String?, args: OffloadArgs, restrict: Boolean): NativeOffloadResult {
        if (pkg.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "network ${if (restrict) "restrict" else "allow"} <pkg>", args)
        val results = JSONObject()
        val all = args.hasFlag("all")
        // Resolve the uid once, only when a netpolicy branch needs it. An
        // unresolved package must fail here: passing uid 0 would edit the
        // system bucket.
        val uid by lazy { pkgUid(pkg) }
        if (args.hasFlag("background") || all) {
            // RUN_ANY_IN_BACKGROUND appop
            val mode = if (restrict) "ignore" else "allow"
            val r = ShizukuManager.runProcess(arrayOf("appops", "set", pkg, "RUN_ANY_IN_BACKGROUND", mode))
            results.put("background", r.exitCode == 0)
        }
        if (args.hasFlag("wifi") || all) {
            val id = uid ?: return errEnvelope("PACKAGE_NOT_FOUND", "cannot resolve uid for $pkg", args)
            // cmd netpolicy is the modern surface; older devices use `cmd netpolicy set restrict-background`
            val r = ShizukuManager.runProcess(arrayOf("cmd", "netpolicy",
                if (restrict) "add" else "remove", "restrict-background-whitelist", id.toString()))
            results.put("wifi", r.exitCode == 0)
        }
        if (args.hasFlag("data") || all) {
            val id = uid ?: return errEnvelope("PACKAGE_NOT_FOUND", "cannot resolve uid for $pkg", args)
            val r = ShizukuManager.runProcess(arrayOf("cmd", "netpolicy",
                if (restrict) "add" else "remove", "restrict-background-blacklist", id.toString()))
            results.put("data", r.exitCode == 0)
        }
        return okEnvelope(results, args)
    }

    private fun networkStats(pkg: String?, args: OffloadArgs): NativeOffloadResult {
        if (pkg.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "network stats <pkg>", args)
        // M5: resolve the uid BEFORE the 10 s netstats dump. The old order
        // called `dumpsys package` afterwards, and on HyperOS that second
        // privileged call regularly came back empty → uid 0 → every byte
        // counter read as zero.
        val uid = pkgUid(pkg)
            ?: return errEnvelope("PACKAGE_NOT_FOUND", "cannot resolve uid for $pkg (pm list packages / dumpsys package returned no userId)", args)
        // dumpsys netstats detail; surface the per-uid block.
        val r = ShizukuManager.runProcess(arrayOf("dumpsys", "netstats", "detail"), timeoutMs = 10_000)
        if (r.exitCode != 0) return errEnvelope("OPERATION_FAILED", failMessage(r), args)
        val (rx, tx) = NetstatsParser.parse(r.stdout, uid)
        val obj = JSONObject().put("package", pkg).put("uid", uid).put("rx_bytes", rx).put("tx_bytes", tx)
        return okEnvelope(obj, args)
    }

    /** Resolved uid, or null when the package is not installed for this user. */
    private fun pkgUid(pkg: String): Int? {
        // `pm list packages -U` is cheap and prints `package:<pkg> uid:<n>`.
        val list = ShizukuManager.runProcess(arrayOf("pm", "list", "packages", "-U", pkg), timeoutMs = 6_000)
        if (list.exitCode == 0) {
            for (line in list.stdout.lineSequence()) {
                val m = Regex("""package:(\S+)\s+uid:(\d+)""").find(line.trim())
                if (m != null && m.groupValues[1] == pkg) {
                    return m.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
                }
            }
        }
        val dump = ShizukuManager.runProcess(arrayOf("dumpsys", "package", pkg), timeoutMs = 8_000)
        return Regex("""userId=(\d+)""").find(dump.stdout)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun packageExists(pkg: String): Boolean {
        val r = ShizukuManager.runProcess(arrayOf("pm", "list", "packages", pkg), timeoutMs = 6_000)
        if (r.exitCode != 0) {
            // Fail open: a transient Shizuku hiccup must not turn a real
            // package into PACKAGE_NOT_FOUND.
            AppLogger.warning(TAG, "pm list packages $pkg failed; skipping existence check")
            return true
        }
        return r.stdout.lineSequence().any { it.trim().removePrefix("package:") == pkg }
    }

    /**
     * Best-effort slice of `dumpsys notification` for one app: from the
     * `  <pkg> ...` header to the next header-shaped line. Returns null when
     * the dump has no per-app headers, so callers can keep the old behaviour.
     */
    private fun sectionForPackage(dump: String, pkg: String): String? {
        val header = Regex("""(?m)^\s{2,}${Regex.escape(pkg)}(?:\s|\(|:|$)""").find(dump) ?: return null
        val rest = dump.substring(header.range.first)
        val next = Regex("""(?m)^\s{2}[\w.]+(?:\s*\(uid=\d+\))?:\s*$""").find(rest.substringAfter('\n'))
            ?: return rest
        return rest.substring(0, next.range.first + 1)
    }

    // ─── Group: input ─────────────────────────────────────────────────────
    private fun handleInput(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(INPUT_HELP)
        return when (sub) {
            "tap" -> inputTap(args.positional.getOrNull(1), args.positional.getOrNull(2), rest, args)
            "swipe" -> inputSwipe(args.positional.drop(1), rest, args)
            "key" -> inputKey(args.positional.getOrNull(1), rest, args)
            "text" -> inputText(args.positional.drop(1).joinToString(" "), rest, args)
            "help", "--help", "-h" -> ok(INPUT_HELP)
            else -> unknownSubcommand("input", sub, args)
        }
    }

    /**
     * P0 virtual display: find `-d <id>` / `--display <id>` anywhere in the
     * input argv. OffloadArgs parses `--display <id>` as a value flag, but
     * `-d <id>` becomes boolean-flag + positional, so scan the raw tokens.
     */
    private fun inputDisplayId(rest: List<String>): String? {
        var i = 0
        while (i < rest.size) {
            val t = rest[i]
            when {
                t == "-d" -> { val v = rest.getOrNull(i + 1); if (v != null) { i++; return v } }
                t.startsWith("--display=") -> return t.substringAfter("=")
                t == "--display" -> { val v = rest.getOrNull(i + 1); if (v != null) { i++; return v } }
            }
            i++
        }
        return null
    }

    /**
     * R3: `input tap 1 2 --display 9999` used to pass `-d 9999` to `input`,
     * which happily exits 0 without injecting anywhere. Validate the display
     * first, so a typo is DISPLAY_NOT_FOUND instead of a silent no-op. A
     * valid virtual display still goes through `input -d <id>`.
     */
    private fun validateInputDisplay(rest: List<String>, args: OffloadArgs): NativeOffloadResult? {
        val hasDisplayOption = rest.any {
            it == "-d" || it == "--display" || it.startsWith("--display=")
        }
        val raw = inputDisplayId(rest)
        if (raw == null) {
            if (hasDisplayOption) {
                return errEnvelope("INVALID_ARGS", "--display requires a numeric display id", args)
            }
            return null
        }
        val id = raw.toIntOrNull()
            ?: return errEnvelope("INVALID_ARGS", "--display must be a numeric display id (got '$raw')", args)
        if (id < 0) return errEnvelope("INVALID_ARGS", "--display must be >= 0 (got $id)", args)
        if (!inputDisplayExists(id)) {
            return errEnvelope(
                "DISPLAY_NOT_FOUND",
                "no display $id; run `android-shizuku-cli display list` or `android-vd-cli list`",
                args,
            )
        }
        return null
    }

    /**
     * R3: `input` must reject a display id that only `wm size -d` echoes.
     * Some ROMs print the main display's size for an unknown id and exit 0,
     * so the shared [displayExists] fallback can be a false positive. For
     * input, the authoritative sources are the app-managed display registry
     * and `dumpsys display`; a real `android-vd-cli` display is always in the
     * former, and system displays are in the latter.
     */
    private fun inputDisplayExists(id: Int): Boolean {
        if (id == DEFAULT_DISPLAY_ID) return true
        if (MinisAgentDisplayManager.get(id) != null) return true
        try {
            val dm = context.getSystemService(DisplayManager::class.java)
            if (dm?.getDisplay(id) != null) return true
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "input display $id probe failed: ${t.message}")
        }
        val dump = ShizukuManager.runProcess(arrayOf("dumpsys", "display"), timeoutMs = 6_000)
        return dump.exitCode == 0 &&
            Regex("""(?:mDisplayId=|displayId=)\s*$id\b""").containsMatchIn(dump.stdout)
    }

    private fun inputTap(x: String?, y: String?, rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        if (x.isNullOrBlank() || y.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "input tap <x> <y> [-d|--display N]", args)
        validateInputDisplay(rest, args)?.let { return it }
        val cmd = mutableListOf("input")
        inputDisplayId(rest)?.let { cmd.addAll(listOf("-d", it)) }
        cmd.addAll(listOf("tap", x, y))
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("tap", "$x,$y"), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun inputSwipe(coords: List<String>, rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        if (coords.size < 4) return errEnvelope("INVALID_ARGS", "input swipe <x1> <y1> <x2> <y2> [-d|--display N]", args)
        validateInputDisplay(rest, args)?.let { return it }
        val cmd = mutableListOf("input")
        inputDisplayId(rest)?.let { cmd.addAll(listOf("-d", it)) }
        cmd.addAll(listOf("swipe", coords[0], coords[1], coords[2], coords[3]))
        args.get("duration")?.let { cmd.add(it) }
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("swipe", coords.take(4)), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun inputKey(key: String?, rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        if (key.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "input key <keycode> [-d|--display N]", args)
        validateInputDisplay(rest, args)?.let { return it }
        val cmd = mutableListOf("input")
        inputDisplayId(rest)?.let { cmd.addAll(listOf("-d", it)) }
        cmd.add("keyevent")
        if (args.hasFlag("long-press")) cmd.add("--longpress")
        cmd.add(key)
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("key", key), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun inputText(text: String, rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        if (text.isBlank()) return errEnvelope("INVALID_ARGS", "input text <text> [--display N]", args)
        validateInputDisplay(rest, args)?.let { return it }
        // `input text` doesn't accept spaces directly — replace with %s
        val safe = text.replace(' ', '%').replace("'", "")
        val cmd = mutableListOf("input")
        // text joins the positional args; the parser consumes `-d N` as a
        // short value flag, so both spellings are safe to forward here.
        (args.get("display") ?: args.get("d"))?.let { cmd.addAll(listOf("-d", it)) }
        cmd.addAll(listOf("text", safe))
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("text", text), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    // ─── Group: notification ──────────────────────────────────────────────
    private fun handleNotification(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(NOTIFICATION_HELP)
        return when (sub) {
            "list" -> notificationList(args)
            "dismiss" -> notificationDismiss(args)
            "channel" -> notificationChannel(rest.drop(1), args)
            "help", "--help", "-h" -> ok(NOTIFICATION_HELP)
            else -> unknownSubcommand("notification", sub, args)
        }
    }

    private fun notificationList(args: OffloadArgs): NativeOffloadResult {
        val r = ShizukuManager.runProcess(arrayOf("dumpsys", "notification", "--noredact"), timeoutMs = 8_000)
        if (r.exitCode != 0) return errEnvelope("OPERATION_FAILED", failMessage(r), args)
        val arr = JSONArray()
        val pkgFilter = args.get("package")
        // Each NotificationRecord block starts with "NotificationRecord(...)"
        val regex = Regex("""NotificationRecord\(.*?pkg=([^\s]+).*?id=(\d+).*?tag=([^\s]+)?""")
        for (m in regex.findAll(r.stdout)) {
            val pkg = m.groupValues[1]
            if (pkgFilter != null && pkg != pkgFilter) continue
            arr.put(JSONObject()
                .put("packageName", pkg)
                .put("id", m.groupValues[2].toIntOrNull() ?: -1)
                .put("tag", m.groupValues[3].takeUnless { it.isBlank() || it == "null" }))
        }
        return okEnvelope(arr, args)
    }

    private fun notificationDismiss(args: OffloadArgs): NativeOffloadResult {
        if (args.hasFlag("all")) {
            val r = ShizukuManager.runProcess(arrayOf("cmd", "notification", "cancel_all"))
            return if (r.exitCode == 0) okEnvelope(JSONObject().put("cancelled", "all"), args)
            else errEnvelope("OPERATION_FAILED", failMessage(r), args)
        }
        val pkg = args.get("package")
        val id = args.get("id")
        return when {
            pkg != null -> {
                val r = ShizukuManager.runProcess(arrayOf("cmd", "notification", "cancel", pkg))
                if (r.exitCode == 0) okEnvelope(JSONObject().put("cancelled", pkg), args)
                else errEnvelope("OPERATION_FAILED", failMessage(r), args)
            }
            id != null -> {
                val r = ShizukuManager.runProcess(arrayOf("cmd", "notification", "cancel", id))
                if (r.exitCode == 0) okEnvelope(JSONObject().put("cancelled_id", id), args)
                else errEnvelope("OPERATION_FAILED", failMessage(r), args)
            }
            else -> errEnvelope("INVALID_ARGS", "notification dismiss --all | --package <pkg> | --id <id>", args)
        }
    }

    private fun notificationChannel(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return errEnvelope("INVALID_ARGS", "notification channel list <pkg> | set <pkg> <channelId> [--block|--unblock|--importance N]", args)
        return when (sub) {
            "list" -> {
                val pkg = rest.getOrNull(1) ?: return errEnvelope("INVALID_ARGS", "notification channel list <pkg>", args)
                if (!packageExists(pkg)) {
                    return errEnvelope("PACKAGE_NOT_FOUND", "$pkg is not installed for the current user", args)
                }
                val r = ShizukuManager.runProcess(arrayOf("dumpsys", "notification"), timeoutMs = 8_000)
                if (r.exitCode != 0) return errEnvelope("OPERATION_FAILED", failMessage(r), args)
                val arr = JSONArray()
                val regex = Regex("""NotificationChannel\{.*?id=([^,]+).*?name=([^,]+).*?importance=(\d+)""")
                // dumpsys groups channels under a per-app header. When such a
                // header exists, only read that app's block; otherwise fall
                // back to the whole dump (older layouts) instead of returning
                // an empty list for a package that does have channels.
                val scoped = sectionForPackage(r.stdout, pkg)
                for (m in regex.findAll(scoped ?: r.stdout)) {
                    arr.put(JSONObject()
                        .put("id", m.groupValues[1])
                        .put("name", m.groupValues[2])
                        .put("importance", m.groupValues[3].toIntOrNull() ?: -1)
                        .put("package", pkg))
                }
                okEnvelope(arr, args)
            }
            "set" -> {
                val pkg = rest.getOrNull(1)
                val ch = rest.getOrNull(2)
                if (pkg == null || ch == null) return errEnvelope("INVALID_ARGS", "notification channel set <pkg> <channelId>", args)
                val cmd = mutableListOf("cmd", "notification")
                when {
                    args.hasFlag("block") -> { cmd.addAll(listOf("set_bubbles", pkg, "0")) }  // best-effort
                    args.hasFlag("unblock") -> { cmd.addAll(listOf("set_bubbles", pkg, "1")) }
                    else -> {
                        val imp = args.get("importance") ?: return errEnvelope("INVALID_ARGS", "channel set requires --block/--unblock/--importance", args)
                        cmd.addAll(listOf("set_channel_importance", pkg, ch, imp))
                    }
                }
                val r = ShizukuManager.runProcess(cmd.toTypedArray())
                if (r.exitCode == 0) okEnvelope(JSONObject().put("channel", ch).put("package", pkg), args)
                else errEnvelope("OPERATION_FAILED", failMessage(r), args)
            }
            else -> errEnvelope("INVALID_ARGS", "notification channel list|set", args)
        }
    }

    // ─── Group: file ──────────────────────────────────────────────────────
    private fun handleFile(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(FILE_HELP)
        return when (sub) {
            "ls" -> fileLs(args.positional.getOrNull(1), args)
            "pull" -> filePullPush(args.positional.getOrNull(1), args.positional.getOrNull(2), args, pull = true)
            "push" -> filePullPush(args.positional.getOrNull(1), args.positional.getOrNull(2), args, pull = false)
            "rm" -> fileRm(args.positional.getOrNull(1), args)
            "help", "--help", "-h" -> ok(FILE_HELP)
            else -> unknownSubcommand("file", sub, args)
        }
    }

    private fun fileLs(path: String?, args: OffloadArgs): NativeOffloadResult {
        if (path.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "file ls <path>", args)
        val cmd = mutableListOf("ls", "-la")
        if (args.hasFlag("recursive", "r")) cmd.add("-R")
        cmd.add(path)
        val r = ShizukuManager.runProcess(cmd.toTypedArray(), timeoutMs = 8_000)
        return if (r.exitCode == 0) {
            // P2: entries are structured; the old raw `ls` text was not
            // machine-readable and callers had to parse toybox output anyway.
            okEnvelope(
                JSONObject().put("path", path).put("entries", parseLsEntries(r.stdout)),
                args,
            )
        } else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    /** Parse toybox `ls -la` (optionally -R) into {name,type} rows. */
    private fun parseLsEntries(stdout: String): JSONArray {
        val entries = JSONArray()
        for (raw in stdout.lineSequence()) {
            val line = raw.trimEnd()
            if (line.isBlank() || line.startsWith("total ")) continue
            // `ls -R` prints a "path:" header before each directory.
            if (line.endsWith(":") && line.first() !in "dlbcps-") continue
            val kind = when (line.firstOrNull()) {
                'd' -> "directory"
                'l' -> "symlink"
                '-' -> "file"
                'b', 'c' -> "device"
                'p' -> "fifo"
                's' -> "socket"
                else -> continue
            }
            // perms links owner group size date time name...
            val parts = line.split(Regex("\\s+"), limit = 8)
            if (parts.size < 8) continue
            val name = parts[7]
            if (name == "." || name == "..") continue
            entries.put(JSONObject().put("name", name).put("type", kind))
        }
        return entries
    }

    private fun filePullPush(src: String?, dst: String?, args: OffloadArgs, pull: Boolean): NativeOffloadResult {
        if (src.isNullOrBlank() || dst.isNullOrBlank()) {
            return errEnvelope("INVALID_ARGS", "file ${if (pull) "pull" else "push"} <src> <dst>", args)
        }
        // Use cp via Shizuku — works for both directions because the
        // Shizuku service has full FS access, while our own uid usually
        // does not for /Android/data/* paths.
        val r = ShizukuManager.runProcess(arrayOf("cp", "-r", src, dst), timeoutMs = 30_000)
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("src", src).put("dst", dst), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    private fun fileRm(path: String?, args: OffloadArgs): NativeOffloadResult {
        if (path.isNullOrBlank()) return errEnvelope("INVALID_ARGS", "file rm <path>", args)
        val cmd = mutableListOf("rm")
        if (args.hasFlag("recursive", "r")) cmd.add("-rf") else cmd.add("-f")
        cmd.add(path)
        val r = ShizukuManager.runProcess(cmd.toTypedArray())
        return if (r.exitCode == 0) okEnvelope(JSONObject().put("removed", path), args)
        else errEnvelope("OPERATION_FAILED", failMessage(r), args)
    }

    // ─── Group: device ────────────────────────────────────────────────────
    private fun handleDevice(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        val sub = rest.firstOrNull() ?: return ok(DEVICE_HELP)
        return when (sub) {
            "info" -> deviceInfo(args)
            "battery" -> deviceBattery(args)
            "usage" -> deviceUsage(args)
            "help", "--help", "-h" -> ok(DEVICE_HELP)
            else -> unknownSubcommand("device", sub, args)
        }
    }

    private fun deviceInfo(args: OffloadArgs): NativeOffloadResult {
        val obj = JSONObject()
            .put("brand", android.os.Build.BRAND)
            .put("model", android.os.Build.MODEL)
            .put("manufacturer", android.os.Build.MANUFACTURER)
            .put("androidVersion", android.os.Build.VERSION.RELEASE)
            .put("sdkInt", android.os.Build.VERSION.SDK_INT)
            .put("buildId", android.os.Build.ID)
        val mem = readMemInfo()
        if (mem != null) {
            obj.put("total_memory_mb", mem.first)
            obj.put("available_memory_mb", mem.second)
            obj.put("memory_source", "proc/meminfo")
        }
        return okEnvelope(obj, args)
    }

    /** Device-wide RAM from /proc/meminfo (world-readable from the app uid). */
    private fun readMemInfo(): Pair<Long, Long>? {
        val file = java.io.File("/proc/meminfo")
        if (!file.canRead()) return null
        var totalKb = 0L
        var availKb = 0L
        return try {
            file.forEachLine { line ->
                when {
                    line.startsWith("MemTotal:") -> totalKb = line.filter { it.isDigit() }.toLongOrNull() ?: 0L
                    line.startsWith("MemAvailable:") -> availKb = line.filter { it.isDigit() }.toLongOrNull() ?: 0L
                }
            }
            if (totalKb <= 0) null else (totalKb / 1024) to (availKb / 1024)
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "read /proc/meminfo failed: ${t.message}")
            null
        }
    }

    private fun deviceBattery(args: OffloadArgs): NativeOffloadResult {
        val r = ShizukuManager.runProcess(arrayOf("dumpsys", "battery"), timeoutMs = 5_000)
        if (r.exitCode != 0) return errEnvelope("OPERATION_FAILED", failMessage(r), args)
        val obj = JSONObject()
        for (line in r.stdout.lineSequence()) {
            val t = line.trim()
            val colon = t.indexOf(':')
            if (colon <= 0) continue
            val k = t.substring(0, colon).trim()
            val v = t.substring(colon + 1).trim()
            obj.put(k.replace(' ', '_').lowercase(), v)
        }
        return okEnvelope(obj, args)
    }

    private fun deviceUsage(args: OffloadArgs): NativeOffloadResult {
        val pkg = args.get("package")
        val cmd = mutableListOf("dumpsys", "usagestats")
        val r = ShizukuManager.runProcess(cmd.toTypedArray(), timeoutMs = 10_000)
        if (r.exitCode != 0) return errEnvelope("OPERATION_FAILED", failMessage(r), args)
        // Surface raw usagestats text — full structured parsing would dwarf this handler.
        val filtered = if (pkg != null) {
            r.stdout.lineSequence().filter { it.contains(pkg) }.joinToString("\n")
        } else {
            r.stdout
        }
        val top = args.getInt("top")
        val limited = if (top != null) filtered.lineSequence().take(top).joinToString("\n") else filtered
        return ok(limited + "\n")
    }

    // ─── Group: exec (raw shell passthrough) ───────────────────────────────
    /**
     * T341: wildcard fallback. Curated subcommands cover the well-known
     * surface, but LLM priors include a long tail of intuitive shell calls
     * (`pm list packages -f`, `cmd statusbar expand-notifications`, …) that
     * don't fit any group. `exec` joins remaining argv into a single shell
     * command string and runs it under Shizuku via `sh -c` so metacharacters
     * (`;`, `|`, `>`, backticks) keep their shell meaning. Caller is
     * responsible for quoting.
     */
    private fun handleExec(rest: List<String>, args: OffloadArgs): NativeOffloadResult {
        if (rest.isEmpty() || rest.firstOrNull() in listOf("help", "--help", "-h")) return ok(EXEC_HELP)
        val cmd = rest.joinToString(" ")
        val timeout = args.getInt("timeout-ms")?.toLong() ?: 30_000L
        val r = ShizukuManager.runProcess(arrayOf("sh", "-c", cmd), timeoutMs = timeout)
        val data = JSONObject()
            .put("command", cmd)
            .put("exitCode", r.exitCode)
            .put("stdout", r.stdout)
            .put("stderr", r.stderr)
            .put("combined", r.combined)
        return if (r.exitCode == 0) {
            okEnvelope(data, args)
        } else {
            // Surface non-zero exit with the same envelope shape so callers
            // get stdout/stderr even on failure — many shell tools (e.g.
            // `settings get` for an unknown key) exit non-zero with content.
            val obj = JSONObject().put("ok", false)
                .put("error", JSONObject()
                    .put("code", "OPERATION_FAILED")
                    .put("message", failMessage(r, "exec `$cmd`")))
                .put("data", data)
            val body = OffloadOutput.formatBody(obj.toString(2), args)
            NativeOffloadResult(r.exitCode, body + "\n")
        }
    }

    // ─── Helpers ──────────────────────────────────────────────────────────

    private data class PermInfo(val name: String, val granted: Boolean, val dangerous: Boolean)

    private fun parseDumpsysPermissions(s: String): List<PermInfo> {
        val out = mutableListOf<PermInfo>()
        val lines = s.lineSequence()
        var inSection = false
        var dangerous = false
        for (raw in lines) {
            val line = raw.trim()
            if (line.startsWith("requested permissions:")) { inSection = true; dangerous = false; continue }
            if (line.startsWith("install permissions:")) { inSection = true; dangerous = false; continue }
            if (line.startsWith("runtime permissions:")) { inSection = true; dangerous = true; continue }
            if (line.isEmpty()) { inSection = false; continue }
            if (!inSection) continue
            // `android.permission.X: granted=true`
            val colon = line.indexOf(':')
            val name = if (colon > 0) line.substring(0, colon) else line
            val granted = line.contains("granted=true")
            // Plain requested permissions section has no granted= marker;
            // skip those (they're shadowed by install/runtime entries).
            if (line.contains("granted=") || dangerous) {
                out.add(PermInfo(name.trim(), granted, dangerous))
            }
        }
        return out.distinctBy { it.name }
    }

    private fun parseDumpsysPackage(s: String, pkg: String): JSONObject {
        val obj = JSONObject().put("packageName", pkg)
        val regexes = mapOf(
            "versionName" to Regex("""versionName=([^\s]+)"""),
            "versionCode" to Regex("""versionCode=(\d+)"""),
            "targetSdk" to Regex("""targetSdk=(\d+)"""),
            "minSdk" to Regex("""minSdk=(\d+)"""),
            "firstInstallTime" to Regex("""firstInstallTime=([^\n]+)"""),
            "lastUpdateTime" to Regex("""lastUpdateTime=([^\n]+)"""),
            "installerPackageName" to Regex("""installerPackageName=([^\s]+)"""),
            "dataDir" to Regex("""dataDir=([^\s]+)"""),
            "codePath" to Regex("""codePath=([^\s]+)"""),
        )
        for ((k, r) in regexes) {
            r.find(s)?.groupValues?.get(1)?.let { obj.put(k, it) }
        }
        return obj
    }

    /** Pull all `--<flag-prefix> key=value` repeated args. */
    private fun extras(@Suppress("UNUSED_PARAMETER") args: OffloadArgs, prefix: String): List<Pair<String, String>> {
        // OffloadArgs collapses repeated --key value into a single map entry.
        // For multiplexed extras, callers pass `--extra-string` once with a
        // semicolon-separated list: --extra-string foo=bar;baz=qux.
        val raw = args.get(prefix) ?: return emptyList()
        return raw.split(';').mapNotNull {
            val eq = it.indexOf('='); if (eq <= 0) null else it.substring(0, eq) to it.substring(eq + 1)
        }
    }

    private fun ok(body: String) = NativeOffloadResult(0, body)

    private fun okEnvelope(payload: Any, args: OffloadArgs): NativeOffloadResult {
        val obj = JSONObject().put("ok", true).put("data", payload)
        val body = OffloadOutput.formatBody(obj.toString(2), args)
        return NativeOffloadResult(0, body + "\n")
    }

    /**
     * T339: many shell commands invoked via Shizuku exit non-zero with empty
     * stdout/stderr (e.g. `settings get` for an unknown key, `pm clear` on a
     * non-existent package). Wrap [r] so callers never surface a blank message
     * — the synthesized fallback keeps the original command context in view.
     */
    private fun failMessage(r: ShizukuManager.ProcessResult, context: String): String =
        sanitizeShellMessage(r.combined.ifBlank { "$context failed (exitCode=${r.exitCode})" })

    /**
     * T343 overload: when no specific command context is available, still
     * synthesize a non-blank message keyed on exitCode so callers don't see
     * empty `OPERATION_FAILED` envelopes (the SIGTERM-143 + empty-output
     * combo was the surface symptom of the runProcess reflection bug).
     */
    private fun failMessage(r: ShizukuManager.ProcessResult): String =
        sanitizeShellMessage(r.combined.ifBlank {
            when (r.exitCode) {
                124 -> "command timed out (exitCode=124); raise --timeout-ms or check Shizuku service health."
                143 -> "command was killed (SIGTERM/exitCode=143); privileged process destroyed mid-flight."
                else -> "command failed (exitCode=${r.exitCode})"
            }
        })

    /**
     * B1: `am` failures print a Java stack trace to stderr. The agent only
     * needs the exception line; frame lines (`\tat com.android…`) are noise
     * and used to leak into `error.message`.
     */
    private fun sanitizeShellMessage(text: String): String {
        val kept = text.lineSequence()
            .filterNot { FRAME_LINE.matches(it) }
            .joinToString("\n")
            .trim()
        return kept.ifBlank { text.trim() }
    }

    private fun errEnvelope(code: String, message: String, args: OffloadArgs): NativeOffloadResult {
        val obj = JSONObject().put("ok", false).put(
            "error",
            JSONObject().put("code", code).put("message", message),
        )
        val body = OffloadOutput.formatBody(obj.toString(2), args)
        AppLogger.warning(TAG, "$code: $message")
        // M4: bad arguments exit 2, runtime failures exit 1.
        val exit = if (code in ARG_ERROR_CODES) EXIT_INVALID_ARGS else 1
        return NativeOffloadResult(exit, body + "\n")
    }

    /** R4: every group's unknown subcommand uses the same JSON error shape. */
    private fun unknownSubcommand(group: String, sub: String, args: OffloadArgs): NativeOffloadResult =
        errEnvelope(
            "INVALID_ARGS",
            "$group: unknown subcommand '$sub'. Run `android-shizuku-cli $group --help` for usage.",
            args,
        )

    companion object {
        private const val TAG = "ShizukuOffload"

        /** M4: 0 success, 2 bad arguments, 1 runtime failure. */
        private const val EXIT_INVALID_ARGS = 2
        private const val DEFAULT_DISPLAY_ID = 0

        private val ARG_ERROR_CODES = setOf(
            "INVALID_ARGS", "DISPLAY_NOT_FOUND", "USER_NOT_FOUND",
            "PACKAGE_NOT_FOUND", "CONFIRMATION_REQUIRED",
        )

        /** Options that take a value when written with a single dash (`am` style). */
        private val SHORT_VALUE_FLAGS = setOf("a", "d", "p", "n", "c", "u")

        private val FRAME_LINE = Regex("""^\s*at [\w.$]+\([^)]*\)\s*$""")

        /**
         * M3: union allowlist of every flag this CLI documents anywhere.
         * Deliberately a union, not per-subcommand: it catches typos and
         * invented flags without rejecting a valid flag used one level up.
         */
        private val KNOWN_FLAGS = setOf(
            "help", "h", "compact", "q", "quiet",
            // package / permission
            "system", "third-party", "3", "disabled", "filter", "format",
            "replace", "r", "downgrade", "grant-permissions", "keep-data", "k",
            "granted", "denied", "dangerous", "cache-only", "plain",
            // activity / input
            "action", "a", "data", "d", "package", "p", "component", "n",
            "category", "c", "user", "display", "extra-string", "extra-int",
            "extra-bool", "W", "duration", "long-press",
            // display
            "width", "height", "density", "force",
            // settings / network
            "prefix", "background", "wifi", "data", "all",
            // notification
            "id", "block", "unblock", "importance",
            // file / device / exec
            "long", "l", "recursive", "top", "timeout-ms",
            // user
            "managed-profile", "guest",
        )
        private val TOP_RESUMED_ACTIVITY =
            Regex("""topResumedActivity=ActivityRecord\{\S+ u(\d+) ([^/\s]+)/([^\s}]+)""")
        private val RESUMED_ACTIVITY =
            Regex("""mResumedActivity=ActivityRecord\{\S+ u(\d+) ([^/\s]+)/([^\s}]+)""")

        private const val ACTIVITY_START_USAGE = """
  activity start -n <pkg>/<cls> [--display N]
  activity start -a <action> [-d <uri>] [-c <category>] [-p <pkg>] [--display N]
  Flags: -a/--action, -n/--component (NOT -c), -c/--category, -d/--data,
         -p/--package, --user N, --display N, --extra-string/--extra-int/--extra-bool k=v
"""

        private const val DISPLAY_SET_USAGE = """
  display set --display <id> [--width W --height H] [--density D] [--force]
    --display defaults to 0 (the phone's own screen) and requires --force.
    `wm size`/`wm density` without -d always rewrite display 0.
  display reset --display <id> [--force]
"""

        private const val HELP = """android-shizuku-cli — privileged Android system control via Shizuku.

Usage:
  android-shizuku-cli <group> <subcommand> [flags]
  android-shizuku-cli exec <any shell command>      ← fallback passthrough

Fallback:
  exec         Run an arbitrary shell command with Shizuku privilege.
               Use this when no curated subcommand fits — `exec` accepts
               any `adb shell`-style invocation (pm, am, cmd, dumpsys,
               settings, wm, ime, appops, input, …) and returns
               {stdout, stderr, exitCode}. Curated groups below are
               convenience wrappers around `exec` that return structured
               JSON for common operations.

Groups:
  package      list / info / install / uninstall / enable / disable / clear / path
  permission   list / grant / revoke / appops
  activity     start / force-stop / kill / broadcast / top
  display      list / set / reset
  settings     get / set / delete / list
  user         list / create / remove / switch / start / stop
  network      restrict / allow / stats
  input        tap / swipe / key / text
  notification list / dismiss / channel
  file         ls / pull / push / rm
  device       info / battery / usage
  service      status / ping

Common flags:
  --format json|text|csv     output format (default text)
  --compact                  single-line JSON
  -q, --quiet                strip envelope (data only on success, error on failure)
  --user <id>                target user ID
  --help                     group / subcommand help

Run `android-shizuku-cli <group> --help` for group-specific flags.
"""

        private const val EXEC_HELP = """exec — raw shell passthrough (T341).

Usage:
  android-shizuku-cli exec <shell command...>     [--timeout-ms N]

Runs the joined argv via `sh -c` under the Shizuku service uid (same
privilege as `adb shell`). Returns {ok, data:{command, exitCode, stdout,
stderr, combined}}. On non-zero exit the stdout/stderr are still
included in `data` so callers can diagnose without re-running.

Examples:
  android-shizuku-cli exec pm list packages -f
  android-shizuku-cli exec dumpsys battery
  android-shizuku-cli exec "settings get global airplane_mode_on"
  android-shizuku-cli exec "logcat -d -t 200 | grep MyTag"

Notes:
  - Caller owns quoting/escaping. Metacharacters (; | > backticks) work.
  - Default timeout 30s; override via --timeout-ms.
  - Prefer curated subcommands when they exist — they emit structured JSON.
"""

        private const val SERVICE_HELP = """service — Shizuku runtime status.

Usage:
  android-shizuku-cli service status        State + version + uid
  android-shizuku-cli service ping          Quick connection check
"""

        private const val PACKAGE_HELP = """package — installed-app management.

Usage:
  android-shizuku-cli package list [--system|-3|--disabled] [--filter X]
  android-shizuku-cli package info <pkg>
  android-shizuku-cli package install <apkPath> [--grant-permissions] [--downgrade]
  android-shizuku-cli package uninstall <pkg> [--keep-data]
  android-shizuku-cli package enable <pkg>
  android-shizuku-cli package disable <pkg>
  android-shizuku-cli package clear <pkg> [--cache-only]
  android-shizuku-cli package path <pkg>
"""

        private const val PERMISSION_HELP = """permission — runtime + AppOps permissions.

Usage:
  android-shizuku-cli permission list <pkg> [--granted|--denied|--dangerous] [--plain]
  android-shizuku-cli permission grant <pkg> <permission>
  android-shizuku-cli permission revoke <pkg> <permission>
  android-shizuku-cli permission appops <pkg> <op> <allow|deny|ignore|default>

permission list returns {ok:true,data:{granted:[...],denied:[...]}} by default;
--plain keeps the old check-mark text.
"""

        private const val ACTIVITY_HELP = """activity — Activity / process management.

Usage:
  android-shizuku-cli activity start [-p pkg] [-c component] [-a action] [-d uri]
                               [--user U] [--display N]
                               [--extra-string k=v;k=v] [--extra-int k=v]
    --display N                P0 virtual display: launch on that display id
                               (from `android-vd-cli create`); `am start`
                               natively accepts `--display`.
  android-shizuku-cli activity force-stop <pkg>
  android-shizuku-cli activity kill <pkg>
  android-shizuku-cli activity broadcast <action> [--package pkg]
  android-shizuku-cli activity top
"""

        private const val DISPLAY_HELP = """display — display & resolution.

Usage:
  android-shizuku-cli display list
  android-shizuku-cli display set [--display ID] [--width N] [--height N] [--density DPI] [--force]
  android-shizuku-cli display reset [--display ID]

--display defaults to 0 (the phone's own screen). `set` on display 0 requires
--force: those overrides change what the USER sees and can leave the UI
unusable. `reset` is the recovery path and never needs --force. Target a
virtual display id (android-vd-cli list) to resize an agent screen instead.
"""

        private const val SETTINGS_HELP = """settings — system Settings DB.

Usage:
  android-shizuku-cli settings get <global|secure|system> <key>
  android-shizuku-cli settings set <ns> <key> <value>
  android-shizuku-cli settings delete <ns> <key>
  android-shizuku-cli settings list <ns> [--filter X]
"""

        private const val USER_HELP = """user — multi-user management.

Usage:
  android-shizuku-cli user list
  android-shizuku-cli user create <name> [--managed-profile|--guest]
  android-shizuku-cli user remove <userId>
  android-shizuku-cli user switch <userId>
  android-shizuku-cli user start <userId>
  android-shizuku-cli user stop <userId>
"""

        private const val NETWORK_HELP = """network — net policy & stats.

Usage:
  android-shizuku-cli network restrict <pkg> [--background|--wifi|--data|--all]
  android-shizuku-cli network allow <pkg> [--background|--wifi|--data|--all]
  android-shizuku-cli network stats <pkg>
"""

        private const val INPUT_HELP = """input — input simulation.

Usage:
  android-shizuku-cli input tap <x> <y> [-d|--display N]
  android-shizuku-cli input swipe <x1> <y1> <x2> <y2> [--duration MS] [-d|--display N]
  android-shizuku-cli input key <KEYCODE> [--long-press] [-d|--display N]
  android-shizuku-cli input text <text> [--display N]

  -d/--display N targets that display id (P0 virtual display from
  `android-vd-cli create`), e.g. `input tap 540 1200 -d 7`.
  `input text` only accepts the long `--display` form: its text is the
  joined positional args, and a short `-d N` would leak N into the text.
"""

        private const val NOTIFICATION_HELP = """notification — system notifications.

Usage:
  android-shizuku-cli notification list [--package pkg]
  android-shizuku-cli notification dismiss [--all|--package pkg|--id N]
  android-shizuku-cli notification channel list <pkg>
  android-shizuku-cli notification channel set <pkg> <channelId>
                                         [--block|--unblock|--importance N]
"""

        private const val FILE_HELP = """file — privileged file access.

Usage:
  android-shizuku-cli file ls <path> [-r]
  android-shizuku-cli file pull <remote> <local>
  android-shizuku-cli file push <local> <remote>
  android-shizuku-cli file rm <path> [-r]

file ls returns {ok:true,data:{path,entries:[{name,type}]}}.
"""

        private const val DEVICE_HELP = """device — device state.

Usage:
  android-shizuku-cli device info
  android-shizuku-cli device battery
  android-shizuku-cli device usage [--package pkg] [--top N]
"""
    }
}
