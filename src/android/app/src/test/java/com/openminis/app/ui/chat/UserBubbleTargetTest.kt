package com.openminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-fab-up-target] The scroll-to-previous-turn button walks "the
 * user's turns". This pins what that means.
 *
 * The bug: `role == "user"` was used as the test, but two kinds of
 * system-written message carry the user role and render as their own card
 * instead of a `user:` bubble — a scheduled task's prompt and a sub agent
 * callback. Counting them made the button aim at turns with no row to land on,
 * so it either stopped on the wrong content or fell through to RESTORE and
 * looked dead. It surfaced once sub agent cards shipped, because that is when
 * callbacks started appearing in quantity.
 *
 * These assertions are the contract between the walk and
 * `buildFlatChatItems`: anything that returns true here must be emitted as a
 * `UserBubble` there, and anything false must not be.
 */
class UserBubbleTargetTest {

    private fun msg(role: String, content: String) =
        ChatMessage(id = "m1", role = role, content = content)

    @Test
    fun `a typed message is a user bubble`() {
        assertTrue(msg("user", "帮我查一下今天的天气").rendersAsUserBubble())
    }

    /** Content that merely mentions the markers is still the user talking. */
    @Test
    fun `a message that only talks about the markers is still a bubble`() {
        assertTrue(msg("user", "what does <agent_callback> mean?").rendersAsUserBubble())
        assertTrue(msg("user", "the scheduled_task tag confused me").rendersAsUserBubble())
    }

    @Test
    fun `a sub agent callback is not a user bubble`() {
        assertFalse(
            msg("user", "<agent_callback kind=\"finished\" job=\"j1\">done</agent_callback>")
                .rendersAsUserBubble(),
        )
    }

    @Test
    fun `plain callback marker mention remains editable`() {
        val mention = msg("user", "what does <agent_callback> mean?")
        assertTrue(canEditUserBubble(mention, listOf(mention)))
    }

    @Test
    fun `programmatic row remains non editable even without callback markup`() {
        val row = msg("user", "plain queued text").copy(queuedOrigin = QueuedPromptOrigin.PROGRAMMATIC)
        assertFalse(canEditUserBubble(row, listOf(row)))
    }

    @Test
    fun `an invalid callback remains a navigable literal bubble`() {
        assertTrue(msg("user", "<agent_callback>bare</agent_callback>").rendersAsUserBubble())
        assertTrue(msg("user", "<agent_callback kind=\"finished\" job=\"unfinished\">").rendersAsUserBubble())
    }

    @Test
    fun `navigation resolves deduped callback keys without losing real imported ids`() {
        val older = msg("user", "first")
        val row = msg("user", "second").copy(id = "row")
        val messages = listOf(older, row)
        assertEquals(1, messageIndexForRowKey("callback:row#2", messages))
        assertEquals(1, messageIndexForRowKey("callback:row#3", messages))
        assertEquals(1, messageIndexForRowKey("mdblock:row:text_1:2", messages))
        assertEquals(2, messageIndexForRowKey("callback:row#2", messages + row.copy(id = "row#2")))
        assertEquals(0, messageIndexForRowKey("callback:missing#2", messages))
    }

    @Test
    fun `only a whole standalone persisted prompt can be edited`() {
        val first = msg("user", "one").copy(id = "queued_msg_a", sourceDbIds = listOf("db"))
        val second = first.copy(id = "queued_msg_b", content = "two")
        val all = listOf(first, msg("assistant", "reply"), second)
        assertFalse(canEditUserBubble(first, all))
        assertFalse(canEditUserBubble(second, all))
        assertTrue(canEditUserBubble(first, listOf(first)))
        assertTrue(canEditUserBubble(second, listOf(first.copy(sourceDbIds = listOf("other")), second)))
        val direct = first.copy(id = "db", sourceDbIds = emptyList())
        assertTrue(canEditUserBubble(direct, listOf(direct)))
        assertFalse(canEditUserBubble(direct, listOf(direct, second)))
        assertFalse(canEditUserBubble(second, listOf(direct, second)))
        val queued = first.copy(isQueued = true)
        assertFalse(canEditUserBubble(queued, listOf(queued)))
        assertFalse(canEditUserBubble(first, listOf(first.copy(content = "changed"))))
        assertFalse(canEditUserBubble(first, emptyList()))
    }

