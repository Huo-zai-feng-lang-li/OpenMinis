package com.openminis.app.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VdReusePolicyTest {

    private fun candidate(
        displayId: Int = 12,
        owner: String = "session-a",
        group: Int = 3,
        on: Boolean = true,
        frame: Boolean = true,
        black: Boolean? = false,
        topPackage: String? = "com.example.app",
        user: Int = 0,
    ) = VdReuseCandidate(displayId, owner, group, on, frame, black, topPackage, user)

    @Test
    fun picksMatchingTopTask() {
        val hit = VdReusePolicy.pick(listOf(candidate()), "com.example.app", 0, "session-a")
        assertEquals(12, hit?.displayId)
    }

    @Test
    fun rejectsSharedDisplayGroup() {
        assertNull(VdReusePolicy.pick(listOf(candidate(group = 0)), "com.example.app", 0, "session-a"))
    }

    @Test
    fun rejectsDisplayThatIsOff() {
        assertNull(VdReusePolicy.pick(listOf(candidate(on = false)), "com.example.app", 0, "session-a"))
    }

    @Test
    fun rejectsDisplayWithoutAFrame() {
        assertNull(VdReusePolicy.pick(listOf(candidate(frame = false)), "com.example.app", 0, "session-a"))
    }

    @Test
    fun rejectsBlackAndUnanalysedFrames() {
        assertNull(VdReusePolicy.pick(listOf(candidate(black = true)), "com.example.app", 0, "session-a"))
        assertNull(VdReusePolicy.pick(listOf(candidate(black = null)), "com.example.app", 0, "session-a"))
    }

    @Test
    fun rejectsDifferentTopPackage() {
        assertNull(VdReusePolicy.pick(listOf(candidate(topPackage = "com.other")), "com.example.app", 0, "session-a"))
    }

    @Test
    fun rejectsDifferentUser() {
        assertNull(VdReusePolicy.pick(listOf(candidate(user = 999)), "com.example.app", 0, "session-a"))
    }

    @Test
    fun rejectsUnknownLaunchUser() {
        assertNull(VdReusePolicy.pick(listOf(candidate(user = -1)), "com.example.app", 0, "session-a"))
        assertNull(VdReusePolicy.pick(listOf(candidate(user = -1)), "com.example.app", 999, "session-a"))
    }

    @Test
    fun rejectsOtherSessionButAcceptsBlankOwnerForBlankCaller() {
        assertNull(VdReusePolicy.pick(listOf(candidate(owner = "session-b")), "com.example.app", 0, "session-a"))
        assertEquals(
            12,
            VdReusePolicy.pick(listOf(candidate(owner = "")), "com.example.app", 0, null)?.displayId,
        )
    }

    @Test
    fun picksFirstMatchingDisplay() {
        val hit = VdReusePolicy.pick(
            listOf(
                candidate(displayId = 13, topPackage = "com.other"),
                candidate(displayId = 14),
                candidate(displayId = 15),
            ),
            "com.example.app",
            0,
            "session-a",
        )
        assertEquals(14, hit?.displayId)
    }
}
