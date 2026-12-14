package com.openminis.app.sandbox.offload

import com.openminis.app.offload.MediaPlayerManager
import com.openminis.app.sandbox.NativeOffloadHandler
import com.openminis.app.sandbox.NativeOffloadRequest
import com.openminis.app.sandbox.NativeOffloadResult
import org.json.JSONObject

/**
 * android-player — control audio playback (and, with --float, video in a
 * chat floating window).
 *
 * Usage:
 *   android-player play <session> <path> [--float]
 *   android-player pause <session>
 *   android-player resume <session>
 *   android-player seek <session> <position_ms>
 *   android-player stop <session>
 *   android-player status <session>
 *   android-player list
 */
class PlayerOffloadHandler : NativeOffloadHandler {
    override fun handle(request: NativeOffloadRequest): NativeOffloadResult {
        val args = OffloadArgs(request.argv.drop(1), setOf("float"))
        // [T-offload-defaults-batch-android] Help only on explicit
        // --help/-h; no subcommand defaults to `list` (NOT `status`, which
        // requires a <session> id and would exit 2 with zero args).
        if (args.hasFlag("h", "help")) {
            return NativeOffloadResult(0, HELP)
        }

        val sub = args.positional.firstOrNull() ?: "list"
        val id = args.positional.getOrNull(1)
        val result = try {
            when (sub) {
                "play" -> {
                    val path = args.positional.getOrNull(2)
                    if (id == null || path == null) {
                        return invalid(args, "play: need <session> <path>")
                    }
                    if (args.hasFlag("float")) {
                        com.openminis.app.ui.floating.FloatingPlayerEntry.playFloating(id, path, request.sessionId)
                    } else {
                        MediaPlayerManager.play(id, path, chatSessionId = request.sessionId)
                    }
                }
                "pause" -> {
                    if (id == null) return invalid(args, "pause: need <session>")
                    MediaPlayerManager.pause(id)
                }
                "resume" -> {
                    if (id == null) return invalid(args, "resume: need <session>")
                    MediaPlayerManager.resume(id)
                }
                "seek" -> {
                    val pos = args.positional.getOrNull(2)?.toIntOrNull()
                    if (id == null || pos == null) {
                        return invalid(args, "seek: need <session> <position_ms>")
                    }
                    MediaPlayerManager.seek(id, pos)
                }
                "stop" -> {
                    if (id == null) return invalid(args, "stop: need <session>")
                    MediaPlayerManager.stop(id)
                }
                "status" -> {
                    if (id == null) return invalid(args, "status: need <session>")
                    MediaPlayerManager.status(id)
                }
                "list" -> MediaPlayerManager.listSessions()
                else -> return invalid(args, "unknown subcommand '$sub'")
            }
        } catch (e: Throwable) {
            return failure(args, e.message ?: "unknown")
        }
        val err = result.startsWith("Error")
        return if (err) {
            failure(args, result.removePrefix("Error:").trim())
        } else {
            // MediaPlayerManager still returns human sentences; keep the
            // message intact but under the shared {ok,data} envelope.
            val body = JSONObject().put("ok", true)
                .put("data", JSONObject().put("message", result.trimEnd('\n')))
            NativeOffloadResult(0, OffloadOutput.formatBody(body.toString(2), args) + "\n")
        }
    }

    private fun invalid(args: OffloadArgs, message: String): NativeOffloadResult {
        val body = JSONObject().put("ok", false)
            .put("error", JSONObject().put("code", "INVALID_ARGS").put("message", message))
        return NativeOffloadResult(2, OffloadOutput.formatBody(body.toString(2), args) + "\n")
    }

    private fun failure(args: OffloadArgs, message: String): NativeOffloadResult {
        val body = JSONObject().put("ok", false)
            .put("error", JSONObject().put("code", "PLAYER_ERROR").put("message", message))
        return NativeOffloadResult(1, OffloadOutput.formatBody(body.toString(2), args) + "\n")
    }

    companion object {
        private const val HELP = """android-player — control audio and video playback sessions

Usage:
  android-player                    Same as `list` (default subcommand)
  android-player play <session> <path> [--float]
  android-player pause <session>
  android-player resume <session>
  android-player seek <session> <position_ms>
  android-player stop <session>
  android-player status <session>
  android-player list

  --float   play in a floating window over the chat that ran it: a round
            icon; tap it for the player. Video needs it (there is no other
            screen for it). Audio keeps playing without it. From a chat that
            is not on screen, the window waits there and starts when that
            chat is opened.
  status / list show chat_session=<id>: the chat that started the session.
"""
    }
}
