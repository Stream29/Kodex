package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
    onOpenSession: (AgentId) -> Unit,
    onOpenAgent: (AgentId) -> Unit,
    onOpenAcpSession: (AcpSessionId) -> Unit,
): SchedulesCatalogViewModel = SchedulesCatalogViewModelImpl(scope, port, onOpenSession, onOpenAgent, onOpenAcpSession)

private class SchedulesCatalogViewModelImpl(
    scope: CoroutineScope,
    private val port: SchedulesCatalogPort,
    private val onOpenSession: (AgentId) -> Unit,
    private val onOpenAgent: (AgentId) -> Unit,
    private val onOpenAcpSession: (AcpSessionId) -> Unit,
) : SchedulesCatalogViewModel {
    private val owner = Job(scope.coroutineContext[Job])
    private val commands = CoroutineScope(scope.coroutineContext + owner)
    private val actionMutex = Mutex()
    private val requests = MutableStateFlow(0L)
    private val mutableState = MutableStateFlow(SchedulesCatalogState())
    override val state = mutableState.asStateFlow()
    private var catalog: List<ScheduleSessionGroup> = emptyList()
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

    override fun setFilterCurrentSessionOnly(enabled: Boolean) {
        mutableState.update { it.copy(filterCurrentSessionOnly = enabled, groups = visibleGroups(enabled, it.focus)) }
    }

    override fun setFocus(focus: ScheduleCatalogFocus?) {
        mutableState.update { it.copy(focus = focus, groups = visibleGroups(it.filterCurrentSessionOnly, focus)) }
    }

    override fun openTarget(entry: ManagedScheduleEntry) {
        if (!owner.isActive) return
        when (val target = entry.record.target) {
            is ScheduleTarget.BuiltInAgent -> {
                if (entry.isSubagent) onOpenAgent(target.agentId) else onOpenSession(requireNotNull(entry.rootAgentId))
            }
            is ScheduleTarget.AcpSession -> onOpenAcpSession(target.acpSessionId)
        }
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
        catalog = entries.groupBy { it.sessionKey() }.map { (key, entriesInSession) ->
            val items = entriesInSession.sortedWith(compareBy({ it.record.triggerAt }, { it.record.scheduleId }))
            val session = items.first()
            ScheduleSessionGroup(key, session.sessionName, session.cwd, session.environmentId, items)
        }.sortedWith(compareBy(
            { it.items.first().record.triggerAt },
            { it.key is ScheduleSessionKey.Acp },
            { it.key.numericId() },
        ))
        mutableState.update {
            it.copy(groups = visibleGroups(it.filterCurrentSessionOnly, it.focus), loading = false, loadError = null)
        }
    }

    private fun loadFailed(message: String) {
        streamReady = false
        mutableState.update { it.copy(loading = false, loadError = message) }
    }

    private fun visibleGroups(filtered: Boolean, focus: ScheduleCatalogFocus?): List<ScheduleSessionGroup> =
        if (filtered) catalog.filter { it.key == focus?.session } else catalog
}

private fun ManagedScheduleEntry.sessionKey(): ScheduleSessionKey = when (val target = record.target) {
    is ScheduleTarget.BuiltInAgent -> ScheduleSessionKey.BuiltIn(requireNotNull(rootAgentId))
    is ScheduleTarget.AcpSession -> ScheduleSessionKey.Acp(target.acpSessionId)
}

private fun ScheduleSessionKey.numericId(): Int = when (this) {
    is ScheduleSessionKey.BuiltIn -> rootAgentId.value
    is ScheduleSessionKey.Acp -> sessionId.value
}
