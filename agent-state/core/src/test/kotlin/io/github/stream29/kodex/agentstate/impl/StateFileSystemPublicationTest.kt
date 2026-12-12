package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlin.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val stateFileSystemPublicationTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        for (cancelled in listOf(false, true)) {
            test("checkpoint cannot overwrite a durable settings CAS whose caller is still waiting (cancelled=$cancelled)") {
                val backing = InMemoryKodexAgentStorage.empty()
                val storage = StatePublicationStorage(backing)
                storage.initialize(testResponsesSettings(model = OpenAiModelId("initial")))
                val networkEntered = CompletableDeferred<Unit>()
                val networkRelease = CompletableDeferred<Unit>()
                val commitEntered = CompletableDeferred<Unit>()
                val commitRelease = CompletableDeferred<Unit>()
                val execution = testResponsesExecution(mockOpenAiClient {
                    createRemoteCompactionV2Response {
                        networkEntered.complete(Unit)
                        networkRelease.await()
                        RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "result"), null)
                    }
                }, storage)
                val inputIndex = execution.state.appendUserMessage(listOf(ContentItem.InputText("compact")))
                val before = storage.getSettingsAt(inputIndex)
                val compacting = async(start = CoroutineStart.UNDISPATCHED) {
                    if (cancelled) {
                        execution.state.compact(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
                    } else {
                        assertFailsWith<MainTrackFrontierMismatchException> {
                            execution.state.compact(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
                        }
                    }
                }
                var writer: kotlinx.coroutines.Deferred<Boolean>? = null
                try {
                    networkEntered.await()
                    storage.postCommitGate = commitEntered to commitRelease
                    val latest = before.copy(name = "title", instructions = "selected")
                    val cas = async(start = CoroutineStart.UNDISPATCHED) {
                        execution.state.compareAndSetSettings(before, latest)
                    }
                    writer = cas
                    commitEntered.await()
                    val settingsIndex = inputIndex + 1
                    assertEquals(latest, backing.getSettingsAt(settingsIndex))
                    assertEquals(settingsIndex, storage.currentMainTrackFrontier().mainTrackIndex)
                    assertFalse(cas.isCompleted)
                    assertEquals(AgentState.UserMessage, storage.testState())
                    if (cancelled) {
                        compacting.cancel()
                        assertFailsWith<CancellationException> { compacting.await() }
                    } else {
                        networkRelease.complete(Unit)
                        compacting.await()
                    }
                    commitRelease.complete(Unit)
                    assertTrue(cas.await())
                    assertEquals(settingsIndex, storage.latestIndex())
                    assertEquals(latest, storage.getSettingsAt(settingsIndex))
                    assertEquals(listOf(0, settingsIndex), storage.getCommitsIn(0..settingsIndex, AgentCommitType.SettingsTypes).map { it.index })
                    assertTrue(storage.getCommitsIn(0..settingsIndex, AgentCommitType.CompactionCheckpointTypes).isEmpty())
                    assertEquals(AgentState.UserMessage, storage.testState())
                } finally {
                    commitRelease.complete(Unit)
                    networkRelease.complete(Unit)
                    writer?.cancelAndJoin()
                    compacting.cancelAndJoin()
                    execution.provider.close()
                }
            }
        }
    }
}

private class StatePublicationStorage(
    private val delegate: MutableKodexAgentStorage,
) : MutableKodexAgentStorage by delegate {
    var postCommitGate: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null

    override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock, expectedTurnClock: TurnClock?, trailingCommits: List<AgentCommit>,
        timestamp: Instant, transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Int? {
        val index = delegate.patchSettingsIfAt(expectedRevertClock, expectedTurnClock, trailingCommits, timestamp, transform)
        if (index != null) {
            postCommitGate?.also {
                postCommitGate = null
                it.first.complete(Unit)
                it.second.await()
            }
        }
        return index
    }
}
