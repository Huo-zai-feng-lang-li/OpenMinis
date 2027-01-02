package com.openminis.app.ui.chat

import android.net.Uri
import androidx.room.Room
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.ProductionSources
import com.openminis.app.agent.jobs.AgentCallback
import com.openminis.app.agent.userask.UserAskDeferred
import com.openminis.app.data.db.MessageEntity
import com.openminis.app.ui.chat.share.ChatShareContent
import org.json.JSONArray
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.MediaRef
import com.openminis.app.data.repository.AttachedFilesInventory
import com.openminis.app.data.storage.MediaStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class QueuedDrainGuardTest {
    private val dropped = PreparedAttachments(
        imageParts = emptyList(), imageUris = emptyList(), attachmentNames = emptyList(),
        mediaRefPartsJson = emptyList(), imageUploadPaths = emptyList(),
        attachedFilesXml = null, nonImageUris = emptyList(),
    )

    private fun turn(vararg texts: String, prepared: PreparedAttachments = dropped) =
        ChatAttachmentIngest.queuedTurn(texts.toList(), prepared) { null }

    @Test
    fun droppedFilesAndBlankCaptionsProduceNoModelParts() {
        assertTrue(turn("").parts.isEmpty())
        assertTrue(turn("", "  \n", "").parts.isEmpty())
        // Display metadata alone must not make a user message sendable.
        assertTrue(turn("", prepared = dropped.copy(attachmentNames = listOf("x"))).parts.isEmpty())
    }

    @Test
    fun combinedBatchKeepsRealTextWhenFilesFail() {
        val merged = turn("", "first", "  ", "second")
        assertEquals("first\n\nsecond", merged.text)
        assertEquals(listOf(AgentContentPart.Text("first"), AgentContentPart.Text("second")), merged.parts)
    }

    @Test
    fun survivingImageOrFileIsSendableWithoutText() {
        val image = LLMMessage.ImagePart(byteArrayOf(1), "image/png")
        val photo = turn("", prepared = dropped.copy(imageParts = listOf(image)))
        assertTrue(photo.parts.single() is AgentContentPart.ImageData)
        val xml = "<user-attached-files><file path=\"a.pdf\" /></user-attached-files>"
        val document = turn("", prepared = dropped.copy(attachedFilesXml = xml))
        assertEquals(AgentContentPart.Text(xml), document.parts.single())
    }

    private fun queued(id: String, vararg files: String) = ChatMessage(
        id = "queued_msg_$id", role = "user", content = id, isQueued = true, queuedPromptId = id,
        attachmentNames = files.toList(), attachmentUris = files.map { Uri.parse("content://staged/$it") },
    )

    private fun input(id: String, name: String) = InputAttachment(
        id = id, fileName = name, uri = Uri.parse("content://staged/$id"),
        mimeType = if (name.endsWith(".png")) "image/png" else "application/pdf",
        kind = if (name.endsWith(".png")) InputAttachment.Kind.IMAGE else InputAttachment.Kind.DOCUMENT,
    )

    private fun readCompatibleBoundary(json: String, expectedIndex: Int): QueuedPromptBoundary {
        val parts = JSONArray(json)
        val iosTypes = setOf("text", "mediaRef", "toolUse", "toolResult")
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            val type = part.getString("type")
            assertFalse(type == "queuedPromptBoundary")
            assertTrue(type in iosTypes)
            assertEquals(i == expectedIndex, part.has("queuedBoundary"))
        }
        assertFalse(parts.getJSONObject(expectedIndex).getJSONObject("queuedBoundary").has("type"))
        return checkNotNull(QueuedPromptBoundary.read(parts))
    }

    @Test
    fun singleQueuedPromptUsesFirstTextEvenAfterAPastedRef() {
        val prompt = QueuedPrompt("u", "[Pasted#1] caption [Pasted#2] tail")
        fun ref(id: Int) = ChatPartsJson.buildMediaRefPartJson(
            MediaRef("$id", "pastes/$id", PastedMedia.MIME, PastedMedia.fileNameFor(id)))
        val body = listOf(
            ref(1), """{"type":"text","value":" caption "}""", ref(2), """{"type":"text","value":" tail"}""",
        )
        val plan = PastePlan.split(listOf(prompt.text), listOf(listOf(PastedText(1, "one"), PastedText(2, "two"))))
        val paste = PastedParts(body, "", emptyList(), emptyList(), plan, listOf(0, 1))
        val json = ChatPartsJson.buildUserPartsJson(prompt.text, emptyList(), bodyPartsJson = body,
            boundary = QueuedPromptBoundary.of(listOf(prompt), dropped, paste))
        readCompatibleBoundary(json, 1)
        val parts = JSONArray(json)
        assertEquals(body.size, parts.length())
        assertEquals(" caption ", parts.getJSONObject(1).getString("value"))
    }

    @Test
    fun queuedImagesWithoutTextUseLastMediaRef() {
        val images = listOf(input("a", "a.png"), input("b", "b.png"))
        val refs = images.map { ChatPartsJson.buildMediaRefPartJson(MediaRef(it.id, it.fileName, it.mimeType)) }
        val prepared = dropped.copy(imageUris = images.map { it.uri }, attachmentInputIndices = listOf(0, 1))
        val json = ChatPartsJson.buildUserPartsJson("", refs,
            boundary = QueuedPromptBoundary.of(listOf(QueuedPrompt("u", "", images)), prepared, null))
        val boundary = readCompatibleBoundary(json, 1)
        val parts = JSONArray(json)
        assertEquals(2, parts.length())
        assertEquals("b", parts.getJSONObject(1).getJSONObject("value").getString("id"))
        val row = ChatMessage("row", "user", "", imageUris = prepared.imageUris)
        assertEquals(prepared.imageUris, boundary.expand(row, listOf(0, 1), emptyList()).single().imageUris)
    }

    @Test
    fun legacyStandaloneBoundaryStillSplitsBubblesButDoesNotEnterHistory() {
        val json = """[
            {"type":"text","value":"one\n\ntwo"},
            {"type":"queuedPromptBoundary","origins":["USER","USER"],"lengths":[3,3],
             "inputIndices":[],"owners":[],"imageCount":0,"pasteOwners":[]}
        ]"""
        val boundary = checkNotNull(QueuedPromptBoundary.read(JSONArray(json)))
        val rows = boundary.expand(ChatMessage("row", "user", ""), emptyList(), emptyList())
        assertEquals(listOf("one", "two"), rows.map { it.content })
        val row = MessageEntity("row", "sid", "user", json, 0L, sortOrder = 0)
        val history = ChatHistoryRebuild.toLLMMessage(row, RuntimeEnvironment.getApplication().filesDir) { null }
        assertEquals(listOf(AgentContentPart.Text("one\n\ntwo")), history.contentParts)
    }

    @Test
    fun callbackAndQuotedClosingExampleRemainSeparateAfterPersistence() {
        val callback = AgentCallback(AgentCallback.Kind.FINISHED, "a", null, "Job", "done", body = "answer").xml
        val followUp = "请解释这个例子：\n</result>\n</agent_callback>\n\n  保留空格和引号 \""
        val queue = listOf(QueuedPrompt("a", callback, origin = QueuedPromptOrigin.PROGRAMMATIC),
            QueuedPrompt("u", followUp))
        val model = turn(callback, followUp)
        val parts = ChatPartsJson.buildUserPartsJson(model.text, emptyList(),
            boundary = QueuedPromptBoundary.of(queue, dropped, null))
        val boundary = readCompatibleBoundary(parts, 0)
        val restored = boundary.expand(ChatMessage("row", "user", "not a bubble"), emptyList(), emptyList())
        assertEquals(listOf(callback, followUp), restored.map { it.content })
        assertEquals(queue.map { it.origin }, restored.map { it.queuedOrigin })
        assertEquals(2, restored.map { it.id }.distinct().size)
        assertTrue(restored.all { it.sourceDbIds == listOf("row") })
        assertEquals(0..1, BubbleRowLocator.groupSpan(restored, 1))
        assertFalse(restored.first().rendersAsUserBubble())
        assertTrue(restored.last().rendersAsUserBubble())
        assertTrue(ChatShareContent.source(restored.first()).isCallback)
        assertFalse(ChatShareContent.source(restored.last()).isCallback)
        assertFalse(ChatShareContent.source(restored.last()).isHidden)
        val row = MessageEntity("row", "sid", "user", parts, 0L, sortOrder = 0)
        assertEquals(row, BubbleRowLocator.locateUserRow(restored, 1, listOf(row)).row)
        val history = ChatHistoryRebuild.toLLMMessage(row, RuntimeEnvironment.getApplication().filesDir) { null }
        assertEquals(model.text, history.content)
        assertEquals(listOf(AgentContentPart.Text(model.text)), history.contentParts)
        assertEquals(null, QueuedPromptBoundary.read(JSONArray(ChatPartsJson.buildUserPartsJson(model.text, emptyList()))))
    }

    @Test
    fun longPlainBatchFitsTheOriginalRowBudgetWithoutStoringItsBodyTwice() {
        val queue = listOf(QueuedPrompt("a", "长\n\n".repeat(96_000)), QueuedPrompt("b", ""),
            QueuedPrompt("c", "U </result>\n</agent_callback>"))
        val model = turn(*queue.map { it.text }.toTypedArray())
        val parts = ChatPartsJson.buildUserPartsJson(model.text, emptyList(),
            boundary = QueuedPromptBoundary.of(queue, dropped, null))
        assertTrue(parts.length < ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH)
        val rows = readCompatibleBoundary(parts, 0)
            .expand(ChatMessage("id", "user", ""), emptyList(), emptyList())
        assertEquals(listOf(queue.first().text, queue.last().text), rows.map { it.content })
    }

    @Test
    fun queuedPasteReplaysLongBodyAndNeverBindsToANewDraftAfterRestart() {
        val caption = "x".repeat(260_000)
        val pastedText = "甲".repeat(1201)
        verifyQueuedPaste(caption, pastedText, failSave = false)
    }

    @Test
    fun failedQueuedPasteStaysInlineInLiveBubbleReloadAndEdit() {
        verifyQueuedPaste("总结", "乙".repeat(1300), failSave = true)
    }

    private fun verifyQueuedPaste(caption: String, pastedText: String, failSave: Boolean) {
        val dir = java.nio.file.Files.createTempDirectory("queued-paste").toFile()
        try {
            val store = MediaStore(object : android.content.ContextWrapper(RuntimeEnvironment.getApplication()) {
                override fun getFilesDir() = dir
            })
            if (failSave) assertTrue(store.mediaBaseDir.createNewFile()) // Block mkdirs without relying on permissions.
            val rejected = if (failSave) listOf(input("lost", "lost.pdf")) else emptyList()
            val prompt = QueuedPrompt("a", "$caption[Pasted#1]", rejected)
            val queue = listOf(prompt)
            val snapshots = QueuedPasteSnapshots()
            val composer = mutableListOf(PastedText(1, pastedText), PastedText(2, "not sent"))
            assertEquals(listOf(composer.last()), snapshots.take(prompt, composer))
            composer.clear() // Removing the live chips must not change the queued body.
            val paste = checkNotNull(ChatAttachmentIngest.pastedParts(
                checkNotNull(snapshots.plan(queue)), "sid", store, Uri::fromFile,
            ))
            val boundary = QueuedPromptBoundary.of(queue, dropped, paste)
            val json = ChatPartsJson.buildUserPartsJson(prompt.text, emptyList(), bodyPartsJson = paste.partsJson,
                boundary = boundary)
            assertTrue(json.length <= ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH)
            val meta = JSONArray(json).getJSONObject(0).getJSONObject(QueuedPromptBoundary.KEY)
            assertFalse(meta.has("texts"))
            assertEquals(2, meta.getInt("bodyPartCount"))
            assertEquals(if (failSave) "[]" else "[0]", meta.getJSONArray("pasteOwners").toString())
            assertEquals(if (failSave) "[1]" else null, meta.optJSONArray("inlinePasteParts")?.toString())
            val row = MessageEntity("row", "sid", "user", json, 0L, sortOrder = 0)
            val history = ChatHistoryRebuild.toLLMMessage(row, store.mediaBaseDir) { null }
            assertEquals(caption + pastedText, history.content)
            val live = ChatViewModel.drainedMessages(emptyList(), queue, listOf(row.id), dropped, paste, boundary).single()
            assertEquals(if (failSave) caption + pastedText else caption, live.content)
            assertEquals(if (failSave) 0 else 1, live.attachmentUris.size)
            val reloaded = readCompatibleBoundary(json, 0).expand(
                live.copy(content = ""), emptyList(), paste.uiUris.indices.toList(),
            ).single()
            assertEquals(live.content, reloaded.content)
            assertEquals(live.attachmentUris, reloaded.attachmentUris)
            val (edited, consumed) = expandPastePlaceholders(reloaded.content, listOf(PastedText(1, "另一份草稿")))
            assertEquals(live.content, edited)
            assertTrue(consumed.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aLaterDraftCannotBindToAnEarlierLiteralEvenWhenTheyDrainTogether() {
        val literal = QueuedPrompt("old", "[Pasted#1]")
        val snapshots = QueuedPasteSnapshots()
        snapshots.take(literal, emptyList())
        val draft = PastedText(1, "甲".repeat(1201))
        val later = QueuedPrompt("later", "new [pasted#1]")
        val callback = QueuedPrompt("cb", "callback [Pasted#1]", origin = QueuedPromptOrigin.PROGRAMMATIC)
        assertEquals(null, snapshots.plan(listOf(literal)))
        assertTrue(snapshots.take(later, listOf(draft)).isEmpty())
        assertEquals(null, snapshots.plan(listOf(literal)))
        val queue = listOf(literal, later, callback)
        val dir = java.nio.file.Files.createTempDirectory("queued-same-id").toFile()
        try {
            val store = MediaStore(object : android.content.ContextWrapper(RuntimeEnvironment.getApplication()) {
                override fun getFilesDir() = dir
            })
            val paste = checkNotNull(ChatAttachmentIngest.pastedParts(
                checkNotNull(snapshots.plan(queue)), "sid", store, Uri::fromFile,
            ))
            val expected = "${literal.text}\n\nnew ${draft.text}\n\n${callback.text}"
            assertEquals(expected, paste.modelText)
            assertEquals(1, paste.uiUris.size)
            val boundary = QueuedPromptBoundary.of(queue, dropped, paste)
            val json = ChatPartsJson.buildUserPartsJson(turn(*queue.map { it.text }.toTypedArray()).text,
                emptyList(), bodyPartsJson = paste.partsJson, boundary = boundary)
            val row = MessageEntity("row", "sid", "user", json, 0L, sortOrder = 0)
            assertEquals(expected, ChatHistoryRebuild.toLLMMessage(row, store.mediaBaseDir) { null }.content)
            val live = ChatViewModel.drainedMessages(emptyList(), queue, listOf(row.id), dropped, paste, boundary)
            val restored = readCompatibleBoundary(json, 0).expand(
                ChatMessage(row.id, "user", "", attachmentNames = paste.uiNames, attachmentUris = paste.uiUris),
                emptyList(), listOf(0),
            )
            assertEquals(listOf(literal.text, "new ", callback.text), restored.map { it.content })
            assertEquals(listOf(0, 1, 0), restored.map { it.attachmentUris.size })
            assertEquals(live.map { it.content }, restored.map { it.content })
            val fresh = PastedText(2, "fresh paste during edit")
            assertEquals(2, QueuedPromptBatching.nextEditPasteId(restored.first(), 1))
            val aliases = restored.first().copy(content = "[pasted#01] [Pasted#2] [Pasted#999999999999]")
            assertEquals(3, QueuedPromptBatching.nextEditPasteId(aliases, 1))
            val available = QueuedPromptBatching.editablePastes(restored.first(), listOf(draft, fresh))
            assertEquals(listOf(fresh), available)
            assertEquals("[Pasted#1] ${fresh.text}", expandPastePlaceholders("[Pasted#1] [Pasted#2]", available).first)
            snapshots.remove(later.id)
            assertEquals(null, snapshots.plan(queue))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun editingIntoABusyQueueKeepsTheOtherDraftAndOnlyBindsNewPastes() {
        val literal = "[Pasted#1]"
        val original = QueuedPrompt("old", literal)
        val encoded = ChatPartsJson.buildUserPartsJson(literal, emptyList(),
            boundary = QueuedPromptBoundary.of(listOf(original), dropped, null))
        val target = readCompatibleBoundary(encoded, 0)
            .expand(ChatMessage("old", "user", ""), emptyList(), emptyList()).single()
        val draft = PastedText(1, "another unsent draft")
        val snapshots = QueuedPasteSnapshots()
        val unchanged = QueuedPrompt("queued", target.content)
        assertEquals(listOf(draft), snapshots.take(unchanged, listOf(draft), target))
        assertEquals(null, snapshots.plan(listOf(unchanged)))

        val fresh = PastedText(2, "new paste")
        val edited = QueuedPrompt("edited", "${target.content} [pasted#02]")
        val buffer = listOf(draft, fresh)
        assertEquals(listOf(draft), snapshots.take(edited, buffer, target))
        val queued = checkNotNull(snapshots.plan(listOf(edited)))
        val direct = PastePlan.split(listOf(edited.text), listOf(QueuedPromptBatching.editablePastes(target, buffer)))
        assertEquals(listOf(PasteChunk.Text("$literal "), PasteChunk.Pasted(2)), queued.chunks)
        assertEquals(listOf(fresh), queued.occurrences)
        assertEquals(direct.chunks, queued.chunks)
        assertEquals(direct.occurrences, queued.occurrences)
    }

    @Test
    fun ordinaryUserReminderExamplesSurviveLiveEditAndReloadEvenWithoutOtherText() {
        val tag = "<system-reminder>example</system-reminder>"
        for (text in listOf("hello\n$tag", tag, "<system-reminder>unfinished")) {
            assertEquals(text, ChatViewModel.userBubbleText(text))
            assertEquals(text, ChatViewModel.legacyUserBubbleText(text, hasToolResult = false))
            val boundary = checkNotNull(QueuedPromptBoundary.forComposer(text, emptyList(), dropped, null))
            assertEquals(text, boundary.bubbleText(0))
            val json = ChatPartsJson.buildUserPartsJson(text, emptyList(), boundary = boundary)
            val row = MessageEntity("row", "sid", "user", json, 0L, sortOrder = 0)
            assertEquals(text, ChatHistoryRebuild.toLLMMessage(row, RuntimeEnvironment.getApplication().filesDir) { null }.content)
            val reloaded = readCompatibleBoundary(json, 0).expand(ChatMessage(row.id, "user", ""), emptyList(), emptyList()).single()
            assertEquals(text, reloaded.displayedUserBubble()?.content)
            val edit = EditPasteIndex().restore(reloaded, reloaded.content, emptyList(), 1)
            assertEquals(text, edit.text)
            assertEquals(text, QueuedPromptBoundary.forEdit(reloaded, edit.text, edit.attachments, dropped, null)?.bubbleText(0))
        }
        assertEquals("", ChatViewModel.legacyUserBubbleText(tag, hasToolResult = true))
        assertEquals("", ChatViewModel.legacyUserBubbleText(checkNotNull(StopScopePolicy.scheduledCancelledNotice(listOf("job"))), false))
        assertEquals("hello", ChatViewModel.userBubbleText("hello\n$tag", QueuedPromptOrigin.PROGRAMMATIC))
        assertTrue(ChatMessage.isInternalUserNudgeText(ChatMessage.SUBAGENT_RESUME_NUDGE_TEXT))
        assertEquals(null, QueuedPromptBoundary.forComposer("plain", emptyList(), dropped, null))
    }

    @Test
    fun clearingChatDiscardsUnsentAndQueuedPastesBeforeAMarkerCanBeTypedAgain() {
        val old = PastedText(1, "OLD_BODY")
        val prompt = QueuedPrompt("before-clear", old.placeholder)
        val snapshots = QueuedPasteSnapshots()
        assertTrue(snapshots.take(prompt, listOf(old)).isEmpty())
        assertEquals(listOf(old), snapshots.plan(listOf(prompt))?.occurrences)
        snapshots.clear()
        assertEquals(null, snapshots.plan(listOf(prompt)))
        val typed = QueuedPrompt("after-clear", old.placeholder)
        assertTrue(snapshots.take(typed, emptyList()).isEmpty())
        assertEquals(null, snapshots.plan(listOf(typed)))
        val json = ChatPartsJson.buildUserPartsJson(typed.text, emptyList())
        val row = MessageEntity("new", "sid", "user", json, 0L, sortOrder = 0)
        assertEquals(old.placeholder, ChatHistoryRebuild.toLLMMessage(row, RuntimeEnvironment.getApplication().filesDir) { null }.content)
        body("clearChat").assertInOrder(
            "chatEpoch++", "_pastedTexts.value = emptyList()", "queuedPastes.clear()",
            "editPastes = EditPasteIndex()", "_promptQueue.value = emptyList()",
        )
        assertFalse(body("clearChat").contains("nextPasteId ="))
        vm.substringAfter("    private fun sendMessage(").assertInOrder(
            "val sendEpoch = chatEpoch", "val sendPastes = if (headless) emptyList() else _pastedTexts.value",
            "ensureCurrentChat(sendEpoch, prepared)", "val pasted = ChatAttachmentIngest.pastedParts(",
        )
        for (name in listOf("injectQueuedPromptsAsNewTurn", "drainQueuedPrompts")) {
            body(name).assertInOrder("queuedCommit.commit(queuedIds)", "ensureCurrentChat(epoch, prepared)", "buildPastedParts(queued, sid)")
        }
    }

    @Test
    fun resendingAQueuedEditRebuildsOneBoundaryAndProtectsTheNextEdit() {
        val target = ChatMessage("old", "user", "[Pasted#1]", queuedOrigin = QueuedPromptOrigin.USER)
        val text = "甲<system-reminder>乙</system-reminder>[Pasted#1]"
        val boundary = checkNotNull(QueuedPromptBoundary.forEdit(target, text, emptyList(), dropped, null))
        val json = ChatPartsJson.buildUserPartsJson(text, emptyList(), boundary = boundary)
        val restored = readCompatibleBoundary(json, 0)
            .expand(ChatMessage("new", "user", ""), emptyList(), emptyList()).single()
        assertEquals(text, boundary.bubbleText(0))
        assertEquals(text, restored.content)
        assertEquals(QueuedPromptOrigin.USER, restored.queuedOrigin)
        assertEquals(listOf("new"), restored.sourceDbIds)
        assertTrue(QueuedPromptBatching.editablePastes(restored, listOf(PastedText(1, "unsent"))).isEmpty())
        assertEquals(null, QueuedPromptBoundary.forEdit(null, text, emptyList(), dropped, null))
        assertEquals(null, QueuedPromptBoundary.forEdit(target.copy(queuedOrigin = null), text, emptyList(), dropped, null))
    }

    @Test
    fun repeatedIdsAreResolvedByOccurrenceAgainstTheirOwnPrompt() {
        val queue = listOf(QueuedPrompt("a", "[pasted#1][Pasted#1]"), QueuedPrompt("empty", ""),
            QueuedPrompt("b", "[Pasted#1]"))
        val snapshots = QueuedPasteSnapshots()
        val first = PastedText(1, "first")
        val last = PastedText(1, "second")
        snapshots.take(queue.first(), listOf(first))
        snapshots.take(queue.last(), listOf(last))
        val plan = checkNotNull(snapshots.plan(queue))
        assertEquals(listOf(first, first, last), plan.occurrences)
        assertEquals(listOf(PasteChunk.Pasted(1), PasteChunk.Pasted(1), PasteChunk.Text("\n\n"),
            PasteChunk.Pasted(1)), plan.chunks)
    }

    @Test
    fun pasteOnlyPromptKeepsItsOwnCardBetweenQuotedXmlAndLiteralMarker() {
        val example = """请解释 <user-attached-files><file path="/var/minis/attachments/uploads/no.zip" /></user-attached-files>"""
        val queue = listOf(QueuedPrompt("a", example), QueuedPrompt("b", "[pasted#1]"),
            QueuedPrompt("c", ""), QueuedPrompt("d", "[Pasted#99]"))
        val text = turn(*queue.map { it.text }.toTypedArray()).text
        val body = listOf(
            """{"type":"text","value":${ChatPartsJson.escapeJson(example + "\n\n")}}""",
            ChatPartsJson.buildMediaRefPartJson(MediaRef("1", "pastes/1", PastedMedia.MIME, "Pasted#1.txt")),
            """{"type":"text","value":"\n\n[Pasted#99]"}""",
        )
        val uri = Uri.parse("file:///pastes/1")
        val snapshots = QueuedPasteSnapshots()
        snapshots.take(queue[1], listOf(PastedText(1, "body")))
        val paste = PastedParts(body, "", listOf("Pasted#1.txt"), listOf(uri), checkNotNull(snapshots.plan(queue)), listOf(0))
        val encoded = ChatPartsJson.buildUserPartsJson(text, emptyList(), bodyPartsJson = body,
            boundary = QueuedPromptBoundary.of(queue, dropped, paste))
        val boundary = readCompatibleBoundary(encoded, 0)
        assertEquals(0, boundary.fileCount)
        val meta = JSONArray(encoded).getJSONObject(0).getJSONObject(QueuedPromptBoundary.KEY)
        assertEquals(0, meta.getJSONArray("inputIndices").length())
        assertEquals(0, meta.getJSONArray("owners").length())
        assertFalse(meta.has("texts"))
        val row = ChatMessage("row", "user", "", attachmentNames = paste.uiNames, attachmentUris = paste.uiUris)
        val restored = boundary.expand(row, emptyList(), listOf(0))
        assertEquals(listOf(example, "", "[Pasted#99]"), restored.map { it.content })
        assertEquals(listOf(emptyList<Uri>(), listOf(uri), emptyList<Uri>()), restored.map { it.attachmentUris })
    }

    @Test
    fun oldComposerMarkerDoesNotOverridePersistedInlineTextButAnUnconsumedLiteralSurvives() {
        val body = "总结[Pasted#1]"
        val legacy = """{"type":"queuedPromptBoundary","origins":["USER"],"texts":["$body"],
            "inputIndices":[],"owners":[],"imageCount":0,"pasteOwners":[]}"""
        val consumed = JSONArray("""[{"type":"text","value":"总结"},{"type":"text","value":"真正的正文"},$legacy]""")
        assertEquals(null, QueuedPromptBoundary.read(consumed))
        val literal = JSONArray("""[{"type":"text","value":"$body"},$legacy]""")
        assertEquals(body, checkNotNull(QueuedPromptBoundary.read(literal)).bubbleText(0))
    }

    @Test
    fun anUnmappableLargeRewriteFallsBackToTheActualBodyInsteadOfCopyingTheOriginal() {
        val original = "a".repeat(260_000)
        val rewritten = "b".repeat(260_000)
        val queue = listOf(QueuedPrompt("a", original, origin = QueuedPromptOrigin.PROGRAMMATIC))
        val json = ChatPartsJson.buildUserPartsJson(rewritten, emptyList(),
            boundary = QueuedPromptBoundary.of(queue, dropped, null))
        assertTrue(json.length <= ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH)
        val parts = JSONArray(json)
        assertEquals(rewritten, parts.getJSONObject(0).getString("value"))
        assertFalse(parts.getJSONObject(0).getJSONObject(QueuedPromptBoundary.KEY).getBoolean("grouped"))
        val restored = checkNotNull(QueuedPromptBoundary.read(parts))
            .expand(ChatMessage("id", "user", ""), emptyList(), emptyList()).single()
        assertEquals(rewritten, restored.content)
        assertEquals(QueuedPromptOrigin.PROGRAMMATIC, restored.queuedOrigin)
    }

    @Test
    fun boundaryNeverPushesAnOtherwiseValidRowOverTheRepositoryLimit() {
        val overhead = ChatPartsJson.buildUserPartsJson("", emptyList()).length
        val body = "x".repeat(ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH - overhead)
        val queue = listOf(QueuedPrompt("a", body))
        val json = ChatPartsJson.buildUserPartsJson(body, emptyList(), boundary = QueuedPromptBoundary.of(queue, dropped, null))
        assertEquals(ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH, json.length)
        assertEquals(body, JSONArray(json).getJSONObject(0).getString("value"))

        val nearLimit = body.dropLast(96) // A compact frame fits but the full one does not.
        val compact = ChatPartsJson.buildUserPartsJson(nearLimit, emptyList(),
            boundary = QueuedPromptBoundary.of(listOf(QueuedPrompt("a", nearLimit)), dropped, null))
        assertTrue(compact.length <= ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH)
        val part = JSONArray(compact).getJSONObject(0)
        assertEquals(nearLimit, part.getString("value"))
        assertFalse(part.getJSONObject(QueuedPromptBoundary.KEY).getBoolean("grouped"))
    }

    @Test
    fun compactBoundaryPreservesAnEntireReminderShapedUserPromptAtTheRowLimit() {
        val text = "<system-reminder>" + "汉".repeat(499_841) + "</system-reminder>"
        val base = ChatPartsJson.buildUserPartsJson(text, emptyList())
        assertEquals(499_904, base.length)
        assertEquals(96, ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH - base.length)
        val queue = listOf(QueuedPrompt("q", text))
        val boundary = QueuedPromptBoundary.of(queue, dropped, null)
        val encoded = ChatPartsJson.buildUserPartsJson(text, emptyList(), boundary = boundary)
        assertTrue(encoded.length <= ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH)
        val metadata = JSONArray(encoded).getJSONObject(0).getJSONObject(QueuedPromptBoundary.KEY)
        assertFalse(metadata.getBoolean("grouped"))
        assertEquals(1, metadata.getInt("bodyPartCount"))
        val row = readCompatibleBoundary(encoded, 0).expand(ChatMessage("id", "user", ""), emptyList(), emptyList()).single()
        assertEquals(text, boundary.bubbleText(0))
        assertEquals(text, row.content)
        assertEquals(QueuedPromptOrigin.USER, row.queuedOrigin)
        assertTrue(row.rendersAsUserBubble())
    }

    @Test
    fun minimalBoundaryFitsWhenOnly37CharactersRemainAndPreservesLiteralMarkup() {
        val text = "<system-reminder>" + "汉".repeat(499_900) + "</system-reminder>"
        val original = ChatPartsJson.buildUserPartsJson(text, emptyList())
        assertEquals(499_963, original.length)
        assertEquals(37, ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH - original.length)
        // Previous builds left this exact row unframed. It must also survive the upgrade.
        val old = checkNotNull(QueuedPromptBoundary.read(JSONArray(original), original.length))
        assertEquals(text, old.bubbleText(0))
        val json = ChatPartsJson.buildUserPartsJson(text, emptyList(),
            boundary = QueuedPromptBoundary.of(listOf(QueuedPrompt("q", text)), dropped, null))
        assertTrue(json.length <= ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH)
        assertEquals(text, JSONArray(json).getJSONObject(0).getString("value"))
        val restored = readCompatibleBoundary(json, 0)
            .expand(ChatMessage("row", "user", ""), emptyList(), emptyList()).single()
        assertEquals(text, restored.content)
        assertEquals(QueuedPromptOrigin.USER, restored.queuedOrigin)
        assertTrue(restored.rendersAsUserBubble())
    }

    @Test
    fun tinyBoundaryHidesOnlyAnAppAuthoredAnswerSuffixInAMergedBubble() {
        val plain = QueuedPrompt("plain", "first")
        val answer = QueuedPrompt("answer", "SQLite\n${UserAskDeferred.ANSWER_REMINDER}", deferredAnswer = true)
        val literal = answer.copy(id = "literal", deferredAnswer = false)

        fun reload(first: QueuedPrompt, second: QueuedPrompt, overhead: Int): String {
            val text = turn(first.text, second.text).text
            val parts = mutableListOf("""{"type":"text","value":${ChatPartsJson.escapeJson(text)}}""")
            val base = parts.single().length + 2 // Array brackets.
            // Exactly enough room for ,"queuedBoundary":{"b":1,"da":[1]}.
            QueuedPromptBoundary.of(listOf(first, second), dropped, null)
                .attachTo(parts, bodyPartCount = 1, maxLength = base + 34)
            val json = "[${parts.single()}]"
            assertEquals(base + overhead, json.length)
            val part = JSONArray(json).getJSONObject(0)
            assertEquals(text, part.getString("value"))
            val frame = part.getJSONObject(QueuedPromptBoundary.KEY)
            assertEquals(1, frame.getInt("b"))
            if (second.deferredAnswer) assertEquals(1, frame.getJSONArray("da").getInt(0))
            else assertFalse(frame.has("da"))
            return readCompatibleBoundary(json, 0).bubbleText(0)
        }

        val visible = reload(plain, answer, overhead = 34)
        assertEquals("first\n\nSQLite", visible)
        assertFalse(visible.contains(UserAskDeferred.ANSWER_REMINDER))
        assertEquals("first\n\n${literal.text}", reload(plain, literal, overhead = 25))
        assertTrue(reload(answer, literal, overhead = 25).endsWith(literal.text))
    }

    @Test
    fun unframeableReminderAtTheExactCapIsOneVisibleBodyNotAnInternalNote() {
        val text = "<system-reminder>" + "汉".repeat(499_937) + "</system-reminder>"
        val json = ChatPartsJson.buildUserPartsJson(text, emptyList(),
            boundary = QueuedPromptBoundary.of(listOf(QueuedPrompt("q", text)), dropped, null))
        assertEquals(ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH, json.length)
        val parts = JSONArray(json)
        assertFalse(parts.getJSONObject(0).has(QueuedPromptBoundary.KEY))
        val restored = checkNotNull(QueuedPromptBoundary.read(parts, json.length))
            .expand(ChatMessage("row", "user", ""), emptyList(), emptyList()).single()
        assertEquals(text, restored.content)
        assertTrue(restored.rendersAsUserBubble())
        val note = ChatPartsJson.buildUserPartsJson("<system-reminder>internal</system-reminder>", emptyList())
        assertEquals(null, QueuedPromptBoundary.read(JSONArray(note), note.length))
    }

    @Test
    fun nearLimitFallbackKeepsLiteralInventoryInTheBodyAndRealCardsAfterIt() {
        val quoted = """<user-attached-files><file path="/var/minis/attachments/uploads/quoted.pdf" /></user-attached-files>"""
        val xml = "<user-attached-files>\n  <file path=\"/var/minis/attachments/uploads/real.pdf\" />\n</user-attached-files>"
        val overhead = ChatPartsJson.buildUserPartsJson(quoted, emptyList(), xml).length
        val prepared = dropped.copy(attachmentInputIndices = listOf(0), attachedFilesXml = xml)
        for (room in listOf(37, 0)) {
            val text = quoted + "汉".repeat(ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH - overhead - room)
            val prompt = QueuedPrompt("q", text, listOf(input("doc", "real.pdf")))
            val json = ChatPartsJson.buildUserPartsJson(text, emptyList(), xml,
                boundary = QueuedPromptBoundary.of(listOf(prompt), prepared, null))
            assertTrue(json.length <= ChatRepository.MAX_MESSAGE_PARTS_JSON_LENGTH)
            val boundary = checkNotNull(QueuedPromptBoundary.read(JSONArray(json), json.length))
            assertEquals(1, boundary.fileCount)
            assertEquals(text, boundary.bubbleText(0))
        }
    }

    @Test
    fun legacyCompactBodyStopsBeforeTheInventoryAndKeepsAllCards() {
        val parts = JSONArray("""[
            {"type":"text","value":"<system-reminder>one</system-reminder>",
             "queuedBoundary":{"grouped":false,"bodyPartCount":3,"fileCount":1}},
            {"type":"mediaRef","value":{}},
            {"type":"text","value":" two"},
            {"type":"text","value":"<user-attached-files>inventory</user-attached-files>"}
        ]""")
        val boundary = checkNotNull(QueuedPromptBoundary.read(parts))
        val files = listOf(Uri.parse("file:///uploads/a.pdf"), Uri.parse("file:///pastes/1"))
        val row = ChatMessage("row", "user", "", attachmentUris = files, attachmentNames = listOf("a.pdf", "Pasted#1.txt"))
        val restored = boundary.expand(row, emptyList(), listOf(0)).single()
        assertEquals(1, boundary.fileCount)
        assertEquals("<system-reminder>one</system-reminder> two", restored.content)
        assertEquals(files, restored.attachmentUris)
        parts.getJSONObject(0).getJSONObject(QueuedPromptBoundary.KEY).put("bodyPartCount", 99)
        assertEquals(null, QueuedPromptBoundary.read(parts))
    }

    @Test
    fun reloadedSlotsSkipMissingImagesAndKeepPastesAndFilesWithTheirOwner() {
        val queue = listOf(
            QueuedPrompt("a", "one [Pasted#1]", listOf(input("0", "a.pdf"), input("1", "gone.png"))),
            QueuedPrompt("b", "two [Pasted#2]", listOf(input("2", "lost.pdf"), input("3", "b.png"))),
            QueuedPrompt("c", "", listOf(input("4", "bad.pdf"))),
        )
        val tile = Uri.parse("file:///model/b.jpg")
        val original = Uri.parse("file:///uploads/b.png")
        val file = Uri.parse("file:///uploads/a.pdf")
        val paste = Uri.parse("file:///pastes/two")
        val stored = dropped.copy(imageUris = listOf(Uri.EMPTY, tile), attachmentInputIndices = listOf(1, 3, 0))
        val body = listOf(
            """{"type":"text","value":"one "}""",
            """{"type":"text","value":"inline"}""",
            """{"type":"text","value":"\n\ntwo "}""",
            ChatPartsJson.buildMediaRefPartJson(MediaRef("2", "pastes/two", PastedMedia.MIME, "Pasted#2.txt")),
        )
        val snapshots = QueuedPasteSnapshots()
        snapshots.take(queue[0], listOf(PastedText(1, "inline")))
        snapshots.take(queue[1], listOf(PastedText(2, "saved")))
        val pasted = PastedParts(body, "one inline\n\ntwo saved", listOf("Pasted#2.txt"), listOf(paste),
            checkNotNull(snapshots.plan(queue)), listOf(1))
        val xml = """<user-attached-files><file path="/var/minis/attachments/uploads/a.pdf" /></user-attached-files>"""
        val encoded = ChatPartsJson.buildUserPartsJson(turn(*queue.map { it.text }.toTypedArray()).text, emptyList(),
            attachedFilesXml = xml, bodyPartsJson = body, boundary = QueuedPromptBoundary.of(queue, stored, pasted))
        val boundary = readCompatibleBoundary(encoded, 0)
        val meta = JSONArray(encoded).getJSONObject(0).getJSONObject(QueuedPromptBoundary.KEY)
        assertEquals(body.size, meta.getInt("bodyPartCount"))
        assertFalse(meta.has("texts"))
        assertEquals(1, boundary.fileCount)
        val row = ChatMessage("row", "user", "", imageUris = listOf(tile), imageOriginalUris = listOf(original),
            attachmentNames = listOf("b.png", "a.pdf", "Pasted#2.txt"), attachmentUris = listOf(file, paste))
        val result = boundary.expand(row, imageSlots = listOf(1), pasteSlots = listOf(0))
        assertEquals(listOf("one inline", "two "), result.map { it.content })
        assertEquals(listOf("a.pdf"), result.first().attachmentNames)
        assertEquals(listOf(file), result.first().attachmentUris)
        assertEquals(listOf("b.png", "Pasted#2.txt"), result.last().attachmentNames)
        assertEquals(listOf(original), result.last().imageOriginalUris)
        assertEquals(listOf(paste), result.last().attachmentUris)
    }

    @Test
    fun withdrawalDuringPreparationInvalidatesTheWholeSnapshotButNotTheNextBatch() = runBlocking {
        val a = QueuedPrompt("a", "withdraw")
        val b = QueuedPrompt("b", "keep")
        val later = QueuedPrompt("later", "later")
        val queue = MutableStateFlow(listOf(a))
        val gate = QueuedBatchCommit(queue, Dispatchers.Unconfined)
        val writes = mutableListOf<Set<String>>()
        var loops = 0
        suspend fun drain(ids: Set<String>) {
            val committed = gate.commit(ids) {
                writes += ids
                queue.value = queue.value.filterNot { it.id in ids }
            }
            if (committed) loops++
        }
        val ingest = CompletableDeferred<Unit>()
        val draining = launch(start = CoroutineStart.UNDISPATCHED) {
            val snapshot = QueuedPromptBatching.nextDrainBatch(queue.value).map { it.id }.toSet()
            ingest.await()
            drain(snapshot)
        }
        assertTrue(gate.canWithdraw(a.id))
        queue.value = emptyList() // The sole pending prompt was withdrawn during IO.
        ingest.complete(Unit)
        draining.join()
        assertTrue(writes.isEmpty())
        assertEquals(0, loops)

        queue.value = listOf(a, b)
        val snapshot = QueuedPromptBatching.nextDrainBatch(queue.value).map { it.id }.toSet()
        queue.value = listOf(b, later) // Same size, different membership.
        drain(snapshot)
        assertTrue(writes.isEmpty())
        assertEquals(0, loops)
        assertEquals(listOf(b, later), queue.value)
        drain(setOf(b.id))
        assertEquals(listOf(setOf(b.id)), writes)
        assertEquals(1, loops)
        assertEquals(listOf(later), queue.value)
    }

    @Test
    fun stopDuringCommittedAppendCannotRetryTheSameRow() = runBlocking {
        val a = QueuedPrompt("a", "first")
        val later = QueuedPrompt("later", "second")
        val queue = MutableStateFlow(listOf(a, later))
        val gate = QueuedBatchCommit(queue, Dispatchers.Unconfined)
        val inserted = CompletableDeferred<Unit>()
        val finishTouch = CompletableDeferred<Unit>()
        var writes = 0
        val writing = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.commit(setOf(a.id)) {
                writes++
                inserted.complete(Unit)
                finishTouch.await()
                queue.value = queue.value.drop(1)
            }
        }
        inserted.await()
        writing.cancel()
        assertFalse(gate.canWithdraw(a.id))
        assertTrue(gate.canWithdraw(later.id))
        val retry = launch(start = CoroutineStart.UNDISPATCHED) {
            assertFalse(gate.commit(setOf(a.id)) { writes++ })
        }
        finishTouch.complete(Unit)
        writing.join()
        retry.join()
        assertEquals(1, writes)
        assertTrue(gate.canWithdraw(a.id))
        assertEquals(listOf(later), queue.value)
    }

    @Test
    fun failureAfterInsertRollsBackBothTheNewRowAndTheEditCut() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val repo = ChatRepository(db.chatDao())
            val sid = repo.createSession("queue").id
            val first = repo.appendMessage(sid, "user", ChatPartsJson.buildUserPartsJson("original", emptyList()))
            val reply = repo.appendMessage(sid, "assistant", ChatPartsJson.buildUserPartsJson("reply", emptyList()))
            val sql = db.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER fail_touch BEFORE UPDATE ON sessions BEGIN SELECT RAISE(ABORT, 'touch failed'); END")
            val replacement = ChatPartsJson.buildUserPartsJson("edited", emptyList())
            for (parts in listOf("[]", replacement)) {
                val failure = runCatching { repo.appendMessage(sid, "user", parts, replaceFrom = first.sortOrder) }
                assertTrue(failure.isFailure)
                assertEquals(listOf(first, reply), repo.loadMessages(sid))
            }
            sql.execSQL("DROP TRIGGER fail_touch")
            val edited = repo.appendMessage(sid, "user", replacement, replaceFrom = first.sortOrder)
            assertEquals(first.sortOrder, edited.sortOrder)
            assertEquals(listOf(edited), repo.loadMessages(sid))
        } finally {
            db.close()
        }
    }

    @Test
    fun replacingAFireNeverRemovesTheReservedOneOrItsBubble() = runBlocking {
        val fire = QueuedPrompt("old", "old", origin = QueuedPromptOrigin.PROGRAMMATIC, scheduledTaskId = "same")
        val queue = MutableStateFlow(listOf(fire))
        val gate = QueuedBatchCommit(queue, Dispatchers.Unconfined)
        fun replace(id: String) {
            val old = QueuedPromptBatching.supersededBy(queue.value, "same").filter(gate::canWithdraw)
            queue.value = queue.value.filterNot { it.id in old } + fire.copy(id = id)
        }
        replace("ready")
        assertEquals(listOf("ready"), queue.value.map { it.id })
        assertTrue(gate.commit(setOf("ready")) {
            assertEquals(setOf("ready"), gate.lockedIds.value)
            replace("new")
            replace("newer")
            assertEquals(listOf("ready", "newer"), queue.value.map { it.id })
            queue.value = queue.value.drop(1)
        })
        assertTrue(gate.lockedIds.value.isEmpty())
        assertEquals("newer", queue.value.single().id)
        assertTrue(body("enqueuePrompt").contains(".filter(queuedCommit::canWithdraw)"))
        assertEquals(2, vm.split("val accepted = enqueuePrompt(").size - 1)
        assertFalse(body("sendMessage").contains("_promptQueue.value.size == before + 1"))
    }

    @Test
    fun deliveryAndReplyBothPrecedeAPromptEnqueuedDuringIngest() {
        val sent = ChatViewModel.drainedMessages(listOf(queued("a"), queued("b")),
            listOf(QueuedPrompt("a", "a")), listOf("a-row"), dropped)
        val answer = ChatMessage("answer", "assistant", "answer to a")
        val firstTurn = ChatViewModel.beforeQueued(sent, listOf(answer))
        val both = ChatViewModel.drainedMessages(firstTurn, listOf(QueuedPrompt("b", "b")), listOf("b-row"), dropped)
        assertEquals(listOf("a", "answer to a", "b"), both.map { it.content })
        assertEquals(listOf("a", "answer to a"), both.take(BubbleRowLocator.groupSpan(both, 2).first).map { it.content })
        val fire = queued("fire")
        val earlier = ChatViewModel.drainedMessages(listOf(fire, queued("c")),
            listOf(QueuedPrompt("c", "c")), listOf("c-row"), dropped)
        assertEquals(listOf("c", "fire"), earlier.map { it.content })
        assertTrue(earlier.last().isQueued)
    }

    @Test
    fun midTurnExpansionAvoidsBothLiveIdsAndDatabaseIdsOutsideItsPlaceholders() {
        val placeholder = queued("a")
        val prior = ChatMessage("row:queued:1", "assistant", "previous", sourceDbIds = listOf("row:queued:2"))
        val result = ChatViewModel.drainedMessages(
            listOf(placeholder), listOf(QueuedPrompt("a", "one"), QueuedPrompt("b", "two")), listOf("row"), dropped,
            existingMessages = listOf(prior, placeholder),
        )
        assertEquals(listOf(placeholder.id, "row:queued:3"), result.map { it.id })
    }

    @Test
    fun pastedQueueBodyDoesNotConsumeTheFollowingTextInventory() {
        val xml = "<user-attached-files>\n  <file path=\"a.pdf\" />\n</user-attached-files>"
        val queued = turn("[Pasted#1]", "   ", "next", prepared = dropped.copy(attachedFilesXml = xml))
        assertEquals(2, queued.bodyPartCount)
        val expanded = "long paste\n\nnext"
        val history = ChatAttachmentIngest.queuedHistoryMessage(
            queued.text, expanded, emptyList(), queued.parts, "interrupt", null, queued.bodyPartCount,
        )
        assertEquals(listOf(expanded, xml, "interrupt").map { AgentContentPart.Text(it) }, history.contentParts)
    }

    @Test
    fun failedWriteDoesNotPreventWithdrawalOrRetry() = runBlocking {
        val a = QueuedPrompt("a", "first")
        val queue = MutableStateFlow(listOf(a))
        val gate = QueuedBatchCommit(queue, Dispatchers.Unconfined)
        val failure = runCatching { gate.commit(setOf(a.id)) { throw java.io.IOException("write failed") } }
        assertTrue(failure.exceptionOrNull() is java.io.IOException)
        assertTrue(gate.canWithdraw(a.id))
        assertEquals(listOf(a), queue.value)
        assertTrue(gate.commit(setOf(a.id)) { queue.value = emptyList() })
    }

    @Test
    fun singlePartialDrainReplacesOnlyItsBubbleWithStoredFiles() {
        val before = ChatMessage(id = "prior", role = "assistant", content = "answer")
        val other = queued("other")
        val later = queued("later", "later.pdf")
        val prompt = QueuedPrompt("a", "a<system-reminder>hidden</system-reminder>",
            listOf(input("1", "huge.mp4"), input("2", "photo.png"), input("3", "notes.pdf")))
        val stored = dropped.copy(
            imageUris = listOf(Uri.parse("file:///model/photo.jpg")),
            imageOriginalUris = listOf(Uri.parse("file:///uploads/photo.png")),
            attachmentNames = listOf("photo.png", "notes.pdf"),
            nonImageUris = listOf(Uri.parse("file:///uploads/notes.pdf")),
            attachmentInputIndices = listOf(1, 2),
        )
        val result = ChatViewModel.drainedMessages(
            listOf(before, queued("a", "huge.mp4"), other, later),
            listOf(prompt), sourceDbIds = listOf("row"), prepared = stored,
        )
        val sent = ChatMessage(
            id = "row", role = "user", content = prompt.text, queuedOrigin = prompt.origin, sourceDbIds = listOf("row"),
            imageUris = stored.imageUris, imageOriginalUris = stored.imageOriginalUris,
            attachmentNames = stored.attachmentNames, attachmentUris = stored.nonImageUris,
        )
        assertEquals(listOf(before, sent, other, later), result)
        assertEquals("row", result[1].forkAnchorId())
    }

    @Test
    fun multiPromptPartialDrainUsesActualIngestSlotsEvenForDuplicateNames() {
        val literal = queued("a", "same.pdf").copy(content = "<system-reminder>example</system-reminder>")
        val callback = queued("b", "same.pdf").copy(content = "<agent_callback kind=\"progress\">x</agent_callback>")
        val caption = queued("c", "same.pdf").copy(content = "请解释提醒")
        val rejectedOnly = queued("d", "unreadable.pdf").copy(content = "")
        val later = queued("later", "later.pdf")
        val batch = listOf(literal, callback, caption, rejectedOnly).map { message ->
            val id = message.queuedPromptId!!
            QueuedPrompt(id, message.content, listOf(input(id, message.attachmentNames.single())))
        }
        val context = RuntimeEnvironment.getApplication()
        val dir = java.nio.file.Files.createTempDirectory("queued-drain").toFile()
        try {
            val prepared = ChatAttachmentIngest.prepare(
                attachments = batch.flatMap { it.attachments }, sessionId = "test", filesDir = dir,
                mediaStore = MediaStore(context), clockMs = { 0L }, onBudgetMutated = {}, fileUri = Uri::fromFile,
                sizeOf = { if (it.id == "a") AttachmentLimits.MAX_DOCUMENT_BYTES + 1 else null },
                openStream = { if (it.id == "d") null else it.id.byteInputStream() },
            )
            assertEquals(listOf(1, 2), prepared.attachmentInputIndices)
            assertEquals(listOf("same.pdf", "same_1.pdf"), prepared.attachmentNames)
            val model = ChatAttachmentIngest.queuedTurn(batch.map { it.text }, prepared) { null }
            val parts = ChatPartsJson.buildUserPartsJson(model.text, prepared.mediaRefPartsJson, prepared.attachedFilesXml)
            assertEquals(prepared.attachmentNames, AttachedFilesInventory.uploadedFiles(parts).map { it.name })
            assertEquals(AgentContentPart.Text(checkNotNull(prepared.attachedFilesXml)), model.parts.last())
            val sent = ChatViewModel.drainedMessages(
                listOf(literal, callback, caption, rejectedOnly, later), batch, listOf("row"), prepared,
            )
            assertEquals(listOf(literal.content, callback.content, caption.content, later.content), sent.map { it.content })
            assertEquals(listOf(emptyList<String>(), listOf("same.pdf"), listOf("same_1.pdf")), sent.take(3).map { it.attachmentNames })
            assertEquals(prepared.nonImageUris, sent.take(3).flatMap { it.attachmentUris })
            assertTrue(sent.take(3).all { !it.isQueued && it.queuedPromptId == null && it.sourceDbIds == listOf("row") })
            assertEquals(0..2, BubbleRowLocator.groupSpan(sent, 1))
            assertEquals(later, sent.last())
            // A later edit may reuse one stored original: abandoning that batch must not delete it.
            val reused = input("reuse", "same.pdf").copy(uri = prepared.nonImageUris.first(), fromMessageId = "row")
            val retry = ChatAttachmentIngest.prepare(
                attachments = listOf(reused, input("fresh", "new.pdf")), sessionId = "test", filesDir = dir,
                mediaStore = MediaStore(context), clockMs = { 0L }, onBudgetMutated = {}, fileUri = Uri::fromFile,
                openStream = { it.id.byteInputStream() },
            )
            assertEquals(listOf(0, 1), retry.attachmentInputIndices)
            assertEquals(prepared.nonImageUris.first(), retry.nonImageUris.first())
            retry.discardUnsentCopies()
            assertTrue(java.io.File(retry.nonImageUris.first().path!!).exists())
            assertFalse(java.io.File(retry.nonImageUris.last().path!!).exists())
            prepared.discardUnsentCopies()
            assertTrue(prepared.nonImageUris.none { java.io.File(it.path!!).exists() })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun imageFirstOrderingAndFailedPhotosDoNotMoveAttachmentsBetweenPrompts() {
        val a = queued("a", "file.pdf", "bad.png").copy(imageUris = listOf(Uri.parse("content://staged/bad")))
        val b = queued("b", "photo.png", "fallback.png")
        val batch = listOf(a, b).map { message ->
            QueuedPrompt(message.queuedPromptId!!, message.content, message.attachmentNames.map { input(it, it) })
        }
        val stored = dropped.copy(
            imageUris = listOf(Uri.parse("file:///model/photo.jpg")),
            imageOriginalUris = listOf(Uri.parse("file:///uploads/photo.png")),
            nonImageUris = listOf(Uri.parse("file:///uploads/file.pdf"), Uri.parse("file:///uploads/fallback.png")),
            attachmentNames = listOf("photo.png", "file.pdf", "fallback.png"),
            attachmentInputIndices = listOf(2, 0, 3),
        )
        val sent = ChatViewModel.drainedMessages(listOf(a, b), batch, listOf("row"), stored)
        assertTrue(sent[0].imageUris.isEmpty() && sent[0].imageOriginalUris.isEmpty())
        assertEquals(listOf("file.pdf"), sent[0].attachmentNames)
        assertEquals(stored.nonImageUris.take(1), sent[0].attachmentUris)
        assertEquals(stored.imageUris, sent[1].imageUris)
        assertEquals(stored.imageOriginalUris, sent[1].imageOriginalUris)
        assertEquals(listOf("photo.png", "fallback.png"), sent[1].attachmentNames)
        assertEquals(stored.nonImageUris.drop(1), sent[1].attachmentUris)
    }

    @Test
    fun captionSurvivesWithoutTheRejectedFile() {
        val prompt = QueuedPrompt("caption", "caption", listOf(input("a", "huge.mp4")))
        val sent = ChatViewModel.drainedMessages(
            listOf(queued("caption", "huge.mp4")), listOf(prompt), listOf("row"), dropped,
        )
        assertEquals(ChatMessage(id = "row", role = "user", content = "caption", queuedOrigin = prompt.origin,
            sourceDbIds = listOf("row")), sent.single())
    }

    @Test
    fun completeDrainKeepsSeparateBubblesLinkedToTheSameRow() {
        val prompts = listOf(queued("a", "notes.pdf"), queued("b"))
        val batch = listOf(QueuedPrompt("a", "a", listOf(input("1", "notes.pdf"))), QueuedPrompt("b", "b"))
        val stored = dropped.copy(attachmentNames = listOf("notes.pdf"), attachmentInputIndices = listOf(0),
            nonImageUris = listOf(Uri.parse("file:///uploads/notes.pdf")))
        val sent = ChatViewModel.drainedMessages(prompts, batch, listOf("row"), stored)
        assertEquals(prompts.map { it.content }, sent.map { it.content })
        assertEquals(stored.nonImageUris, sent.first().attachmentUris)
        assertEquals(0..1, BubbleRowLocator.groupSpan(sent, 1))
    }

    @Test
    fun declaredSizePreflightAllowsUnknownOrInLimitAttachments() {
        val image = (AttachmentLimits.MAX_IMAGE_BYTES + 1) to true
        val file = (AttachmentLimits.MAX_DOCUMENT_BYTES + 1) to false
        assertTrue(AttachmentLimits.allDeclaredTooLarge(listOf(image, file)))
        assertFalse(AttachmentLimits.allDeclaredTooLarge(listOf(image, null to false)))
        assertFalse(AttachmentLimits.allDeclaredTooLarge(listOf(file, AttachmentLimits.MAX_IMAGE_BYTES to true)))
    }

    @Test
    fun interruptedNoticeIsRetriedAndAnEqualCountArrivingDuringDisplaySurvives() = runBlocking {
        val notices = PendingAttachmentNotices()
        val seen = mutableListOf<Int>()
        notices.tryEmit(2)
        val leaving = launch(start = CoroutineStart.UNDISPATCHED) {
            notices.events.collect { seen += it; awaitCancellation() }
        }
        leaving.cancelAndJoin()
        notices.tryEmit(1) // Off-screen: still owed the first two, plus one more.
        val returning = launch(start = CoroutineStart.UNDISPATCHED) {
            notices.events.collect { count ->
                seen += count
                check(seen.size <= 3)
                if (seen.size == 2) notices.tryEmit(3)
            }
        }
        returning.cancelAndJoin()
        assertEquals(listOf(2, 3, 3), seen)
    }

    @Test
    fun withdrawnBatchReportsNothingAndTheRetryReportsEachFailureOnceEvenWithoutText() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        for (caption in listOf("keep", "")) {
            val a = QueuedPrompt("a", "withdraw", listOf(input("withdrawn", "gone.pdf")))
            val b = QueuedPrompt("b", caption, listOf(input("limit", "big.pdf"), input("read", "missing.pdf")))
            val queue = MutableStateFlow(listOf(a, b))
            val gate = QueuedBatchCommit(queue, Dispatchers.Unconfined)
            val tooLarge = PendingAttachmentNotices()
            val unsaved = PendingAttachmentNotices()
            val seen = mutableListOf<String>()
            fun ingest() = ChatAttachmentIngest.prepare(
                attachments = queue.value.flatMap { it.attachments }, sessionId = "test", filesDir = context.filesDir,
                mediaStore = MediaStore(context), clockMs = { 0L }, fileUri = Uri::fromFile, onBudgetMutated = {},
                openStream = { null }, sizeOf = { if (it.id == "limit") AttachmentLimits.MAX_DOCUMENT_BYTES + 1 else null },
                onTooLarge = { seen += it; tooLarge.tryEmit(it.size) },
                onUnsaved = { seen += it; unsaved.tryEmit(it.size) },
                deferNotices = true,
            )
            val stale = ingest()
            queue.value = listOf(b)
            assertFalse(gate.commit(setOf(a.id, b.id)) { stale.publishNotices() })
            stale.discardUnsentCopies()
            stale.publishNotices() // Even an accidental late publication must be harmless.
            assertTrue(seen.isEmpty())
            val live = ingest()
            assertEquals(caption.isEmpty(), turn(caption, prepared = live).parts.isEmpty())
            assertTrue(seen.isEmpty())
            assertTrue(gate.commit(setOf(b.id)) {
                queue.value = emptyList()
                live.publishNotices()
            })
            live.publishNotices()
            assertEquals(listOf("missing.pdf", "big.pdf"), seen)
            kotlinx.coroutines.withTimeout(5_000L) {
                assertEquals(1, tooLarge.events.first())
                assertEquals(1, unsaved.events.first())
            }
        }
    }

    @Test
    fun earlyRejectionOnlyRestoresTheUsersOwnClearedComposer() {
        val text = "  inspect [Pasted#7]\n"
        val input = MutableStateFlow("")
        ChatViewModel.restoreRejectedComposerText(input, text, headless = false)
        assertEquals(text, input.value)
        for (newer in listOf("new draft", " ")) {
            input.value = newer
            ChatViewModel.restoreRejectedComposerText(input, text, headless = false)
            assertEquals(newer, input.value)
        }
        input.value = ""
        ChatViewModel.restoreRejectedComposerText(input, text, headless = true)
        assertEquals("", input.value)
    }

    @Test
    fun recoverableRefusalsRestoreTheUntrimmedTextBeforeAnyAttachmentClear() {
        val send = vm.substringAfter("    private fun sendMessage(", "").substringBefore("clearAttachments()")
        val restore = "restoreRejectedComposerText(_inputText, text, headless)"
        send.assertInOrder(
            restore, "return SubmitOutcome.Rejected(\"enqueue_declined\")",
            restore, "return SubmitOutcome.Rejected(\"session_compacting\")",
            "if (initialProvider == null)", "_error.value = \"No provider configured\"",
            restore, "return SubmitOutcome.Rejected(\"no_provider\")",
            restore, "return SubmitOutcome.Rejected(\"attachments_too_large\")",
            "_hasInjectedShareContent.value = false", "val currentAttachments = promptAttachments",
        )
        assertFalse(send.contains("_attachments.value ="))
        assertFalse(body("holdSendForContext").contains(restore)) // the dialog owns its parked text
    }

    // Pin the side effects around the pure builder without constructing the Android ViewModel.
    private val vm by lazy { ProductionSources.read("ui/chat/ChatViewModel.kt").replace("\r\n", "\n") }

    private fun body(name: String) = vm.substringAfter("fun $name(", "").substringBefore("\n    }\n")

    private fun String.assertInOrder(vararg steps: String) {
        var from = 0
        for (step in steps) {
            val at = indexOf(step, from)
            assertTrue("Missing or out of order: $step", at >= 0)
            from = at + step.length
        }
    }

    @Test
    fun editRehydratesOnlyCommittedPastesAndDoesNotCarryThemOutOfEditMode() {
        body("editMessage").assertInOrder("editPastes.restore(msg, text, restored, nextPasteId)", "setComposerDraft(draft)", "return draft.text")
        assertTrue(body("cancelEdit").contains("_pastedTexts.value = emptyList()"))
        assertTrue(vm.contains("editPastes.record(persistedUser.id, pasted)"))
        assertTrue(vm.contains("editPastes.record(userEntity.id, queuedPaste)"))
        assertTrue(vm.contains("editPastes.record(drainedRow.id, drainPaste)"))
        assertTrue(vm.contains("editPastes?.record(id, Uri.fromFile(pf), captionLength, resolved)"))
        assertTrue(vm.contains("stripAttachedFilesXml(legacyUserBubbleText(raw, hasToolResult))"))
    }

    @Test
    fun editWaitsForPreparedAttachmentsAndOnlyPublishesCommittedCuts() {
        val send = vm.substringAfter("    private fun sendMessage(", "")
        send.assertInOrder(
            "val prepared = prepareUserAttachments(currentAttachments", "if (sendIngestStopped.get())",
            "editingId != null && prepared.isEmpty", "truncateBeforeEdit(editingId)",
            "if (sendIngestStopped.get() ||", "QueuedPromptBatching.editablePastes(editCut?.target, sendPastes)",
            "QueuedPromptBoundary.forEdit(editCut?.target, trimmed, currentAttachments, prepared, pasted)",
            "boundary = editBoundary", "chatRepository.appendMessage(",
            "replaceFrom = editCut.sortOrder", "publishEditCut(editCut)", "prepared.publishNotices()",
            "releaseSharedAttachments(currentAttachments)", "queuedOrigin = editCut?.target?.queuedOrigin",
            "content = editBoundary?.bubbleText(0)",
        )
        assertFalse(body("truncateBeforeEdit").contains("deleteMessagesAfter("))
        assertFalse(body("truncateBeforeEdit").contains("_messages.value ="))
    }

    @Test
    fun budgetDropsWaitForAcknowledgementAndStopWithoutAProviderKeepsTheQueue() {
        assertTrue(vm.contains("private val _imageBudgetEvent = PendingAttachmentNotices()"))
        assertTrue(body("ingestUserAttachments").contains("_imageBudgetEvent.tryEmit(budgetResult.droppedCount)"))
        val noProvider = body("resumeQueueAfterCancel").substringAfter("if (initialProvider == null)", "")
            .substringBefore("var provider:")
        assertTrue(noProvider.contains("return@launch"))
        assertFalse(noProvider.contains("_promptQueue.value ="))
        assertFalse(noProvider.contains("_messages.value ="))
    }

    @Test
    fun bothConsumersSkipBeforeWritingAndRemoveOnlyTheirLiveBatch() {
        for ((name, exit) in listOf("injectQueuedPromptsAsNewTurn" to "return null", "drainQueuedPrompts" to "continue")) {
            val consumer = body(name)
            val guard = "if (combinedParts.isEmpty()) {"
            consumer.assertInOrder(
                "val queuedIds = queued.map { it.id }.toSet()", "prepareUserAttachments(",
                "val combinedParts = queuedTurn.parts", guard, "= chatRepository.appendMessage(", "agentHistory.add(",
            )
            val empty = consumer.substringAfter(guard).substringBefore("}").trim().lines().map { it.trim() }
            assertEquals(listOf("discardEmptyQueuedBatch(queuedIds, prepared, combinedAttachments)", exit), empty)
        }
        body("drainQueuedPrompts").assertInOrder("if (combinedParts.isEmpty())", "runAgentLoop(")
        body("discardEmptyQueuedBatch").assertInOrder(
            "val committed = queuedCommit.commit(queuedIds)", "withContext(Dispatchers.Main)",
            "_promptQueue.update { prompts -> prompts.filterNot { it.id in queuedIds } }",
            "_messages.update { messages -> messages.filterNot { it.queuedPromptId in queuedIds } }",
            "prepared.publishNotices()",
            "if (committed) releaseSharedAttachments(attachments) else prepared.discardUnsentCopies()",
        )
    }

    @Test
    fun skippedInsertDoesNotReplaceTheAssistantOrAbandonAnActiveToolResult() {
        val boundary = vm.substringAfter("val insertBatch = QueuedPromptBatching.nextInsertBatch(", "")
            .substringBefore("// Two ways to leave the for-loop")
        boundary.assertInOrder(
            "if (insertBatch.isNotEmpty() && !stopBeforeInsert)", "injectQueuedPromptsAsNewTurn(",
            "if (handled != null)", "assistantId = handled.newAssistantId", "continue",
            "if (toolStopHere) {", "updateAssistantMessage(", "loopExitedNormally = true", "break",
        )
        assertFalse(boundary.substringBefore("if (toolStopHere) {").contains("break"))
    }

    @Test
    fun bothConsumersClaimTheLiveBatchAfterIoAndBeforeAnyPasteOrWrite() {
        body("withdrawQueuedMessage").assertInOrder("queuedPromptId", "queuedCommit.canWithdraw(pid)", "removeQueuedPrompt(pid)")
        for ((name, exit) in listOf("injectQueuedPromptsAsNewTurn" to "return null", "drainQueuedPrompts" to "continue")) {
            body(name).assertInOrder(
                "prepareUserAttachments(", "userPromptSentTime(sid, userText)",
                "val committed = queuedCommit.commit(queuedIds)", "buildPastedParts(queued, sid)", "chatRepository.appendMessage(",
                "withContext(NonCancellable + Dispatchers.Main)", "_promptQueue.value = _promptQueue.value.filterNot",
                "queuedIds.forEach(queuedPastes::remove)", "prepared.publishNotices()",
                "if (!committed)", "prepared.discardUnsentCopies()", exit, "releaseSharedAttachments(combinedAttachments)",
            )
            assertFalse(body(name).contains("_pastedTexts"))
        }
        body("drainQueuedPrompts").assertInOrder("if (!committed)", "continue", "runAgentLoop(")
        body("injectQueuedPromptsAsNewTurn").assertInOrder(
            "if (queued.size == 1)", "queuedUserBubble(", "else {", "drainedMessages(",
            "_messages.value.filter { it.queuedPromptId in queuedIds }", "sourceDbIds = listOf(userEntity.id)",
            "existingMessages = _messages.value",
            "_messages.value = _messages.value.filterNot", "if (!runContext.isActive)", "return@withContext",
            "val nextAssistantMsg = ChatMessage(",
        )
        body("ingestUserAttachments").assertInOrder(
            "queued: Boolean = true", "ChatAttachmentIngest.prepare(", "deferNotices = true",
            "if (!queued && stopRequested())", "prepared.discardUnsentCopies()",
        )
    }

    @Test
    fun drainPublishesThePersistedBatchOnMainBeforeTheNextLoop() {
        body("drainQueuedPrompts").assertInOrder(
            "val combinedAttachments = queued.flatMap { it.attachments }",
            "val prepared = prepareUserAttachments(combinedAttachments, sid)",
            "val userText = queuedTurn.text", "val drainedRow = chatRepository.appendMessage(",
            "withContext(NonCancellable + Dispatchers.Main)",
            "_promptQueue.value = _promptQueue.value.filterNot { it.id in queuedIds }",
            "_messages.update { messages ->", "drainedMessages(",
            "messages, queued, sourceDbIds = listOf(drainedRow.id), prepared = prepared",
            "agentHistory.add(drainedHistory)", "runAgentLoop(",
        )
    }

    @Test
    fun enqueueAcceptsSynchronouslyButQueriesSizesOnlyDuringIoIngest() {
        val enqueue = body("enqueuePrompt")
        assertFalse(enqueue.contains("AttachmentSize.of"))
        assertFalse(enqueue.contains("allDeclaredTooLarge"))
        enqueue.assertInOrder(
            "attachments = pendingAttachments", "if (ownsComposer) {", "val editing = _editingMessageId.value",
            "val target = editing?.let { id -> _messages.value.firstOrNull { it.id == id } }",
            "_pastedTexts.value = queuedPastes.take(prompt, _pastedTexts.value, target)",
            "_editingMessageId.compareAndSet(editing, null)",
            "_promptQueue.value = _promptQueue.value + prompt",
            "_messages.value = _messages.value + chatMsg", "clearAttachments()",
        )
        assertTrue(body("prepareUserAttachments").contains("ingestUserAttachments(attachments, sessionId, stopRequested = { false })"))
        assertTrue(vm.contains("ingestUserAttachments(attachments, sessionId, stopRequested, reuseSource, queued = false)"))
        body("ingestUserAttachments").assertInOrder(
            "withContext(Dispatchers.IO)", "ChatAttachmentIngest.prepare(",
            "sizeOf = { AttachmentSize.of(context, it.uri) }",
            "onTooLarge = { names ->", "_attachmentTooLargeEvent.tryEmit(names.size)",
            "onUnsaved = { names ->", "_attachmentSaveFailedEvent.tryEmit(names.size)",
        )
    }

    @Test
    fun bothIngestFailureReasonsReachTheScreen() {
        val notRead = vm.substringAfter("ChatAttachmentIngest.ImageIngest.NotRead -> {", "").substringBefore("continue")
        assertTrue(notRead.contains("unsaved.add(attachment.fileName)"))
        ProductionSources.read("ui/chat/ChatScreen.kt").assertInOrder(
            "viewModel.attachmentTooLargeEvent.collect", "snackbarHostState.showSnackbar(", "R.string.attachment_too_large",
            "viewModel.attachmentSaveFailedEvent.collect", "snackbarHostState.showSnackbar(", "R.plurals.attachment_save_failed",
        )
    }
}
