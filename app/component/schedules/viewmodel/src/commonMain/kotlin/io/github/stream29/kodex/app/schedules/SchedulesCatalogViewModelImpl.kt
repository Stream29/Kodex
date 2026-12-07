package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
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
    private val requests = MutableStateFlow(0L)
    private val mutableState = MutableStateFlow(SchedulesCatalogState())
    override val state = mutableState.asStateFlow()
    private var catalog: Map<SessionRef, List<ManagedScheduleEntry>> = emptyMap()
    private val collapsed = mutableSetOf<SessionRef>()
    private var streamReady = false

    init {
        commands.launch {
            requests.collectLatest { request ->
                streamReady = false
                if (request != 0L) {
                    try {
                        publish(port.listAllSchedules())
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        loadFailed(failure.message ?: "Could not load schedules.")
                    }
                }
                var retryMillis = 1_000L
                while (isActive) {
                    try {
                        port.getSchedulesFlow().collect { entries ->
                            streamReady = true
                            retryMillis = 1_000L
                            publish(entries)
                        }
                        loadFailed("Schedule updates disconnected. Reconnecting…")
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        loadFailed(failure.message ?: "Could not subscribe to schedule updates.")
                    }
                    delay(retryMillis)
                    retryMillis = (retryMillis * 2).coerceAtMost(8_000L)
                }
            }
        }
    }

    override fun refresh() {
        requests.update { it + 1 }
    }

    override fun setShowArchived(enabled: Boolean) {
        mutableState.update { it.copy(showArchived = enabled, groups = visibleGroups(enabled)) }
    }

    override fun toggleSession(ref: SessionRef) {
        if (row(ref) == null) return
        if (!collapsed.add(ref)) collapsed.remove(ref)
        mutableState.update { it.copy(groups = visibleGroups(it.showArchived)) }
    }

    private fun row(ref: SessionRef): SessionCatalogRow? {
        owner.ensureActive()
        val entry = catalog[ref]?.first() ?: return null
        if (entry.sessionArchived && !state.value.showArchived) return null
        return SessionCatalogRow(ref, entry.sessionName, entry.cwd, entry.environmentId, entry.sessionArchived,
            true, entry.sessionRunning, entry.sessionHasPendingAsk, !entry.environmentOnline, null, null)
    }

    override suspend fun open(ref: SessionRef) { row(ref)?.let { actions.open(it) } }
    override suspend fun rename(ref: SessionRef) { row(ref)?.let { actions.rename(it) } }
    override suspend fun setArchived(ref: SessionRef, archived: Boolean) {
        if (row(ref) != null) actions.setArchived(ref, archived)
    }
    override suspend fun requestDelete(ref: SessionRef) {
        row(ref)?.takeUnless { it.running }?.let { actions.requestDelete(it) }
    }

    override fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) =
        mutate { port.updateSchedule(scheduleId, trigger, description) }

    override fun deleteSchedule(scheduleId: Long) = mutate { port.deleteSchedule(scheduleId) }

    override fun close() = owner.cancel()

    private fun mutate(block: suspend () -> Unit) {
        commands.launch {
            actionMutex.withLock {
                mutableState.update { it.copy(actionError = null) }
                try {
                    block()
                    if (!streamReady) refresh()
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    mutableState.update { it.copy(actionError = failure.message ?: "Could not change schedule.") }
                }
            }
        }
    }

    private fun publish(entries: List<ManagedScheduleEntry>) {
        catalog = entries.sortedWith(compareBy({ it.record.triggerAt }, { it.record.scheduleId })).groupBy { it.sessionRef }
        collapsed.retainAll(catalog.keys)
        mutableState.update {
            it.copy(groups = visibleGroups(it.showArchived), loading = false, loadError = null)
        }
    }

    private fun loadFailed(message: String) {
        streamReady = false
        mutableState.update { it.copy(loading = false, loadError = message) }
    }

    private fun visibleGroups(showArchived: Boolean): List<ScheduleEnvironmentGroup> =
        catalog.values.filter { showArchived || !it.first().sessionArchived }
            .groupBy { it.first().environmentId }.map { (environment, sessions) ->
                ScheduleEnvironmentGroup(environment, sessions.groupBy { it.first().cwd }.map { (cwd, directorySessions) ->
                    ScheduleDirectoryGroup(cwd, directorySessions.map { entries ->
                        val session = entries.first()
                        val ref = session.sessionRef
                        val id = when (ref) {
                            is SessionRef.BuiltIn -> ref.rootAgentId.value
                            is SessionRef.Acp -> ref.sessionId.value
                        }
                        ScheduleSessionGroup(ref, session.sessionName?.takeIf { it.isNotBlank() } ?: "Session #$id",
                            ref !in collapsed, session.sessionRunning, session.sessionHasPendingAsk, session.sessionArchived,
                            session.environmentOnline, entries.map {
                                ScheduleItem(it.record.scheduleId, it.record.description, it.record.cron, it.record.triggerAt)
                            })
                    })
                })
            }
}
