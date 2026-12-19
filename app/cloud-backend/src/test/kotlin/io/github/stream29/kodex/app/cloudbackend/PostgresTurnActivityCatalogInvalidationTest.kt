package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.SessionGroupNonces
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSessionCatalog
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.eventbus.contract.CatalogRefreshBus
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.rpc.models.AgentStateValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration

private val activityDatabase = System.getenv("KODEX_TEST_PG_DATABASE")

private suspend fun withActivitySessions(
    store: TurnStore,
    notifier: CatalogRefreshBus = SessionGroupNonces(),
    block: suspend CoroutineScope.(PostgresDatabase, PostgresKodexSessionRepository) -> Unit,
) = coroutineScope {
    val schema = "activity_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = "127.0.0.1", port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(activityDatabase), schema = schema, sslMode = PostgresSslMode.Disable,
    )
    val credentials = PostgresCredentials(
        System.getenv("KODEX_TEST_PG_USER") ?: System.getProperty("user.name"),
        System.getenv("KODEX_TEST_PG_PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            initializeKodexPostgresSchema(db)
            val provider = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))
            ownedProviderModelCatalog(OfflineModelClient, provider).use { models ->
                val dependencies = KodexAgentDependencies(OfflineModelClient, models, TestAgentContextSettings, turnStore = store)
                val sessions = PostgresKodexSessionRepository(db, dependencies, catalogNotifier = notifier)
                try {
                    block(db, sessions)
                } finally {
                    sessions.closeAndJoin()
                }
            }
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

val postgresTurnActivityCatalogInvalidationTest by testSuite(
    testConfig = if (activityDatabase == null) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("lease-only changes and a release after a committed answer refresh both the catalog and tabs") {
        InMemoryTurnStore(nowMs = { 1_000_000L }).use { store ->
            withActivitySessions(store) { db, sessions ->
                val cwd = AgentCwd("test", "/")
                val provider = AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test"))
                val root = sessions.create(cwd, provider, "catalog")
                val initial = PostgresAgentStorage.open(db, root)
                val settings = KodexAgentSettings(cwd = cwd, name = "catalog", runner = AgentRunnerSettings.Responses(provider))
                initial.commitInitial(initial.currentHead().revertClock, listOf(settings), Clock.System.now())
                val storage = assertNotNull(sessions.openAgentStorage(root) {})
                val catalog = PostgresUnifiedSessionCatalog(
                    db, db.ioDispatcher, sessions, environments = { emptyList() }, scope = this,
                    catalogWakeups = emptyFlow(), fallbackRefreshInterval = Duration.INFINITE,
                )
                val versions = combine(sessions.sessionCatalogNonce, catalog.changesNonce) { version, _ -> version }
                    .produceIn(this)
                var previous = -1L
                suspend fun refresh(running: Boolean) {
                    val version = withTimeout(3_000L) { versions.receive() }
                    assertTrue(version > previous)
                    previous = version
                    val query = CatalogReadQuery.GroupPage(UnifiedSessionGroupQuery("test", "/"))
                    val entry = assertIs<CatalogReadResult.GroupPage>(catalog.readCatalog(query)).page.entries.single()
                    assertEquals(root, entry.rootAgentId)
                    assertEquals(running, entry.running)
                    val tab = assertIs<TabLookup.Found>(catalog.readTabs(TabsQuery(listOf(root))).entries.single())
                    assertEquals(running, tab.state is AgentStateValue.Running)
                }
                try {
                    refresh(false)
                    val idle = store.startTurn(root, TurnLeaseId("idle")).leaseId
                    refresh(true)
                    assertTrue(store.finishTurnIfIdle(root, idle))
                    refresh(false)
                    val released = store.startTurn(root, TurnLeaseId("released")).leaseId
                    refresh(true)
                    store.releaseAndWake(root, released)
                    refresh(false)

                    val last = store.startTurn(root, TurnLeaseId("committed")).leaseId
                    refresh(true)
                    val frontier = storage.beginTurn().second
                    val answer = StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)
                    storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(answer))
                    refresh(true) // The commit invalidation was consumed before the lease was released.
                    assertTrue(store.finishTurnIfIdle(root, last))
                    refresh(false)
                } finally {
                    versions.cancel()
                    catalog.closeAndJoin()
                }
            }
        }
    }

    for (source in listOf("Catalog", "Turn")) {
        test("$source completion or failure after the baseline terminates the observation") {
            InMemoryTurnStore().use { store ->
                var failure: Throwable? = null
                var finish = CompletableDeferred<Unit>()
                val finite = flow {
                    emit(Unit)
                    finish.await()
                    failure?.let { throw it }
                }
                val turns = object : TurnStore by store {
                    override fun activeAgentInvalidations(): Flow<Unit> =
                        if (source == "Turn") finite else store.activeAgentInvalidations()
                }
                val bus = object : CatalogRefreshBus by SessionGroupNonces() {
                    override fun subscribeChanges(): Flow<Unit> = finite
                }
                withActivitySessions(turns, if (source == "Catalog") bus else SessionGroupNonces()) { _, sessions ->
                    suspend fun observe(): Unit = withTimeout(3_000L) {
                        sessions.sessionCatalogNonce.onEach { finish.complete(Unit) }.collect {}
                    }
                    val ended = assertFailsWith<IllegalStateException> { observe() }
                    assertTrue(ended.message.orEmpty().contains(source))
                    finish = CompletableDeferred()
                    failure = IllegalArgumentException("broken subscription")
                    val thrown = assertFailsWith<IllegalArgumentException> { observe() }
                    assertEquals("broken subscription", thrown.message)
                }
            }
        }
    }
}
