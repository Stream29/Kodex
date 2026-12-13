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
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class RpcSessionResumeTest {
    @Test fun resumeSkipsDuplicateClicksWhileQueuedOrRunning() = runTest {
        val http = ResumeHttpClient()
        val id = AgentId(41)
        val oauth = httpOAuthAttemptBusiness(http)
        val global = httpGlobalBusiness(http, oauth)
        val runtime = httpAgentBusiness(http, httpAgentPreview(http))
        val binding = RpcSessionBinding.createFromHttp(
            global = global,
            runtime = runtime,
            client = http,
            turnErrors = http.turnErrors,
            scope = backgroundScope,
            agentId = id,
            invalidate = { throw it },
        )
        val agent = createRpcAgentViewModel(binding, backgroundScope, reportUnhandledError = { throw it })

        agent.resume()
        runCurrent()
        val first = http.resumes.single()
        assertEquals(RevertClock(301L), first.targetEpoch)
        assertFalse(binding.running.value)

        // The click guard must skip duplicate clicks while a Resume command is already queued.
        http.controls.value = ControlsSnapshot(
            version = 1L,
            commands = listOf(TurnControl.Resume(first.commandId, RevertClock(301L), reason = ResumeReason.UserRequested)),
        )
        runCurrent()
        assertEquals(http.controls.value, binding.controls.value)
        repeat(2) { agent.resume() }
        runCurrent()
        assertEquals(1, http.resumes.size)

        // And skip clicks while a turn is active.
        http.turnState.value = TurnState.Active(TurnLeaseId("lease-1"), TurnClock(1L), TurnPhase.Running)
        http.controls.value = ControlsSnapshot(version = 2L, commands = emptyList())
        http.head.value = TimelineHead(RevertClock(301L), 1)
        runCurrent()
        assertTrue(binding.running.value)
        assertTrue(binding.controls.value.commands.isEmpty())
        repeat(2) { agent.resume() }
        runCurrent()
        assertEquals(1, http.resumes.size)

        // Once idle again with no queued resume, clicking resume admits a new command.
        http.turnState.value = TurnState.NotActive
        runCurrent()
        agent.resume()
        runCurrent()
        assertEquals(2, http.resumes.size)
        assertEquals(RevertClock(301L), http.resumes[1].targetEpoch)
    }

    @Test fun forceCompactFollowsErrorPredecessorEligibility() = runTest {
        val http = ResumeHttpClient()
        val id = AgentId(42)
        val oauth = httpOAuthAttemptBusiness(http)
        val global = httpGlobalBusiness(http, oauth)
        val runtime = httpAgentBusiness(http, httpAgentPreview(http))
        val binding = RpcSessionBinding.createFromHttp(
            global = global,
            runtime = runtime,
            client = http,
            turnErrors = http.turnErrors,
            scope = backgroundScope,
            agentId = id,
            invalidate = { throw it },
        )
        val agent = createRpcAgentViewModel(binding, backgroundScope, reportUnhandledError = { throw it })
        suspend fun advanceState(next: AgentStateSnapshot) {
            http.stateSnapshot = next
            http.head.value = TimelineHead(http.head.value.revertClock, http.head.value.headIndex + 1)
            runCurrent()
            agent.state.first { it == next }
            runCurrent()
        }

        // Empty and non-compactable Error snapshots must not dispatch compact.
        agent.forceCompact()
        runCurrent()
        assertEquals(0, http.compacts.size)

        advanceState(AgentStateSnapshot.Error(canResume = false, canCompact = false))
        agent.forceCompact()
        runCurrent()
        assertEquals(0, http.compacts.size)

        advanceState(AgentStateSnapshot.Error(canResume = true, canCompact = false))
        agent.forceCompact()
        runCurrent()
        assertEquals(0, http.compacts.size)

        // AssistantFinal + Error -> canCompact = true -> dispatches compact.
        advanceState(AgentStateSnapshot.Error(canResume = false, canCompact = true))
        agent.forceCompact()
        runCurrent()
        assertEquals(1, http.compacts.size)
        http.controls.value = ControlsSnapshot(http.controls.value.version + 2, emptyList())
        advanceState(AgentStateSnapshot.Error(canResume = true, canCompact = true))
        agent.timelineCommandInProgress.first { !it }
        assertFalse(agent.timelineCommandInProgress.value)

        // Compacted + Error -> canCompact = true -> dispatches compact.
        agent.forceCompact()
        runCurrent()
        assertEquals(2, http.compacts.size)
        http.controls.value = ControlsSnapshot(http.controls.value.version + 2, emptyList())
        advanceState(AgentStateSnapshot.Compacted)
        agent.timelineCommandInProgress.first { !it }
        assertFalse(agent.timelineCommandInProgress.value)

        // Plain Compacted does not dispatch compact.
        agent.forceCompact()
        runCurrent()
        assertEquals(2, http.compacts.size)
    }
}

