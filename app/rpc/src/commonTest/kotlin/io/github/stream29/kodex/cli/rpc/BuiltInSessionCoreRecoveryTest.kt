package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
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
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.InvalidSessionHttpReply
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class BuiltInSessionCoreRecoveryTest {
    @OptIn(ExperimentalUuidApi::class)
    @Test fun httpResumeReturnsOnAdmissionWhileTheTurnIsStillIdle() = runTest {
        val http = CoreTransport()
        val binding = http.bind(backgroundScope, 3)
        val resume = async { binding.resume() }
        runCurrent()

        val submitted = http.controlSubmissions.single()
        val command = assertIs<TurnControl.Resume>(submitted.command)
        assertEquals(null, submitted.expectedInvocationId)
        assertEquals(ResumeReason.UserRequested, command.reason)
        assertEquals(binding.storage.cacheNonce.value, command.targetEpoch)
        assertEquals('7', Uuid.parse(command.commandId).toString()[14])
        assertTrue(resume.isCompleted)
        resume.await()
        assertFalse(binding.running.value)
        assertEquals(0, http.count(3, "turn/resume"))
        assertEquals(0, http.count(3, "controls/${command.commandId}/result"))
    }

    @Test fun httpResumeReportsAdmissionAndTransportFailuresWithoutClosingTheAgent() = runTest {
        val http = CoreTransport()
        val binding = http.bind(backgroundScope, 3)
        val failures = mutableListOf<Throwable>()
        val agent = createRpcAgentViewModel(binding, backgroundScope, failures::add)

        val rejections = listOf(
            ControlResult.Rejected(ControlRejection.PreconditionFailed, "Refresh before resuming."),
            ControlResult.Rejected(ControlRejection.StaleEpoch),
        )
        rejections.forEach { rejection ->
            http.onControl = { ControlAdmission.AlreadySettled(rejection) }
            agent.resume()
            runCurrent()
            assertEquals(rejection.detail ?: rejection.reason.name, assertIs<IllegalStateException>(failures.last()).message)
        }
        http.onControl = { ControlAdmission.PayloadConflict }
        agent.resume()
        runCurrent()
        assertEquals("Resume command identity conflict.", assertIs<IllegalStateException>(failures.last()).message)

        http.onControl = { throw BusinessTransportUnavailable() }
        agent.resume()
        runCurrent()
        assertEquals(BusinessCallFailure.Unconfirmed, assertIs<BusinessCallException>(failures.last()).failure)
        assertEquals(4, failures.size)

        for (result in listOf(ControlResult.Applied(binding.storage.cacheNonce.value, 0), ControlResult.Cancelled)) {
            http.onControl = { ControlAdmission.AlreadySettled(result) }
            agent.resume()
            runCurrent()
        }
        http.onControl = { ControlAdmission.Accepted }
        agent.resume()
        runCurrent()
        val retryIds = http.controlSubmissions.map { it.command.commandId }
        assertEquals(7, retryIds.size)
        assertEquals(7, retryIds.toSet().size)
        assertEquals(4, failures.size)
        assertEquals(AgentCoreSyncState.Ready, binding.coreSync.value)
        assertEquals(0, http.count(3, "turn/resume"))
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
        assertEquals(1, http.count(1, "keep-alive"))
        assertEquals(5, http.active(1))
        assertEquals(5, http.active(2))
        val initialEpoch = left.historyReadEpoch?.value

        http.busy = true
        http.disconnect(1)
        http.disconnect(2)
        runCurrent()
        assertEquals(AgentCoreSyncState.Reconnecting, left.coreSync.value)
        assertEquals(0, http.active(1) + http.active(2))
        composer.submit(revision)
        val offlineEdit = composer.update("edited offline", 14)
        assertFailsWith<IllegalStateException> { left.submit(listOf(ContentItem.InputText("do not send"))) }
        assertFailsWith<IllegalStateException> { left.revertHistory(1, 100) }
        assertEquals(0, http.count(1, "messages"))

        advanceTimeBy(80_000)
        runCurrent()
        assertEquals(AgentCoreSyncState.Busy, left.coreSync.value)
        assertEquals(AgentCoreSyncState.Busy, right.coreSync.value)
        assertTrue(http.count(1, "history/cache-nonce") > 5)
        assertTrue(http.count(2, "history/cache-nonce") > 5)
        assertTrue(http.count(1, "history/cache-nonce") < 15)
        assertEquals(1, http.count(1, "keep-alive"))
        assertEquals(1, http.count(2, "keep-alive"))
        assertEquals(0, http.active(1) + http.active(2))

        http.busy = false
        http.nonces[2] = 7 // A smaller nonce is still a completely new history.
        advanceTimeBy(16_000)
        runCurrent()
        assertEquals(AgentCoreSyncState.Ready, left.coreSync.value)
        assertEquals(AgentCoreSyncState.Ready, right.coreSync.value)
        assertNotSame(initialEpoch, left.historyReadEpoch?.value)
        assertEquals(100L, left.storage.cacheNonce.value)
        assertEquals(7L, right.storage.cacheNonce.value)
        assertEquals("Settings for nonce 7", right.settings.value.name)
        assertEquals("edited offline", composer.state.value.text)
        assertEquals(0, http.count(1, "messages"))
        composer.submit(offlineEdit)
        assertEquals(1, http.count(1, "messages"))
        // Valid first frames resynchronize the view, but silence cannot reset capped backoff.
        advanceTimeBy(15_000)
        http.disconnect(1)
        runCurrent()
        val probesBeforeDelay = http.count(1, "history/cache-nonce")
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(probesBeforeDelay, http.count(1, "history/cache-nonce"))
        leftOwner.cancelAndJoin()
        rightOwner.cancelAndJoin()
        val requestsAtClose = http.seen.size
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(requestsAtClose, http.seen.size)
        assertEquals(0, http.active(1) + http.active(2))
    }

    @Test fun lateHistoryReplyCannotCrossRoundsEvenWithEqualNonce() = runTest {
        val http = CoreTransport()
        val owner = Job(backgroundScope.coroutineContext[Job])
        val page = http.bind(CoroutineScope(backgroundScope.coroutineContext + owner), 1)
        runCurrent()
        val oldHistory = CompletableDeferred<Unit>()
        http.historyReply = oldHistory
        val staleRead = async {
            assertFailsWith<CacheNonceMismatch> { page.storage.countCommitsIn(0..0, AgentCommitType.IndexTypes) }
        }
        runCurrent()
        assertEquals(1, http.count(1, "history/count"))
        http.disconnect(1)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(AgentCoreSyncState.Ready, page.coreSync.value)
        assertEquals(100L, page.storage.cacheNonce.value)
        oldHistory.complete(Unit)
        staleRead.await()
        owner.cancelAndJoin()
    }

    @Test fun renewalLossUsesReadOnlyProbeAndConfirmedInactivityAdmitsOneExplicitActivation() = runTest {
        val http = CoreTransport()
        val owner = Job(backgroundScope.coroutineContext[Job])
        val page = http.bind(CoroutineScope(backgroundScope.coroutineContext + owner), 1)
        runCurrent()
        http.loseNextActivation = true
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(AgentCoreSyncState.Reconnecting, page.coreSync.value)
        val afterLoss = http.seen.size
        http.rejectNextSettingsRead = true
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(AgentCoreSyncState.Ready, page.coreSync.value)
        assertTrue(http.seen.drop(afterLoss).first().target.endsWith("/history/cache-nonce"))
        assertEquals(2, http.count(1, "keep-alive"))
        assertTrue(http.count(1, "history/cache-nonce") >= 3) // Failed A10 started another round.

        http.inactive += 1
        http.loseNextActivation = true
        http.disconnect(1)
        runCurrent()
        val beforeRead = http.seen.size
        advanceTimeBy(8_000)
        runCurrent()
        assertEquals(AgentCoreSyncState.Ready, page.coreSync.value)
        assertEquals(3, http.count(1, "keep-alive"))
        assertEquals(
            listOf("history/cache-nonce", "keep-alive", "history/cache-nonce"),
            http.seen.drop(beforeRead).take(3).map { it.target.substringAfter("/agents/1/") },
        )
        val renewals = http.seen.filter { it.target.endsWith("/keep-alive") }
        assertTrue(renewals.all { it.nonReplayable })
        assertEquals(renewals.size, renewals.distinctBy { it.commandNonce }.size)
        owner.cancelAndJoin()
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
            if (malformed) assertIs<InvalidSessionHttpReply>(terminal.await())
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
    private val client = businessHttpClient(this)
    private val runtime = httpAgentBusiness(client, httpAgentPreview(client))
    private val global = httpGlobalBusiness(client, httpOAuthAttemptBusiness(client))
    val seen = mutableListOf<BusinessHttpRequest>()
    val nonces = mutableMapOf<Int, Long>()
    val inactive = mutableSetOf<Int>()
    var busy = false
    var malformed = false
    var denial: BusinessErrorCode? = null
    var loseNextActivation = false
    var rejectNextSettingsRead = false
    var historyReply: CompletableDeferred<Unit>? = null
    var onControl: () -> ControlAdmission = { ControlAdmission.Accepted }
    val controlSubmissions = mutableListOf<BusinessRequests.ControlSubmission>()
    private val streams = mutableMapOf<String, CompletableDeferred<Unit>>()

    suspend fun bind(scope: CoroutineScope, id: Int, onInvalid: (Throwable) -> Unit = { throw it }): RpcSessionBinding =
        RpcSessionBinding.createFromHttp(global, runtime, scope, AgentId(id), {}, onInvalid)

    fun count(id: Int, path: String) = seen.count { it.target == "/api/agents/$id/$path" }
    fun active(id: Int) = streams.keys.count { it.startsWith("/api/agents/$id/") }
    fun disconnect(id: Int) {
        streams.getValue("/api/agents/$id/state/changes").complete(Unit)
    }

    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
        seen += request
        val id = request.target.substringAfter("/agents/", "").substringBefore('/').toIntOrNull()
        val nonce = nonces[id] ?: 100L
        fun raw(text: String, type: String, status: Int = 200, waitAtEnd: suspend () -> Unit = {}, close: () -> Unit = {}) =
            Reply(request, status, type, text, waitAtEnd, close)
        fun <T> value(route: BusinessHttpRoute<*, *, T>, value: T) =
            raw(route.encodeValue(value), BusinessJsonContentType)
        fun error(code: BusinessErrorCode) = raw(
            BusinessJson.encode(BusinessError.serializer(), BusinessError(code, request.requestId, BusinessEffect.NotApplied)),
            BusinessJsonContentType, code.status,
        )
        fun <T> stream(route: BusinessHttpRoute<*, *, T>, value: T): BusinessHttpReply {
            if (id != null && busy) return error(BusinessErrorCode.BUSY)
            if (id != null) denial?.let { return error(it) }
            val end = CompletableDeferred<Unit>()
            check(streams.put(request.target, end) == null) { "Overlapping observation: ${request.target}" }
            val frame = if (id != null && malformed) "event: invalid\ndata: null\n\n"
                else BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, value)
            return raw(frame, BusinessSseContentType, waitAtEnd = { end.await() }, close = { streams.remove(request.target) })
        }
        return when (request.target.substringAfter("/agents/$id/")) {
            "keep-alive" -> {
                inactive.remove(checkNotNull(id))
                if (loseNextActivation) {
                    loseNextActivation = false
                    throw BusinessTransportUnavailable()
                }
                raw("", BusinessJsonContentType, 204)
            }
            "history/cache-nonce" -> if (checkNotNull(id) in inactive) error(BusinessErrorCode.AGENT_NOT_ACTIVE) else value(A.getCacheNonce, nonce)
            "history/cache-nonce/changes" -> stream(A.getCacheNonceFlow, nonce)
            "history/latest-index" -> value(A.getLatestIndex, 0)
            "history/latest-index/changes" -> stream(A.getLatestIndexFlow, 0)
            "state" -> value(A.getState, AgentStateSnapshot.AssistantMessage)
            "state/changes" -> stream(A.getStateFlow, AgentStateSnapshot.AssistantMessage)
            "turn/running" -> value(A.getRunningTurn, false)
            "turn/running/changes" -> stream(A.getRunningTurnFlow, false)
            "controls/changes" -> stream(A.observeControls, ControlQueueSnapshot(emptyList()))
            "controls" -> {
                controlSubmissions += BusinessJson.decode(BusinessRequests.ControlSubmission.serializer(), checkNotNull(request.body))
                value(A.submitControl, onControl())
            }
            "history/last" -> {
                val body = BusinessJson.decode(BusinessRequests.HistoryPage.serializer(), checkNotNull(request.body))
                if (AgentCommitType.SettingsSnapshot !in body.types) return value(A.getLastCommitsIn, emptyList())
                if (rejectNextSettingsRead) {
                    rejectNextSettingsRead = false
                    throw BusinessTransportUnavailable()
                }
                val settings = KodexAgentSettings(
                    cwd = AgentCwd("local", "/fixture"),
                    name = "Settings for nonce $nonce",
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("fixture"))),
                )
                value(A.getLastCommitsIn, listOf(IndexedAgentCommit(0, settings, Instant.DISTANT_PAST)))
            }
            "history/count" -> {
                historyReply?.await()
                value(A.countCommitsIn, 1)
            }
            "workspace" -> value(A.getWorkspace, AgentCwd("local", "/fixture"))
            "messages" -> raw("", BusinessJsonContentType, 204)
            "/api/environments/terminals/list" -> value(G.listEnvironmentTerminals, emptyList())
            // The auxiliary terminal projection is intentionally not part of this test's stream accounting.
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
    private val waitAtEnd: suspend () -> Unit,
    private val onClose: () -> Unit,
) : BusinessHttpReply {
    override val requestId = request.requestId
    private val bytes = text.encodeToByteArray()
    private var at = 0

    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
        if (at == bytes.size) {
            waitAtEnd()
            return -1
        }
        val count = minOf(bytes.size - at, length)
        bytes.copyInto(destination, offset, at, at + count)
        at += count
        return count
    }

    override fun close() = onClose()
}
