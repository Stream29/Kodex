package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.time.Instant

public actual fun createAcpSessionTabViewModel(
    scope: CoroutineScope,
    business: AcpBusiness,
    sessionId: AcpSessionId,
): AcpSessionTabViewModel = AcpSessionTabViewModelImpl(scope, business, sessionId)

private const val ReconnectDelayMillis = 1_000L
private const val KeepAliveIntervalMillis = 20_000L

private class AcpSessionTabViewModelImpl(
    scope: CoroutineScope,
    private val business: AcpBusiness,
    override val sessionId: AcpSessionId,
) : AcpViewModelOwner(scope), AcpSessionTabViewModel {
    private val model = MutableStateFlow(AcpSessionTabState())
    private val observationOwner = SupervisorJob(this.scope.coroutineContext.job)
    private val commits = AcpCommitReader(business, sessionId)
    private val historyModel = AcpHistoryViewModelImpl(this.scope, commits, AcpLiveHistory(this.scope, commits, business::followText))
    private val indexModel = AcpHistoryIndexViewModelImpl(this.scope, commits, historyModel::requestScrollToCommitIndex)
    private var answeredAskId: Int? = null
    private val askModel = AcpAskUserViewModelImpl(
        this.scope,
        submitAnswer = { askId, answers -> business.submitAcpAskUserAnswer(sessionId, askId, answers) },
        onAnswered = { askId ->
            answeredAskId = askId
            updateSummary { if (it.pendingAsk?.askId == askId) it.copy(pendingAsk = null) else it }
        },
    )
    private val refreshHandoff = Channel<Unit>(Channel.CONFLATED)
    private val composerModel = AcpComposerViewModelImpl(
        this.scope,
        submitPrompt = { parts, commandId ->
            business.submitPrompt(sessionId, parts, commandId).also { refreshHandoff.trySend(Unit) }
        },
        getReceipt = { commandId -> business.getSubmitReceipt(sessionId, commandId) },
    )
    private val actions = mutableSetOf<Action>()
    override val state = model.asStateFlow()
    override val history: AcpHistoryViewModel = historyModel
    override val historyIndex: AcpHistoryIndexViewModel = indexModel
    override val askUser: AcpAskUserViewModel = askModel
    override val composer: AcpComposerViewModel = composerModel

    init {
        val observations = CoroutineScope(this.scope.coroutineContext + observationOwner)
        observations.launch { observe() }
        observations.launch { keepAlive() }
        observations.launch { observeHandoff() }
    }

    private suspend fun observeHandoff() {
        for (ignored in refreshHandoff) {
            do {
                if (!observeAcpFailure({}) {
                    val composer = composerModel.state.value
                    val before = composer.handoff
                    val latest = if (before != null && composer.handoffPending) {
                        business.getSubmitReceipt(sessionId, before.commandId)
                    } else business.getLatestHandoff(sessionId)
                    currentCoroutineContext().ensureActive()
                    if (composerModel.state.value.handoff == before) composerModel.updateHandoff(latest)
                }) return
                if (composerModel.state.value.handoffPending) delay(ReconnectDelayMillis)
            } while (composerModel.state.value.handoffPending)
        }
    }

    private suspend fun keepAlive() {
        while (currentCoroutineContext().isActive) {
            if (!observeAcpFailure({}) {
                business.keepSessionAlive(sessionId)
            }) return
            delay(KeepAliveIntervalMillis)
        }
    }

    private suspend fun observe() {
        while (currentCoroutineContext().isActive) {
            if (!observeAcpFailure(::reconnecting) {
                if (model.value.session == null) loadInitialSummary()
                business.streamSession(sessionId).collect { event ->
                    when (event) {
                        is AcpSessionStreamEvent.Snapshot -> {
                            val summary = event.summary
                            check(summary.sessionId == sessionId)
                            if (model.value.streamStatus != AcpStreamStatus.Live) refreshHandoff.trySend(Unit)
                            applyStreamSummary(summary.latestSeq) { summary }
                        }
                        is AcpSessionStreamEvent.StateChanged -> {
                            applyStreamSummary(event.latestSeq) { current ->
                                current.copy(
                                    state = event.state, online = event.online, latestSeq = event.latestSeq,
                                    pendingInputCount = event.pendingInputCount,
                                    pendingInputs = event.pendingInputs,
                                    pendingAsk = event.pendingAsk,
                                    configOptions = event.configOptions ?: current.configOptions,
                                    usage = event.usage ?: current.usage,
                                    title = event.title ?: current.title,
                                )
                            }
                        }
                    }
                    model.update {
                        if (it.streamStatus == AcpStreamStatus.AuthenticationExpired) it
                        else it.copy(streamStatus = AcpStreamStatus.Live, streamError = null)
                    }
                }
                reconnecting("ACP stream disconnected")
            }) return
            delay(ReconnectDelayMillis)
        }
    }

    private suspend fun observeAcpFailure(onFailure: (String) -> Unit, operation: suspend () -> Unit): Boolean {
        if (model.value.streamStatus == AcpStreamStatus.AuthenticationExpired) return false
        try {
            operation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val message = failure.message ?: "ACP request failed"
            if ((failure as? BusinessCallException)?.reportedError?.code == BusinessErrorCode.UNAUTHENTICATED) {
                model.update { it.copy(streamStatus = AcpStreamStatus.AuthenticationExpired, streamError = message) }
                observationOwner.cancel()
                return false
            }
            onFailure(message)
        }
        return true
    }

    private suspend fun loadInitialSummary() {
        val summary = business.getSession(sessionId)
        check(summary.sessionId == sessionId)
        currentCoroutineContext().ensureActive()
        publishSummary(summary)
        updateLiveHistory(summary)
        publishHistoryFence(summary.latestSeq)
        refreshHandoff.trySend(Unit)
        model.update { it.copy(streamStatus = AcpStreamStatus.Connecting, streamError = null) }
    }

    private fun reconnecting(message: String) {
        model.update {
            if (it.streamStatus == AcpStreamStatus.AuthenticationExpired) it
            else it.copy(streamStatus = AcpStreamStatus.Reconnecting, streamError = message)
        }
    }

    private fun applyStreamSummary(latestSeq: Int, change: (AcpSessionSummary) -> AcpSessionSummary) {
        val current = model.value.session ?: return
        if (latestSeq < current.latestSeq) return
        val next = change(current)
        if (next.state != current.state || next.online != current.online) refreshHandoff.trySend(Unit)
        publishSummary(next)
        updateLiveHistory(next)
        publishHistoryFence(latestSeq)
    }

    private fun publishHistoryFence(latest: Int) {
        // State frames carry the committed history fence; queryCommits supplies the rows.
        historyModel.updateLatest(latest)
        indexModel.updateLatest(latest)
    }

    override fun stopSession() {
        runAction(Action.Stop) {
            val session = model.value.session ?: return@runAction
            val running = session.state as? AcpSessionStateValue.Running
            if (session.online &&
                (session.pendingInputCount > 0 || composerModel.state.value.handoffPending ||
                    running != null && running.phase != AcpRunningPhase.Cancelling)
            ) {
                business.stopSession(sessionId)
            }
        }
    }

    override fun setSessionConfig(configId: String, value: String) {
        runAction(Action.Config) {
            val before = model.value.session ?: return@runAction
            if (!before.online || before.state == AcpSessionStateValue.Attaching) return@runAction
            val option = before.configOptions.firstOrNull { it.id == configId } ?: return@runAction
            if (option.currentValue == value || option.options.none { it.value == value }) return@runAction
            val updated = business.setSessionConfig(sessionId, configId, value)
            ensureActive()
            updateSummary {
                if (it.configOptions == before.configOptions) it.copy(configOptions = updated.configOptions) else it
            }
        }
    }

    override fun renameSession(title: String) {
        val name = title.trim()
        if (name.isEmpty()) return
        runAction(Action.Rename) {
            val before = model.value.session ?: return@runAction
            if (before.title == name) return@runAction
            val updated = business.renameSession(sessionId, name)
            ensureActive()
            updateSummary { if (it.title == before.title) it.copy(title = updated.title) else it }
        }
    }

    override fun setArchived(archived: Boolean) {
        runAction(Action.Archive) {
            val before = model.value.session ?: return@runAction
            if (before.archived == archived) return@runAction
            val updated = business.setArchived(sessionId, archived)
            ensureActive()
            updateSummary { if (it.archived == before.archived) it.copy(archived = updated.archived) else it }
        }
    }

    override fun applySessionMetadata(updatedAt: Instant, title: String?, archived: Boolean?) {
        updateSummary {
            it.copy(title = title ?: it.title, archived = archived ?: it.archived, updatedAt = maxOf(it.updatedAt, updatedAt))
        }
    }

    private inline fun updateSummary(change: (AcpSessionSummary) -> AcpSessionSummary) {
        val current = model.value.session ?: return
        publishSummary(change(current))
    }

    private fun publishSummary(incoming: AcpSessionSummary) {
        val summary = if (incoming.pendingAsk?.askId == answeredAskId && answeredAskId != null) {
            incoming.copy(pendingAsk = null)
        } else incoming
        model.update { it.copy(session = summary) }
        askModel.updatePending(summary.pendingAsk)
        composerModel.updateSession(summary)
    }

    private fun updateLiveHistory(summary: AcpSessionSummary) {
        historyModel.updateRunning(summary.state as? AcpSessionStateValue.Running, summary.latestSeq)
    }

    private fun runAction(action: Action, command: suspend CoroutineScope.() -> Unit) {
        if (!active || !actions.add(action)) return
        publishActions(null)
        scope.launch {
            try {
                reportAcpFailure({ error -> publishActions(error) }) { command() }
            } finally {
                actions.remove(action)
                publishActions(model.value.actionError)
            }
        }
    }

    private fun publishActions(error: String?) {
        model.update {
            it.copy(
                actionError = error,
                stopping = Action.Stop in actions,
                configuring = Action.Config in actions,
            )
        }
    }

    private enum class Action { Stop, Config, Rename, Archive }
}
