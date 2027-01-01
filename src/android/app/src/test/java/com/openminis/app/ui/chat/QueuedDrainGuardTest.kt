package com.openminis.app.ui.chat

import android.net.Uri
import com.openminis.app.ProductionSources
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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

    @Test
    fun singlePartialDrainReplacesOnlyItsBubbleWithStoredFiles() {
        val before = ChatMessage(id = "prior", role = "assistant", content = "answer")
        val other = queued("other")
        val later = queued("later", "later.pdf")
        val stored = dropped.copy(
            imageUris = listOf(Uri.parse("file:///model/photo.jpg")),
            imageOriginalUris = listOf(Uri.parse("file:///uploads/photo.png")),
            attachmentNames = listOf("photo.png", "notes.pdf"),
            nonImageUris = listOf(Uri.parse("file:///uploads/notes.pdf")),
        )
        val result = ChatViewModel.drainedMessages(
            listOf(before, queued("a", "huge.mp4"), other, later),
            setOf("a"), sourceDbIds = listOf("row"),
            userText = "a<system-reminder>hidden</system-reminder>", prepared = stored, inputAttachmentCount = 3,
        )
        val sent = ChatMessage(
            id = "row", role = "user", content = "a",
            imageUris = stored.imageUris, imageOriginalUris = stored.imageOriginalUris,
            attachmentNames = stored.attachmentNames, attachmentUris = stored.nonImageUris,
        )
        assertEquals(listOf(before, sent, other, later), result)
        assertEquals("row", result[1].forkAnchorId())
    }

    @Test
    fun multiPromptPartialDrainKeepsSeparateBubblesAndTheirText() {
        val literalReminder = queued("a", "huge.mp4").copy(content = "请看示例")
        val callback = queued("b", "notes.pdf").copy(content = "<agent_callback kind=\"progress\">x</agent_callback> 请解释提醒")
        val result = ChatViewModel.drainedMessages(
            listOf(literalReminder, callback), setOf("a", "b"), sourceDbIds = listOf("row"),
            userText = "请看示例\n\n<agent_callback kind=\"progress\">x</agent_callback> 请解释提醒",
            prepared = dropped.copy(attachmentNames = listOf("notes.pdf")), inputAttachmentCount = 2,
        )
        assertEquals(
            listOf(literalReminder, callback).map {
                it.copy(isQueued = false, queuedPromptId = null, sourceDbIds = listOf("row"))
            },
            result,
        )
        assertEquals(listOf("请看示例", "<agent_callback kind=\"progress\">x</agent_callback> 请解释提醒"), result.map { it.content })
        assertEquals(0..1, BubbleRowLocator.groupSpan(result, 1))
    }

    @Test
    fun captionSurvivesWithoutTheRejectedFile() {
        val sent = ChatViewModel.drainedMessages(
            listOf(queued("caption", "huge.mp4")), setOf("caption"), sourceDbIds = listOf("row"),
            userText = "caption", prepared = dropped, inputAttachmentCount = 1,
        )
        assertEquals(ChatMessage(id = "row", role = "user", content = "caption"), sent.single())
    }

    @Test
    fun completeDrainKeepsSeparateBubblesLinkedToTheSameRow() {
        val prompts = listOf(queued("a", "notes.pdf"), queued("b"))
        val sent = ChatViewModel.drainedMessages(
            prompts, setOf("a", "b"), sourceDbIds = listOf("row"), userText = "a\n\nb",
            prepared = dropped.copy(attachmentNames = listOf("notes.pdf")), inputAttachmentCount = 1,
        )
        assertEquals(prompts.map { it.copy(isQueued = false, queuedPromptId = null, sourceDbIds = listOf("row")) }, sent)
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
    fun bothConsumersSkipBeforeWritingAndRemoveOnlyTheirLiveBatch() {
        for ((name, exit) in listOf("injectQueuedPromptsAsNewTurn" to "return null", "drainQueuedPrompts" to "continue")) {
            val consumer = body(name)
            val guard = "if (combinedParts.isEmpty()) {"
            consumer.assertInOrder(
                "val queuedIds = queued.map { it.id }.toSet()", "prepareUserAttachments(",
                "val combinedParts = queuedTurn.parts", guard, "= chatRepository.appendMessage(", "agentHistory.add(",
            )
            val empty = consumer.substringAfter(guard).substringBefore("}").trim().lines().map { it.trim() }
            assertEquals(listOf("discardEmptyQueuedBatch(queuedIds)", exit), empty)
        }
        body("drainQueuedPrompts").assertInOrder("if (combinedParts.isEmpty())", "runAgentLoop(")
        body("discardEmptyQueuedBatch").assertInOrder(
            "withContext(Dispatchers.Main)",
            "_promptQueue.update { prompts -> prompts.filterNot { it.id in queuedIds } }",
            "_messages.update { messages -> messages.filterNot { it.queuedPromptId in queuedIds } }",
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
    fun drainPublishesThePersistedBatchOnMainBeforeTheNextLoop() {
        body("drainQueuedPrompts").assertInOrder(
            "val combinedAttachments = queued.flatMap { it.attachments }",
            "val prepared = prepareUserAttachments(combinedAttachments, sid)",
            "val userText = queuedTurn.text", "val drainedRow = chatRepository.appendMessage(",
            "withContext(NonCancellable + Dispatchers.Main)",
            "_promptQueue.value = _promptQueue.value.filterNot { it.id in queuedIds }",
            "_messages.update { messages ->", "drainedMessages(",
            "messages, queuedIds, sourceDbIds = listOf(drainedRow.id)",
            "userText = userText, prepared = prepared, inputAttachmentCount = combinedAttachments.size",
            "agentHistory.add(drainedHistory)", "runAgentLoop(",
        )
    }

    @Test
    fun enqueueAcceptsSynchronouslyButQueriesSizesOnlyDuringIoIngest() {
        val enqueue = body("enqueuePrompt")
        assertFalse(enqueue.contains("AttachmentSize.of"))
        assertFalse(enqueue.contains("allDeclaredTooLarge"))
        enqueue.assertInOrder(
            "attachments = pendingAttachments", "_promptQueue.value = _promptQueue.value + prompt",
            "_messages.value = _messages.value + chatMsg", "clearAttachments()",
        )
        assertTrue(body("prepareUserAttachments").contains("ingestUserAttachments(attachments, sessionId, stopRequested = { false })"))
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
