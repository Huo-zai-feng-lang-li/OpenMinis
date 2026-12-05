package com.openminis.app.shizuku

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-vd-lockdown] The launch guard must only block on a VISIBLE task for the
 * requested user.
 *
 * The old `activeTasksOn` passed `true` as the third `getTasks` argument —
 * that parameter is `keepIntentExtra`, not `hideClosedTasks` — and never
 * checked `TaskInfo.isVisible`, so any historical task counted and every
 * launch failed with `APP_VISIBLE_ON_MAIN`.
 */
class MainScreenHitTest {

    @Test
    fun `visible task for the launch user blocks`() {
        val rows = listOf(MainTaskRow(listOf("com.x"), userId = 0, visible = true))
        assertTrue(mainScreenHit(rows, "com.x", userId = 0, anyUser = false))
    }

    @Test
    fun `invisible task does not block`() {
        val rows = listOf(MainTaskRow(listOf("com.x"), userId = 0, visible = false))
        assertFalse(mainScreenHit(rows, "com.x", userId = 0, anyUser = false))
    }

    @Test
    fun `another user's visible task does not block a cross-user launch`() {
        val rows = listOf(MainTaskRow(listOf("com.x"), userId = 10, visible = true))
        assertFalse(mainScreenHit(rows, "com.x", userId = 0, anyUser = false))
    }

    @Test
    fun `unknown task user is treated as a possible match`() {
        val rows = listOf(MainTaskRow(listOf("com.x"), userId = null, visible = true))
        assertTrue(mainScreenHit(rows, "com.x", userId = 0, anyUser = false))
    }

    @Test
    fun `same-user launch ignores the task user`() {
        val rows = listOf(MainTaskRow(listOf("com.x"), userId = 10, visible = true))
        assertTrue(mainScreenHit(rows, "com.x", userId = 0, anyUser = true))
    }

    @Test
    fun `other package visible task does not block`() {
        val rows = listOf(MainTaskRow(listOf("com.y"), userId = 0, visible = true))
        assertFalse(mainScreenHit(rows, "com.x", userId = 0, anyUser = true))
    }

    @Test
    fun `task containing the package among several components blocks`() {
        val rows = listOf(MainTaskRow(listOf("com.y", "com.x"), userId = 0, visible = true))
        assertTrue(mainScreenHit(rows, "com.x", userId = 0, anyUser = false))
    }
}
