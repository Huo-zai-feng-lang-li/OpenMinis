package com.openminis.app.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import com.openminis.app.agent.jobs.AgentJobRegistry
import com.openminis.app.scheduled.ScheduledSessionHold
import com.openminis.app.scheduled.ScheduledTaskManager
import kotlinx.coroutines.delay

/**
 * The pinned top-bar pill row: the scheduled-countdown pill and this
 * chat's sub-agent pill, with the original pre-vd layout rule:
 *
 * - exactly ONE of the two visible -> that pill is centred on the whole
 *   row (it owns the full width and centers itself);
 * - BOTH visible -> two wrap-content pills in a SpaceEvenly row, so the
 *   left margin, the gap and the right margin are equal;
 * - neither visible -> an empty row, nothing pinned.
 *
 * The visibility decision mirrors each pill's own show/hide logic
 * (jobs + per-session dismissals) so the lanes switch live when a job
 * starts or finishes. The pills themselves stay self-contained: each
 * still no-ops when its own state says hidden, so this mount is a
 * pure layout container.
 */
@Composable
internal fun PinnedPillRow(currentSessionId: () -> String) {
    val context = LocalContext.current
    val manager = remember { ScheduledTaskManager(context.applicationContext) }
    val tasksFlow = remember { manager.store().observe() }
    val tasks by tasksFlow.collectAsState(initial = remember { manager.store().all() })
    val running by ScheduledSessionHold.runningTaskIds.collectAsState()
    val agentJobs by AgentJobRegistry.jobs.collectAsState()

    val sessionId = currentSessionId()

    val schedJobs = ScheduledPillModel.jobs(sessionId, tasks, running.keys, 0L) {
        ScheduledSessionHold.upstreamUnfinished(it, tasks, running.keys, agentJobs, 0L)
    }
    val schedLiveIds = schedJobs.mapTo(HashSet()) { it.id }
    val shownSched =
        ScheduledPillModel.state(schedJobs) != null &&
            !ScheduledPillModel.isDismissed(schedLiveIds, ScheduledPillDismissals.hidden[sessionId] ?: emptySet())

    val subLive = LocalSubAgentPillModel.jobsFor(sessionId, agentJobs)
    val subLiveIds = subLive.mapTo(HashSet()) { it.id }
    val shownSub =
        LocalSubAgentPillModel.state(subLive) != null &&
            !LocalSubAgentPillModel.isDismissed(subLiveIds, SubAgentPillDismissals.hidden[sessionId] ?: emptySet())

    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 2.dp),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceEvenly,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        when {
            shownSched && shownSub -> {
                // SpaceEvenly puts three equal gaps around two wrap-content
                // pills: left edge, between pills, and right edge. That is
                // exactly the symmetry the top bar promises (and the previous
                // two weighted lanes left a wider centre gap than the edges).
                ScheduledTaskPill(currentSessionId = currentSessionId, fillWidth = false)
                SubAgentPill(currentSessionId = currentSessionId, fillWidth = false)
            }
            shownSched -> Box(modifier = Modifier.fillMaxWidth(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                ScheduledTaskPill(currentSessionId = currentSessionId)
            }
            shownSub -> Box(modifier = Modifier.fillMaxWidth(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                SubAgentPill(currentSessionId = currentSessionId)
            }
            else -> Unit
        }
    }
}
