package com.openminis.app.sandbox.offload

import com.openminis.app.logging.AppLogger
import com.openminis.app.sandbox.NativeOffloadHandler
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import org.json.JSONArray
import org.json.JSONObject

/**
 * M4 — one reply shape and one exit-code contract for every CLI that has no
 * envelope of its own.
 *
 * Contract (documented in docs/cli-json-contract.md):
 *   success: {"ok":true,"data":<object|array|null>}          exit 0
 *   failure: {"ok":false,"error":{"code":"…","message":"…"}}  exit 2 (bad args) / 1 (runtime)
 *
 * Handlers that already emit an envelope (`android-shizuku-cli`,
 * `android-a11y-cli`, `android-vd-cli`) are not wrapped: they own the same
 * shape internally and the adapter would only risk double-wrapping.
 */
internal object OffloadEnvelope {

    private const val EXIT_OK = 0
    private const val EXIT_RUNTIME = 1
    private const val EXIT_ARGS = 2

    /** Exit codes that already mean something to the a11y CLI (77) stay untouched. */
    private val PASSTHROUGH_EXITS = setOf(77)

    fun normalize(
        tool: String,
        request: NativeOffloadRequest,
        result: NativeOffloadResult,
    ): NativeOffloadResult {
        val argv = request.argv.drop(1)
        // Help/version are prose by contract; wrapping them would make the
        // CLI unreadable exactly when the user asked how to use it. `help`
        // only counts as the FIRST token: `sessions search help` is a query.
        if (argv.isEmpty() ||
            argv[0] == "help" || argv[0] == "--version" ||
            argv.any { it == "--help" || it == "-h" }
        ) {
            return result
        }
        if (result.exitCode in PASSTHROUGH_EXITS) return result

        val raw = result.output.trim()
        val parsed = parseJson(raw)
        val exit = when (result.exitCode) {
            EXIT_OK -> EXIT_OK
            EXIT_ARGS -> EXIT_ARGS
            else -> EXIT_RUNTIME
        }

        if (parsed is JSONObject && parsed.has("ok")) {
            return canonicalizeExisting(result, parsed, exit)
        }

        val body = if (exit == EXIT_OK) {
            JSONObject()
                .put("ok", true)
                .put(
                    "data",
                    when (parsed) {
                        is JSONObject -> parsed
                        is JSONArray -> parsed
                        else -> if (raw.isEmpty()) JSONObject.NULL else JSONObject().put("text", raw)
                    },
                )
        } else {
            val message = when (parsed) {
                is JSONObject -> parsed.optString("message")
                    .ifBlank { parsed.optString("error") }
                    .ifBlank { raw }
                else -> raw.ifBlank { "$tool failed (exit ${result.exitCode})" }
            }
            if (message.isBlank()) AppLogger.warning("OffloadEnvelope", "$tool failed with an empty message")
            JSONObject()
                .put("ok", false)
                .put(
                    "error",
                    JSONObject()
                        .put("code", if (exit == EXIT_ARGS) "INVALID_ARGS" else "OPERATION_FAILED")
                        .put("message", message.ifBlank { "$tool failed (exit ${result.exitCode})" }),
                )
        }
        return NativeOffloadResult(if (exit == EXIT_OK) 0 else exit, body.toString() + "\n")
    }

    /**
     * R4b: older handlers (notably minis-config) wrote
     * `{"ok":false,"error":"unknown_path","reason":"…"}`. Rewrite that into
     * the M4 nested shape without touching a handler that already complies.
     */
    private fun canonicalizeExisting(
        result: NativeOffloadResult,
        parsed: JSONObject,
        exit: Int,
    ): NativeOffloadResult {
        if (parsed.optBoolean("ok", false)) return result
        val error = parsed.opt("error")
        if (error is JSONObject &&
            error.optString("code").isNotBlank() &&
            error.optString("message").isNotBlank()
        ) {
            return result
        }
        val rawCode = when (error) {
            is String -> error
            is JSONObject -> error.optString("code")
            else -> parsed.optString("code")
        }.ifBlank { "OPERATION_FAILED" }
        val message = parsed.optString("message")
            .ifBlank { parsed.optString("reason") }
            .ifBlank { rawCode }
        val fixed = JSONObject(parsed.toString())
        fixed.put(
            "error",
            JSONObject()
                .put("code", rawCode.uppercase(java.util.Locale.US))
                .put("message", message),
        )
        fixed.remove("reason")
        fixed.remove("message")
        val fixedExit = if (exit == EXIT_OK) EXIT_RUNTIME else exit
        return NativeOffloadResult(fixedExit, fixed.toString() + "\n")
    }

    private fun parseJson(raw: String): Any? {
        if (raw.isEmpty()) return null
        val first = raw.first()
        if (first != '{' && first != '[') return null
        return runCatching {
            if (first == '{') JSONObject(raw) else JSONArray(raw)
        }.getOrNull()
    }
}

/**
 * Thin wrapper used at the registration site, so the nine legacy CLIs get
 * the shared contract without every handler re-implementing it.
 */
internal class EnvelopeAdapter(
    private val tool: String,
    private val inner: NativeOffloadHandler,
) : NativeOffloadHandler {
    override fun handle(request: NativeOffloadRequest): NativeOffloadResult =
        OffloadEnvelope.normalize(tool, request, inner.handle(request))
}