    @Test
    fun `restored ids keep colons and navigation never skips a grouped follow-up`() {
        val older = msg("user", "older")
        val callback = msg("user", """<agent_callback kind="finished" job="J">done</agent_callback>""")
            .copy(id = "row", sourceDbIds = listOf("row"))
        val another = callback.copy(id = "row:queued:1")
        val followUp = callback.copy(id = "row:queued:2", content = "question")
        val all = listOf(older, callback, another, followUp)
        assertEquals(3, messageIndexForRowKey("user:row:queued:2", all))
        assertEquals(2, messageIndexForRowKey("callback:row:queued:1#2", all))
        for (key in listOf("callback:row", "callback:row:queued:1", "user:row:queued:2")) {
            assertEquals(followUp.id, userAnchorForRowKey(key, all))
        }
        val withReply = all + msg("assistant", "answer").copy(id = "m1:reply")
        assertEquals(followUp.id, userAnchorForRowKey("mdblock:m1:reply:text_1:2", withReply))
        assertEquals(followUp.id, userAnchorForRowKey("header:m1:reply", withReply))
        val mixed = callback.copy(content = "${callback.content}\n\n${callback.content}\n\nnext")
        val collision = listOf(older.copy(id = "row#2"), mixed)
        assertEquals(mixed.id, userAnchorForRowKey("callback:row#2", collision))
        assertFalse(canEditUserBubble(followUp, all))
        assertFalse(canEditUserBubble(callback, listOf(callback)))
        assertFalse(canEditUserBubble(older, listOf(older, older)))
    }

    @Test
    fun `attachment-only queue withdraws by prompt id and cannot cut unpersisted rows`() {
        val queued = msg("user", "").copy(
            id = "queued_msg_p", queuedPromptId = "p", isQueued = true, attachmentNames = listOf("report.pdf"),
        )
        assertTrue(queued.canWithdraw(emptySet()))
        assertTrue(queued.canWithdraw(setOf(queued.id)))
        assertFalse(queued.canWithdraw(setOf("p")))
        assertFalse(queued.copy(isQueued = false).canWithdraw(emptySet()))
        assertFalse(queued.copy(queuedPromptId = null).canWithdraw(emptySet()))
        assertFalse(canEditUserBubble(queued, listOf(queued)))
        assertNull(userBubbleCut(queued, listOf(queued), retry = false))
    }

    @Test
    fun `direct mention and paste edits cancel the preview before mutating either draft`() {
        val screen = com.openminis.app.ProductionSources.read("ui/chat/ChatScreen.kt")
        val mention = screen.substringBefore("viewModel.selectMention(", "").substringAfterLast(".clickable {", "")
        val remove = screen.substringBefore("val marker = pasted.placeholder", "").substringAfterLast("onRemove = {", "")
        assertTrue(mention.contains("dictation.cancel()"))
        assertTrue(remove.contains("dictation.cancel()"))
    }

    @Test
    fun `an attachment-only queue item uses the same withdraw action outside the text row`() {
        val ui = com.openminis.app.ProductionSources.read("ui/chat/ChatUserMessageUI.kt")
        val attachmentOnly = ui.substringAfter("} else if (isQueued && onWithdraw != null) {", "").substringBefore("}")
        assertTrue(attachmentOnly.contains("WithdrawQueuedMessageButton(onWithdraw)"))
    }

    @Test
    fun `a scheduled task prompt is not a user bubble`() {
        assertFalse(
            msg("user", "<scheduled_task id=\"t1\">check the build</scheduled_task>")
                .rendersAsUserBubble(),
        )
    }

    /** An id-less marker is a literal user message, just like an invalid callback. */
    @Test
    fun `an id-less scheduled marker still renders as a bubble`() {
        assertTrue(msg("user", "<scheduled_task>bare</scheduled_task>").rendersAsUserBubble())
    }

    @Test
    fun `assistant and system messages are never user bubbles`() {
        assertFalse(msg("assistant", "here you go").rendersAsUserBubble())
        assertFalse(msg("system", "you are a helpful assistant").rendersAsUserBubble())
    }
}
