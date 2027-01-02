package com.openminis.app.ui.chat

import android.net.Uri
import com.openminis.app.agent.jobs.AgentCallback
import com.openminis.app.data.repository.AttachedFilesInventory
import com.openminis.app.data.repository.ChatRepository
import org.json.JSONArray
import org.json.JSONObject

/**
 * [T-scheduled-preemptive-insert] Which queued prompts go out together, and
 * when.
 *
 * Two delivery points exist. The TOOL BOUNDARY — a turn's tool calls have all
 * finished and their results are in history, the next model request has not
 * been made — is where a prompt can be slipped into a running loop without
 * cutting any tool short. The DRAIN runs once the loop has converged (and
 * after a Stop).
 *
 * The rules, and why:
 *  - A scheduled fire always travels ALONE. It carries its own envelope and
 *    possibly its own prefilled tool call; merged with other prompts it
 *    became one message holding several unrelated triggers, and a prefill
 *    had no single turn to belong to.
 *  - At the tool boundary, in this order of priority
 *    ([FIX-261127-SUBAGENT-QUEUE-ANDROID], option 1+, same order as iOS and
 *    Windows):
 *      1. the user's own follow-up: it takes every queued finished /
 *         interrupted sub agent result with it, in queue order, so a result
 *         queued next to it goes in in the same message instead of being
 *         overtaken;
 *      2. finished / interrupted sub agent callbacks: all of them, merged into
 *         one message. Before, a result waited for the whole parent turn to
 *         end, often minutes behind a long tool chain;
 *      3. one scheduled fire.
 *    Everything else (progress reports and time warnings, RPC / CLI sends)
 *    keeps waiting for the drain, as [QueuedPromptOrigin] describes.
 *    [FIX-261127-ANDROID-ALIGN] Exactly iOS `QueueDeliveryPlanner.take(.toolGap)`
 *    and Windows `plan_at`: the user's batch used to take every non-scheduled
 *    prompt, and a results batch used to take the same jobs' progress too.
 *  - One scheduled fire per boundary. Several pending fires are delivered one
 *    boundary (or drain round) at a time, oldest first, so the original task
 *    still gets a model turn between them.
 *  - Non-scheduled prompts keep their old behaviour at the drain: merged into
 *    one message.
 */
internal object QueuedPromptBatching {

    /** What a tool-boundary batch is, which decides the note it carries. */
    enum class InsertKind { NONE, USER, CALLBACKS, SCHEDULED }

    /** The sub agent callback [prompt] carries, if it is a programmatic one. */
    private fun callbackOf(prompt: QueuedPrompt): AgentCallback? {
        if (prompt.isScheduledFire || prompt.origin != QueuedPromptOrigin.PROGRAMMATIC) return null
        return AgentCallback.parse(prompt.text)
    }

    /** A finished or interrupted sub agent callback: the result of a run that is over. */
    fun isResultCallback(prompt: QueuedPrompt): Boolean = when (callbackOf(prompt)?.kind) {
        AgentCallback.Kind.FINISHED, AgentCallback.Kind.INTERRUPTED -> true
        else -> false
    }

    /** The user's own follow-up (a scheduled fire never is one). */
    private fun isUserFollowUp(prompt: QueuedPrompt): Boolean =
        !prompt.isScheduledFire && prompt.origin == QueuedPromptOrigin.USER

    /** What to slip in at a tool boundary; empty = nothing may go in now. */
    fun nextInsertBatch(queue: List<QueuedPrompt>): List<QueuedPrompt> {
        // 1. The user's follow-up, with every queued sub agent result, in
        //    queue order.
        if (queue.any(::isUserFollowUp)) {
            return queue.filter { isUserFollowUp(it) || isResultCallback(it) }
        }
        // 2. Every finished / interrupted sub agent result, merged.
        val results = queue.filter(::isResultCallback)
        if (results.isNotEmpty()) return results
        // 3. One scheduled fire, oldest first.
        return queue.firstOrNull { it.isScheduledFire }?.let { listOf(it) } ?: emptyList()
    }

    /** Which of the three tool-boundary kinds [batch] is. */
    fun insertKind(batch: List<QueuedPrompt>): InsertKind = when {
        batch.isEmpty() -> InsertKind.NONE
        batch.size == 1 && batch[0].isScheduledFire -> InsertKind.SCHEDULED
        batch.any { it.origin == QueuedPromptOrigin.USER } -> InsertKind.USER
        else -> InsertKind.CALLBACKS
    }

