package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpRecord
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Instant

public actual fun createAcpSessionTabViewModel(
    scope: CoroutineScope,
    business: AcpBusiness,
    sessionId: AcpSessionId,
): AcpSessionTabViewModel = AcpSessionTabViewModelImpl(scope, business, sessionId)

private const val HistoryLimit = 100
private const val ReconnectDelayMillis = 1_000L
private const val KeepAliveIntervalMillis = 20_000L

private class AcpSessionTabViewModelImpl(
    scope: CoroutineScope,
    private val business: AcpBusiness,
    override val sessionId: AcpSessionId,
) : AcpViewModelOwner(scope), AcpSessionTabViewModel {
    private val model = MutableStateFlow(AcpSessionTabState())
    private var records = emptyList<AcpRecord>()
    // Only consumed log records advance this cursor, never a summary's high-water mark.
    private var cursor = -1
    private var stateSeq = -1
    private var lifecycleRevision = 0L
    private var messageFollow: Job? = null
    private var thoughtFollow: Job? = null
    private val actions = mutableSetOf<Action>()
    override val state = model.asStateFlow()

    init {
        this.scope.launch { observe() }
        this.scope.launch { keepAlive() }
    }

    private suspend fun keepAlive() {
        while (currentCoroutineContext().isActive) {
            reportAcpFailure({}) {
                business.keepSessionAlive(sessionId)
            }
            delay(KeepAliveIntervalMillis)
        }
    }

    private suspend fun observe() {
        while (currentCoroutineContext().isActive) {
            reportAcpFailure(::reconnecting) {
                if (model.value.session == null) loadInitialWindow()
                business.streamSession(sessionId, afterSeq = cursor).collect { event ->
                    when (event) {
                        is AcpSessionStreamEvent.Snapshot -> {
                            val summary = event.summary
                            check(summary.sessionId == sessionId)
                            applyStreamSummary(summary.latestSeq) { summary }
                            catchUp(summary.latestSeq)
                        }
                        is AcpSessionStreamEvent.StateChanged -> {
                            applyStreamSummary(event.latestSeq) { current ->
                                current.copy(
                                    state = event.state, online = event.online, latestSeq = event.latestSeq,
                                    pendingInputCount = event.pendingInputCount,
                                    configOptions = event.configOptions ?: current.configOptions,
                                    usage = event.usage ?: current.usage,
                                    title = event.title ?: current.title,
                                )
                            }
                            catchUp(event.latestSeq)
                        }
                        is AcpSessionStreamEvent.RecordAppended -> {
                            val record = event.record
                            if (record.seq > cursor && record.seq - 1 > cursor) catchUp(record.seq - 1)
                            append(listOf(record))
                        }
                    }
                    model.update { it.copy(streamStatus = AcpStreamStatus.Live, streamError = null) }
                }
                reconnecting("ACP stream disconnected")
            }
            delay(ReconnectDelayMillis)
        }
    }

    private suspend fun loadInitialWindow() {
        val summary = business.getSession(sessionId)
        check(summary.sessionId == sessionId)
        // Without a cursor readEvents returns the oldest page. Start at the tail known at getSession.
        val page = business.readEvents(
            sessionId, afterSeq = (summary.latestSeq - HistoryLimit).takeIf { it >= 0 },
            limit = HistoryLimit, view = AcpReadView.Full,
        )
        check(page.sessionId == sessionId)
        currentCoroutineContext().ensureActive()
        records = page.records.sortedBy { it.seq }
        cursor = records.lastOrNull()?.seq ?: -1
        stateSeq = summary.latestSeq
        publishSummary(summary.copy(latestSeq = maxOf(summary.latestSeq, cursor))) {
            it.copy(
                timeline = projectAcpTimeline(records),
                streamStatus = AcpStreamStatus.Connecting,
                streamError = null,
            )
        }
    }

    private fun reconnecting(message: String) {
        model.update { it.copy(streamStatus = AcpStreamStatus.Reconnecting, streamError = message) }
    }

    private fun applyStreamSummary(latestSeq: Int, change: (AcpSessionSummary) -> AcpSessionSummary) {
        if (latestSeq < stateSeq) return
        stateSeq = latestSeq
        updateSummary { current ->
            val next = change(current)
            if (next.state != current.state || next.online != current.online) lifecycleRevision++
            next.copy(latestSeq = maxOf(current.latestSeq, latestSeq))
        }
    }

    private suspend fun catchUp(throughSeq: Int) {
        while (cursor < throughSeq) {
            val page = business.readEvents(sessionId, afterSeq = cursor, limit = HistoryLimit, view = AcpReadView.Full)
            check(page.sessionId == sessionId)
            currentCoroutineContext().ensureActive()
            val previous = cursor
            append(page.records.sortedBy { it.seq })
            check(cursor > previous) { "Missing ACP events after sequence $cursor" }
        }
    }

    private fun append(incoming: List<AcpRecord>) {
        val newRecords = incoming.filter { it.seq > cursor }
        if (newRecords.isEmpty()) return
        var previous = cursor
        for (record in newRecords) {
            check(record.seq - 1 == previous) { "Missing ACP events after sequence $previous" }
            previous = record.seq
        }
        cursor = previous
        records = (records + newRecords).takeLast(HistoryLimit)
        // Records don't carry live keys. A summary change clears retired text atomically;
        // appending history must not clear text already streaming under a replacement key.
        model.update {
            it.copy(
                session = it.session?.let { summary -> summary.copy(latestSeq = maxOf(summary.latestSeq, cursor)) },
                timeline = projectAcpTimeline(records),
            )
        }
    }

    override fun setDraftText(text: String) = editDraft { it.copy(text = text) }
    override fun setDraftImages(images: List<AcpPromptPart.Image>) = editDraft { it.copy(images = images.toList()) }

    private fun editDraft(change: (AcpComposerDraft) -> AcpComposerDraft) {
        if (!active) return
        model.update { state ->
            val draft = change(state.draft)
            if (draft == state.draft) state else state.copy(draft = draft.copy(revision = state.draft.revision + 1))
        }
    }

    override fun submitPrompt(expectedRevision: Long, expectedQuestion: AcpSessionStateValue.AwaitingAnswer?) {
        val draft = model.value.draft
        if (draft.revision != expectedRevision) return
        val parts = buildList {
            if (draft.text.isNotBlank()) add(AcpPromptPart.Text(draft.text))
            addAll(draft.images)
        }
        if (parts.isEmpty()) return
        runAction(Action.Submit) {
            val before = model.value.session ?: return@runAction
            if (!before.online || before.state as? AcpSessionStateValue.AwaitingAnswer != expectedQuestion) return@runAction
            val revision = lifecycleRevision
            val receipt = business.submitPrompt(sessionId, parts)
            ensureActive()
            if (revision == lifecycleRevision) updateSummary { it.copy(state = receipt.state) }
            editDraft { if (it.revision == expectedRevision) AcpComposerDraft(revision = it.revision) else it }
        }
    }

    override fun stopSession() {
        runAction(Action.Stop) {
            val session = model.value.session ?: return@runAction
            val running = session.state as? AcpSessionStateValue.Running
            if (session.online &&
                (session.pendingInputCount > 0 || running != null && running.phase != AcpRunningPhase.Cancelling)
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

    private fun publishSummary(
        summary: AcpSessionSummary,
        update: (AcpSessionTabState) -> AcpSessionTabState = { it },
    ) {
        val previous = model.value.session?.state as? AcpSessionStateValue.Running
        val running = summary.state as? AcpSessionStateValue.Running
        val messageKey = running?.activeTextKey
        val thoughtKey = running?.activeThoughtKey
        val messageChanged = messageKey != previous?.activeTextKey
        val thoughtChanged = thoughtKey != previous?.activeThoughtKey
        model.update {
            update(it).copy(
                session = summary,
                liveMessageText = if (messageChanged) "" else it.liveMessageText,
                liveThoughtText = if (thoughtChanged) "" else it.liveThoughtText,
            )
        }
        if (messageChanged) {
            messageFollow?.cancel()
            messageFollow = messageKey?.let { key ->
                followText(key) { state, chunk -> state.copy(liveMessageText = state.liveMessageText + chunk) }
            }
        }
        if (thoughtChanged) {
            thoughtFollow?.cancel()
            thoughtFollow = thoughtKey?.let { key ->
                followText(key) { state, chunk -> state.copy(liveThoughtText = state.liveThoughtText + chunk) }
            }
        }
    }

    private fun followText(key: String, appendChunk: (AcpSessionTabState, String) -> AcpSessionTabState): Job =
        scope.launch {
            // History still catches up if following is unsupported or the text stream ends early.
            reportAcpFailure({}) {
                business.followText(key).collect { chunk ->
                    ensureActive()
                    model.update { appendChunk(it, chunk) }
                }
            }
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
                submitting = Action.Submit in actions,
                stopping = Action.Stop in actions,
                configuring = Action.Config in actions,
            )
        }
    }

    private enum class Action { Submit, Stop, Config, Rename, Archive }
}
