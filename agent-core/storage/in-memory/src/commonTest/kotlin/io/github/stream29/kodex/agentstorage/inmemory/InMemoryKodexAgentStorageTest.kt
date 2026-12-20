package io.github.stream29.kodex.agentstorage.inmemory

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

private fun settings(model: String = "initial-model"): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId(model))),
    )

private fun storage(): InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(settings())
private fun timestamp(seconds: Long): Instant = Instant.fromEpochSeconds(seconds)
private fun userMessage(text: String): StableUserMessage = StableUserMessage(listOf(ContentItem.InputText(text)))

val inMemoryKodexAgentStorageTest by testSuite {
    test("initialized settings are the only part of group one") {
        val db = storage()
        assertEquals(1L, db.latestIndexFlow.value)
        assertEquals(0L, db.cacheNonce.value)
        assertEquals(CommitType.SnapshotLlmSettings, db.getCommitExact(1).single().commit.commitType)
        val (_, f) = db.beginTurn()
        val updated = settings("new")
        db.commitIfAt(f.revertClock, f.turnClock, 1, listOf(updated))
        assertEquals(updated.runner.providerConfig, db.getExecutionBinding().second)
        db.revertTo(f.revertClock, f.turnClock, 1, resume = false)
        assertEquals(settings().runner.providerConfig, db.getExecutionBinding().second)
    }

    test("sparse imports preserve Long and part positions and reject overflow") {
        val last = IndexedAgentCommit(Long.MAX_VALUE, userMessage("last"), timestamp(1), 17)
        val db = InMemoryKodexAgentStorage.importCommits(agentId = null, commits = listOf(last))
        assertEquals(listOf(last), db.getLastCommitsIn(1L..Long.MAX_VALUE))
        assertFailsWith<IllegalStateException> { db.appendMessageCommit("overflow") }
        assertEquals(0L, db.revertTo(RevertClock(0), TurnClock(0), 0, resume = false).headIndex)
    }

    test("only actual NUL is replaced") {
        val row = storage().appendMessageCommit("a\u0000b\\u0000")
        assertEquals("a\uFFFDb\\u0000", assertIs<IndexEvent.NoSteer.ProgressNote>(row.commit).message)
    }
}