    /**
     * What the drain sends as its next turn; empty = the queue is empty.
     *
     * [FIX-261127-SUBAGENT-QUEUE-ANDROID] Same priority as the tool boundary:
     * a user follow-up or a finished sub agent result goes before a scheduled
     * fire that queued ahead of it, so the fire cannot push it back by a whole
     * turn. Otherwise a fire at the head of the queue goes first, alone.
     */
    fun nextDrainBatch(queue: List<QueuedPrompt>): List<QueuedPrompt> {
        val first = queue.firstOrNull() ?: return emptyList()
        val priorityWaiting = queue.any {
            !it.isScheduledFire && (it.origin == QueuedPromptOrigin.USER || isResultCallback(it))
        }
        return if (first.isScheduledFire && !priorityWaiting) listOf(first) else queue.filterNot { it.isScheduledFire }
    }

    /**
     * Ids of queued fires a new fire of [taskId] replaces. Two undelivered
     * fires of the same task would run the same check twice in a row; the
     * newer one has the fresher prefilled output, so it wins. Fires of
     * different tasks never replace each other.
     */
    fun supersededBy(queue: List<QueuedPrompt>, taskId: String): List<String> =
        queue.filter { it.scheduledTaskId == taskId }.map { it.id }

    // Saved blocks are already cards and failed saves are inline. Any marker left in
    // a restored caption is literal, not a reference to another draft with the same id.
    private val pasteMarker = Regex("""\[[Pp]asted#(\d+)]""")

    private fun literalIds(target: ChatMessage): Set<Int> = pasteMarker.findAll(target.content)
        .mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()

    fun nextEditPasteId(target: ChatMessage?, next: Int): Int {
        if (target == null) return next
        val literals = literalIds(target)
        var id = next
        while (id in literals) id++
        return id
    }

    fun editablePastes(target: ChatMessage?, buffer: List<PastedText>): List<PastedText> {
        if (target == null || buffer.isEmpty()) return buffer
        val literals = literalIds(target)
        return buffer.filterNot { it.id in literals }
    }

    /** Return a stable expanded-row id that cannot collide with a real message id. */
    fun makeExpandedId(rowId: String, index: Int, existingIds: Set<String>): String {
        if (index == 0) return rowId
        val base = "$rowId:queued:$index"
        if (base !in existingIds) return base
        var suffix = index + 1
        var candidate = "$rowId:queued:$suffix"
        while (candidate in existingIds) {
            suffix++
            candidate = "$rowId:queued:$suffix"
        }
        return candidate
    }
}

/** Per-VM sidecar: queue copies retain their id; cleared/truncated prompts must not keep a paste alive. */
internal class QueuedPasteSnapshots {
    private val byPrompt = java.util.Collections.synchronizedMap(java.util.WeakHashMap<String, List<PastedText>>())

    // Transfer only referenced chips, just like staged attachments. Never consume a later draft at commit.
    fun take(prompt: QueuedPrompt, buffer: List<PastedText>, target: ChatMessage? = null): List<PastedText> {
        val snapshot = QueuedPromptBatching.editablePastes(target, buffer)
        if (snapshot.isEmpty()) return buffer
        val ids = splitPastePlaceholders(prompt.text, snapshot).second
        if (ids.isEmpty()) return buffer
        // Partition the original buffer: a protected literal still belongs to the other draft.
        val (bound, remaining) = buffer.partition { it.id in ids }
        byPrompt[prompt.id] = bound
        return remaining
    }

    fun remove(id: String) { byPrompt.remove(id) }
    fun clear() { byPrompt.clear() }

    fun plan(queue: List<QueuedPrompt>): PastePlan? {
        val buffers = queue.map { byPrompt[it.id].orEmpty() }
        if (buffers.all { it.isEmpty() }) return null
        return PastePlan.split(queue.map { it.text.ifBlank { "" } }, buffers)
    }
}

/** Only actual saved paste parts are editable as text. An upload can have the very same filename. */
internal class EditPasteIndex {
    private class Card(val uri: Uri, val offset: Int, val body: String)

