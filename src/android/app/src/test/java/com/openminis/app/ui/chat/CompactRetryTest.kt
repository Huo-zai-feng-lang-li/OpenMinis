package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FEAT-261121-05] A failed compaction's notice ("Compaction failed: The
 * network connection was lost.") was text only. It now carries a small round
 * Retry button while it is the current failure:
 *  - Retry runs the same compaction again through the existing entry;
 *  - a success removes the notice, another failure replaces it with the new
 *    one (which offers Retry in turn), a cancelled attempt leaves it;
 *  - sending a message or loading a chat ends the offer.
 */
class CompactRetryTest {
    private val vm by lazy { ProductionSources.read("ui/chat/ChatViewModel.kt") }
    private val views by lazy { ProductionSources.read("ui/chat/ChatMiscViews.kt") }
    private val screen by lazy { ProductionSources.read("ui/chat/ChatScreen.kt") }

    @Test fun `a retry that succeeds ends the offer and removes the error line`() {
        assertTrue(CompactRetryRule.offerEnds(succeeded = true))
        assertTrue(CompactRetryRule.removesSupersededRow("n1", offered = "n1", succeeded = true))
    }

    @Test fun `a retry that fails again leaves one error line - the new one, offering Retry`() {
        assertFalse(CompactRetryRule.offerEnds(succeeded = false))
        assertTrue("the old line goes", CompactRetryRule.removesSupersededRow("n1", offered = "n2", succeeded = false))
    }

    @Test fun `a cancelled retry leaves the line and its Retry`() {
        assertFalse(CompactRetryRule.removesSupersededRow("n1", offered = "n1", succeeded = false))
        assertFalse(CompactRetryRule.offerEnds(succeeded = false))
    }

    @Test fun `a first failure has nothing to remove`() {
        assertFalse(CompactRetryRule.removesSupersededRow(null, offered = "n1", succeeded = false))
        assertFalse(CompactRetryRule.removesSupersededRow(null, offered = null, succeeded = true))
    }

    @Test fun `Retry takes no tap while a turn or a compaction runs, or with no offer`() {
        assertTrue(CompactRetryRule.canRetry(hasOffer = true, streaming = false, compacting = false))
        assertFalse(CompactRetryRule.canRetry(hasOffer = true, streaming = true, compacting = false))
        assertFalse(CompactRetryRule.canRetry(hasOffer = true, streaming = false, compacting = true))
        assertFalse(CompactRetryRule.canRetry(hasOffer = false, streaming = false, compacting = false))
    }

    @Test fun `each failure notice that says to try again offers Retry, with the anchor it used`() {
        assertEquals("failed, stalled, stopped", 3, vm.split("_compactRetryOffer.value = CompactRetryOffer(appendSystemInfo(").size - 1)
        assertEquals(3, vm.split("), retryAnchorDbMessageId)").size - 1)
        assertTrue(vm.contains("val retryAnchorDbMessageId = anchorIdxOverride?.let { history.getOrNull(it)?.dbMessageId }"))
        assertTrue(vm.contains("val supersededRetryNotice = _compactRetryOffer.value?.noticeId"))
    }

    @Test fun `Retry goes through the existing compaction entries`() {
        val retry = vm.substringAfter("    fun retryFailedCompact() {").substringBefore("\n    }\n")
        assertTrue(retry.contains("if (anchor != null) compactBefore(anchor) else compactAll()"))
        assertTrue(retry.contains("CompactRetryRule.canRetry("))
    }

    @Test fun `the attempt settles the offer when it ends, whatever way it ended`() {
        assertTrue(vm.contains("withContext(NonCancellable + Dispatchers.Main) {\n                        if (isCurrent()) settleCompactRetryOffer(supersededRetryNotice, compactSucceeded)"))
        assertTrue(vm.contains("val isCurrent = { compactEpoch == chatEpoch && sid == activeSessionId }"))
    }

    @Test fun `clear cancels compaction and the writer checks the original anchor before insert and publish`() {
        val start = vm.substringAfter("private inline fun compactAllImpl(", "").substringBefore("private suspend fun commitCompactMarker(")
        val history = start.indexOf("val history = agentHistory.toList()")
        assertTrue(start.indexOf("val compactEpoch = chatEpoch") in 0 until history)
        assertTrue(start.indexOf("val sid = activeSessionId") in 0 until history)
        assertTrue(start.contains("val lastCompactedDbId = history[anchorIdx].dbMessageId ?: return"))
        assertTrue(start.contains("lastCompactedMessageId = lastCompactedDbId"))
        assertTrue(start.contains("commitCompactMarker(compactEpoch, marker)"))
        assertFalse(start.contains("insertCompactMarker("))
        val commit = vm.substringAfter("private suspend fun commitCompactMarker(", "").substringBefore("fun revertCompact()")
        val lock = commit.indexOf("chatWriter.withLock {")
        val check = "ensureCurrentChat(epoch, sid = sid)"
        val anchor = commit.indexOf("messageStamps(sid).none { it.id == marker.lastCompactedMessageId }")
        val insert = commit.indexOf("insertCompactMarker(marker)")
        val main = commit.indexOf("withContext(Dispatchers.Main)")
        val publish = commit.indexOf("_compactSummary.value = marker.summary")
        assertTrue(lock >= 0 && commit.indexOf(check) in lock until anchor)
        assertTrue(commit.indexOf("return@withLock false", anchor) in anchor until insert)
        assertTrue(commit.indexOf(check, anchor) in anchor until insert && insert < main)
        assertTrue(commit.indexOf(check, main) in main until publish && publish < commit.indexOf("_messages.value = messages"))
        assertTrue(commit.contains("deleteCompactMarker(marker.id)"))
        val clear = vm.substringAfter("fun clearChat() {", "").substringBefore("chatRepository.dao.deleteCompactMarkers(sid)")
        val cancel = clear.indexOf("compactJob?.cancel()")
        assertTrue(clear.indexOf("chatEpoch++") in 0 until cancel && cancel < clear.indexOf("chatWriter.withLock {"))
    }

    @Test fun `sending a message and loading a chat end the offer`() {
        val send = vm.substringAfter("        _canResume.value = false\n        // [FEAT-261121-05]").substringBefore("\n\n")
        assertTrue(send.contains("_compactRetryOffer.value = null"))
        val load = vm.substringAfter("    private fun loadSession(): kotlinx.coroutines.Job? {").take(400)
        assertTrue(load.contains("_compactRetryOffer.value = null"))
    }

    @Test fun `the button is a small round icon with a name for screen readers, on the notice it belongs to only`() {
        val chip = views.substringAfter("private fun CompactRetryChip(retry: CompactRetryAction) {").substringBefore("\n}\n")
        assertTrue(chip.contains(".clip(CircleShape)"))
        assertTrue(chip.contains("Icons.Default.Refresh"))
        assertTrue(chip.contains(".semantics { contentDescription = label }"))
        assertTrue(chip.contains("stringResource(R.string.chat_longpress_retry)"))
        assertFalse("icon only: no word", chip.contains("Text("))
        assertTrue(chip.contains("enabled = active,"))
        assertTrue(chip.contains("if (retry.busy) {\n            CircularProgressIndicator("))
        assertTrue(screen.contains("retry = compactRetryAction(viewModel, item.block.id),"))
        assertTrue(screen.contains("if (offer?.noticeId != blockId) return null"))
    }
}