private class ResumeHttpClient : BusinessHttpClient {
    val head = MutableStateFlow(TimelineHead(RevertClock(301L), 0))
    val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
    val controls = MutableStateFlow(ControlsSnapshot(0L, emptyList()))
    val errors = Channel<TurnError>()
    var stateSnapshot: AgentStateSnapshot = AgentStateSnapshot.Empty
    val resumes = mutableListOf<TurnControlRequests.AtEpoch>()
    val compacts = mutableListOf<TurnControlRequests.AtEpoch>()
    val turnErrors = TurnErrorSubscription { _, onReady ->
        flow {
            onReady()
            emitAll(errors.receiveAsFlow())
        }
    }
    private val settings = IndexedAgentCommit(
        0,
        KodexAgentSettings(
            cwd = AgentCwd("local", "/fixture"),
            runner = AgentRunnerSettings.Responses(
                AgentProviderConfig.Responses(providerId = "test", model = OpenAiModelId("test")),
            ),
        ),
        Instant.DISTANT_PAST,
    )

    @Suppress("UNCHECKED_CAST")
    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R = when (route.id) {
        AgentBusinessRoutes.getWorkspace.id -> AgentCwd("local", "/fixture")
        AgentBusinessRoutes.getSessionName.id -> BusinessRequests.SessionName(null)
        StatelessAgentRoutes.stateAt.id -> stateSnapshot
        AgentBusinessRoutes.countCommitsIn.id -> compacts.size
        AgentBusinessRoutes.getLastCommitsIn.id -> {
            val page = body as BusinessRequests.HistoryPage
            if (AgentCommitType.SettingsSnapshot in page.types) listOf(settings) else emptyList<IndexedAgentCommit>()
        }
        StatelessAgentRoutes.resume.id -> {
            val request = body as TurnControlRequests.AtEpoch
            resumes += request
            TurnControlAccepted(request.commandId)
        }
        StatelessAgentRoutes.compact.id -> {
            val request = body as TurnControlRequests.AtEpoch
            compacts += request
            TurnControlAccepted(request.commandId)
        }
        else -> error("Unexpected HTTP unary route: ${route.id}")
    } as R

    @Suppress("UNCHECKED_CAST")
    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = when (route) {
        StatelessAgentRoutes.headChanges -> head as Flow<R>
        StatelessAgentRoutes.turnState -> turnState as Flow<R>
        StatelessAgentRoutes.controlsSnapshot -> controls as Flow<R>
        GlobalBusinessRoutes.listEnvironmentTerminalsFlow -> flow {
            emit(emptyList<Nothing>() as R)
            awaitCancellation()
        }
        else -> error("Unexpected HTTP snapshot route: ${route.id}")
    }

    override fun oauthAttemptStates(ref: AttemptRef): Flow<OAuthAttemptState> = emptyFlow()
    override suspend fun followText(start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (UInt, String) -> Unit) =
        error("Unexpected output request")
}