    // The UI keeps the row id alive. Share the strings already read for history instead of doing
    // disk IO on the edit tap, and let a deleted row release its entries. Offsets exclude cards.
    private val rows = java.util.WeakHashMap<String, MutableList<Card>>()

    fun record(rowId: String, uri: Uri, offset: Int, body: String) {
        rows.getOrPut(rowId) { mutableListOf() }.add(Card(uri, offset, body))
    }

    fun record(rowId: String, paste: PastedParts?) {
        if (paste == null || paste.uiUris.isEmpty()) return
        var offset = 0
        var occurrence = 0
        var card = 0
        for (chunk in paste.plan.chunks) when (chunk) {
            is PasteChunk.Text -> offset += chunk.value.length
            is PasteChunk.Pasted -> {
                val body = paste.plan.occurrences[occurrence].text
                if (paste.savedMarkerIndices.getOrNull(card) == occurrence) {
                    record(rowId, paste.uiUris[card++], offset, body)
                } else offset += body.length // Failed saves already appear inline in the caption.
                occurrence++
            }
        }
    }

    fun restore(target: ChatMessage, caption: String, files: List<InputAttachment>, nextId: Int): ComposerDraft {
        val cards = rows[target.sourceDbIds.singleOrNull() ?: target.id] ?: return ComposerDraft(caption, files)
        val remaining = files.toMutableList()
        val pastes = mutableListOf<PastedText>()
        var next = nextId
        val text = buildString {
            var cursor = 0
            for (card in cards) {
                val index = remaining.indexOfFirst { !it.isImage && it.uri == card.uri }
                if (index < 0) continue // Missing file, or a different bubble in a grouped row.
                remaining.removeAt(index)
                val at = card.offset.coerceIn(cursor, caption.length)
                append(caption, cursor, at)
                val entry = PastedText(QueuedPromptBatching.nextEditPasteId(target, next), card.body)
                pastes.add(entry)
                append(entry.placeholder)
                next = entry.id + 1
                cursor = at
            }
            append(caption, cursor, caption.length)
        }
        return ComposerDraft(text, remaining, pastes)
    }
}

/** Resolve each prompt before joining: a literal in one can have the same id as a paste in another. */
internal class PastePlan private constructor(
    val prompts: List<List<PasteChunk>>,
    val chunks: List<PasteChunk>,
    val occurrences: List<PastedText>,
) {
    companion object {
        fun split(texts: List<String>, buffers: List<List<PastedText>>): PastePlan {
            val occurrences = mutableListOf<PastedText>()
            val prompts = texts.mapIndexed { i, text ->
                val (pieces, ids) = splitPastePlaceholders(text, buffers[i])
                if (ids.isNotEmpty()) {
                    val byId = buffers[i].associateBy { it.id }
                    for (piece in pieces) if (piece is PasteChunk.Pasted) occurrences.add(byId.getValue(piece.id))
                }
                pieces
            }
            return PastePlan(prompts, prompts.singleOrNull() ?: join(prompts), occurrences)
        }

        private fun join(prompts: List<List<PasteChunk>>): List<PasteChunk> {
            val chunks = mutableListOf<PasteChunk>()
            val prose = StringBuilder()
            fun flush() {
                if (prose.isNotEmpty()) chunks.add(PasteChunk.Text(prose.toString()))
                prose.clear()
            }
            var hasBody = false
            for (pieces in prompts) {
                if (pieces.isEmpty()) continue
                if (hasBody) prose.append("\n\n")
                hasBody = true
                for (piece in pieces) when (piece) {
                    is PasteChunk.Text -> prose.append(piece.value)
                    is PasteChunk.Pasted -> {
                        flush()
                        chunks.add(piece)
                    }
                }
            }
            flush()
            return chunks
        }
    }
}

