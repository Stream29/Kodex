package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class BuiltInSessionCoreRecoveryTest {
    @Test fun cancellingTurnBlocksComposerUntilIdleWithoutDiscardingTheDraft() = runTest {
        val active = TurnState.Active(TurnLeaseId("composer-lease"), TurnClock(1), TurnPhase.Running)
        val cancelling = active.copy(phase = TurnPhase.Cancelling)
        val http = CoreTransport().apply { initialTurn = active }
        val binding = http.bind(backgroundScope, 1)
        val sendBlocked = MutableStateFlow(false)
        val composer = createRpcComposerViewModel(binding, backgroundScope, sendBlocked) { _, failure ->
            error(failure.message)
        }
        try {
            val revision = composer.update("retained steer", 5)
            runCurrent()
            assertEquals(active, binding.turnState.value)
            assertTrue(composer.state.value.submitEnabled)

            http.publishTurn(1, cancelling)
            runCurrent()
            assertEquals(cancelling, binding.turnState.value)
            assertEquals(AgentCoreSyncState.Ready, binding.coreSync.value)
            assertFalse(composer.state.value.submitEnabled)
            composer.submit(revision)
            assertEquals(0, http.count(1, "messages"))

            val openedWhileCancelling = createRpcComposerViewModel(binding, backgroundScope) { _, failure ->
                error(failure.message)
            }
            try {
                assertFalse(openedWhileCancelling.state.value.submitEnabled)
            } finally {
                openedWhileCancelling.close()
            }

            http.publishTurn(1, TurnState.NotActive)
            runCurrent()
            assertEquals(TurnState.NotActive, binding.turnState.value)
            assertTrue(composer.state.value.submitEnabled)
            sendBlocked.value = true
            runCurrent()
            assertFalse(composer.state.value.submitEnabled)
            sendBlocked.value = false
            runCurrent()
            val restored = composer.state.value
            assertTrue(restored.submitEnabled)
            assertEquals("retained steer", restored.text)
            assertEquals(5, restored.cursorOffset)
            assertEquals(revision, restored.revision)
            assertEquals(0, http.count(1, "messages"))
            composer.submit(revision)
            assertEquals(1, http.count(1, "messages"))
            assertEquals("", composer.state.value.text)
        } finally {
            composer.close()
        }
    }

    @Test fun proxyFailuresOnCoreStreamsAndDerivedReadsRecoverWithoutInvalidation() = runTest {
        for (path in listOf("history/head/changes", "turn/state/changes", "controls/changes", "history/state", "history/last")) {
            val http = CoreTransport()
            val owner = Job(backgroundScope.coroutineContext[Job])
            val page = http.bind(CoroutineScope(backgroundScope.coroutineContext + owner), 1)
            val composer = createRpcComposerViewModel(page, CoroutineScope(backgroundScope.coroutineContext + owner)) { _, failure ->
                error(failure.message)
            }
            composer.update("keep this draft", 15)
            http.proxyPath = path
            if (path == "history/state" || path == "history/last") http.nonces[1] = 101L
            http.disconnect(1, if (path.endsWith("/changes")) path else "history/head/changes")
            advanceTimeBy(45_000)
            runCurrent()
            assertEquals(AgentCoreSyncState.Reconnecting, page.coreSync.value, "path=$path")
            assertEquals(0L, page.recoveryEpoch.value)
            http.proxyPath = null
            advanceTimeBy(45_000)
            runCurrent()
            assertEquals(AgentCoreSyncState.Ready, page.coreSync.value, "path=$path")
            assertEquals(1L, page.recoveryEpoch.value, "path=$path")
            assertEquals(3, http.active(1), "path=$path")
            assertEquals("keep this draft", composer.state.value.text)
            owner.cancelAndJoin()
        }
    }

    @Test fun httpResumeReportsTurnErrorAndTransportFailuresWithoutClosingTheAgent() = runTest {
        val http = CoreTransport()
        val binding = http.bind(backgroundScope, 3)
        val failures = mutableListOf<Throwable>()
        val agent = createRpcAgentViewModel(binding, backgroundScope, failures::add)

        http.onResume = { req ->
            http.liveErrors.tryEmit(AgentTurnError(AgentId(3), TurnError(req.commandId, "resume", "PRECONDITION_FAILED", "Refresh before resuming.")))
            TurnControlAccepted(req.commandId)
        }
        agent.resume()
        runCurrent()
        val rejected = assertIs<AgentTimelineControlRejected>(failures.last())
        assertEquals("Refresh before resuming.", rejected.error.message)

        http.onResume = { throw BusinessTransportUnavailable() }
        agent.resume()
        runCurrent()
        assertEquals(BusinessCallFailure.Unconfirmed, assertIs<BusinessCallException>(failures.last()).failure)
        assertEquals(2, failures.size)
        assertEquals(AgentCoreSyncState.Ready, binding.coreSync.value)
    }

    @Test fun busyTabsRecoverPastOldLimitWithoutReplayingDraft() = runTest {
        val http = CoreTransport()
        val leftOwner = Job(backgroundScope.coroutineContext[Job])
        val rightOwner = Job(backgroundScope.coroutineContext[Job])
        val leftScope = CoroutineScope(backgroundScope.coroutineContext + leftOwner)
        val left = http.bind(leftScope, 1)
        val right = http.bind(CoroutineScope(backgroundScope.coroutineContext + rightOwner), 2)
        val composer = createRpcComposerViewModel(left, leftScope) { _, failure -> error(failure.message) }
        val revision = composer.update("retained draft", 14)
        runCurrent()
        assertEquals(3, http.active(1))
        assertEquals(3, http.active(2))

        http.busy = true
        http.disconnect(1)
        http.disconnect(2)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(AgentCoreSyncState.Busy, left.coreSync.value)
        assertEquals(0, http.active(1) + http.active(2))
        composer.submit(revision)
        val offlineEdit = composer.update("edited offline", 14)
        assertFailsWith<IllegalStateException> { left.submit(listOf(ContentItem.InputText("do not send"))) }
        assertFailsWith<IllegalStateException> { left.timelineControls.revert(1, RevertClock(100)) }
        assertEquals(0, http.count(1, "messages"))

        advanceTimeBy(80_000)
        runCurrent()
        assertEquals(AgentCoreSyncState.Busy, left.coreSync.value)
        assertEquals(AgentCoreSyncState.Busy, right.coreSync.value)
        assertEquals(0, http.active(1) + http.active(2))

        http.busy = false
        http.nonces[2] = 7 // A smaller revert clock is still a completely new history.
        advanceTimeBy(40_000)
        runCurrent()
        assertEquals(AgentCoreSyncState.Ready, left.coreSync.value)
        assertEquals(AgentCoreSyncState.Ready, right.coreSync.value)
        assertEquals(RevertClock(100L), left.head.value.revertClock)
        assertEquals(RevertClock(7L), right.head.value.revertClock)
        assertEquals("Settings for nonce 7", right.settings.value.name)
        assertEquals("edited offline", composer.state.value.text)
        assertEquals(0, http.count(1, "messages"))
        composer.submit(offlineEdit)
        runCurrent()
        assertEquals(1, http.count(1, "messages"))

        leftOwner.cancelAndJoin()
        rightOwner.cancelAndJoin()
        val requestsAtClose = http.seen.size
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(requestsAtClose, http.seen.size)
        assertEquals(0, http.active(1) + http.active(2))
    }

    @Test fun malformedSnapshotAndConfirmedDenialStopInsteadOfRetrying() = runTest {
        for (malformed in listOf(true, false)) {
            val http = CoreTransport()
            val owner = Job(backgroundScope.coroutineContext[Job])
            val terminal = CompletableDeferred<Throwable>()
            val page = http.bind(CoroutineScope(backgroundScope.coroutineContext + owner), 1) { terminal.complete(it) }
            runCurrent()
            http.denial = if (malformed) null else BusinessErrorCode.FORBIDDEN
            http.malformed = malformed
            http.disconnect(1)
            advanceTimeBy(2_000)
            runCurrent()
            assertTrue(terminal.isCompleted)
            assertEquals(AgentCoreSyncState.Reconnecting, page.coreSync.value)
            val count = http.seen.size
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(count, http.seen.size)
            owner.cancelAndJoin()
        }
    }

    @Test fun jitterPersistsAfterCeilingAndResetStartsFromBase() {
        var jitter = 0.8
        val backoff = SessionRecoveryBackoff { jitter }
        assertEquals(400.milliseconds, backoff.next())
        repeat(16) { backoff.next() }
        assertEquals(10_000.milliseconds, backoff.next())
        jitter = 1.19
        assertEquals(14_875.milliseconds, backoff.next())
        backoff.reset()
        assertEquals(595.milliseconds, backoff.next())
    }
}

