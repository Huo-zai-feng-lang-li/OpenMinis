package com.openminis.app.display

/**
 * A display that may already be running the package `run` was asked for.
 * The host task list is the source of truth; this snapshot only carries the
 * fields the reuse decision needs, so the decision stays unit-testable.
 */
internal data class VdReuseCandidate(
    val displayId: Int,
    val ownerSession: String,
    val displayGroupId: Int,
    val stateOn: Boolean,
    val hasFrame: Boolean,
    /** null = the frame was not analysed; reuse only on an explicit false. */
    val blackFrame: Boolean?,
    val topPackage: String?,
    /** -1 = host did not record a launch user; strict mode refuses reuse. */
    val launchedUser: Int,
)

/**
 * Why reuse exists: a cold `run` creates a display, force-stops the app and
 * waits for a splash. When the app is already the top task on an owned
 * display, the same result is one repin plus a frame read. Reuse is refused
 * unless every identity/visibility fact matches, so a wrong display can never
 * be mistaken for the requested app.
 */
internal object VdReusePolicy {

    fun pick(
        candidates: List<VdReuseCandidate>,
        packageName: String,
        userId: Int,
        ownerSession: String?,
    ): VdReuseCandidate? {
        val owner = ownerSession ?: ""
        return candidates.firstOrNull { c ->
            c.displayId > 0 &&
                c.displayGroupId > 0 &&
                c.stateOn &&
                c.hasFrame &&
                c.blackFrame == false &&
                c.topPackage == packageName &&
                // launchComponent records every successful `am start`, so a
                // real display has an exact user. -1 means an older helper or
                // an untracked task: refuse rather than guess user 0 vs 999.
                c.launchedUser == userId &&
                c.ownerSession == owner
        }
    }
}