/** Presentation metadata only. Never split model text on callback/XML-looking user input. */
internal class QueuedPromptBoundary private constructor(
    private val texts: List<String>,
    private val origins: List<QueuedPromptOrigin>,
    private val inputIndices: List<Int>,
    private val owners: List<Int>,
    private val imageCount: Int,
    private val pasteOwners: List<Int>,
    private val starts: List<Int>,
    private val inlinePasteParts: List<Int>,
    private val compactFileCount: Int? = null,
    /** Prompt indexes that are the app's own deferred answers (note hidden). */
    private val deferredAnswers: Set<Int> = emptySet(),
) {
    val fileCount: Int get() = compactFileCount ?: (owners.size - imageCount)

    fun bubbleText(index: Int): String =
        ChatViewModel.userBubbleText(texts[index], origins[index], deferredAnswer = index in deferredAnswers)

    // The caller has already escaped each part. Allow for both brackets and the commas;
    // an optional UI frame must never make the repository truncate a valid model row.
    fun attachTo(parts: MutableList<String>, bodyPartCount: Int, maxLength: Int) {
        val room = maxLength - parts.sumOf { it.length } - parts.size - 1
        if (parts.isEmpty() || room <= 0) return
        val array = JSONArray(parts.map { JSONObject(it) })
        // iOS skips rows with unknown part types but ignores extra keys on existing parts.
        val index = parts.indices.firstOrNull { array.getJSONObject(it).optString("type") == "text" } ?: parts.lastIndex
        fun attach(metadata: JSONObject): Boolean {
            // Re-encoding a large text part can escape every </ and exhaust even a tiny frame.
            val field = metadataField(metadata)
            if (field.length > room) return false
            parts[index] = parts[index].trimEnd().dropLast(1) + field + "}"
            return true
        }
        if (attach(partJson(array, bodyPartCount)) || attach(compactJson(bodyPartCount))) return
        // An abbreviated body count implies grouped=false. Never trim the model text to fit it.
        // An earlier answer must not hide the same suffix typed by a later user.
        val last = texts.indexOfLast { it.isNotEmpty() }
        val deferred = if (last in deferredAnswers) deferredAnswers else emptySet()
        attach(tinyJson(bodyPartCount, fileCount, QueuedPromptOrigin.USER !in origins, deferred))
    }

    // The first bodyPartCount parts are the entire caption, excluding the generated inventory.
    // Even when individual bubble offsets cannot fit, this range must survive a reload.
    private fun compactJson(bodyPartCount: Int): JSONObject = JSONObject()
        .put("grouped", false).put("bodyPartCount", bodyPartCount).put("fileCount", fileCount)
        .apply { if (QueuedPromptOrigin.USER !in origins) put("programmatic", true) }
        .apply { if (deferredAnswers.isNotEmpty()) put("deferredAnswers", JSONArray(deferredAnswers.toList())) }

    private fun partJson(parts: JSONArray, bodyPartCount: Int): JSONObject {
        val part = JSONObject()
            .put("origins", JSONArray(origins.map { it.name }))
            .put("inputIndices", JSONArray(inputIndices))
            .put("owners", JSONArray(owners))
            .put("imageCount", imageCount)
            .put("pasteOwners", JSONArray(pasteOwners))
            .put("bodyPartCount", bodyPartCount)
            .put("starts", JSONArray(starts))
            .put("lengths", JSONArray(texts.map { it.length }))
        if (inlinePasteParts.isNotEmpty()) part.put("inlinePasteParts", JSONArray(inlinePasteParts))
        if (deferredAnswers.isNotEmpty()) part.put("deferredAnswers", JSONArray(deferredAnswers.toList()))
        // A scheduled insert can rewrite the envelope. Keep large rewrites as a single body.
        if (readTexts(part, parts) != texts) {
            part.remove("starts")
            part.remove("lengths")
            if (texts.sumOf { it.length } <= 4096) part.put("texts", JSONArray(texts))
            else return compactJson(bodyPartCount)
        }
        return part
    }

    // Missing stored images/pastes are skipped by the file resolver. Keep their original
    // ordinals so the next readable file cannot move to a different prompt.
    fun expand(
        row: ChatMessage, imageSlots: List<Int>, pasteSlots: List<Int>, liveIds: List<String?> = emptyList(),
        existingIds: Set<String> = emptySet(),
    ): List<ChatMessage> {
        if (compactFileCount != null) {
            return listOf(row.copy(content = bubbleText(0), queuedOrigin = origins.single(), sourceDbIds = listOf(row.id)))
        }
        val files = row.attachmentUris.size - pasteSlots.size
        val fileOwners = if (files == fileCount) owners.drop(imageCount) else List(files) { null }
        val visibleOwners = imageSlots.map { owners.getOrNull(it) } + fileOwners +
            pasteSlots.map { pasteOwners.getOrNull(it) }
        val slots = visibleOwners.indices.groupBy { visibleOwners[it] }
        val occupied = existingIds.toMutableSet().apply {
            add(row.id)
            addAll(liveIds.filterNotNull())
        }
        return texts.mapIndexedNotNull { index, text ->
            val positions = slots[index].orEmpty()
            if (positions.isEmpty() && text.isBlank()) return@mapIndexedNotNull null
            val messageId = liveIds.getOrNull(index) ?: QueuedPromptBatching.makeExpandedId(row.id, index, occupied)
            occupied += messageId
            row.copy(
                id = messageId,
                sourceDbIds = listOf(row.id),
                content = bubbleText(index),
                queuedOrigin = origins[index],
                imageUris = positions.mapNotNull { row.imageUris.getOrNull(it) },
                imageOriginalUris = positions.filter { it < row.imageUris.size }
                    .map { row.imageOriginalUris.getOrNull(it) }.takeIf { it.any { uri -> uri != null } }.orEmpty(),
                attachmentNames = positions.mapNotNull { row.attachmentNames.getOrNull(it) },
                attachmentUris = positions.mapNotNull { row.attachmentUris.getOrNull(it - row.imageUris.size) },
            )
        }
    }

    companion object {
        const val KEY = "queuedBoundary"
        const val TYPE = "queuedPromptBoundary" // Legacy standalone part; read only.

        private fun metadataField(metadata: JSONObject) = ",\"$KEY\":$metadata"

        private fun tinyJson(
            body: Int, files: Int, programmatic: Boolean, deferred: Set<Int> = emptySet(),
        ) = JSONObject().apply {
            put("b", body)
            if (files != 0) put("f", files)
            if (programmatic) put("p", true)
            if (deferred.isNotEmpty()) put("da", JSONArray(deferred.toList()))
        }

        // An edit replaces the batch with one new turn; offsets and attachment slots can all change.
        fun forEdit(
            target: ChatMessage?, text: String, attachments: List<InputAttachment>,
            prepared: PreparedAttachments, paste: PastedParts?,
        ): QueuedPromptBoundary? {
            val origin = target?.queuedOrigin ?: return null
            return of(listOf(QueuedPrompt(target.id, text, attachments, origin)), prepared, paste)
        }

        // Preserve explicit authorship for reminder examples, and the exact caption (including
        // spaces around cards and inline fallback text) for an ordinary, non-queued paste.
        fun forComposer(
            text: String, attachments: List<InputAttachment>, prepared: PreparedAttachments, paste: PastedParts?,
            deferredAnswer: Boolean = false,
        ): QueuedPromptBoundary? {
            if (paste == null && !deferredAnswer && !text.contains("<system-reminder", ignoreCase = true)) return null
            return of(
                listOf(QueuedPrompt("composer", text, attachments, deferredAnswer = deferredAnswer)),
                prepared, paste,
            )
        }

        fun of(queue: List<QueuedPrompt>, prepared: PreparedAttachments, paste: PastedParts?): QueuedPromptBoundary {
            val inputs = queue.flatMapIndexed { i, prompt -> List(prompt.attachments.size) { i } }
            val raw = queue.map { it.text.ifBlank { "" } }
            val pasted = mutableListOf<Int>()
            val inlineParts = mutableListOf<Int>()
            val texts = if (paste == null) raw else renderPastes(paste, pasted, inlineParts)
            // queuedTurn joins nonblank *originals*. A paste-only prompt still gets its
            // separators even when it becomes a zero-length caption plus a file card.
            var end = 0
            var hasBody = false
            val starts = raw.mapIndexed { i, text ->
                if (text.isNotEmpty()) {
                    if (hasBody) end += 2
                    hasBody = true
                }
                end.also { end += texts[i].length }
            }
            return QueuedPromptBoundary(
                texts, queue.map { it.origin }, prepared.attachmentInputIndices,
                prepared.attachmentInputIndices.map { inputs[it] }, prepared.imageUris.size, pasted, starts, inlineParts,
                deferredAnswers = queue.mapIndexedNotNull { i, prompt -> i.takeIf { prompt.deferredAnswer } }.toSet(),
            )
        }

        private fun renderPastes(
            paste: PastedParts, owners: MutableList<Int>, inlineParts: MutableList<Int>,
        ): List<String> {
            val saved = paste.savedMarkerIndices.toSet()
            // The ingest writes one part per joined chunk (not per prompt). Use occurrence
            // ordinals, since two copies of the same marker can have different save results.
            val markerParts = paste.plan.chunks.mapIndexedNotNull { i, chunk ->
                i.takeIf { chunk is PasteChunk.Pasted }
            }
            val replacements = markerParts.mapIndexed { occurrence, partIndex ->
                if (occurrence in saved) return@mapIndexed null // The card carries this occurrence.
                inlineParts.add(partIndex)
                paste.plan.occurrences[occurrence].text
            }
            var ordinal = 0
            return paste.plan.prompts.mapIndexed { owner, chunks ->
                buildString {
                    for (chunk in chunks) when (chunk) {
                        is PasteChunk.Text -> append(chunk.value)
                        is PasteChunk.Pasted -> {
                            val replacement = replacements[ordinal++]
                            if (replacement == null) owners.add(owner) else append(replacement)
                        }
                    }
                }
            }
        }

        private fun storedTexts(part: JSONObject, texts: JSONArray, parts: JSONArray): List<String>? {
            val originals = List(texts.length()) { texts.getString(it) }
            // Legacy frames could contain consumed composer markers. If the stored body
            // differs, let the ordinary parts reader restore its real text and cards.
            if (!part.has("bodyPartCount") && originals.any { it.contains("[Pasted#", ignoreCase = true) } &&
                originals.filter { it.isNotBlank() }.joinToString("\n\n") != parts.optJSONObject(0)?.opt("value")
            ) return null
            return originals
        }

        private fun bodyText(parts: JSONArray, count: Int): String? {
            if (count !in 0..parts.length()) return null
            return buildString {
                for (i in 0 until count) {
                    val item = parts.getJSONObject(i)
                    when (item.getString("type")) {
                        "text" -> append(item.opt("value") as? String ?: return null)
                        "mediaRef" -> Unit // Saved pastes have a card, no editable marker.
                        else -> return null
                    }
                }
            }
        }

        private fun readTexts(part: JSONObject, parts: JSONArray): List<String>? {
            val texts = part.optJSONArray("texts")
            if (texts != null) return storedTexts(part, texts, parts)
            val lengths = part.getJSONArray("lengths")
            val starts = part.optJSONArray("starts")
            if (starts != null && starts.length() != lengths.length()) return null
            val count = if (starts == null) 1 else part.getInt("bodyPartCount")
            val body = bodyText(parts, count) ?: return null
            var start = 0
            val result = ArrayList<String>(lengths.length())
            for (i in 0 until lengths.length()) {
                val length = lengths.getInt(i)
                val offset = starts?.getInt(i) ?: if (start > 0 && length > 0) start + 2 else start
                if (offset != start) {
                    if (i == 0 || offset != start + 2 || !body.startsWith("\n\n", start)) return null
                    start += 2
                }
                if (length !in 0..(body.length - start)) return null
                result.add(body.substring(start, start + length))
                start += length
            }
            return result.takeIf { start == body.length }
        }

        fun read(parts: JSONArray, storedLength: Int? = null): QueuedPromptBoundary? {
            var legacy: JSONObject? = null
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                part.optJSONObject(KEY)?.let { return fromJson(it, parts) }
                if (part.optString("type") == TYPE) legacy = part
            }
            if (legacy != null) return fromJson(legacy, parts)
            return unframedAtLimit(parts, storedLength ?: parts.toString().length)
        }

        // The original smallest field: ,"queuedBoundary":{"grouped":false,"bodyPartCount":1,"fileCount":0}
        private const val LEGACY_COMPACT_LENGTH = 67

        private fun unframedAtLimit(parts: JSONArray, storedLength: Int): QueuedPromptBoundary? {
            // Old rows that could not fit a compact field, and new rows with no room at all,
            // have no on-disk bit to spare. Missing metadata in that range means ungrouped.
            val room = ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH - storedLength
            if (room >= LEGACY_COMPACT_LENGTH || parts.length() == 0) return null
            val last = parts.optJSONObject(parts.length() - 1)?.opt("value") as? String
            val inventory = parts.length() > 1 && last != null &&
                last.startsWith("${AttachedFilesInventory.OPEN_TAG}\n  <file path=\"${AttachedFilesInventory.UPLOADS_DIR}") &&
                last.endsWith("\n${AttachedFilesInventory.CLOSE_TAG}")
            val count = if (inventory) parts.length() - 1 else parts.length()
            val files = if (inventory) {
                // Never turn inventory quoted in the body into cards. Keep real image refs for deduplication.
                val tail = JSONArray()
                for (i in 0 until count) {
                    val item = parts.optJSONObject(i) ?: continue
                    if (item.optString("type") == "mediaRef") tail.put(item)
                }
                AttachedFilesInventory.uploadedFiles(tail.put(parts.optJSONObject(count))).size
            } else 0
            return fromJson(tinyJson(count, files, false), parts)
        }

        private fun readCompact(part: JSONObject, parts: JSONArray): QueuedPromptBoundary? {
            val tiny = part.has("b")
            val body = bodyText(parts, part.getInt(if (tiny) "b" else "bodyPartCount")) ?: return null
            // Older rewritten envelopes kept owners/imageCount instead of fileCount.
            val files = if (tiny) part.optInt("f", 0)
                else if (part.has("fileCount")) part.getInt("fileCount")
                else part.getJSONArray("owners").length() - part.getInt("imageCount")
            if (files < 0) return null
            val programmatic = part.optBoolean("p") || part.optBoolean("programmatic") ||
                part.optJSONArray("origins")?.optString(0) == QueuedPromptOrigin.PROGRAMMATIC.name
            val origin = if (programmatic) QueuedPromptOrigin.PROGRAMMATIC else QueuedPromptOrigin.USER
            val deferred = if (tiny && part.has("da")) {
                // Original queue indices collapse to the one restored bubble at index zero.
                val indices = part.getJSONArray("da")
                if ((0 until indices.length()).any { indices.getInt(it) >= 0 }) setOf(0) else emptySet()
            } else if (part.has("deferredAnswers")) {
                part.getJSONArray("deferredAnswers").let { arr -> (0 until arr.length()).map { arr.getInt(it) }.toSet() }
            } else emptySet()
            return QueuedPromptBoundary(listOf(body), listOf(origin), emptyList(), emptyList(), 0,
                emptyList(), emptyList(), emptyList(), compactFileCount = files,
                deferredAnswers = deferred,
            )
        }

        private fun fromJson(part: JSONObject, parts: JSONArray): QueuedPromptBoundary? {
            return try {
                if (part.has("b") || !part.optBoolean("grouped", true)) return readCompact(part, parts)
                fun indices(key: String) = part.getJSONArray(key).let { arr -> List(arr.length()) { arr.getInt(it) } }
                val texts = readTexts(part, parts) ?: return null
                val origins = part.getJSONArray("origins").let { arr ->
                    List(arr.length()) { i ->
                        when (arr.getString(i)) {
                            "USER" -> QueuedPromptOrigin.USER
                            "PROGRAMMATIC" -> QueuedPromptOrigin.PROGRAMMATIC
                            else -> return null
                        }
                    }
                }
                if (origins.size != texts.size) return null
                val inputs = indices("inputIndices")
                val owners = indices("owners")
                val images = part.getInt("imageCount")
                val pastes = indices("pasteOwners")
                val inlineParts = if (part.has("inlinePasteParts")) indices("inlinePasteParts") else emptyList()
                val count = part.optInt("bodyPartCount", 0)
                if (inlineParts.any { it !in 0 until count || parts.optJSONObject(it)?.optString("type") != "text" }) return null
                if (texts.isEmpty() || owners.size != inputs.size || images !in 0..owners.size ||
                    owners.any { it !in texts.indices } || pastes.any { it !in texts.indices }
                ) return null
                val starts = if (part.has("starts")) indices("starts") else emptyList()
                val deferred = if (part.has("deferredAnswers")) indices("deferredAnswers").toSet() else emptySet()
                QueuedPromptBoundary(texts, origins, inputs, owners, images, pastes, starts, inlineParts,
                    deferredAnswers = deferred)
            } catch (_: org.json.JSONException) {
                null
            }
        }
    }
}