private class CoreTransport : BusinessHttpTransport {
    private val client = businessHttpClient("9.8.7", this)
    private val runtime = httpAgentBusiness(client, httpAgentPreview(client))
    private val global = httpGlobalBusiness(client, httpOAuthAttemptBusiness(client))
    val seen = mutableListOf<BusinessHttpRequest>()
    val nonces = mutableMapOf<Int, Long>()
    var busy = false
    var malformed = false
    var denial: BusinessErrorCode? = null
    var proxyPath: String? = null
    val liveErrors = MutableSharedFlow<AgentTurnError>(extraBufferCapacity = 16)
    var onResume: (TurnControlRequests.AtEpoch) -> TurnControlAccepted = { TurnControlAccepted(it.commandId) }
    var initialTurn: TurnState = TurnState.NotActive
    private val streams = mutableMapOf<String, Channel<String>>()

    suspend fun bind(scope: CoroutineScope, id: Int, onInvalid: (Throwable) -> Unit = { throw it }): RpcSessionBinding =
        RpcSessionBinding.createFromHttp(
            global = global,
            runtime = runtime,
            client = client,
            liveErrors = liveErrors,
            scope = scope,
            agentId = AgentId(id),
            invalidate = onInvalid,
        )

    fun count(id: Int, path: String) = seen.count { it.target == "/api/agents/$id/$path" }
    fun active(id: Int) = streams.keys.count { it.startsWith("/api/agents/$id/") }
    fun disconnect(id: Int, path: String = "history/head/changes") {
        streams.getValue("/api/agents/$id/$path").close()
    }

