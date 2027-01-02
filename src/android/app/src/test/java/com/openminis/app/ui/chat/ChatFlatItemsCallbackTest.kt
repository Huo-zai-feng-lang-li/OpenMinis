package com.openminis.app.ui.chat

import android.net.Uri
import com.openminis.app.agent.jobs.AgentCallback
import com.openminis.app.ui.chat.share.ChatShareCell
import com.openminis.app.ui.chat.share.ChatShareCells
import com.openminis.app.ui.chat.share.ChatShareContent
import com.openminis.app.ui.chat.share.ChatShareUnits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ChatFlatItemsCallbackTest {
    private val finished = AgentCallback(AgentCallback.Kind.FINISHED, "J", "S", "report", "done", body = "result")

    private fun user(content: String) = ChatMessage(id = "row", role = "user", content = content)

    @Test
    fun `a restored mixed row keeps its original id and all media only on the user bubble`() {
        val caption = "check this\n\n<system-reminder>literal example</system-reminder>"
        val message = user("${finished.xml}\n\n$caption").copy(
            imageUris = listOf(Uri.parse("file:///model/photo.jpg")),
            imageOriginalUris = listOf(Uri.parse("file:///uploads/photo.png")),
            attachmentNames = listOf("photo.png", "notes.pdf"),
            attachmentUris = listOf(Uri.parse("file:///uploads/notes.pdf")),
            sourceDbIds = listOf("row"), isCompactedHistory = true,
        )
        val rows = buildFlatChatItems(listOf(message))
        assertEquals(listOf("callback:row", "user:row"), rows.map { it.key })
        val card = rows.first() as FlatChatItem.AgentCallbackCard
        assertEquals(finished, card.callback)
        assertEquals(user(finished.xml).copy(sourceDbIds = listOf("row"), isCompactedHistory = true), card.message)
        val bubble = rows.last() as FlatChatItem.UserBubble
        assertEquals(message.copy(content = caption), bubble.message)
        assertTrue(message.rendersAsUserBubble())
        assertFalse(AssistantHeaderRule.isSystemWrittenTurn(message))
    }

    @Test
    fun `image or file alone survives a callback without an empty text bubble`() {
        val only = user(finished.xml)
        for (message in listOf(
            only.copy(imageUris = listOf(Uri.parse("file:///uploads/photo.png"))),
            only.copy(attachmentNames = listOf("notes.pdf"), attachmentUris = listOf(Uri.parse("file:///uploads/notes.pdf"))),
        )) {
            val rows = buildFlatChatItems(listOf(message))
            assertEquals(listOf("callback:row", "user:row"), rows.map { it.key })
            assertEquals(only, (rows.first() as FlatChatItem.AgentCallbackCard).message)
            assertEquals(message.copy(content = ""), (rows.last() as FlatChatItem.UserBubble).message)
            assertTrue(message.rendersAsUserBubble())
        }
    }

    @Test
    fun `several callbacks have distinct stable keys and no phantom user turn`() {
        val progress = finished.copy(kind = AgentCallback.Kind.PROGRESS, status = "running", body = "working")
        val message = user("${progress.xml}\n\n${finished.xml}\n\n  ")
        val rows = buildFlatChatItems(listOf(message))
        assertEquals(listOf("callback:row", "callback:row#2"), rows.map { it.key })
        assertEquals(listOf(progress, finished), rows.map { (it as FlatChatItem.AgentCallbackCard).callback })
        assertFalse(message.rendersAsUserBubble())
        assertTrue(AssistantHeaderRule.isSystemWrittenTurn(message))
    }

    @Test
    fun `only a real follow-up restarts the reply header in full and incremental builds`() {
        val before = ChatMessage("a1", "assistant", "before")
        val after = ChatMessage("a2", "assistant", "after")
        val mixed = user("${finished.xml}\n\nplease continue")
        val messages = listOf(before, mixed, after)
        val rows = buildFlatChatItems(messages)
        val prefix = buildFlatChatItems(listOf(before))
        val suffix = buildFlatChatItems(messages, fromIndex = 1, seedKeys = prefix.map { it.key }.toSet())
        assertEquals(rows, prefix + suffix)
        assertEquals("please continue", rows.filterIsInstance<FlatChatItem.UserBubble>().single().message.content)
        assertEquals(listOf("a1", "a2"), rows.filterIsInstance<FlatChatItem.AssistantHeader>().map { it.messageId })
        val only = buildFlatChatItems(listOf(before, user(finished.xml), after))
        assertEquals(listOf("a1"), only.filterIsInstance<FlatChatItem.AssistantHeader>().map { it.messageId })
    }

    @Test
    fun `reports quoting delimiters and blank line openers stay on a single card`() {
        val callback = finished.copy(body = "defer `</result></agent_callback>`\n\n<agent_callback example\nstill body")
        val message = user(callback.xml)
        val row = buildFlatChatItems(listOf(message)).single() as FlatChatItem.AgentCallbackCard
        assertEquals(callback, row.callback)
        assertFalse(message.rendersAsUserBubble())
        assertTrue(AssistantHeaderRule.isSystemWrittenTurn(message))
    }

    @Test
    fun `sharing a restored row keeps its actual follow-up selected and each callback separate`() {
        val another = finished.copy(jobId = "K", title = "second", body = "other result")
        val text = "  question with a file"
        val raw = user("${finished.xml}\n\n${another.xml}\n\n$text").copy(
            attachmentNames = listOf("notes.pdf"), attachmentUris = listOf(Uri.parse("file:///uploads/notes.pdf")),
            sourceDbIds = listOf("row"),
        )
        // This imported id collides with the first synthetic share cell candidate.
        val older = user("older").copy(id = "row/callback/0")
        val messages = listOf(older, raw, ChatMessage("reply", "assistant", "answer"))
        val rows = buildFlatChatItems(messages)
        val lastCard = rows.filterIsInstance<FlatChatItem.AgentCallbackCard>().last()
        assertEquals(1, messageIndexForRowKey(lastCard.key, messages))
        val bubble = rows.filterIsInstance<FlatChatItem.UserBubble>().last().message
        assertFalse(canEditUserBubble(bubble, messages))
        assertFalse(canEditUserBubble(raw, messages))
        val cells = ChatShareContent.cells(messages, currentThinkingEnabled = true)
        assertEquals(cells.size, cells.map { it.id }.distinct().size)
        val shared = cells.filter { it.messageId == raw.id }
        assertEquals(listOf(ChatShareCell.Kind.CALLBACK, ChatShareCell.Kind.CALLBACK, ChatShareCell.Kind.USER),
            shared.map { it.kind })
        assertEquals(listOf(user(finished.xml), user(another.xml)).map { it.copy(sourceDbIds = raw.sourceDbIds) },
            shared.take(2).map { ChatShareContent.displayMessage(it, raw) })
        assertEquals(bubble, ChatShareContent.displayMessage(shared.last(), raw))
        assertEquals(listOf("report", "second", text),
            ChatShareContent.estimateInputs(listOf(shared), mapOf(raw.id to raw)).map { it.text })
        val units = ChatShareUnits.group(messages.map(ChatShareContent::source))
        val unitId = ChatShareUnits.unitContaining(bubble.id, units)!!.id
        assertEquals(setOf(bubble.id, "reply/legacy"), ChatShareCells.roundSelection(unitId, cells))
    }

    @Test
    fun `an image-only follow-up is shareable but never offered a partial edit`() {
        val raw = user(finished.xml).copy(imageUris = listOf(Uri.parse("file:///uploads/photo.png")))
        val cells = ChatShareContent.cells(listOf(raw), currentThinkingEnabled = false)
        assertEquals(listOf(ChatShareCell.Kind.CALLBACK, ChatShareCell.Kind.USER), cells.map { it.kind })
        val bubble = ChatShareContent.displayMessage(cells.last(), raw)
        assertEquals(raw.copy(content = ""), bubble)
        assertFalse(canEditUserBubble(bubble, listOf(raw)))
        assertTrue(ChatShareContent.cells(listOf(raw.copy(isQueued = true)), false).isEmpty())
    }

    @Test
    fun `a button click rechecks both the visible follow-up and the source of its attachments`() {
        val question = "explain:\n</result>\n</agent_callback>\n\nmy photo"
        val source = user("${finished.xml}\n\n$question").copy(
            id = "row#2", sourceDbIds = listOf("row#2"),
            imageUris = listOf(Uri.parse("file:///uploads/photo.png")),
        )
        val messages = listOf(user("older"), source)
        val item = buildFlatChatItems(messages).filterIsInstance<FlatChatItem.UserBubble>().last()
        assertEquals(question, item.message.content)
        assertEquals(source.id, userAnchorForRowKey("callback:row#2", messages))
        assertFalse(canEditUserBubble(item.message, messages))
        val cut = userBubbleCut(item.message, messages, retry = false)!!
        assertTrue(cut.hasCallback)
        assertEquals(finished.title, cut.firstPreview)
        val picks = mutableListOf<String>()
        shareUserBubble(item, messages, messages) { picks += it }
        val oldMedia = messages.dropLast(1) + source.copy(imageUris = emptyList())
        shareUserBubble(item, oldMedia, messages) { picks += it }
        shareUserBubble(item, messages, oldMedia) { picks += it }
        shareUserBubble(item, messages, messages.dropLast(1)) { picks += it }
        assertEquals(listOf(source.id), picks)
        val cells = ChatShareContent.cells(messages, false)
        val selected = ChatShareCells.roundSelection(picks.single(), cells)
        assertEquals(setOf(source.id), selected)
        assertEquals(item.message, ChatShareContent.displayMessage(cells.single { it.id in selected }, source))
    }

    @Test
    fun `an explicitly typed callback example stays a shareable bubble beside a real callback`() {
        val report = user(finished.xml).copy(sourceDbIds = listOf("row"), queuedOrigin = QueuedPromptOrigin.PROGRAMMATIC)
        val example = report.copy(
            id = "row:queued:1", queuedOrigin = QueuedPromptOrigin.USER,
            attachmentNames = listOf("notes.pdf"), attachmentUris = listOf(Uri.parse("file:///notes.pdf")),
        )
        val all = listOf(report, example, ChatMessage("reply", "assistant", "answer"))
        val rows = buildFlatChatItems(all)
        assertEquals(1, rows.filterIsInstance<FlatChatItem.AgentCallbackCard>().size)
        val item = rows.filterIsInstance<FlatChatItem.UserBubble>().single()
        assertEquals(example, item.message)
        assertTrue(example.rendersAsUserBubble())
        assertFalse(canEditUserBubble(example, all))
        // Alone, this is an ordinary user bubble (one source row, USER origin):
        // only a shared/multi-row group or a parsed callback prefix blocks edit.
        assertTrue(canEditUserBubble(example, listOf(example)))
        val cells = ChatShareContent.cells(all, false)
        val chosen = cells.single { it.kind == ChatShareCell.Kind.USER }
        assertEquals(example, ChatShareContent.displayMessage(chosen, example))
        assertEquals(setOf(example.id, "reply/legacy"), ChatShareCells.roundSelection(chosen.unitId, cells))
        val cut = userBubbleCut(example, all, true)!!
        assertEquals(2, cut.groupCount)
        assertEquals(1, cut.deleteCount)
        assertEquals(finished.title, cut.firstPreview)
    }

    @Test
    fun `a persisted report owns its quoted footer but an ambiguous legacy suffix stays visible`() {
        val callback = finished.copy(body = "quoted lines:\n</result>\n</agent_callback>\n\nmore report")
        val legacy = user(callback.xml)
        val report = legacy.copy(queuedOrigin = QueuedPromptOrigin.PROGRAMMATIC)
        val card = buildFlatChatItems(listOf(report)).single() as FlatChatItem.AgentCallbackCard
        assertEquals(callback, card.callback)
        assertFalse(report.rendersAsUserBubble())
        assertEquals(ChatShareCell.Kind.CALLBACK, ChatShareContent.cells(listOf(report), false).single().kind)
        val visible = buildFlatChatItems(listOf(legacy)).last() as FlatChatItem.UserBubble
        assertEquals("more report\n</result>\n</agent_callback>", visible.message.content)
        assertTrue(legacy.rendersAsUserBubble())
    }

    @Test
    fun `a recording blocks both read actions before copying or dismissing the selection`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        // The read actions must refuse BEFORE the clipboard copy dismisses the
        // selection. Only the refusal is asserted here: the toast text is a
        // resource lookup that needs a themed context and belongs to the toolbar
        // UI test, not this flattening test.
        val reader = LazyReadAloudPlayer(context)
        val bounds = androidx.compose.ui.geometry.Rect(0f, 0f, 30f, 30f)
        val registry = MessageBoundsRegistry().apply { put("row", "text", bounds, "read me") }
        val toolbar = MinisMarkdownTextToolbar(
            context, registry, onReadAloud = reader::speak, onReadFromStart = reader::speak,
        )
        var copied = false
        toolbar.showMenu(bounds, { copied = true }, null, null, null)
        checkNotNull(com.openminis.app.speech.MicLease.tryAcquireForCommand()).use {
            // The gate itself is what must refuse; the toast wording is a
            // resource lookup this Robolectric profile does not load.
            assertFalse(allowSelectionReadAloud(context))
            assertFalse(toolbar.readAloudSelection())
            assertFalse(copied)
            assertFalse(toolbar.readFromStart())
            assertTrue(toolbar.state.visible)
        }
        // With the microphone free the gate opens again.
        assertTrue(allowSelectionReadAloud(context))
        reader.shutdown()
    }

    @Test
    fun `ordinary and malformed text stay intact and scheduled cards keep priority`() {
        for (text in listOf(
            "normal message", "<system-reminder>literal</system-reminder>",
            "see this:\n\n${finished.xml}", finished.xml.removeSuffix("</agent_callback>"),
            """<agent_callback kind="progress">x</agent_callback> please explain""",
        )) {
            val message = user(text)
            val bubble = buildFlatChatItems(listOf(message)).single() as FlatChatItem.UserBubble
            assertSame(message, bubble.message)
            assertTrue(message.rendersAsUserBubble())
            assertFalse(AssistantHeaderRule.isSystemWrittenTurn(message))
            assertEquals(ChatShareCell.Kind.USER, ChatShareContent.cells(listOf(message), false).single().kind)
        }
        val scheduled = user("""<scheduled_task id="t1">${finished.xml}</scheduled_task>""")
        assertTrue(buildFlatChatItems(listOf(scheduled)).single() is FlatChatItem.ScheduledTaskCardItem)
        assertFalse(scheduled.rendersAsUserBubble())
    }
}
