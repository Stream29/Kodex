package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public actual fun createSchedulesCatalogViewModel(
    scope: CoroutineScope,
    port: SchedulesCatalogPort,
    actions: SessionGroupActions,
): SchedulesCatalogViewModel = SchedulesCatalogViewModelImpl(scope, port, actions)

private class SchedulesCatalogViewModelImpl(
    scope: CoroutineScope,
    private val port: SchedulesCatalogPort,
    private val actions: SessionGroupActions,
) : SchedulesCatalogViewModel {
    private val owner = Job(scope.coroutineContext[Job])
    private val commands = CoroutineScope(scope.coroutineContext + owner)
    private val actionMutex = Mutex()
    private val refreshRequests = MutableStateFlow(0L)
    private val mutableState = MutableStateFlow(SchedulesCatalogState())
    override val state = mutableState.asStateFlow()
    private var catalog: Map<AgentId, List<ManagedScheduleEntry>> = emptyMap()
    private val collapsed = mutableSetOf<AgentId>()

    init {
        commands.launch {
            refreshRequests.collectLatest {
                mutableState.update { it.copy(loading = true, loadError = null) }
                var retryMillis = 1_000L
                while (isActive) {
                    try {
                        port.getSchedulesFlow().collect { entries ->
                            retryMillis = 1_000L
                            publish(entries)
                        }
                        loadFailed("Schedule updates disconnected. Reconnecting…")
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        loadFailed("Could not subscribe to schedule updates: ${failure.scheduleDiagnostic()}")
                    }
                    delay(retryMillis)
                    retryMillis = (retryMillis * 2).coerceAtMost(8_000L)
                }
            }
        }
    }

    override fun refresh() {
        refreshRequests.update { it + 1 }
    }

    override fun setShowArchived(enabled: Boolean) {
        mutableState.update { it.copy(showArchived = enabled, groups = visibleGroups(enabled)) }
    }

    override fun toggleSession(rootAgentId: AgentId) {
        if (row(rootAgentId) == null) return
        if (!collapsed.add(rootAgentId)) collapsed.remove(rootAgentId)
        mutableState.update { it.copy(groups = visibleGroups(it.showArchived)) }
    }

    private fun row(rootAgentId: AgentId): SessionCatalogRow? {
        owner.ensureActive()
        val entry = catalog[rootAgentId]?.first() ?: return null
        if (entry.sessionArchived && !state.value.showArchived) return null
        return SessionCatalogRow(
            rootAgentId = rootAgentId,
            name = entry.sessionName,
            cwd = entry.cwd,
            environmentId = entry.environmentId,
            archived = entry.sessionArchived,
            hasSchedule = true,
            running = entry.sessionRunning,
            hasPendingAsk = entry.sessionHasPendingAsk,
            offline = !entry.environmentOnline,
            updatedAt = null,
            createdAt = null,
        )
    }

    override suspend fun open(rootAgentId: AgentId) { row(rootAgentId)?.let { actions.open(it) } }
    override suspend fun rename(rootAgentId: AgentId) { row(rootAgentId)?.let { actions.rename(it) } }
    override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) {
        if (row(rootAgentId) != null) actions.setArchived(rootAgentId, archived)
    }
    override suspend fun requestDelete(rootAgentId: AgentId) {
        row(rootAgentId)?.takeUnless { it.running }?.let { actions.requestDelete(it) }
    }

    override fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) =
        mutate("Could not update schedule #$scheduleId") { port.updateSchedule(scheduleId, trigger, description) }

    override fun deleteSchedule(scheduleId: Long) =
        mutate("Could not delete schedule #$scheduleId") { port.deleteSchedule(scheduleId) }

    override fun close() = owner.cancel()

    private fun mutate(operation: String, block: suspend () -> Unit) {
        commands.launch {
            actionMutex.withLock {
                mutableState.update { it.copy(actionError = null) }
                try {
                    block()
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    mutableState.update { it.copy(actionError = "$operation: ${failure.scheduleDiagnostic()}") }
                }
            }
        }
    }

    private fun publish(entries: List<ManagedScheduleEntry>) {
        catalog = entries.sortedWith(compareBy({ it.record.triggerAt }, { it.record.scheduleId })).groupBy { it.rootAgentId }
        collapsed.retainAll(catalog.keys)
        mutableState.update {
            it.copy(groups = visibleGroups(it.showArchived), loading = false, loadError = null)
        }
    }

    private fun loadFailed(message: String) {
        mutableState.update { it.copy(loading = false, loadError = message) }
    }

    private fun visibleGroups(showArchived: Boolean): List<ScheduleEnvironmentGroup> =
        catalog.values.filter { showArchived || !it.first().sessionArchived }
            .groupBy { it.first().environmentId }.map { (environment, sessions) ->
                ScheduleEnvironmentGroup(environment, sessions.groupBy { it.first().cwd }.map { (cwd, directorySessions) ->
                    ScheduleDirectoryGroup(cwd, directorySessions.map { entries ->
                        val session = entries.first()
                        val rootAgentId = session.rootAgentId
                        ScheduleSessionGroup(
                            rootAgentId = rootAgentId,
                            title = session.sessionName?.takeIf { it.isNotBlank() } ?: "Session #${rootAgentId.value}",
                            expanded = rootAgentId !in collapsed,
                            running = session.sessionRunning,
                            hasPendingAsk = session.sessionHasPendingAsk,
                            archived = session.sessionArchived,
                            environmentOnline = session.environmentOnline,
                            items = entries.map {
                                ScheduleItem(it.record.scheduleId, it.record.description, it.record.cron, it.record.triggerAt)
                            },
                        )
                    })
                })
            }
}

private fun Throwable.scheduleDiagnostic(): String = buildString {
    val seen = mutableListOf<Throwable>()
    var next: Throwable? = this@scheduleDiagnostic
    while (next != null) {
        val current = next
        if (seen.any { it === current }) break
        if (seen.isNotEmpty()) append("; caused by ")
        append(current.message?.takeIf(String::isNotBlank) ?: current.toString())
        seen += current
        next = current.cause
    }
}