    fun publishTurn(id: Int, state: TurnState) {
        val frame = BusinessSse.frame(BusinessSseEvent.Snapshot, S.turnState.responseSerializer, state)
        check(streams.getValue("/api/agents/$id/turn/state/changes").trySend(frame).isSuccess)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
        seen += request
        val path = request.target.substringBefore('?')
        val id = path.substringAfter("/agents/", "").substringBefore('/').toIntOrNull()
        val nonce = nonces[id] ?: 100L
        fun raw(text: String, type: String, status: Int = 200, nextFrame: suspend () -> String? = { null }, close: () -> Unit = {}) =
            Reply(request, status, type, text, nextFrame, close)
        fun <T> value(route: BusinessHttpRoute<*, *, T>, value: T) =
            raw(route.encodeValue(value), BusinessJsonContentType)
        fun error(code: BusinessErrorCode) = raw(
            BusinessJson.encode(BusinessError.serializer(), BusinessError(code, request.requestId, BusinessEffect.NotApplied)),
            BusinessJsonContentType, code.status,
        )
        fun <T> stream(route: BusinessHttpRoute<*, *, T>, value: T): BusinessHttpReply {
            if (id != null && busy) return error(BusinessErrorCode.BUSY)
            if (id != null) denial?.let { return error(it) }
            val frames = Channel<String>(Channel.UNLIMITED)
            check(streams.put(path, frames) == null) { "Overlapping observation: $path" }
            val frame = if (id != null && malformed) "event: invalid\ndata: null\n\n"
                else BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, value)
            return raw(frame, BusinessSseContentType, nextFrame = {
                // A derived read may still be retrying after these streams have opened.
                select {
                    frames.onReceiveCatching { it.getOrNull() }
                    onTimeout(BusinessSseKeepaliveInterval) { BusinessSseKeepalive }
                }
            }, close = {
                streams.remove(path)
                frames.cancel()
            })
        }
        val operation = path.substringAfter("/agents/$id/")
        if (operation == proxyPath) return raw("Gateway temporarily unavailable", "text/html", 503)
        return when (operation) {
            "history/head/changes" -> stream(S.headChanges, TimelineHead(RevertClock(nonce), 0))
            "turn/state/changes" -> stream(S.turnState, initialTurn)
            "controls/changes" -> stream(S.controlsSnapshot, ControlsSnapshot(0L, emptyList()))
            "history/state" -> value(S.stateAt, AgentStateSnapshot.AssistantFinal)
            "turn/resume" -> {
                val req = BusinessJson.decode(TurnControlRequests.AtEpoch.serializer(), checkNotNull(request.body))
                raw(BusinessJson.encode(TurnControlAccepted.serializer(), onResume(req)), BusinessJsonContentType, 202)
            }
            "messages" -> {
                val req = BusinessJson.decode(TurnControlRequests.Submit.serializer(), checkNotNull(request.body))
                raw(BusinessJson.encode(TurnControlAccepted.serializer(), TurnControlAccepted(req.commandId)), BusinessJsonContentType, 202)
            }
            "history/last" -> {
                val body = BusinessJson.decode(BusinessRequests.HistoryPage.serializer(), checkNotNull(request.body))
                if (AgentCommitType.SettingsSnapshot !in body.types) return value(A.getLastCommitsIn, emptyList())
                val settings = KodexAgentSettings(
                    cwd = AgentCwd("local", "/fixture"),
                    name = "Settings for nonce $nonce",
                    runner = AgentRunnerSettings.Responses(
                        AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("fixture")),
                    ),
                )
                value(A.getLastCommitsIn, listOf(IndexedAgentCommit(0, settings, Instant.DISTANT_PAST)))
            }
            "workspace" -> value(A.getWorkspace, AgentCwd("local", "/fixture"))
            "session-name" -> value(A.getSessionName, BusinessRequests.SessionName(null))
            "/api/environments/terminals/list/changes" -> error(BusinessErrorCode.BUSY)
            else -> error("Unexpected fixture path: ${request.target}")
        }
    }
}

private class Reply(
    request: BusinessHttpRequest,
    override val status: Int,
    override val contentType: String,
    text: String,
    private val nextFrame: suspend () -> String?,
    private val onClose: () -> Unit,
) : BusinessHttpReply {
    override val requestId = request.requestId
    private var bytes = text.encodeToByteArray()
    private var at = 0

    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
        if (at == bytes.size) {
            bytes = nextFrame()?.encodeToByteArray() ?: return -1
            at = 0
        }
        val count = minOf(bytes.size - at, length)
        bytes.copyInto(destination, offset, at, at + count)
        at += count
        return count
    }

    override fun close() {
        onClose()
    }
}
