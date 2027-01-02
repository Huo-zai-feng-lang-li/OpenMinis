package com.openminis.app.data

import android.content.Context
import com.openminis.app.agent.jobs.AgentCallback
import com.openminis.app.backup.BackupFormat
import com.openminis.app.data.db.MessageEntity
import com.openminis.app.data.repository.AttachedFilesInventory
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.logging.AppLogger
import com.openminis.app.ui.chat.ChatMessage
import com.openminis.app.ui.chat.ModelImageRef
import com.openminis.app.ui.chat.QueuedPromptBoundary
import com.openminis.app.ui.chat.QueuedPromptOrigin
import com.openminis.app.ui.chat.UploadedFileRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

internal class BranchAttachmentException(cause: Throwable? = null) :
    IOException("Cannot safely copy an attachment or pasted text. No branch was created.", cause)

/**
 * Clone a session (or its skill/memory artifacts) into a fresh local session.
 * Mirrors iOS `SessionForkManager`. Android MVP only implements the **local**
 * branch of the iOS API — `forkSession` (from iCloud-mirrored remote devices)
 * is deferred until we ship a cross-device sync layer; see spec §7.8.
 *
 * The returned session carries "(Copy)" suffix and entirely new message ids,
 * so the duplicate and its source are independent. Compact markers ARE cloned
 * (T-session-duplicate-compact-marker-android, iOS parity e8ac8b82) with their
 * message-id references remapped onto the duplicated messages, so the compact
 * divider/shadow is preserved on the copy.
 */
