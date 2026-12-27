package io.github.stream29.kodex.app.schedules

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.describeFrontendFailure
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.milliseconds

public actual fun createSchedulesCatalogViewModel(
    scope: CoroutineScope,
    port: SchedulesCatalogPort,
    actions: SessionGroupActions,
    initialFolds: SchedulesCatalogManualFolds?,
): SchedulesCatalogViewModel = SchedulesCatalogViewModelImpl(scope, port, actions, initialFolds)

private class SchedulesCatalogViewModelImpl(
    scope: CoroutineScope,
    private val port: SchedulesCatalogPort,
    private val actions: SessionGroupActions,
    initialFolds: SchedulesCatalogManualFolds? = null,
) : SchedulesCatalogViewModel {
    private val owner = Job(scope.coroutineContext[Job])
    private val commands = CoroutineScope(scope.coroutineContext + owner)
    private val actionMutex = Mutex()
    private val mutableState = MutableStateFlow(SchedulesCatalogState())
    override val state = mutableState.asStateFlow()
    private var collapsedSessions: Set<AgentId> = initialFolds?.collapsedSessions.orEmpty()
    private val manualFolds = createManualFoldPersistence<SchedulesCatalogManualFolds>()
    override val localFoldsPersistence = manualFolds.persistence
    private val slot = port.invalidations?.let { source ->
        observeScopedQuery(
            commands, mutableState.subscriptionCount.map { if (it > 0) Unit else null },
            source = source,
            scopeOf = { CatalogScope.Schedules },
            trailingWindow = 250.milliseconds,
            onFailure = { _, failure ->
                val message = "Could not subscribe to schedule updates: ${describeFrontendFailure(failure)}"
                mutableState.update { it.copy(loading = false, loadError = message) }
            },
        ) { _, _, _: Unit?, _ ->
            loadSchedules()
        }
    } ?: observeQuery(
        commands, mutableState.subscriptionCount.map { if (it > 0) Unit else null }, port.changes,
        onFailure = { _, failure ->
            val message = "Could not subscribe to schedule updates: ${describeFrontendFailure(failure)}"
            mutableState.update { it.copy(loading = false, loadError = message) }
        },
    ) { _, _, _: Unit? ->
        loadSchedules()
    }

    private suspend fun loadSchedules() {
        actions.store.beginRead().use { read ->
            val sessions = port.list().groupBy { it.rootAgentId }
            currentCoroutineContext().ensureActive()
            read.commit(sessions.values.map { it.first().summary() }, this)
            val collapsed = collapsedSessions
            val groups = sessions.values.groupBy { it.first().environmentId }.map { (environment, roots) ->
                ScheduleEnvironmentGroup(environment, roots.map { entries ->
                    val id = entries.first().rootAgentId
                    ScheduleSessionGroup(id, id !in collapsed, entries.map { (record) ->
                        ScheduleItem(record.scheduleId, record.description, record.message, record.cron, record.triggerAt, record.enabled)
                    })
                })
            }
            mutableState.update { it.copy(groups = groups, loading = false, loadError = null) }
        }
    }

    init { owner.invokeOnCompletion { actions.store.releaseCatalog(this) } }

    private fun sessions() = state.value.groups.asSequence().flatMap { it.sessions }
    private fun member(id: AgentId): ScheduleSessionGroup? {
        owner.ensureActive()
        return sessions().find { it.rootAgentId == id }
    }

    override fun refresh() = slot.refresh()
    override fun toggleSession(rootAgentId: AgentId) {
        val target = member(rootAgentId) ?: return
        val nextExpanded = !target.expanded
        manualFolds.recordManualEdit {
            val collapsed = if (nextExpanded) collapsedSessions - rootAgentId else collapsedSessions + rootAgentId
            collapsedSessions = collapsed
            mutableState.update { state ->
                state.copy(groups = state.groups.map { env ->
                    env.copy(sessions = env.sessions.map {
                        if (it.rootAgentId == rootAgentId) it.copy(expanded = it.rootAgentId !in collapsed) else it
                    })
                })
            }
            SchedulesCatalogManualFolds(collapsed)
        }
    }

    override fun restoreManualFolds(folds: SchedulesCatalogManualFolds, onlyIfUntouched: Boolean) {
        if (!owner.isActive) return
        if (!manualFolds.canRestore(onlyIfUntouched)) return
        collapsedSessions = folds.collapsedSessions
        val collapsed = collapsedSessions
        mutableState.update { current ->
            if (current.groups.isEmpty()) current
            else current.copy(groups = current.groups.map { env ->
                env.copy(sessions = env.sessions.map { session ->
                    val expanded = session.rootAgentId !in collapsed
                    if (session.expanded == expanded) session else session.copy(expanded = expanded)
                })
            })
        }
    }

    override suspend fun open(rootAgentId: AgentId) { if (member(rootAgentId) != null) actions.open(rootAgentId) }
    override suspend fun rename(rootAgentId: AgentId) { if (member(rootAgentId) != null) actions.rename(rootAgentId) }
    override suspend fun requestDelete(rootAgentId: AgentId) {
        if (member(rootAgentId) != null && actions.store.summaries.value[rootAgentId].isIdleForDeletion) actions.requestDelete(rootAgentId)
    }

    override fun clearActionError() {
        mutableState.update { it.copy(actionError = null) }
    }

    override fun close() = owner.cancel()

    override fun submitScheduleMutation(rootAgentId: AgentId, scheduleId: Long, mutation: ScheduleMutation): Deferred<String?> =
        commands.async {
            actionMutex.withLock {
                clearActionError()
                val verb = if (mutation is ScheduleMutation.Edit) "update" else "delete"
                val diagnostic = try {
                    if (member(rootAgentId)?.items.orEmpty().none { it.scheduleId == scheduleId }) {
                        error("Schedule #$scheduleId no longer exists under session #${rootAgentId.value}.")
                    }
                    when (mutation) {
                        is ScheduleMutation.Edit -> port.update(scheduleId, mutation)
                        ScheduleMutation.Delete -> port.delete(scheduleId)
                    }
                    null
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    "Could not $verb schedule #$scheduleId: ${describeFrontendFailure(failure)}"
                }
                mutableState.update { it.copy(actionError = diagnostic) }
                diagnostic
            }
        }
}

private fun ManagedScheduleEntry.summary() = AgentSummary(
    rootAgentId, rootAgentId, Known(null), Known(sessionName),
    Known(cwd?.takeIf { it.isNotBlank() && environmentId.isNotBlank() }?.let { AgentCwd(environmentId, it) }),
    environmentId, Known(SessionLifecycle.Scheduled), sessionRunning, hasPendingAsk = sessionHasPendingAsk,
    awaitingEvent = sessionAwaitingEvent, hasError = sessionHasError, online = environmentOnline,
    createdAt = Known(createdAt), updatedAt = Known(updatedAt),
)
