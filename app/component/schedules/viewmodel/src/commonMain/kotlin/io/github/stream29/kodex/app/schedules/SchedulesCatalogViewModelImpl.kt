package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
            // Both renderers collect state only while the sidebar is mounted.
            mutableState.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { visible ->
                if (visible) refreshRequests.collectLatest { observeSchedules() }
            }
        }
    }

    private suspend fun observeSchedules() = coroutineScope {
        mutableState.update { it.copy(loading = true, loadError = null) }
        var retryMillis = 1_000L
        var loaded = false
        var reportDisconnect: Job? = null
        try {
            while (isActive) {
                val failure = try {
                    port.getSchedulesFlow().collect { entries ->
                        reportDisconnect?.cancel()
                        reportDisconnect = null
                        port.onSubscriptionRecovered()
                        loaded = true
                        retryMillis = 1_000L
                        publish(entries)
                    }
                    IllegalStateException("Schedules subscription ended unexpectedly (EOF).")
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    failure
                }
                ensureActive()
                val retry = port.onSubscriptionInterrupted(failure)
                val detail = "Could not subscribe to schedule updates: ${failure.scheduleDiagnostic()}"
                if (!loaded || !retry) {
                    loadFailed(detail)
                } else if (reportDisconnect == null) {
                    reportDisconnect = launch {
                        delay(5_000L)
                        loadFailed(detail)
                    }
                }
                if (!retry) break
                delay(retryMillis)
                retryMillis = (retryMillis * 2).coerceAtMost(8_000L)
            }
        } finally {
            reportDisconnect?.cancel()
            port.onSubscriptionRecovered()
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

    override fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) {
        mutate(null, scheduleId, ScheduleMutation.Edit(trigger, description))
    }

    override fun deleteSchedule(scheduleId: Long) {
        mutate(null, scheduleId, ScheduleMutation.Delete)
    }

    override fun clearActionError() {
        mutableState.update { it.copy(actionError = null) }
    }

    override fun submitScheduleMutation(rootAgentId: AgentId, scheduleId: Long, mutation: ScheduleMutation): Deferred<String?> =
        mutate(rootAgentId, scheduleId, mutation)

    override fun close() = owner.cancel()

    private fun mutate(rootAgentId: AgentId?, scheduleId: Long, mutation: ScheduleMutation): Deferred<String?> =
        commands.async {
            actionMutex.withLock {
                clearActionError()
                val verb = if (mutation is ScheduleMutation.Edit) "update" else "delete"
                val diagnostic = try {
                    if (rootAgentId != null && catalog[rootAgentId].orEmpty().none { it.record.scheduleId == scheduleId }) {
                        error("Schedule #$scheduleId no longer exists under session #${rootAgentId.value}.")
                    }
                    when (mutation) {
                        is ScheduleMutation.Edit -> port.updateSchedule(scheduleId, mutation.trigger, mutation.description)
                        ScheduleMutation.Delete -> port.deleteSchedule(scheduleId)
                    }
                    null
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    "Could not $verb schedule #$scheduleId: ${failure.scheduleDiagnostic()}"
                }
                mutableState.update { it.copy(actionError = diagnostic) }
                diagnostic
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
    fun appendFailure(failure: Throwable, prefix: String) {
        if (seen.any { it === failure }) return
        seen += failure
        append(prefix).append(failure.message?.takeIf(String::isNotBlank) ?: failure.toString())
        failure.cause?.let { appendFailure(it, "; caused by ") }
        failure.suppressedExceptions.forEach { appendFailure(it, "; suppressed: ") }
    }
    appendFailure(this@scheduleDiagnostic, "")
}
