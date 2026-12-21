package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentsession.AskOperations
import io.github.stream29.kodex.agentsession.AuthenticatedCaller
import io.github.stream29.kodex.agentsession.CallerContextPort
import io.github.stream29.kodex.agentsession.InvocationVerifierPort
import io.github.stream29.kodex.agentsession.asTimelineHeadBus
import io.github.stream29.kodex.agentsession.contract.BackendAskReceipt
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.auth.AuthenticatedAgentCaller
import io.github.stream29.kodex.auth.withAuthenticatedAgentCaller
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.cli.server.core.CliCoreBackend
import io.github.stream29.kodex.cli.server.core.CliEngine
import io.github.stream29.kodex.cli.server.core.CliHandlers
import io.github.stream29.kodex.cli.server.core.registerCoreSessionAndAgentCommands
import io.github.stream29.kodex.cli.server.streaming.registerCliAskWaitCommands
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.jdbc.insert
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val askGetCliPgDatabase = System.getenv("KODEX_TEST_PG_DATABASE")?.takeIf { it.isNotBlank() }

private val askGetCliSettings = KodexAgentSettings(
    cwd = AgentCwd("test-env", "/work"),
    runner = AgentRunnerSettings.Responses(
        AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test")),
    ),
)

private val askGetCliInput = StableUserMessage(listOf(ContentItem.InputText("start")))

private fun askGetCliArgs(id: String, text: String = "Question $id?"): RequestUserInputArgs =
    RequestUserInputArgs(listOf(RequestUserInputQuestion(id, "Header $id", text)))

private fun askGetCliResponse(id: String, answer: String = "yes"): RequestUserInputResponse =
    RequestUserInputResponse(mapOf(id to RequestUserInputAnswer(listOf(answer))))

private suspend fun withAskGetCliRepo(
    onNotification: ((Notification) -> Unit)? = null,
    onHeadInvalidationsSubscribed: ((AgentId) -> Unit)? = null,
    block: suspend (PostgresDatabase, PostgresKodexSessionRepository, AskOperations, CliEngine) -> Unit,
) = withContext(Dispatchers.Default) {
    val schema = "askgetcli_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = System.getenv("KODEX_TEST_PG_HOST") ?: "127.0.0.1",
        port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(askGetCliPgDatabase),
        schema = schema,
        sslMode = PostgresSslMode.Disable,
        appPool = PostgresPoolConfig(maximumPoolSize = 4),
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
            ownedProviderModelCatalog(OfflineModelClient, provider).use { catalog ->
                InMemoryTurnStore().use { store ->
                    val dependencies = KodexAgentDependencies(
                        OfflineModelClient, catalog, TestAgentContextSettings, turnStore = store,
                    )
                    val sessions = PostgresKodexSessionRepository(db, dependencies)
                    try {
                        val callerPort = CallerContextPort {
                            currentCoroutineContext()[AuthenticatedAgentCaller]?.let {
                                AuthenticatedCaller(it.agentId, it.invocationId)
                            }
                        }
                        val baseHeadBus = store.asTimelineHeadBus()
                        val headBus = if (onHeadInvalidationsSubscribed == null) {
                            baseHeadBus
                        } else {
                            object : TimelineHeadBus by baseHeadBus {
                                override fun headInvalidations(agentId: AgentId): Flow<Unit> =
                                    baseHeadBus.headInvalidations(agentId).onStart {
                                        onHeadInvalidationsSubscribed(agentId)
                                    }
                            }
                        }
                        val asks = AskOperations(
                            sessions = sessions,
                            headBus = headBus,
                            invocations = InvocationVerifierPort { _, _ -> true },
                            callerContext = callerPort,
                            onNotification = { notification -> onNotification?.invoke(notification) },
                        )
                        val backend = object : CliCoreBackend by unusedPorts {
                            private suspend inline fun <T> mapAsk(call: () -> T): T = try {
                                call()
                            } catch (failure: AgentOperationRejected) {
                                rejectBusiness(failure.code, failure.message, failure)
                            } catch (failure: AgentNotFound) {
                                rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND, cause = failure)
                            }

                            override suspend fun listAskUsers(agentId: AgentId?): List<BackendAskReceipt> =
                                mapAsk { asks.listAskUsers(agentId) }

                            override suspend fun readAskUserAtCurrentEpoch(agentId: AgentId, askId: AskId) =
                                mapAsk { asks.readAskUserAtCurrentEpoch(agentId, askId) }

                            override suspend fun createAskUserWithEpoch(
                                agentId: AgentId,
                                arguments: RequestUserInputArgs,
                                deliveryMode: AskUserDeliveryMode,
                            ) = mapAsk { asks.createAskUserWithRevertClock(agentId, arguments, deliveryMode) }

                            override suspend fun submitAskUserAnswer(
                                agentId: AgentId,
                                askId: AskId,
                                expectedEpoch: RevertClock,
                                response: RequestUserInputResponse,
                            ) = mapAsk { asks.submitAskUserAnswer(agentId, askId, expectedEpoch, response) }
                        }
                        val cli = CliEngine(
                            CliHandlers().apply {
                                registerCoreSessionAndAgentCommands(backend)
                                registerCliAskWaitCommands(asks)
                            },
                            backend.testMedia(emptyMap()),
                        )
                        block(db, sessions, asks, cli)
                    } finally {
                        sessions.closeAndJoin()
                    }
                }
            }
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

