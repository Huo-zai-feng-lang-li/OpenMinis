package com.openminis.app.data

import android.content.Context
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.db.MessageEntity
import com.openminis.app.data.model.ModelAttributionSnapshot
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.logging.AppLogger
import java.io.File

/**
 * Clone a session (or its skill/memory artifacts) into a fresh local session.
 * Mirrors iOS `SessionForkManager`. Android MVP only implements the **local**
 * branch of the iOS API — `forkSession` (from iCloud-mirrored remote devices)
 * is deferred until we ship a cross-device sync layer; see spec §7.8.
 *
 * Two shapes of copy live here:
 *  - [duplicateSession] — the whole chat, "Foo (Copy)".
 *  - [branchSession] — the prefix up to one turn, "(Branch)": the fork users
 *    expect when they want two continuations of the same conversation.
 *
 * Both mint entirely new message ids, so the copy and its source are
 * independent. Compact markers ARE cloned with their message-id references
 * remapped onto the copied messages (T-session-duplicate-compact-marker-android,
 * iOS parity e8ac8b82), so the compact divider/shadow survives; a marker that
 * points past a branch's cut is skipped rather than written dangling.
 */
class SessionForkManager(
    private val chatRepository: ChatRepository,
    private val skillRepository: SkillRepository? = null,
    private val filesDir: File,
) {
    companion object {
        private const val TAG = "SessionForkManager"
        private const val ROLE_USER = "user"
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
        val new = chatRepository.createSession(
            modelId = source.modelId,
            title = dupTitle,
        )
        carryOverSettings(source, new.id, dupTitle)
        val copy = copyMessages(new.id, messages)
        copyCompactMarkers(sessionId, new.id, copy)

        AppLogger.info(
            TAG,
            "duplicated session $sessionId → ${new.id} (${messages.size} msgs, " +
                "category=${source.category}, modelBinding=${source.modelBinding}, " +
                "memoryEnabled=${source.memoryEnabled})",
        )
        return new.id
    }

    /**
     * [T-android-session-branch] Fork [sessionId] at [throughMessageId]: the new
     * session gets every message up to and including that turn, and nothing
     * after it. The source is untouched — this is a copy, not a move.
     *
     * The cut always lands on a turn boundary. If [throughMessageId] is a user
     * message, the assistant answer that belongs to it is pulled in too; a
     * conversation that ends on an unanswered user bubble is not something the
     * composer or the provider adapters expect to resume from, and a cut
     * through an assistant turn would strip a `toolUse` of its `toolResult`.
     *
     * [title] is passed in (not derived here) because the suffix word is
     * localized and the numbering needs the caller's session list; see
     * `SessionDuplicateTitle.make`.
     *
     * Returns the new session's id, or null when the source or the message is
     * gone (deleted while the menu was open).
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
        while (end + 1 < all.size && all[end + 1].role != ROLE_USER) end++
        val prefix = ArrayList(all.subList(0, end + 1))
        if (prefix.isEmpty()) return null

        val new = chatRepository.createSession(
            modelId = source.modelId,
            title = title,
        )
        carryOverSettings(source, new.id, title)
        val copy = copyMessages(new.id, prefix)
        copyCompactMarkers(sessionId, new.id, copy)

        AppLogger.info(
            TAG,
            "branched session $sessionId → ${new.id} at $throughMessageId " +
                "(${prefix.size}/${all.size} msgs, cut=${prefix.last().sortOrder})",
        )
        return new.id
    }

    /**
     * Session-level settings a copy should inherit. Kept in one place so
     * duplicate and branch cannot drift apart (the duplicate path once lost
     * `thinkingOverride` because the two lists were written separately).
     */
    private suspend fun carryOverSettings(source: ChatSessionEntity, newId: String, title: String) {
        // Mirror iOS: carry over the source's category onto the copy so the
        // session-list icon + colour stay consistent with the original.
        if (source.category != null) {
            chatRepository.updateSessionTitleAndCategory(newId, title, source.category)
        }
        // Carry over the user's per-session model binding (the "pinned model"
        // override) so duplicating a coding session pinned to GPT-5 stays
        // pinned to GPT-5 in the copy.
        if (source.modelBinding != null) {
            chatRepository.updateSessionBinding(newId, source.modelBinding, source.modelId)
        }
        // Carry over the per-session memory toggle. Sessions default
        // memoryEnabled=1, so we only need to push the disabled state through;
        // the matching state is already in place from createSession.
        if (source.memoryEnabled == 0) {
            chatRepository.dao.updateMemoryEnabled(newId, 0)
        }
        // T239: carry over the per-session thinking-mode override so a
        // duplicate of a "tuned to MEDIUM" session opens at MEDIUM rather
        // than reverting to the default (parity with memoryEnabled).
        source.thinkingOverride?.let { override ->
            chatRepository.dao.updateThinkingOverride(newId, override)
        }
    }

    /** Old message id → new id, and old id → the new row's sort_order. */
    private class CopyMaps(
        val ids: HashMap<String, String>,
        val sorts: HashMap<String, Int>,
    )

    /**
     * Append [messages] to [newSessionId] in order, minting new ids.
     *
     * [ModelAttributionSnapshot] is carried per message: the Usage page reads
     * those four columns to attribute tokens, and a copy without them falls
     * back to "estimated from the session" — the duplicate would silently
     * become less accurate than its source.
     */
    private suspend fun copyMessages(
        newSessionId: String,
        messages: List<MessageEntity>,
    ): CopyMaps {
        val maps = CopyMaps(HashMap(messages.size), HashMap(messages.size))
        for (msg in messages) {
            val snapshot =
                if (msg.modelId != null && msg.modelDisplayName != null && msg.providerType != null) {
                    ModelAttributionSnapshot(
                        modelId = msg.modelId,
                        displayName = msg.modelDisplayName,
                        providerTypeRaw = msg.providerType,
                        providerInstanceId = msg.providerInstanceId,
                    )
                } else {
                    null
                }
            val newMsg = chatRepository.appendMessage(
                sessionId = newSessionId,
                role = msg.role,
                partsJson = msg.partsJson,
                // [T-usage-step1] Marked copied so the Usage page does not count it twice.
                tokenUsage = com.openminis.app.usage.StoredUsageJson.markCopied(msg.tokenUsage),
                reasoningContent = msg.reasoningContent,
                modelSnapshot = snapshot,
            )
            maps.ids[msg.id] = newMsg.id
            maps.sorts[msg.id] = newMsg.sortOrder
        }
        return maps
    }

    /**
     * [T-session-duplicate-compact-marker-android] Copy compact markers AFTER
     * all messages are appended, so the new sort_orders exist. A session with
     * zero markers makes this a clean no-op.
     *
     * Each marker is remapped independently so multi-compact sessions copy all
     * dividers, in created_at order (listCompactMarkers returns ASC). A marker
     * that references a message outside the copied set — the normal case for
     * every marker past a branch's cut — is skipped instead of being written
     * with a dangling id.
     */
    private suspend fun copyCompactMarkers(
        sourceSessionId: String,
        newSessionId: String,
        copy: CopyMaps,
    ) {
        val markers = chatRepository.dao.listCompactMarkers(sourceSessionId)
        if (markers.isEmpty()) return
        // Remap a referenced message id through the copy map. null → null.
        fun remapId(id: String?): String? = id?.let { copy.ids[it] }
        // Resolve a legacy sort_order fallback to the NEW message's sort_order
        // via the referenced id; keep the original when the id is null or
        // can't be resolved (legacy markers without ids).
        fun remapSort(messageId: String?, original: Int): Int =
            messageId?.let { copy.sorts[it] } ?: original
        var copied = 0
        for (marker in markers) {
            // If a non-null id field does not resolve, the marker is either
            // dangling in the source or sits past the branch cut — skip it
            // rather than write a dangling copy.
            val firstKeptNew = remapId(marker.firstKeptMessageId)
            val lastCompactedNew = remapId(marker.lastCompactedMessageId)
            val boundaryNew = remapId(marker.boundaryMessageId)
            if ((marker.firstKeptMessageId != null && firstKeptNew == null) ||
                (marker.lastCompactedMessageId != null && lastCompactedNew == null) ||
                (marker.boundaryMessageId != null && boundaryNew == null)
            ) {
                AppLogger.warning(
                    TAG,
                    "copyCompactMarkers: skipping compact marker ${marker.id} — a referenced " +
                        "message id is not in the copy map (dangling or past the branch cut)",
                )
                continue
            }
            val markerCopy = marker.copy(
                id = java.util.UUID.randomUUID().toString(),
                sessionId = newSessionId,
                firstKeptSortOrder = remapSort(marker.firstKeptMessageId, marker.firstKeptSortOrder),
                uiBoundarySortOrder = marker.uiBoundarySortOrder?.let {
                    remapSort(marker.boundaryMessageId, it)
                },
                boundaryMessageId = boundaryNew,
                firstKeptMessageId = firstKeptNew,
                lastCompactedMessageId = lastCompactedNew,
                // summary / compactedCount / createdAt / version verbatim.
            )
            chatRepository.dao.insertCompactMarker(markerCopy)
            copied++
        }
        AppLogger.info(TAG, "copyCompactMarkers: copied $copied/${markers.size} marker(s) to $newSessionId")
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
