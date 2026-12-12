package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class SubagentsSidebarViewModelImpl(
    private val scope: CoroutineScope,
    private val catalog: SubagentsCatalogPort,
    private val selectedTab: () -> AgentTabViewModel?,
    private val changeCompletion: suspend (AgentId, AgentCompletionOutcome?) -> Unit,
    private val navigate: suspend (AgentTabViewModel, AgentId, Pair<AgentId, AgentId>, () -> Boolean) -> Boolean,
) : SubagentsSidebarViewModel {
    private val mutableState = MutableStateFlow<SubagentsSidebarState>(SubagentsSidebarState.Closed)
    override val state = mutableState.asStateFlow()
    private var visible = false
    private var observed: Observation? = null

    private class Observation(val tab: AgentTabViewModel) {
        var subscription: Job? = null
        var read: Job? = null
        var connection = 0L
    }

    override fun setVisible(visible: Boolean) {
        if (this.visible == visible) return
        this.visible = visible
        selectionChanged()
    }

    fun selectionChanged() {
        val tab = if (visible) selectedTab() else null
        if (tab != null && observed?.tab === tab) return
        val old = observed
        observed = null
        old?.subscription?.cancel()
        old?.read?.cancel()
        if (tab == null) {
            mutableState.value = if (visible) SubagentsSidebarState.Draft else SubagentsSidebarState.Closed
            return
        }
        val next = Observation(tab)
        observed = next
        mutableState.value = SubagentsSidebarState.Loading
        observeCatalog(next)
    }

    private fun observeCatalog(observation: Observation) {
        observation.subscription = scope.launch {
            try {
                catalog.changes().collect { event ->
                    if (!isCurrent(observation)) return@collect
                    when (event) {
                        SubagentsCatalogEvent.Refresh -> refresh(observation)
                        SubagentsCatalogEvent.Disconnected -> disconnect(observation)
                        is SubagentsCatalogEvent.Interrupted -> disconnect(observation, event.cause)
                    }
                }
                disconnect(observation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                disconnect(observation, failure)
            }
        }
    }

    private fun disconnect(observation: Observation, cause: Throwable? = null) {
        if (!isCurrent(observation)) return
        observation.connection++
        observation.read?.cancel()
        // A clean end must not overwrite an interruption already reported by this subscription.
        if (cause == null && (state.value as? SubagentsSidebarState.Failed)?.cause != null) return
        mutableState.value = SubagentsSidebarState.Failed(
            if (cause == null) "Subagent updates disconnected." else "Subagent updates interrupted: ${describeFrontendFailure(cause)}",
            cause,
        )
    }

    private fun isCurrent(observation: Observation): Boolean =
        observed === observation && selectedTab() === observation.tab

    private fun refresh(observation: Observation) {
        observation.read?.cancel()
        if (state.value !is SubagentsSidebarState.Ready) mutableState.value = SubagentsSidebarState.Loading
        // Cancel without waiting: a superseded transport read must not delay the next one.
        observation.read = scope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                catalog.read(observation.tab.agentId).sidebarState(observation.tab.agentId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                SubagentsSidebarState.Failed("Could not load subagents: ${describeFrontendFailure(failure)}", failure)
            }
            ensureActive()
            if (isCurrent(observation)) mutableState.value = result
        }
        observation.read?.start()
    }

    override fun retry() {
        val current = observed ?: return
        if (!isCurrent(current) || state.value !is SubagentsSidebarState.Failed) return
        if (current.subscription?.isActive == true) refresh(current)
        else {
            mutableState.value = SubagentsSidebarState.Loading
            observeCatalog(current)
        }
    }

    override suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean {
        val current = observed ?: return false
        if (state.value !== from || current.tab.agentId != from.agentId || target == from.agentId) return false
        val connection = current.connection
        val returning = from.parent?.agentId == target
        if (!returning && from.groups.none { group -> group.rows.any { it.agentId == target } }) return false
        val relation = if (returning) from.agentId to target else target to from.agentId
        return navigate(current.tab, target, relation) {
            val latest = state.value as? SubagentsSidebarState.Ready
            isCurrent(current) && current.connection == connection && latest?.agentId == from.agentId &&
                if (returning) latest.parent?.agentId == target
                else latest.groups.any { group -> group.rows.any { it.agentId == target } }
        }
    }

    override suspend fun setCompletion(
        from: SubagentsSidebarState.Ready, target: AgentId, outcome: AgentCompletionOutcome?,
    ) {
        val current = observed ?: return
        if (!isCurrent(current) || state.value !== from) return
        val row = from.groups.asSequence().flatMap { it.rows.asSequence() }.firstOrNull { it.agentId == target } ?: return
        if ((row.completionStatus == null) != (outcome != null)) return
        changeCompletion(target, outcome)
    }
}

internal fun SubagentsSnapshot.sidebarState(agentId: AgentId): SubagentsSidebarState.Ready {
    val byKind = children.filter { it.parentAgentId == agentId && it.agentId != agentId }
        .sortedBy { it.agentId }
        .groupBy { it.groupKind() }
    val groups = SubagentGroupKind.entries.mapNotNull { kind ->
        val siblings = byKind[kind] ?: return@mapNotNull null
        val nameCounts = siblings.groupingBy { it.title() }.eachCount()
        SubagentSidebarGroup(kind, siblings.map { child ->
            val name = child.title()
            child.toRow(if (nameCounts.getValue(name) > 1) "$name #${child.agentId.value}" else name)
        })
    }
    return SubagentsSidebarState.Ready(agentId, parent?.takeUnless { it.agentId == agentId }?.let { it.toRow(it.title()) }, groups)
}

private fun SubagentSummary.groupKind(): SubagentGroupKind {
    // A self-completing child can finish its current turn. Wait status may lag completion.
    if (completed) return if (running) SubagentGroupKind.Running else SubagentGroupKind.Completed
    return when (status) {
        TaskSessionStatus.AwaitingReply -> SubagentGroupKind.AwaitingReply
        TaskSessionStatus.Running -> SubagentGroupKind.Running
        TaskSessionStatus.AwaitingEvent -> SubagentGroupKind.AwaitingEvent
        TaskSessionStatus.Idle -> SubagentGroupKind.Idle
    }
}

private fun SubagentSummary.title(): String = name?.takeIf(String::isNotBlank) ?: "Agent #${agentId.value}"

private fun SubagentSummary.toRow(title: String) = SubagentSidebarRow(
    agentId, title, cwd.path.takeIf(String::isNotBlank), updatedAt, running, completed && running, completionStatus,
)