private suspend fun PostgresKodexSessionRepository.createInitializedAskGetRoot(
    db: PostgresDatabase,
    name: String,
    timestamp: Instant = Instant.fromEpochSeconds(1),
): AgentId {
    val root = create(askGetCliSettings.cwd, askGetCliSettings.runner.providerConfig, name)
    val storage = PostgresAgentStorage.open(db, root)
    storage.commitInitial(storage.currentHead().revertClock, listOf(askGetCliSettings.copy(name = name)), timestamp)
    return root
}

val postgresAskGetCliTest by testSuite(
    testConfig = if (askGetCliPgDatabase == null) TestConfig.disable() else TestConfig,
) {
    test("kodex ask get preserves answered/pending/withdrawn/missing-agent/permission semantics and ignores unrelated corrupt entries") {
        withAskGetCliRepo { db, sessions, asks, cli ->
            val root = sessions.createInitializedAskGetRoot(db, "askget-root")
            val child = sessions.spawnSubagent(root, askGetCliSettings.copy(name = "askget-child"), askGetCliInput).agentId
            val sibling = sessions.spawnSubagent(root, askGetCliSettings.copy(name = "askget-sibling"), askGetCliInput).agentId
            val grandchild = sessions.spawnSubagent(child, askGetCliSettings.copy(name = "askget-grandchild"), askGetCliInput).agentId

            val rootStorage = PostgresAgentStorage.open(db, root)
            val rootAnswered = rootStorage.createAskUser(askGetCliArgs("ra1"), timestamp = Instant.fromEpochSeconds(10))
            val resolvedEpoch = rootStorage.currentHead().revertClock
            rootStorage.answerAskUser(rootAnswered.askId, askGetCliResponse("ra1", "accepted"), timestamp = Instant.fromEpochSeconds(11))
            val keepAnsweredIndex = rootStorage.currentHead().headIndex
            val rootPending = rootStorage.createAskUser(askGetCliArgs("rp2"), timestamp = Instant.fromEpochSeconds(12))
            val rootSyncWithdrawn = rootStorage.createAskUser(
                askGetCliArgs("rw3"),
                timestamp = Instant.fromEpochSeconds(13),
                deliveryMode = AskUserDeliveryMode.SynchronousCli,
            )
            val epochBeforeRevert = rootStorage.currentHead().revertClock

            // 1) Pending entry: resolved_event_id uses current epoch.
            val pendingObj = Json.parseToJsonElement(
                cli.runCliText("ask", "get", "${root.value}:${rootPending.askId.value}", caller = root),
            ).jsonObject
            assertEquals("${root.value}:${rootPending.askId.value}", pendingObj.getValue("ask_id").jsonPrimitive.content)
            assertEquals(epochBeforeRevert.value, pendingObj.getValue("expected_epoch").jsonPrimitive.long)
            assertEquals(
                DynamicEventId.Resolved(root, epochBeforeRevert, rootPending.askId).encode(),
                pendingObj.getValue("resolved_event_id").jsonPrimitive.content,
            )

            // 2) Answered entry with resolvedEpoch present.
            val answeredObj = Json.parseToJsonElement(
                cli.runCliText("ask", "get", "${root.value}:${rootAnswered.askId.value}", caller = null),
            ).jsonObject
            assertEquals("${root.value}:${rootAnswered.askId.value}", answeredObj.getValue("ask_id").jsonPrimitive.content)
            assertEquals(epochBeforeRevert.value, answeredObj.getValue("expected_epoch").jsonPrimitive.long)
            assertEquals(
                DynamicEventId.Resolved(root, resolvedEpoch, rootAnswered.askId).encode(),
                answeredObj.getValue("resolved_event_id").jsonPrimitive.content,
            )

            // 3) Withdraw synchronous ask -> ASK_UNAVAILABLE (must not read earlier snapshot).
            asks.disconnectSynchronousAsk(root, rootSyncWithdrawn.askId, epochBeforeRevert)
            val withdrawnErr = cli.runCliText("ask", "get", "${root.value}:${rootSyncWithdrawn.askId.value}", caller = root, exit = 1)
            assertTrue(withdrawnErr.contains("ASK_UNAVAILABLE"), withdrawnErr)

            // 4) Revert root keeping answered entry: expected_epoch advances, resolved_event_id keeps original resolvedEpoch.
            val revertedHead = rootStorage.revertTo(
                expectedRevertClock = epochBeforeRevert,
                expectedTurnClock = rootStorage.currentMainTrackFrontier().turnClock,
                commitIndex = keepAnsweredIndex,
                resume = false,
            )
            assertNotEquals(resolvedEpoch, revertedHead.revertClock)
            val postRevertAnswered = Json.parseToJsonElement(
                cli.runCliText("ask", "get", "${root.value}:${rootAnswered.askId.value}", caller = root),
            ).jsonObject
            assertEquals(revertedHead.revertClock.value, postRevertAnswered.getValue("expected_epoch").jsonPrimitive.long)
            assertEquals(
                DynamicEventId.Resolved(root, resolvedEpoch, rootAnswered.askId).encode(),
                postRevertAnswered.getValue("resolved_event_id").jsonPrimitive.content,
            )

            // 5) Missing ask ID on existing Agent -> ASK_UNAVAILABLE; missing Agent -> AGENT_NOT_FOUND.
            val missingAskErr = cli.runCliText("ask", "get", "${root.value}:999", caller = null, exit = 1)
            assertTrue(missingAskErr.contains("ASK_UNAVAILABLE"), missingAskErr)
            val missingAgentErr = cli.runCliText("ask", "get", "999999:1", caller = null, exit = 1)
            assertTrue(missingAgentErr.contains("AGENT_NOT_FOUND"), missingAgentErr)
            assertFailsWith<AgentNotFound> { asks.readAskUserAtCurrentEpoch(AgentId(999_999), AskId(1)) }

            // 6) Permission boundaries across root, child, sibling, grandchild, and user.
            val childStorage = PostgresAgentStorage.open(db, child)
            val childAsk = childStorage.createAskUser(askGetCliArgs("c1"), timestamp = Instant.fromEpochSeconds(20))
            val grandchildStorage = PostgresAgentStorage.open(db, grandchild)
            val grandchildAsk = grandchildStorage.createAskUser(askGetCliArgs("gc1"), timestamp = Instant.fromEpochSeconds(25))

            // User can read root, child, and grandchild.
            assertEquals(
                "${child.value}:${childAsk.askId.value}",
                Json.parseToJsonElement(cli.runCliText("ask", "get", "${child.value}:${childAsk.askId.value}", caller = null))
                    .jsonObject.getValue("ask_id").jsonPrimitive.content,
            )
            assertEquals(
                "${grandchild.value}:${grandchildAsk.askId.value}",
                Json.parseToJsonElement(cli.runCliText("ask", "get", "${grandchild.value}:${grandchildAsk.askId.value}", caller = null))
                    .jsonObject.getValue("ask_id").jsonPrimitive.content,
            )
            // Direct parent can read direct child.
            assertEquals(
                "${child.value}:${childAsk.askId.value}",
                Json.parseToJsonElement(cli.runCliText("ask", "get", "${child.value}:${childAsk.askId.value}", caller = root))
                    .jsonObject.getValue("ask_id").jsonPrimitive.content,
            )
            assertEquals(
                "${grandchild.value}:${grandchildAsk.askId.value}",
                Json.parseToJsonElement(cli.runCliText("ask", "get", "${grandchild.value}:${grandchildAsk.askId.value}", caller = child))
                    .jsonObject.getValue("ask_id").jsonPrimitive.content,
            )
            // Forbidden callers are rejected with FORBIDDEN.
            val forbiddenChecks = listOf(
                root to "${grandchild.value}:${grandchildAsk.askId.value}",
                sibling to "${child.value}:${childAsk.askId.value}",
                child to "${root.value}:${rootAnswered.askId.value}",
                grandchild to "${root.value}:${rootAnswered.askId.value}",
            )
            for ((caller, addr) in forbiddenChecks) {
                val err = cli.runCliText("ask", "get", addr, caller = caller, exit = 1)
                assertTrue(err.contains("FORBIDDEN"), "Expected FORBIDDEN for caller=$caller target=$addr, got $err")
            }

            // 7) Snapshot containing answered entry WITHOUT resolvedEpoch, valid answered entry WITH resolvedEpoch,
            //    and an unrelated corrupt entry (questions: {"corrupt": true}).
            val childHead = childStorage.currentHead()
            val answeredWithEpoch = AskUserEntry(
                askId = AskId(10),
                questions = askGetCliArgs("ok10", "Valid answered with epoch?"),
                answer = AskUserAnswer(
                    response = askGetCliResponse("ok10", "alpha"),
                    answeredAt = Instant.fromEpochSeconds(300),
                    resolvedEpoch = childHead.revertClock,
                ),
                createdAt = Instant.fromEpochSeconds(290),
            )
            val answeredWithoutEpoch = AskUserEntry(
                askId = AskId(11),
                questions = askGetCliArgs("ok11", "Legacy answered without resolvedEpoch?"),
                answer = AskUserAnswer(
                    response = askGetCliResponse("ok11", "beta"),
                    answeredAt = Instant.fromEpochSeconds(305),
                    resolvedEpoch = null,
                ),
                createdAt = Instant.fromEpochSeconds(295),
            )
            val corruptSibling = AskUserEntry(
                askId = AskId(12),
                questions = askGetCliArgs("bad12", "Corrupt sibling?"),
                createdAt = Instant.fromEpochSeconds(310),
            )
            val ok10Json = OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), answeredWithEpoch).jsonObject
            val ok11Json = OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), answeredWithoutEpoch).jsonObject
            val corrupt12Json = JsonObject(
                OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), corruptSibling).jsonObject +
                    ("questions" to buildJsonObject { put("corrupt", true) }),
            )
            assertFailsWith<SerializationException> {
                OpenAiJsonCodec.decodeFromString(AskUserEntry.serializer(), corrupt12Json.toString())
            }
            val mixedSnapshot = buildJsonObject {
                put("type", "Snapshot.AskUser")
                put("entries", JsonArray(listOf(ok10Json, ok11Json, corrupt12Json)))
            }.toString()
            db.transaction {
                AgentCommitsTable.insert {
                    it[agentId] = child.value
                    it[commitIndex] = childHead.headIndex + 1L
                    it[partIndex] = 0
                    it[commitType] = CommitType.SnapshotAskUser.wireName
                    it[createdAt] = Instant.fromEpochSeconds(320)
                    it[payload] = mixedSnapshot
                }
            }

            // Full-snapshot explicit list still fails on the corrupt entry, proving ask get bypasses decoding entry 12.
            assertFailsWith<SerializationException> {
                withAuthenticatedAgentCaller(child, "inv-child") { asks.listAskUsers(child) }
            }

            // kodex ask get on valid answered entry with resolvedEpoch succeeds.
            val ok10Obj = Json.parseToJsonElement(
                cli.runCliText("ask", "get", "${child.value}:10", caller = root),
            ).jsonObject
            assertEquals("${child.value}:10", ok10Obj.getValue("ask_id").jsonPrimitive.content)
            assertEquals(childHead.revertClock.value, ok10Obj.getValue("expected_epoch").jsonPrimitive.long)
            assertEquals(
                DynamicEventId.Resolved(child, childHead.revertClock, AskId(10)).encode(),
                ok10Obj.getValue("resolved_event_id").jsonPrimitive.content,
            )

            // kodex ask get on legacy answered entry with missing resolvedEpoch emits resolved_event_id = null.
            val ok11Obj = Json.parseToJsonElement(
                cli.runCliText("ask", "get", "${child.value}:11", caller = child),
            ).jsonObject
            assertEquals("${child.value}:11", ok11Obj.getValue("ask_id").jsonPrimitive.content)
            assertEquals(childHead.revertClock.value, ok11Obj.getValue("expected_epoch").jsonPrimitive.long)
            assertEquals(JsonNull, ok11Obj.getValue("resolved_event_id"))

            // kodex ask get on absent ask returns ASK_UNAVAILABLE without decoding corrupt entry 12.
            val absentWithCorruptErr = cli.runCliText("ask", "get", "${child.value}:999", caller = root, exit = 1)
            assertTrue(absentWithCorruptErr.contains("ASK_UNAVAILABLE"), absentWithCorruptErr)

            // kodex ask wait on already-answered entry 10 succeeds despite corrupt sibling entry 12.
            val immediateWait = cli.waitResult("ask", "wait", "${child.value}:10", caller = root)
            assertEquals(0, immediateWait.exitCode, immediateWait.stderr)
            assertTrue(immediateWait.stdout.contains("alpha"), immediateWait.stdout)
        }
    }

    test("kodex ask wait, awaitAskUserAnswer, and disconnectSynchronousAsk work without regression on real PostgreSQL") {
        val createdCancelAskId = CompletableDeferred<AskId>()
        val cancelWaitSubscribed = CompletableDeferred<Unit>()
        withAskGetCliRepo(
            onNotification = { notification ->
                val created = notification as? Notification.AskUserCreated ?: return@withAskGetCliRepo
                if (created.entry.questions.questions.any { it.id == "cancel-q" }) {
                    createdCancelAskId.complete(created.entry.askId)
                }
            },
            onHeadInvalidationsSubscribed = {
                if (createdCancelAskId.isCompleted) cancelWaitSubscribed.complete(Unit)
            },
        ) { db, sessions, asks, cli ->
            val root = sessions.createInitializedAskGetRoot(db, "askwait-root")

            // 1) Pending ask answered concurrently wakes both kodex ask wait and awaitAskUserAnswer.
            val (pending, epoch) = asks.createAskUserWithRevertClock(root, askGetCliArgs("w1", "Proceed?"))
            val expectedResponse = askGetCliResponse("w1", "proceed")
            coroutineScope {
                val cliWaitDeferred = async {
                    cli.waitResult("ask", "wait", "${root.value}:${pending.askId.value}", caller = null)
                }
                val opsWaitDeferred = async {
                    asks.awaitAskUserAnswer(root, pending.askId, epoch, reconcileInterval = 50.milliseconds)
                }
                asks.submitAskUserAnswer(root, pending.askId, epoch, expectedResponse)

                val cliOut = withTimeout(5.seconds) { cliWaitDeferred.await() }
                assertEquals(0, cliOut.exitCode, cliOut.stderr)
                assertTrue(cliOut.stdout.contains("proceed"), cliOut.stdout)
                val answered = withTimeout(5.seconds) { opsWaitDeferred.await() }
                assertEquals(expectedResponse, answered.answer?.response)
            }

            // 2) disconnectSynchronousAsk withdraws only matching pending SynchronousCli asks, leaving SteerTurn and answered untouched.
            val (asyncPending, asyncEpoch) = asks.createAskUserWithRevertClock(
                root,
                askGetCliArgs("async-keep"),
                deliveryMode = AskUserDeliveryMode.SteerTurn,
            )
            val (syncPending, syncEpoch) = asks.createAskUserWithRevertClock(
                root,
                askGetCliArgs("sync-drop"),
                deliveryMode = AskUserDeliveryMode.SynchronousCli,
            )
            val (syncAnswered, syncAnsweredEpoch) = asks.createAskUserWithRevertClock(
                root,
                askGetCliArgs("sync-answered"),
                deliveryMode = AskUserDeliveryMode.SynchronousCli,
            )
            asks.submitAskUserAnswer(root, syncAnswered.askId, syncAnsweredEpoch, askGetCliResponse("sync-answered", "kept"))

            // Wrong epoch -> does not withdraw.
            asks.disconnectSynchronousAsk(root, syncPending.askId, RevertClock(syncEpoch.value + 1))
            assertNotNull(asks.readAskUserAtCurrentEpoch(root, syncPending.askId))

            // Async SteerTurn -> does not withdraw.
            asks.disconnectSynchronousAsk(root, asyncPending.askId, asyncEpoch)
            assertNotNull(asks.readAskUserAtCurrentEpoch(root, asyncPending.askId))

            // Already answered SynchronousCli -> does not withdraw.
            asks.disconnectSynchronousAsk(root, syncAnswered.askId, syncAnsweredEpoch)
            assertNotNull(asks.readAskUserAtCurrentEpoch(root, syncAnswered.askId))

            // Matching epoch pending SynchronousCli -> withdraws and subsequent get/wait report ASK_UNAVAILABLE.
            asks.disconnectSynchronousAsk(root, syncPending.askId, syncEpoch)
            assertNull(asks.readAskUserAtCurrentEpoch(root, syncPending.askId))
            val waitWithdrawn = cli.waitResult("ask", "wait", "${root.value}:${syncPending.askId.value}", caller = null)
            assertEquals(1, waitWithdrawn.exitCode)
            assertTrue(waitWithdrawn.stderr.contains("ASK_UNAVAILABLE"), waitWithdrawn.stderr)

            // 3) Cancelling `kodex ask create --wait` triggers disconnectSynchronousAsk and removes the pending ask from PG.
            coroutineScope {
                val createWaitJob = async {
                    cli.waitResult(
                        "ask", "create", "--agent=${root.value}", "--wait", "--json",
                        """{"questions":[{"id":"cancel-q","header":"Cancel","question":"Drop on disconnect?"}]}""",
                        caller = null,
                    )
                }
                val cancelTargetId = withTimeout(5.seconds) { createdCancelAskId.await() }
                withTimeout(5.seconds) { cancelWaitSubscribed.await() }
                val storage = PostgresAgentStorage.open(db, root)
                createWaitJob.cancelAndJoin()
                assertNull(asks.readAskUserAtCurrentEpoch(root, cancelTargetId))
                assertNull(storage.readAskUserAt(cancelTargetId, storage.currentHead()))
            }

            // 4) awaitAskUserAnswer wakes on PG even when an unrelated corrupt entry is present in the same snapshot.
            val storage = PostgresAgentStorage.open(db, root)
            val baseHead = storage.currentHead()
            val pendingWithCorrupt = AskUserEntry(
                askId = AskId(88),
                questions = askGetCliArgs("c88", "Await with corrupt sibling?"),
                createdAt = Instant.fromEpochSeconds(600),
            )
            val corruptEntry = AskUserEntry(
                askId = AskId(89),
                questions = askGetCliArgs("c89", "Corrupt sibling"),
                createdAt = Instant.fromEpochSeconds(601),
            )
            val corruptJson = JsonObject(
                OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), corruptEntry).jsonObject +
                    ("questions" to buildJsonObject { put("corrupt", true) }),
            )
            val pendingJson = OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), pendingWithCorrupt).jsonObject
            db.transaction {
                AgentCommitsTable.insert {
                    it[agentId] = root.value
                    it[commitIndex] = baseHead.headIndex + 1L
                    it[partIndex] = 0
                    it[commitType] = CommitType.SnapshotAskUser.wireName
                    it[createdAt] = Instant.fromEpochSeconds(602)
                    it[payload] = buildJsonObject {
                        put("type", "Snapshot.AskUser")
                        put("entries", JsonArray(listOf(pendingJson, corruptJson)))
                    }.toString()
                }
            }
            val answeredWithCorrupt = pendingWithCorrupt.copy(
                answer = AskUserAnswer(
                    response = askGetCliResponse("c88", "resolved-cleanly"),
                    answeredAt = Instant.fromEpochSeconds(610),
                    resolvedEpoch = baseHead.revertClock,
                ),
            )
            val answeredJson = OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), answeredWithCorrupt).jsonObject
            coroutineScope {
                val awaiting = async {
                    asks.awaitAskUserAnswer(root, AskId(88), baseHead.revertClock, reconcileInterval = 30.milliseconds)
                }
                db.transaction {
                    AgentCommitsTable.insert {
                        it[agentId] = root.value
                        it[commitIndex] = baseHead.headIndex + 2L
                        it[partIndex] = 0
                        it[commitType] = CommitType.SnapshotAskUser.wireName
                        it[createdAt] = Instant.fromEpochSeconds(610)
                        it[payload] = buildJsonObject {
                            put("type", "Snapshot.AskUser")
                            put("entries", JsonArray(listOf(answeredJson, corruptJson)))
                        }.toString()
                    }
                }
                val result = withTimeout(5.seconds) { awaiting.await() }
                assertEquals(answeredWithCorrupt, result)
            }
        }
    }
}
