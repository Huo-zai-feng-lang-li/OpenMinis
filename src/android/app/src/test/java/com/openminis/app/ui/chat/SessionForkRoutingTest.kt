package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import com.openminis.app.ui.navigation.shouldOpenFork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the pure decisions directly and check the Android callback wiring in source. */
class SessionForkRoutingTest {
    @Test
    fun `a promoted draft uses one active id for lookup and branching`() {
        val fork = ProductionSources.read("ui/chat/ChatViewModel.kt")
            .substringAfter("fun forkFromMessage(", "").substringBefore("\n    }")
        assertEquals(1, Regex("activeSessionId").findAll(fork).count())
        assertTrue(fork.substringBefore("viewModelScope.launch").contains("val sourceId = activeSessionId"))
        assertTrue(fork.contains("chatRepository.getSession(sourceId)"))
        assertTrue(fork.contains("forkManager.branchSession(sourceId, messageId, title)"))
        assertTrue(fork.contains("if (newId != null) onCreated(newId)"))
    }

    @Test
    fun `a fork opens only while its source pane is both selected and visible`() {
        assertTrue(shouldOpenFork("a", "a", "a"))
        assertFalse(shouldOpenFork("a", "b", "b"))
        // Selection changes before navigation; system Back can pop the detail first.
        assertFalse(shouldOpenFork("a", "b", "a"))
        assertFalse(shouldOpenFork("a", null, "a"))
        assertFalse(shouldOpenFork("a", "a", null))
        assertFalse(shouldOpenFork("a", "a", "b"))
        assertFalse(shouldOpenFork("a", null, null))
    }

    @Test
    fun `a promoted draft keeps its pane key but a new draft wins over a late fork`() {
        val source = "__new__first"
        val other = "__new__second"
        assertTrue(shouldOpenFork(source, source, source))
        assertFalse(shouldOpenFork(source, other, source))
        assertFalse(shouldOpenFork(source, other, other))
        assertFalse(shouldOpenFork("persisted", source, source))
    }

    @Test
    fun `fork anchors preserve real row ids and only strip display suffixes as a fallback`() {
        val bubble = ChatMessage(id = "queued_msg_1", role = "user", content = "text", sourceDbIds = listOf("row"))
        assertEquals("row", bubble.forkAnchorId())
        assertEquals("row", bubble.copy(id = "queued_msg_2").forkAnchorId())
        val imported = bubble.copy(id = "import#part#2", sourceDbIds = listOf("import#part", "later"))
        assertEquals("import#part", imported.forkAnchorId())
        assertEquals("plain", bubble.copy(id = "plain#2", sourceDbIds = emptyList()).forkAnchorId())
        assertEquals("plain", bubble.copy(id = "plain", sourceDbIds = emptyList()).forkAnchorId())
    }

    @Test
    fun `only the failed last assistant can be retried while idle`() {
        val latest = ChatMessage(id = "a2", role = "assistant", content = "answer", error = "failed")
        fun allowed(id: String, tail: ChatMessage? = latest, streaming: Boolean = false) =
            canRetryAssistantError(id, tail, streaming, setOf("a1", "a2"))
        assertFalse(allowed("a1", latest.copy(error = null)))
        assertFalse(allowed("a1#2"))
        assertFalse(allowed("a2", latest.copy(error = null)))
        assertTrue(allowed("a2"))
        assertTrue(allowed("a2#2"))
        assertFalse(allowed("a2#2", streaming = true))
        assertFalse(allowed("a2", latest.copy(isStreaming = true)))
        assertFalse(allowed("a2", null))
        assertFalse(canRetryAssistantError("a2#2", latest, false, setOf("a2#2", "a2")))
        assertTrue(canRetryAssistantError("a2#part#2", latest.copy(id = "a2#part"), false, setOf("a2#part")))
    }

    @Test
    fun `historical errors keep their text without a retryLast callback`() {
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
        assertTrue(screen.contains("val lastAssistant = messages.lastOrNull { it.role == \"assistant\" }"))
        val banner = screen.substringAfter("is FlatChatItem.AssistantError -> InlineErrorBanner(", "")
            .substringBefore("is FlatChatItem.AssistantLegacyContent ->")
        assertTrue(banner.contains("error = item.error,"))
        val retry = banner.substringAfter("onRetry = if (canRetryAssistantError(item.messageId, lastAssistant, isStreaming, grayedMap.keys))", "")
        assertTrue(retry.substringBefore("else null").contains("safeMutate { viewModel.retryLast() }"))
        assertTrue(retry.contains("else null,"))
    }

    @Test
    fun `fork uses the bubble anchor and rechecks the current detail only when creation finishes`() {
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
            .substringAfter("onFork = if (isStreaming || item.message.isQueued) null else ({", "")
            .substringBefore("onWithdraw =")
        assertTrue(screen.contains("viewModel.forkFromMessage(item.message.forkAnchorId()) { newId ->"))
        assertTrue(screen.substringBefore("}").contains("onForkCreated(newId)"))
        val pane = ProductionSources.read("ui/navigation/ChatSplitScaffold.kt")
        val guard = pane.substringAfter("val canOpenFork: () -> Boolean = {", "").substringBefore("detailPane(")
        assertTrue(guard.contains("scope.isActive &&"))
        assertTrue(guard.contains("shareLifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)"))
        assertTrue(guard.contains("shouldOpenFork("))
        assertTrue(guard.contains("sourcePaneKey = sessionId,"))
        assertTrue(guard.contains("selectedSessionId = selectedSessionId,"))
        assertTrue(guard.contains("currentDetailKey = navigator.currentDestination"))
        assertTrue(guard.contains("?.takeIf { it.pane == ListDetailPaneScaffoldRole.Detail }"))
        assertTrue(guard.contains("?.contentKey,"))
        assertTrue(pane.substringAfter("detailPane(", "").substringBefore("if (twoPane)").contains("canOpenFork,"))
        val callback = pane.substringAfter("onForkCreated = { newId ->", "").substringBefore("}")
        assertEquals("if (canOpenFork()) onMoveToInPane(newId)", callback.trim())
        assertTrue(pane.contains("onMoveToSession = { targetId -> onMoveToInPane(targetId) }"))
    }
}