class SessionForkManager(
    private val chatRepository: ChatRepository,
    private val skillRepository: SkillRepository? = null,
    private val filesDir: File,
) {
    companion object {
        private const val TAG = "SessionForkManager"
        // Chat reload hides only complete, exact tags; preview cleanup also eats literal fragments.
        private val DATE_PREFIX = Regex("""(?:media/)?[0-9]{4}/[0-9]{2}/[0-9]{2}/""")
    }

    /**
     * Deep-copy a local session: creates a new session with the same model id
     * and copies every message's payload. Returns the new session's id or
     * null if [sessionId] doesn't exist.
     *
     * Carries over user-meaningful session metadata so the duplicate looks
     * and behaves like the source:
     *   - `category` — drives the session-list icon + colour swatch (see
     *     SessionListScreen.categoryStyle). The bug that motivated this fix:
     *     a "Coding" session duplicated as a generic uncategorised chat with
     *     a default icon. iOS duplicateSession copies this too.
     *   - `modelBinding` — user-pinned model override; if the source session
     *     was pinned to a specific model, the copy should keep it pinned.
     *   - `memoryEnabled` — user-toggled per-session; expectation is that
     *     the copy inherits the source's memory setting rather than
     *     defaulting to on.
     *
     * Deliberately NOT copied (the duplicate is a new session at creation
     * time, not a clone of the source's lifecycle):
     *   - `pinnedAt` (the copy starts unpinned)
     *   - `source` (origin tag like "shortcut" — the copy was made via the
     *     duplicate button, not via the original entry point)
     *   - `editCount` (starts at 0)
     *   - `lastMessage` (createSession seeds it; refreshed by appendMessage)
     *   - `id` / `createdAt` / `updatedAt` (new identity, current timestamps)
     */
    suspend fun duplicateSession(sessionId: String): String? {
        val source = chatRepository.getSession(sessionId) ?: run {
            AppLogger.warning(TAG, "duplicateSession: $sessionId not found")
            return null
        }
        val messages = chatRepository.loadMessages(sessionId)
        val dupTitle = "${source.title ?: "Chat"} (Copy)"
        // Mirror iOS: the copy keeps the source's category so the session-list
        // icon + colour stay consistent with the original. [FEAT-261113-06]
        // And who chose it: a copy of a hand-picked icon is still hand-picked.
        val new = chatRepository.createSession(
            modelId = source.modelId,
            title = dupTitle,
            category = source.category,
            categorySource = source.categorySource,
        )
        // Carry over the user's per-session model binding (the "pinned model"
        // override) so duplicating a coding session pinned to GPT-5 stays
        // pinned to GPT-5 in the copy.
        if (source.modelBinding != null) {
            chatRepository.updateSessionBinding(new.id, source.modelBinding, source.modelId)
        }
        // Carry over the per-session memory toggle. Sessions default
        // memoryEnabled=1, so we only need to push the disabled state through;
        // the matching state is already in place from createSession.
        if (source.memoryEnabled == 0) {
            chatRepository.dao.updateMemoryEnabled(new.id, 0)
        }
        // T239: carry over the per-session thinking-mode override so a
        // duplicate of a "tuned to MEDIUM" session opens at MEDIUM rather
        // than reverting to the default (parity with memoryEnabled).
        source.thinkingOverride?.let { override ->
            chatRepository.dao.updateThinkingOverride(new.id, override)
        }
        // [T-session-duplicate-compact-marker-android] Track old→new message id
        // and old→new sort_order so copied compact markers (which reference DB
        // message ids + legacy sort_orders) can be remapped onto the freshly
        // minted duplicate messages. appendMessage returns the new MessageEntity
        // (id + sortOrder), so no re-query is needed. Aligns iOS e8ac8b82.
        // [FIX-261105-13] The copy's own session folder, and media paths
        // under the source's folder moved to the copy's.
        val copiedFiles = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SessionFolderCopy.copy(filesDir, sessionId, new.id)
        }
        AppLogger.info(TAG, "duplicateSession: copied $copiedFiles file(s) to ${new.id}")
        val oldToNewId = HashMap<String, String>()
        val oldToNewSort = HashMap<String, Int>()
        for (msg in messages) {
            val newMsg = chatRepository.appendMessage(
                sessionId = new.id,
                role = msg.role,
                partsJson = com.openminis.app.backup.BackupRecordMapper.rebaseMediaPaths(msg.partsJson, sessionId, new.id),
                // [T-usage-step1] Marked copied so the Usage page does not count it twice.
                tokenUsage = com.openminis.app.usage.StoredUsageJson.markCopied(msg.tokenUsage),
                reasoningContent = msg.reasoningContent,
                // [FIX-261029-09] The copy re-sends the same prompts, times included.
                sentTime = msg.sentTime,
            )
            oldToNewId[msg.id] = newMsg.id
            oldToNewSort[msg.id] = newMsg.sortOrder
        }

        // [T-session-duplicate-compact-marker-android] Copy compact markers
        // AFTER all messages are appended (so the new sort_orders exist). A
        // session with zero markers makes this a clean no-op — the normal
        // duplicate path is untouched. Each marker is remapped independently so
        // multi-compact sessions copy all dividers, in created_at order
        // (listCompactMarkers returns ASC by created_at).
        val markers = chatRepository.dao.listCompactMarkers(sessionId)
        if (markers.isNotEmpty()) {
            // Remap a referenced message id through the copy map. null → null.
            fun remapId(id: String?): String? = id?.let { oldToNewId[it] }
            // Resolve a legacy sort_order fallback to the NEW message's
            // sort_order via the referenced id; keep the original when the id
            // is null or can't be resolved (legacy markers without ids).
            fun remapSort(messageId: String?, original: Int): Int =
                messageId?.let { oldToNewSort[it] } ?: original
            var copied = 0
            for (marker in markers) {
                // All source messages are copied, so every non-null id field
                // MUST resolve. If one doesn't, the source marker is already
                // dangling — skip it rather than write a dangling copy.
                val firstKeptNew = remapId(marker.firstKeptMessageId)
                val lastCompactedNew = remapId(marker.lastCompactedMessageId)
                val boundaryNew = remapId(marker.boundaryMessageId)
                if ((marker.firstKeptMessageId != null && firstKeptNew == null) ||
                    (marker.lastCompactedMessageId != null && lastCompactedNew == null) ||
                    (marker.boundaryMessageId != null && boundaryNew == null)
                ) {
                    AppLogger.warning(
                        TAG,
                        "duplicateSession: skipping compact marker ${marker.id} — a referenced message id is not in the copy map (dangling source marker)",
                    )
                    continue
                }
                val copy = marker.copy(
                    id = java.util.UUID.randomUUID().toString(),
                    sessionId = new.id,
                    firstKeptSortOrder = remapSort(marker.firstKeptMessageId, marker.firstKeptSortOrder),
                    uiBoundarySortOrder = marker.uiBoundarySortOrder?.let {
                        remapSort(marker.boundaryMessageId, it)
                    },
                    boundaryMessageId = boundaryNew,
                    firstKeptMessageId = firstKeptNew,
                    lastCompactedMessageId = lastCompactedNew,
                    // summary / compactedCount / createdAt / version verbatim.
                )
                chatRepository.dao.insertCompactMarker(copy)
                copied++
            }
            AppLogger.info(TAG, "duplicateSession: copied $copied/${markers.size} compact marker(s) to ${new.id}")
        }

        AppLogger.info(
            TAG,
            "duplicated session $sessionId → ${new.id} (${messages.size} msgs, " +
                "category=${source.category}, modelBinding=${source.modelBinding}, " +
                "memoryEnabled=${source.memoryEnabled})",
        )
        return new.id
    }

    /**
     * [T-android-session-branch] Fork [sessionId] at [throughMessageId]: copy
     * every message up to and including that turn, leaving the source intact.
     * The cut is widened to the end of the assistant turn so a tool_use is
     * never separated from its tool_result. Unlike [duplicateSession], a branch
     * owns its dated media too, so deleting the original cannot break replay.
     */
    suspend fun branchSession(
        sessionId: String,
        throughMessageId: String,
        title: String,
    ): String? {
        val source = chatRepository.getSession(sessionId) ?: run {
            AppLogger.warning(TAG, "branchSession: $sessionId not found")
            return null
        }
        val all = chatRepository.loadMessages(sessionId)
        val cut = all.indexOfFirst { it.id == throughMessageId }
        if (cut < 0) {
            AppLogger.warning(TAG, "branchSession: message $throughMessageId not in $sessionId")
            return null
        }
        var end = cut
        while (end + 1 < all.size) {
            val next = all[end + 1]
            if (next.role == "user" && startsForkTurn(next)) break
            end++
        }
        val prefix = all.subList(0, end + 1).toList()
        if (prefix.isEmpty()) return null

        val new = chatRepository.newSession(
            modelId = source.modelId,
            title = title,
            memoryEnabled = source.memoryEnabled != 0,
            category = source.category,
            categorySource = source.categorySource,
        ).copy(modelBinding = source.modelBinding, thinkingOverride = source.thinkingOverride)
        val sessionIds = withContext(Dispatchers.IO) { chatRepository.dao.listSessions().map { it.id }.toSet() }
        val paths = BranchPaths(sessionId, new.id, filesDir, sessionIds)
        val history = withContext(Dispatchers.Default) { prefix.map(paths::prepare) }
        SessionFolderCopy.withBranchFiles(filesDir, sessionId, new.id, paths.required, paths.externalCopies) { copied ->
            val caller = currentCoroutineContext()
            // Check cancellation inside Room. A cancelled dispatch back AFTER commit must
            // never be mistaken for a rollback and remove a committed branch’s files.
            withContext(NonCancellable) {
                chatRepository.dao.writeBranch {
                    caller.ensureActive()
                    check(chatRepository.getSession(sessionId) != null) { "Branch source was deleted" }
                    check(chatRepository.getSession(new.id) == null) { "Branch id already exists" }
                    chatRepository.dao.insertSession(new)
                    copyBranchHistory(sessionId, new.id, history, if (copied) paths else null)
                    caller.ensureActive()
                }
            }
        }
        AppLogger.info(
            TAG,
            "branched session $sessionId → ${new.id} at $throughMessageId " +
                "(${prefix.size}/${all.size} msgs)",
        )
        return new.id
    }

    private suspend fun copyBranchHistory(
        sessionId: String, newId: String, prefix: List<MessageEntity>, paths: BranchPaths?,
    ) {
        val oldToNewId = HashMap<String, String>()
        val oldToNewSort = HashMap<String, Int>()
        for (msg in prefix) {
            val newMsg = chatRepository.appendMessage(
                sessionId = newId,
                role = msg.role,
                partsJson = msg.partsJson,
                tokenUsage = com.openminis.app.usage.StoredUsageJson.markCopied(msg.tokenUsage),
                reasoningContent = msg.reasoningContent,
                sentTime = msg.sentTime,
            )
            msg.errorInfo?.let { chatRepository.updateMessageErrorInfo(newMsg.id, it) }
            oldToNewId[msg.id] = newMsg.id
            oldToNewSort[msg.id] = newMsg.sortOrder
        }

        for (marker in chatRepository.dao.listCompactMarkers(sessionId)) {
            fun remapId(id: String?): String? = id?.let { oldToNewId[it] }
            fun remapSort(messageId: String?, original: Int): Int =
                messageId?.let { oldToNewSort[it] } ?: original
            val firstKeptNew = remapId(marker.firstKeptMessageId)
            val lastCompactedNew = remapId(marker.lastCompactedMessageId)
            val boundaryNew = remapId(marker.boundaryMessageId)
            if ((marker.firstKeptMessageId != null && firstKeptNew == null) ||
                (marker.lastCompactedMessageId != null && lastCompactedNew == null) ||
                (marker.boundaryMessageId != null && boundaryNew == null)
            ) {
                continue
            }
            chatRepository.dao.insertCompactMarker(
                marker.copy(
                    id = java.util.UUID.randomUUID().toString(),
                    sessionId = newId,
                    summary = paths?.summary(marker.summary) ?: marker.summary,
                    firstKeptSortOrder = remapSort(marker.firstKeptMessageId, marker.firstKeptSortOrder),
                    uiBoundarySortOrder = marker.uiBoundarySortOrder?.let {
                        remapSort(marker.boundaryMessageId, it)
                    },
                    boundaryMessageId = boundaryNew,
                    firstKeptMessageId = firstKeptNew,
                    lastCompactedMessageId = lastCompactedNew,
                ),
            )
        }
    }

    // Backup/duplicate intentionally keep dated paths shared. Branch moves both layouts in one pass.
    private class BranchPaths(
        private val from: String,
        private val to: String,
        private val filesDir: File,
        private val sessionIds: Set<String>,
    ) {
        private data class InventoryBoundary(val bodyPartCount: Int, val fileCount: Int)

        val required = mutableSetOf<String>()
        val externalCopies = mutableMapOf<String, String>()
        private val dated = if (SessionFolderCopy.canCopyBranchFiles(from, to)) {
            Regex("""(?<![0-9])(${DATE_PREFIX.pattern})${Regex.escape(from)}/""")
        } else null

        fun summary(text: String): String = dated?.replace(text) { "${it.groupValues[1]}$to/" } ?: text

        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

        // A short ID can be the year, month, day or even "media". Replace only the owner segment.
        private fun ownerOffset(path: String, modelCopy: Boolean = false, requiredMedia: Boolean = false): Int? {
            if (dated == null) throw BranchAttachmentException()
            val offset = SessionFolderCopy.branchOwnerOffset(path) ?:
                if (requiredMedia) throw BranchAttachmentException() else return null
            val end = path.indexOf('/', offset).let { if (it < 0) path.length else it }
            val owner = path.substring(offset, end)
            if (owner == from) return offset
            if (!SessionFolderCopy.canCopyBranchFiles(owner, to)) throw BranchAttachmentException()
            if (owner !in sessionIds) {
                if (requiredMedia || modelCopy) throw BranchAttachmentException()
                return null
            }
            if (SessionFolderCopy.safeBranchPath(filesDir, path, requireFile = !modelCopy) == null) {
                if (requiredMedia || modelCopy) throw BranchAttachmentException()
                return null
            }
            if (!modelCopy) {
                val target = path.replaceRange(offset, end, to)
                externalCopies[path] = target
                // Same key shape as `move`: the walk reports filesDir-relative
                // paths, so a bare dated path needs the `media/` root and a
                // session-tree path needs `minis-sessions/`.
                required += SessionFolderCopy.branchFileKey(path) ?: throw BranchAttachmentException()
            }
            return offset
        }

        private fun requireUpload(linuxPath: String) {
            if (dated == null) throw BranchAttachmentException()
            val name = ModelImageRef.safeName(AttachedFilesInventory.uploadName(linuxPath))
                ?: throw BranchAttachmentException()
            required += "minis-sessions/$from/attachments/uploads/$name"
        }

        private fun checkMedia(value: JsonObject, nested: Boolean) {
            val uploads = value.string(UploadedFileRef.STORE_KEY) == UploadedFileRef.STORE_UPLOADS
            val linux = value.string("linuxPath").orEmpty()
            if (uploads || linux.startsWith(AttachedFilesInventory.UPLOADS_DIR)) requireUpload(linux)
            if (uploads) return // This legacy form ignores relativePath.
            val path = value.string("relativePath") ?: throw BranchAttachmentException()
            val modelCopy = value.string(ModelImageRef.COPY_KEY) == ModelImageRef.COPY_MODEL
            val offset = ownerOffset(path, modelCopy = modelCopy, requiredMedia = true)
                ?: throw BranchAttachmentException()
            if (modelCopy) {
                val end = path.indexOf('/', offset).let { if (it < 0) path.length else it }
                val prefix = "${path.substring(offset, end)}/attachments/"
                if (offset != 0 || !path.startsWith(prefix) || ModelImageRef.safeName(path.removePrefix(prefix)) == null) {
                    throw BranchAttachmentException()
                }
                // A model copy is never copied by a branch (the reader rebuilds it),
                // so it may only be re-pointed when the uploads original is present:
                // replay falls back to it. Without that the branch would carry a
                // dangling reference. A symlinked/unsafe copy still fails outright.
                SessionFolderCopy.safeBranchPath(filesDir, path, requireFile = false)
                    ?: throw BranchAttachmentException()
                val hasUpload = linux.startsWith(AttachedFilesInventory.UPLOADS_DIR) && linux.isNotEmpty() &&
                    SessionFolderCopy.safeBranchPath(
                        filesDir,
                        "$from/attachments/uploads/${AttachedFilesInventory.uploadName(linux)}",
                        requireFile = true,
                    ) != null
                if (!hasUpload) throw BranchAttachmentException()
            } else if (!nested && (offset == 0 || path.startsWith("media/"))) {
                // Replay opens unmarked parts (including pastes) relative to the media root.
                throw BranchAttachmentException()
            }
        }

        private fun checkPart(part: JsonObject, user: Boolean, scanInventory: Boolean = user) {
            when (part.string("type")) {
                "mediaRef" -> checkMedia(part["value"] as? JsonObject ?: throw BranchAttachmentException(), nested = false)
                "text" -> if (scanInventory) {
                    for (entry in AttachedFilesInventory.entries(part.string("value").orEmpty())) {
                        if (entry.linuxPath.startsWith(AttachedFilesInventory.UPLOADS_DIR)) requireUpload(entry.linuxPath)
                    }
                }
            }
        }

        private fun readParts(json: String): JsonArray? {
            if ("mediaRef" !in json && "relativePath" !in json && "user-attached-files" !in json &&
                "\\u" !in json
            ) return null
            return try {
                BackupFormat.json.parseToJsonElement(json) as? JsonArray
            } catch (_: IllegalArgumentException) {
                // Replay also accepts lenient org.json rows. Do not silently skip their attachments.
                val normalized = runCatching { JSONArray(json).toString() }.getOrNull() ?: return null
                BackupFormat.json.parseToJsonElement(normalized) as? JsonArray
            }
        }

        private fun inventoryBoundary(root: JsonArray): InventoryBoundary? {
            for (part in root) {
                if (part !is JsonObject) continue
                val metadata = (part[QueuedPromptBoundary.KEY] as? JsonObject)
                    ?: if (part.string("type") == QueuedPromptBoundary.TYPE) part else continue
                // The standard frame uses the long keys; a frame written at the
                // row-length limit uses the short ones (`b` = body parts, `f` =
                // file attachments). Both must be read or a fork would treat a
                // literal XML example inside the body as a real attachment.
                fun int(vararg keys: String): Int? {
                    for (key in keys) (metadata[key] as? JsonPrimitive)?.content?.toIntOrNull()?.let { return it }
                    return null
                }
                val body = int("bodyPartCount", "b") ?: continue
                val owners = metadata["owners"] as? JsonArray
                val fileCount = if (owners != null) {
                    val images = int("imageCount") ?: continue
                    owners.size - images
                } else {
                    int("fileCount", "f") ?: 0
                }
                if (body !in 0..root.size || fileCount < 0) continue
                return InventoryBoundary(body, fileCount)
            }
            return null
        }

        private fun move(path: String, modelCopy: Boolean): JsonPrimitive? {
            val offset = ownerOffset(path, modelCopy = modelCopy) ?: return null
            val end = path.indexOf('/', offset).let { if (it < 0) path.length else it }
            if (path.substring(offset, end) != from) return JsonPrimitive(path.replaceRange(offset, end, to))
            // checkMedia has already rejected an unsafe/missing model copy that has no
            // uploads original to fall back to; here a missing copy is simply not made
            // a required file, and its reference is re-pointed like any other.
            if (modelCopy) {
                val shaped = SessionFolderCopy.safeBranchPath(filesDir, path, requireFile = false)
                    ?: throw BranchAttachmentException()
                if (Files.notExists(shaped.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    return JsonPrimitive(path.replaceRange(offset, offset + from.length, to))
                }
            }
            required += SessionFolderCopy.branchFileKey(path) ?: throw BranchAttachmentException()
            return JsonPrimitive(path.replaceRange(offset, offset + from.length, to))
        }

        fun prepare(message: MessageEntity): MessageEntity {
            val json = message.partsJson
            val root = readParts(json) ?: return message
            val boundary = inventoryBoundary(root)
            for ((index, part) in root.withIndex()) if (part is JsonObject) {
                val scanInventory = message.role == "user" &&
                    (boundary == null || (boundary.fileCount > 0 && index >= boundary.bodyPartCount))
                checkPart(part, message.role == "user", scanInventory)
            }
            var changed = false
            fun walk(element: JsonElement): JsonElement = when (element) {
                is JsonArray -> JsonArray(element.map(::walk))
                is JsonObject -> JsonObject(element.mapValues { (key, value) ->
                    if (key == "mediaRef" && value is JsonObject) checkMedia(value, nested = true)
                    val path = if (key == "relativePath" &&
                        element.string(UploadedFileRef.STORE_KEY) != UploadedFileRef.STORE_UPLOADS
                    ) {
                        element.string(key)?.let {
                            move(it, element.string(ModelImageRef.COPY_KEY) == ModelImageRef.COPY_MODEL)
                        }
                    } else null
                    if (path != null) changed = true
                    path ?: walk(value)
                })
                else -> element
            }
            val result = walk(root)
            if (!changed) return message
            val parts = result.toString()
            // Expanding a short ID must not make appendMessage truncate away the attachment.
            if (parts.length > ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH) throw BranchAttachmentException()
            return message.copy(partsJson = parts)
        }
    }

    // Unlike error persistence, a fork follows the visible turn across hidden resume nudges.
    private fun startsForkTurn(message: MessageEntity): Boolean {
        val parts = runCatching { JSONArray(message.partsJson) }.getOrNull() ?: return true
        val boundary = QueuedPromptBoundary.read(parts, message.partsJson.length)
        if (hasDirectForkInput(parts, framed = boundary != null)) return true
        if (boundary == null) return AttachedFilesInventory.uploadedFiles(parts).isNotEmpty()

        // Media parts already cut the turn. As on reload, only the generated inventory counts
        // as files, and each queued prompt has its own origin even when stored in one text part.
        if (boundary.fileCount > 0) return true
        val row = ChatMessage(message.id, message.role, "")
        val hasToolResult = (0 until parts.length()).any {
            parts.optJSONObject(it)?.optString("type") == "toolResult"
        }
        return boundary.expand(row, emptyList(), emptyList()).any {
            hasForkText(it.content, it.queuedOrigin, hasToolResult)
        }
    }

    private fun hasDirectForkInput(parts: JSONArray, framed: Boolean): Boolean {
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: return true
            when (part.optString("type")) {
                "toolResult" -> continue
                QueuedPromptBoundary.TYPE -> if (!framed) return true
                "text" -> {
                    val raw = part.opt("value") as? String ?: return true
                    if (!framed && hasForkText(raw, hasToolResult = hasToolResult(parts))) return true
                }
                else -> return true
            }
        }
        return false
    }

    private fun hasToolResult(parts: JSONArray): Boolean = (0 until parts.length()).any {
        parts.optJSONObject(it)?.optString("type") == "toolResult"
    }

    private fun hasForkText(
        raw: String,
        origin: QueuedPromptOrigin? = null,
        hasToolResult: Boolean = false,
    ): Boolean {
        // A user can quote even an entire reminder or callback verbatim.
        if (origin == QueuedPromptOrigin.USER) return raw.isNotBlank()
        // Old rows carry no origin. Reuse the exact rule the bubble and the edit
        // box use, then parse callbacks out of the text that rule leaves. Do NOT
        // strip every <system-reminder> here: legacyUserVisibleText already
        // returns the user's own text verbatim when the tag was typed by hand,
        // and removing it would hide a real new question from this classifier.
        val visible = com.openminis.app.data.repository.InternalTags.legacyUserVisibleText(
            raw,
            hasToolResult = hasToolResult,
            isKnownInternalNudge = ChatMessage.isInternalUserNudgeText(raw.trim()),
        )
        if (visible !== raw) return visible.isNotBlank()
        val callbacks = AgentCallback.splitLeading(visible, singleReport = origin == QueuedPromptOrigin.PROGRAMMATIC)
        return (callbacks?.remainder ?: visible).isNotBlank()
    }

    /**
     * Clone a skill into the local library. When [skillRepository] is wired,
     * reuses `importFromContent` so the skill lands in DB + `SKILL.md` just
     * like a fresh import. Returns whether the import succeeded.
     */
    fun copySkill(content: String, source: SkillRepository.ImportSource = SkillRepository.ImportSource.FILE): Boolean {
        val repo = skillRepository ?: run {
            AppLogger.warning(TAG, "copySkill: SkillRepository not injected")
            return false
        }
        return repo.importFromContent(content, source) != null
    }

    /**
     * Persist a memory note (plain Markdown / text) under
     * `<filesDir>/minis-global/memory/<fileName>`. Mirrors iOS
     * `SessionForkManager.copyRemoteMemory` which writes under
     * `minisMemoryPersistentDir`. Overwrites if the file already exists.
     */
    fun copyMemory(fileName: String, content: String): Boolean {
        if (fileName.contains("/") || fileName.contains("..")) {
            AppLogger.warning(TAG, "copyMemory: rejecting unsafe fileName '$fileName'")
            return false
        }
        val dir = File(filesDir, "minis-global/memory").apply { mkdirs() }
        return try {
            File(dir, fileName).writeText(content)
            true
        } catch (e: Exception) {
            AppLogger.warning(TAG, "copyMemory: write failed: ${e.message}")
            false
        }
    }
}

/** Convenience: default-wire against application context. */
fun SessionForkManager(
    context: Context,
    chatRepository: ChatRepository,
    skillRepository: SkillRepository? = null,
): SessionForkManager = SessionForkManager(
    chatRepository = chatRepository,
    skillRepository = skillRepository,
    filesDir = context.filesDir,
)
