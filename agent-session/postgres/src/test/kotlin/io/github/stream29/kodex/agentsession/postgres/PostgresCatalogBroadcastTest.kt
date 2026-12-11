package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.utils.coroutines.use
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

val postgresCatalogBroadcastTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val uri = System.getenv("KODEX_TEST_REDIS_URI")?.takeIf(String::isNotBlank) ?: return@testSuite
    val config = RedisConnectionConfig(uri, password = System.getenv("KODEX_TEST_REDIS_PASSWORD"))

    test("a second repository sees create, rename, cwd, and archive changes without a resident session") {
        withIsolatedSessionPostgres { db ->
            SharedRedisClient.open(config).use { redisA ->
                SharedRedisClient.open(config).use { redisB ->
                    withPgDependencies { dependencies ->
                        coroutineScope {
                            PostgresKodexSessionRepository(db, dependencies, catalogNotifier = SessionGroupNonces(redisA)).use { a ->
                                PostgresKodexSessionRepository(db, dependencies, catalogNotifier = SessionGroupNonces(redisB)).use { b ->
                                    val snapshots = Channel<List<KodexSessionEntry>>(Channel.CONFLATED)
                                    val watch = launch { b.sessionCatalogNonce.collect { snapshots.send(b.listEntries()) } }
                                    try {
                                        suspend fun next(predicate: (List<KodexSessionEntry>) -> Boolean) = withTimeout(10_000) {
                                            awaitCatalogSnapshot(snapshots, predicate)
                                        }
                                        assertTrue(next { it.isEmpty() }.isEmpty())
                                        val cwd = AgentCwd("daemon", "/original")
                                        val provider = AgentProviderConfig.Responses("fixture", OpenAiModelId("test"))
                                        val id = a.create(cwd, provider)
                                        assertEquals(id, next { it.singleOrNull()?.rootAgentId == id }.single().rootAgentId)
                                        val storage = assertIs<PostgresAgentStorage>(a.getAgentStorage(id))
                                        val settings = KodexAgentSettings(cwd, "original", AgentRunnerSettings.fresh(provider))
                                        storage.initialize(settings)
                                        next { it.singleOrNull()?.name == "original" }
                                        val frontier = storage.currentMainTrackFrontier()
                                        storage.commitIfAt(
                                            frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                                            listOf(settings.copy(name = "renamed")), Instant.fromEpochSeconds(10),
                                        )
                                        next { it.singleOrNull()?.name == "renamed" }
                                        val target = AgentCwd("daemon", "/moved")
                                        a.turnStore.enqueueControl(id, TurnControl.ReconfigureExecution(
                                            "move", frontier.revertClock, ExecutionConfigurationIntent.Patch.Workspace(target),
                                        ))
                                        checkNotNull(a.newRuntime(id)).drainControls()
                                        next { it.singleOrNull()?.cwd == target }
                                        a.getEntry(id).archive()
                                        next { it.singleOrNull()?.archived == true }
                                        assertTrue(a.openSessions.value.isEmpty() && b.openSessions.value.isEmpty())
                                    } finally {
                                        watch.cancelAndJoin()
                                        snapshots.cancel()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private suspend fun awaitCatalogSnapshot(
    snapshots: Channel<List<KodexSessionEntry>>,
    predicate: (List<KodexSessionEntry>) -> Boolean,
): List<KodexSessionEntry> {
    while (true) {
        val snapshot = snapshots.receive()
        if (predicate(snapshot)) return snapshot
    }
}
