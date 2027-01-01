package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PAR-261111-03] Attachments alone are a message (iOS 9ca4c7137,
 * OpenMinis/OpenMinis#557): button, Enter, swipe-up, queue and title generation.
 */
class ComposerSendRulesTest {

    @Test
    fun attachmentAloneIsSendable() {
        assertTrue(ComposerSendRules.hasSendable("", 1))
        assertTrue(ComposerSendRules.hasSendable("   \n", 2))
    }

    @Test
    fun textAndVoiceKeepTheirOldAnswer() {
        assertTrue(ComposerSendRules.hasSendable("hi", 0))
        assertTrue(ComposerSendRules.hasSendable("", 0, voiceOwesText = true))
        assertFalse(ComposerSendRules.hasSendable("", 0))
        assertFalse(ComposerSendRules.hasSendable("  ", 0, voiceOwesText = false))
    }

    @Test
    fun titleSubjectUsesTextWithoutManifest() {
        val content = "look at this\n\n<user-attached-files>\n<file name=\"a.png\"/>\n</user-attached-files>"
        assertEquals("look at this", ComposerSendRules.titleSubject(content, listOf("a.png")))
        assertEquals("one two", ComposerSendRules.titleSubject("one\n\n  two", emptyList()))
    }

    @Test
    fun titleSubjectFallsBackToFileNames() {
        assertEquals("a.png, notes.pdf", ComposerSendRules.titleSubject("", listOf("a.png", " notes.pdf ")))
        assertEquals(
            "a.png",
            ComposerSendRules.titleSubject("<user-attached-files><file/></user-attached-files>", listOf("a.png")),
        )
        assertEquals("", ComposerSendRules.titleSubject("", emptyList()))
    }

    @Test
    fun textAndAttachmentsNeedAnArmedSwipeToSend() {
        for ((text, count) in listOf("hi" to 0, "" to 1, "  \n" to 2, "caption" to 1)) {
            assertEquals(ComposerSwipeAction.SEND, composerSwipeAction(text, count, armed = true, inputFocused = false))
            assertEquals(ComposerSwipeAction.NONE, composerSwipeAction(text, count, armed = false, inputFocused = false))
        }
        assertEquals(ComposerSwipeAction.SEND, composerSwipeAction("", 1, armed = true, inputFocused = true))
    }

    @Test
    fun emptySwipeOnlyOpensACollapsedKeyboard() {
        assertEquals(ComposerSwipeAction.SHOW_KEYBOARD, composerSwipeAction("", 0, armed = false, inputFocused = false))
        // Removing the last file after the hint armed must not submit an empty message.
        assertEquals(ComposerSwipeAction.SHOW_KEYBOARD, composerSwipeAction("  ", 0, armed = true, inputFocused = false))
        assertEquals(ComposerSwipeAction.NONE, composerSwipeAction("", 0, armed = false, inputFocused = true))
    }

    @Test
    fun composerUsesLiveAttachmentsForTheHintAndRelease() {
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
        val drag = screen.substringAfter("val released = verticalDrag(down.id)", "")
            .substringBefore("val swipedUp =")
        assertTrue(drag.contains("val canSend = ComposerSendRules.hasSendable("))
        assertTrue(drag.contains("viewModel.inputText.value, viewModel.attachments.value.size"))
        assertTrue(drag.contains("if (canSend)"))
        assertTrue(screen.contains("val swipedUp = released && claimed && totalDy < 0"))
        val release = screen.substringAfter("if (swipedUp) {", "").substringBefore("sendSwipeProgress = 0f")
        assertTrue(release.contains("composerSwipeAction("))
        assertTrue(release.contains("text, viewModel.attachments.value.size"))
        assertTrue(release.contains("armed = sendSwipeProgress >= swipeArmFraction"))
        assertTrue(release.contains("ComposerSwipeAction.SEND -> performSendOrEnqueue(text)"))
        assertTrue(release.contains("keyboardController?.show()"))
    }

    @Test
    fun buttonAndEnterAcceptTheSameContent() {
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
        val sendable = "ComposerSendRules.hasSendable(inputText, attachments.size)"
        assertTrue(screen.contains("val hasContent = $sendable"))
        assertTrue(screen.contains("val showStop = sessionBusy && !hasContent"))
        val button = screen.substringAfter("ComposerSendButton(", "").substringBefore("}")
        assertTrue(button.contains("canActivate = hasContent"))
        assertTrue(button.contains("performSendOrEnqueue(inputText)"))

        val enter = screen.substringAfter("val performEnterSend: () -> Boolean = handler@{", "")
            .substringBefore("}")
        val gate = enter.indexOf("if (!$sendable) return@handler false")
        assertTrue(gate >= 0 && enter.indexOf("performSendOrEnqueue(inputText)") > gate)
        assertTrue(enter.trimEnd().endsWith("true"))
        assertFalse(enter.contains("viewModel.sendMessage("))
        val hardware = screen.substringAfter("event.key == Key.Enter &&", "").substringBefore("} else false")
        assertTrue(hardware.contains("performEnterSend()"))
        val newline = screen.substringAfter("if (addedNewline) {", "").substringBefore("return@BasicTextField")
        assertTrue(newline.contains("performEnterSend()"))
        assertTrue(screen.contains("onSend = { performEnterSend() }"))
    }

    @Test
    fun sharedSendRunsLocalCommandsOrDropsTheSlashStashBeforeClearingAndSending() {
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
        val relay = screen.substringAfter("val performSendOrEnqueue:", "").substringBefore("}")
        assertTrue(relay.contains("performSendOrEnqueueNow(rawText)"))
        val shared = screen.substringAfter("val performSendOrEnqueueNow:", "")
            .substringBefore("val performSendOrEnqueue:")
        val command = shared.substringBefore("lastSendTimeMs =")
        assertTrue(command.contains("if (viewModel.tryExecuteInputAsSlashCommand(rawText))"))
        assertTrue(command.contains("return@handler"))
        val send = shared.substringAfter("lastSendTimeMs =", "")
        val endSlash = send.indexOf("viewModel.endSlashSessionForSend()")
        val clear = send.indexOf("viewModel.setInputText(\"\")")
        val submit = send.indexOf("viewModel.sendMessage(rawText)")
        assertTrue(endSlash >= 0 && endSlash < clear && clear < submit)
    }

    @Test
    fun swipeGestureIsKeyedToTheCurrentSessionAndViewModel() {
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
        assertTrue(screen.contains("var sendSwipeProgress by remember(sessionId) { mutableStateOf(0f) }"))
        assertTrue(screen.contains("var sendSwipeLocation by remember(sessionId) { mutableStateOf(Offset.Zero) }"))
        val gesture = screen.substringAfter("val showMoveCapsule =", "").substringBefore("verticalDrag(down.id)")
        assertTrue(gesture.contains(".pointerInput(sessionId, viewModel) {"))
        assertFalse(gesture.contains(".pointerInput(Unit) {"))
    }

    @Test
    fun titlesAndQueueSupportAttachmentsAlone() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("ComposerSendRules.titleSubject(\"\", firstUser.attachmentNames)"))
        assertTrue(vm.contains("ComposerSendRules.titleSubject(firstUser?.content ?: \"\", firstUser?.attachmentNames.orEmpty())"))
        assertTrue(vm.contains("if (trimmed.isBlank() && promptAttachments.isEmpty()) return SubmitOutcome.Rejected(\"empty_prompt\")"))
        // The queue accepts attachments alone (T180), including programmatic sends during compaction.
        assertTrue(vm.contains("if ((trimmed.isBlank() && pendingAttachments.isEmpty()) || !(_isStreaming.value || _isCompacting.value)) return"))
    }

    // [PAR-261114-01]
    @Test
    fun `a drag down off the focused composer puts the keyboard away`() {
        assertTrue(ComposerSendRules.dragDismissesKeyboard(true, 4f, 180f, focused = true, endY = 260f, composerHeight = 150f))
    }

    @Test
    fun `other drags leave the keyboard alone`() {
        // Not focused.
        assertFalse(ComposerSendRules.dragDismissesKeyboard(true, 4f, 180f, focused = false, endY = 260f, composerHeight = 150f))
        // Released inside a tall composer.
        assertFalse(ComposerSendRules.dragDismissesKeyboard(true, 4f, 60f, focused = true, endY = 120f, composerHeight = 150f))
        // Upwards, sideways, or never past the touch slop.
        assertFalse(ComposerSendRules.dragDismissesKeyboard(true, 4f, -180f, focused = true, endY = -40f, composerHeight = 150f))
        assertFalse(ComposerSendRules.dragDismissesKeyboard(true, 200f, 180f, focused = true, endY = 260f, composerHeight = 150f))
        assertFalse(ComposerSendRules.dragDismissesKeyboard(false, 0f, 180f, focused = true, endY = 260f, composerHeight = 150f))
    }
}
