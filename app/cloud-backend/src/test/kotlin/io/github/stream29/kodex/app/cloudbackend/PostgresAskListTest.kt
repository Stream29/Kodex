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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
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
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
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
import kotlin.time.Instant

private val askListPgDatabase = System.getenv("KODEX_TEST_PG_DATABASE")?.takeIf { it.isNotBlank() }

private val askListSettings = KodexAgentSettings(
    cwd = AgentCwd("test-env", "/work"),
    runner = AgentRunnerSettings.Responses(
        AgentProviderConfig.Responses("test", OpenAiModelId("gpt-test")),
    ),
)

private val askListInput = StableUserMessage(listOf(ContentItem.InputText("start")))

private fun askArgs(id: String, text: String = "Question $id?"): RequestUserInputArgs =
    RequestUserInputArgs(listOf(RequestUserInputQuestion(id, "Header $id", text)))

private fun askResponse(id: String, answer: String = "yes"): RequestUserInputResponse =
    RequestUserInputResponse(mapOf(id to RequestUserInputAnswer(listOf(answer))))

private suspend fun withAskListRepo(
    block: suspend (PostgresDatabase, PostgresKodexSessionRepository, AskOperations, CliEngine) -> Unit,
) = withContext(Dispatchers.Default) {
    val schema = "asklist_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = System.getenv("KODEX_TEST_PG_HOST") ?: "127.0.0.1",
        port = System.getenv("KODEX_TEST_PG_PORT")?.toInt() ?: 5432,
        database = checkNotNull(askListPgDatabase),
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
                        val asks = AskOperations(
                            sessions = sessions,
                            headBus = store.asTimelineHeadBus(),
                            invocations = InvocationVerifierPort { _, _ -> true },
                            callerContext = callerPort,
                        )
                        val cli = object : CliCoreBackend by unusedPorts {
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
                        }.engine()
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

private suspend fun PostgresKodexSessionRepository.createInitializedRoot(
    db: PostgresDatabase,
    name: String,
    timestamp: Instant = Instant.fromEpochSeconds(1),
): AgentId {
    val root = create(askListSettings.cwd, askListSettings.runner.providerConfig, name)
    val storage = PostgresAgentStorage.open(db, root)
    storage.commitInitial(storage.currentHead().revertClock, listOf(askListSettings.copy(name = name)), timestamp)
    return root
}

val postgresAskListTest by testSuite(
    testConfig = if (askListPgDatabase == null) TestConfig.disable() else TestConfig,
) {
    test("readPendingChildAsks isolates direct children and preserves neighborhood activity ordering and entry array order") {
        withAskListRepo { db, sessions, asks, _ ->
            val root = sessions.createInitializedRoot(db, "root")
            assertEquals(emptyList(), sessions.readPendingChildAsks(root))

            val childOld = sessions.spawnSubagent(root, askListSettings.copy(name = "old"), askListInput).agentId
            val childTieLow = sessions.spawnSubagent(root, askListSettings.copy(name = "tie-low"), askListInput).agentId
            val childTieHigh = sessions.spawnSubagent(root, askListSettings.copy(name = "tie-high"), askListInput).agentId
            val childLatest = sessions.spawnSubagent(root, askListSettings.copy(name = "latest"), askListInput).agentId
            val childAnsweredOnly = sessions.spawnSubagent(root, askListSettings.copy(name = "answered"), askListInput).agentId
            val childNoAsk = sessions.spawnSubagent(root, askListSettings.copy(name = "no-ask"), askListInput).agentId
            assertTrue(childTieLow.value < childTieHigh.value)

            // Grandchild under childNoAsk and sibling root's child must be isolated from root.
            val grandchild = sessions.spawnSubagent(childNoAsk, askListSettings.copy(name = "grandchild"), askListInput).agentId
            val otherRoot = sessions.createInitializedRoot(db, "other-root")
            val otherRootChild = sessions.spawnSubagent(otherRoot, askListSettings.copy(name = "other-child"), askListInput).agentId

            // childOld: pending(t=50), answered(t=40), pending(t=20) — entry order must stay [1, 3], not reordered by created_at.
            val oldStorage = PostgresAgentStorage.open(db, childOld)
            val oldAsk1 = oldStorage.createAskUser(askArgs("old1"), timestamp = Instant.fromEpochSeconds(50))
            val oldAsk2 = oldStorage.createAskUser(askArgs("old2"), timestamp = Instant.fromEpochSeconds(40))
            oldStorage.answerAskUser(oldAsk2.askId, askResponse("old2"), timestamp = Instant.fromEpochSeconds(45))
            val oldAsk3 = oldStorage.createAskUser(
                askArgs("old3"),
                timestamp = Instant.fromEpochSeconds(20),
                deliveryMode = AskUserDeliveryMode.SynchronousCli,
            )
            oldStorage.appendMessageCommit("old-activity", timestamp = Instant.fromEpochSeconds(100))

            // childTieLow & childTieHigh: identical latest commit timestamp (t=200), so higher agent_id comes first.
            val tieLowStorage = PostgresAgentStorage.open(db, childTieLow)
            val tieLowAsk = tieLowStorage.createAskUser(askArgs("tl1"), timestamp = Instant.fromEpochSeconds(90))
            tieLowStorage.appendMessageCommit("tie-activity", timestamp = Instant.fromEpochSeconds(200))

            val tieHighStorage = PostgresAgentStorage.open(db, childTieHigh)
            val tieHighAsk = tieHighStorage.createAskUser(askArgs("th1"), timestamp = Instant.fromEpochSeconds(80))
            tieHighStorage.appendMessageCommit("tie-activity", timestamp = Instant.fromEpochSeconds(200))

            // childLatest: ask created early (t=10), but latest commit is newest (t=300), so it must appear first.
            val latestStorage = PostgresAgentStorage.open(db, childLatest)
            val latestAsk1 = latestStorage.createAskUser(askArgs("lat1"), timestamp = Instant.fromEpochSeconds(15))
            val latestAsk2 = latestStorage.createAskUser(askArgs("lat2"), timestamp = Instant.fromEpochSeconds(10))
            latestStorage.appendMessageCommit("latest-activity", timestamp = Instant.fromEpochSeconds(300))

            // childAnsweredOnly: only answered entry.
            val answeredStorage = PostgresAgentStorage.open(db, childAnsweredOnly)
            val answeredEntry = answeredStorage.createAskUser(askArgs("ans1"), timestamp = Instant.fromEpochSeconds(400))
            answeredStorage.answerAskUser(answeredEntry.askId, askResponse("ans1"), timestamp = Instant.fromEpochSeconds(401))

            // grandchild & otherRootChild: pending asks that belong to other parents.
            val grandchildAsk = PostgresAgentStorage.open(db, grandchild)
                .createAskUser(askArgs("gc1"), timestamp = Instant.fromEpochSeconds(500))
            PostgresAgentStorage.open(db, otherRootChild)
                .createAskUser(askArgs("oc1"), timestamp = Instant.fromEpochSeconds(600))

            val receipts = assertNotNull(sessions.readPendingChildAsks(root))
            assertEquals(
                listOf(
                    childLatest to latestAsk1.askId,
                    childLatest to latestAsk2.askId,
                    childTieHigh to tieHighAsk.askId,
                    childTieLow to tieLowAsk.askId,
                    childOld to oldAsk1.askId,
                    childOld to oldAsk3.askId,
                ),
                receipts.map { it.agentId to it.entry.askId },
            )
            assertEquals(
                listOf(latestAsk1, latestAsk2, tieHighAsk, tieLowAsk, oldAsk1, oldAsk3),
                receipts.map { it.entry },
            )

            // Verify child ordering matches readAgentNeighborhood exactly.
            val neighborhood = assertNotNull(sessions.readAgentNeighborhood(root, includeChildren = true))
            val expectedChildOrder = neighborhood.children
                .filter { it.hasPendingAsk && it.identity.parentAgentId == root }
                .map { it.identity.agentId }
            assertEquals(expectedChildOrder, receipts.map { it.agentId }.distinct())

            // Direct parent of grandchild sees grandchild's pending ask.
            val grandchildReceipts = withAuthenticatedAgentCaller(childNoAsk, "inv-child-no-ask") {
                asks.listAskUsers(null)
            }
            assertEquals(listOf(grandchild to grandchildAsk.askId), grandchildReceipts.map { it.agentId to it.entry.askId })
        }
    }

    test("readPendingChildAsks reflects revertTo epoch, answer, withdrawal, child deletion, and missing parent") {
        withAskListRepo { db, sessions, asks, _ ->
            val missingParent = AgentId(999_999)
            assertNull(sessions.readPendingChildAsks(missingParent))
            assertFailsWith<AgentNotFound> {
                withAuthenticatedAgentCaller(missingParent, "inv-missing") { asks.listAskUsers(null) }
            }

            val root = sessions.createInitializedRoot(db, "lifecycle-root")
            val childRevert = sessions.spawnSubagent(root, askListSettings.copy(name = "revert"), askListInput).agentId
            val childWithdraw = sessions.spawnSubagent(root, askListSettings.copy(name = "withdraw"), askListInput).agentId
            val childDelete = sessions.spawnSubagent(root, askListSettings.copy(name = "delete"), askListInput).agentId

            val revertStorage = PostgresAgentStorage.open(db, childRevert)
            val keptAsk = revertStorage.createAskUser(askArgs("keep"), timestamp = Instant.fromEpochSeconds(10))
            val keepIndex = revertStorage.currentHead().headIndex
            val discardedAsk = revertStorage.createAskUser(askArgs("discard"), timestamp = Instant.fromEpochSeconds(20))
            val epochBeforeRevert = revertStorage.currentHead().revertClock

            val withdrawStorage = PostgresAgentStorage.open(db, childWithdraw)
            val answerTarget = withdrawStorage.createAskUser(askArgs("ans"), timestamp = Instant.fromEpochSeconds(30))
            val syncAsk = withdrawStorage.createAskUser(
                askArgs("sync"),
                timestamp = Instant.fromEpochSeconds(31),
                deliveryMode = AskUserDeliveryMode.SynchronousCli,
            )
            val withdrawEpoch = withdrawStorage.currentHead().revertClock

            val deleteStorage = PostgresAgentStorage.open(db, childDelete)
            val deletedChildAsk = deleteStorage.createAskUser(askArgs("del"), timestamp = Instant.fromEpochSeconds(40))
            val deleteEpoch = deleteStorage.currentHead().revertClock

            assertEquals(
                listOf(
                    Triple(childDelete, deletedChildAsk.askId, deleteEpoch),
                    Triple(childWithdraw, answerTarget.askId, withdrawEpoch),
                    Triple(childWithdraw, syncAsk.askId, withdrawEpoch),
                    Triple(childRevert, keptAsk.askId, epochBeforeRevert),
                    Triple(childRevert, discardedAsk.askId, epochBeforeRevert),
                ),
                assertNotNull(sessions.readPendingChildAsks(root)).map { Triple(it.agentId, it.entry.askId, it.epoch) },
            )

            // Revert childRevert back to keepIndex: discardedAsk disappears and epoch advances.
            val revertedHead = revertStorage.revertTo(
                expectedRevertClock = epochBeforeRevert,
                expectedTurnClock = revertStorage.currentMainTrackFrontier().turnClock,
                commitIndex = keepIndex,
                resume = false,
            )
            assertNotEquals(epochBeforeRevert, revertedHead.revertClock)
            assertEquals(
                listOf(Triple(childRevert, keptAsk.askId, revertedHead.revertClock)),
                assertNotNull(sessions.readPendingChildAsks(root))
                    .filter { it.agentId == childRevert }
                    .map { Triple(it.agentId, it.entry.askId, it.epoch) },
            )

            // Answer answerTarget and withdraw synchronous syncAsk: childWithdraw has no pending asks left.
            withAuthenticatedAgentCaller(root, "inv-root") {
                asks.submitAskUserAnswer(childWithdraw, answerTarget.askId, withdrawEpoch, askResponse("ans"))
            }
            asks.disconnectSynchronousAsk(childWithdraw, syncAsk.askId, withdrawEpoch)
            assertTrue(assertNotNull(sessions.readPendingChildAsks(root)).none { it.agentId == childWithdraw })

            // Delete childDelete directly: naturally absent without throwing AgentNotFound.
            db.transaction { exec("DELETE FROM agents WHERE agent_id = ${childDelete.value}") }
            assertEquals(
                listOf(Triple(childRevert, keptAsk.askId, revertedHead.revertClock)),
                assertNotNull(sessions.readPendingChildAsks(root)).map { Triple(it.agentId, it.entry.askId, it.epoch) },
            )

            // Delete root Session: readPendingChildAsks returns null and listAskUsers(null) throws AgentNotFound.
            sessions.delete(root)
            assertNull(sessions.readPendingChildAsks(root))
            assertFailsWith<AgentNotFound> {
                withAuthenticatedAgentCaller(root, "inv-root") { asks.listAskUsers(null) }
            }
        }
    }

    test("answered entries are filtered in SQL without decoding corrupt answered JSONB, and missing or null answer stay pending") {
        withAskListRepo { db, sessions, asks, cli ->
            val root = sessions.createInitializedRoot(db, "corrupt-root")
            val child = sessions.spawnSubagent(root, askListSettings.copy(name = "corrupt-child"), askListInput).agentId
            val childStorage = PostgresAgentStorage.open(db, child)
            val childHead = childStorage.currentHead()

            val missingAnswerEntry = AskUserEntry(
                askId = AskId(10),
                questions = askArgs("q10", "Missing answer key?"),
                createdAt = Instant.fromEpochSeconds(100),
                deliveryMode = AskUserDeliveryMode.SteerTurn,
            )
            val corruptAnsweredTemplate = AskUserEntry(
                askId = AskId(11),
                questions = askArgs("q11", "Corrupt answered entry?"),
                createdAt = Instant.fromEpochSeconds(110),
                deliveryMode = AskUserDeliveryMode.SteerTurn,
            )
            val explicitNullAnswerEntry = AskUserEntry(
                askId = AskId(12),
                questions = askArgs("q12", "Explicit null answer?"),
                createdAt = Instant.fromEpochSeconds(120),
                deliveryMode = AskUserDeliveryMode.SynchronousCli,
            )

            val missingAnswerJson = JsonObject(
                OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), missingAnswerEntry).jsonObject - "answer",
            )
            val corruptAnsweredJson = JsonObject(
                OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), corruptAnsweredTemplate).jsonObject +
                    ("answer" to buildJsonObject { put("corrupt", true) }),
            )
            val explicitNullAnswerJson = JsonObject(
                OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), explicitNullAnswerEntry).jsonObject +
                    ("answer" to JsonNull),
            )

            // Prove the corrupt answered entry would fail AskUserEntry decoding if application code ever touched it.
            assertFailsWith<SerializationException> {
                OpenAiJsonCodec.decodeFromString(AskUserEntry.serializer(), corruptAnsweredJson.toString())
            }

            val snapshotPayload = buildJsonObject {
                put("type", "Snapshot.AskUser")
                put("entries", JsonArray(listOf(missingAnswerJson, corruptAnsweredJson, explicitNullAnswerJson)))
            }.toString()

            db.transaction {
                AgentCommitsTable.insert { row ->
                    row[AgentCommitsTable.agentId] = child.value
                    row[AgentCommitsTable.commitIndex] = childHead.headIndex + 1L
                    row[AgentCommitsTable.partIndex] = 0
                    row[AgentCommitsTable.commitType] = "Snapshot.AskUser"
                    row[AgentCommitsTable.createdAt] = Instant.fromEpochSeconds(200)
                    row[AgentCommitsTable.payload] = snapshotPayload
                }
            }

            // Explicit full-snapshot read still decodes the full snapshot and therefore fails on the corrupt answered entry.
            assertFailsWith<SerializationException> {
                withAuthenticatedAgentCaller(root, "inv-root") { asks.listAskUsers(child) }
            }

            // Batch child pending read filters in SQL and decodes only pending entries (both absent and null answer).
            val expectedReceipts = listOf(
                BackendAskReceipt(child, missingAnswerEntry, childHead.revertClock),
                BackendAskReceipt(child, explicitNullAnswerEntry, childHead.revertClock),
            )
            assertEquals(expectedReceipts, sessions.readPendingChildAsks(root))
            val fromOps = withAuthenticatedAgentCaller(root, "inv-root") { asks.listAskUsers(null) }
            assertEquals(expectedReceipts, fromOps)

            val cliBody = cli.runCliText("ask", "list", caller = root)
            val cliEntries = Json.parseToJsonElement(cliBody).jsonArray
            assertEquals(
                listOf("${child.value}:10", "${child.value}:12"),
                cliEntries.map { it.jsonObject.getValue("ask_id").jsonPrimitive.content },
            )
        }
    }

    test("CliEngine kodex ask list and kodex ask list --agent keep ask_id, expected_epoch, resolved_event_id, and explicit target semantics") {
        withAskListRepo { db, sessions, _, cli ->
            val root = sessions.createInitializedRoot(db, "cli-root")
            val child = sessions.spawnSubagent(root, askListSettings.copy(name = "cli-child"), askListInput).agentId

            val rootStorage = PostgresAgentStorage.open(db, root)
            val rootPending = rootStorage.createAskUser(askArgs("r1"), timestamp = Instant.fromEpochSeconds(10))
            val rootAnswered = rootStorage.createAskUser(askArgs("r2"), timestamp = Instant.fromEpochSeconds(11))
            val rootEpoch = rootStorage.currentHead().revertClock
            rootStorage.answerAskUser(rootAnswered.askId, askResponse("r2"), timestamp = Instant.fromEpochSeconds(12))

            val childStorage = PostgresAgentStorage.open(db, child)
            val childPending = childStorage.createAskUser(askArgs("c1"), timestamp = Instant.fromEpochSeconds(20))
            val childAnswered = childStorage.createAskUser(askArgs("c2"), timestamp = Instant.fromEpochSeconds(21))
            val childEpoch = childStorage.currentHead().revertClock
            childStorage.answerAskUser(childAnswered.askId, askResponse("c2"), timestamp = Instant.fromEpochSeconds(22))

            // 1) Parent omits --agent: lists pending asks of direct children with exact wire fields.
            val parentList = Json.parseToJsonElement(cli.runCliText("ask", "list", caller = root)).jsonArray
            assertEquals(1, parentList.size)
            val pendingObj = parentList.single().jsonObject
            assertEquals("${child.value}:${childPending.askId.value}", pendingObj.getValue("ask_id").jsonPrimitive.content)
            assertEquals(childEpoch.value, pendingObj.getValue("expected_epoch").jsonPrimitive.long)
            assertEquals(
                DynamicEventId.Resolved(child, childEpoch, childPending.askId).encode(),
                pendingObj.getValue("resolved_event_id").jsonPrimitive.content,
            )

            // 2) Parent passes explicit --agent <child>: same pending entry projection.
            val parentExplicit = Json.parseToJsonElement(
                cli.runCliText("ask", "list", "--agent", child.value.toString(), caller = root),
            ).jsonArray
            assertEquals(parentList, parentExplicit)

            // 3) Child passes --agent <child>: sees own full history including answered entry.
            val childOwnHistory = Json.parseToJsonElement(
                cli.runCliText("ask", "list", "--agent", child.value.toString(), caller = child),
            ).jsonArray
            assertEquals(
                listOf("${child.value}:${childPending.askId.value}", "${child.value}:${childAnswered.askId.value}"),
                childOwnHistory.map { it.jsonObject.getValue("ask_id").jsonPrimitive.content },
            )
            val answeredObj = childOwnHistory[1].jsonObject
            assertEquals(childEpoch.value, answeredObj.getValue("expected_epoch").jsonPrimitive.long)
            assertEquals(
                DynamicEventId.Resolved(child, childEpoch, childAnswered.askId).encode(),
                answeredObj.getValue("resolved_event_id").jsonPrimitive.content,
            )

            // 4) User passes --agent <root>: sees only root's pending entry.
            val userRootList = Json.parseToJsonElement(
                cli.runCliText("ask", "list", "--agent", root.value.toString(), caller = null),
            ).jsonArray
            assertEquals(1, userRootList.size)
            val rootObj = userRootList.single().jsonObject
            assertEquals("${root.value}:${rootPending.askId.value}", rootObj.getValue("ask_id").jsonPrimitive.content)
            assertEquals(rootEpoch.value, rootObj.getValue("expected_epoch").jsonPrimitive.long)
            assertEquals(
                DynamicEventId.Resolved(root, rootEpoch, rootPending.askId).encode(),
                rootObj.getValue("resolved_event_id").jsonPrimitive.content,
            )

            // 5) User omitting --agent is rejected with INVALID_REQUEST.
            val rejected = cli.runCliText("ask", "list", caller = null, exit = 1)
            assertTrue(rejected.contains("INVALID_REQUEST"), rejected)
        }
    }
}
