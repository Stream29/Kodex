package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.jdbc.insert
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Instant

private fun askGetPgEnv(key: String): String? = System.getenv("KODEX_TEST_PG_$key")

private fun askGetTs(seconds: Long): Instant = Instant.fromEpochSeconds(1_700_000_000L + seconds)

private fun askGetQuestionArgs(id: String, prompt: String = "Question $id?"): RequestUserInputArgs =
    RequestUserInputArgs(listOf(RequestUserInputQuestion(id, "Header $id", prompt)))

private fun askGetAnswerResponse(id: String, value: String = "yes"): RequestUserInputResponse =
    RequestUserInputResponse(mapOf(id to RequestUserInputAnswer(listOf(value))))

private suspend fun withAskGetPgDatabase(
    prefix: String,
    block: suspend (PostgresDatabase, AgentId, KodexAgentSettings) -> Unit,
) {
    val schema = "${prefix}_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = askGetPgEnv("HOST") ?: "127.0.0.1",
        port = askGetPgEnv("PORT")?.toInt() ?: 5432,
        database = checkNotNull(askGetPgEnv("DATABASE")),
        schema = schema,
        sslMode = PostgresSslMode.Disable,
    )
    val credentials = PostgresCredentials(
        askGetPgEnv("USER") ?: System.getProperty("user.name"),
        askGetPgEnv("PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            ensureKodexPostgresSchema(db)
            val root = AgentId(1)
            val settings = KodexAgentSettings(
                cwd = AgentCwd("test-env", "/test"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test", OpenAiModelId("test"))),
            )
            db.transaction {
                AgentsTable.insert {
                    it[agentId] = root.value
                    it[sessionType] = PostgresSessionType.Active.wireName
                    it[cwdEnvironment] = settings.cwd.environmentId
                    it[cwdPath] = settings.cwd.path
                    it[providerConfig] = settings.runner.providerConfig
                }
            }
            block(db, root, settings)
        } finally {
            db.transaction { exec("DROP SCHEMA $schema CASCADE") }
        }
    }
}

internal val postgresAskGetTest by testSuite(
    testConfig = if (askGetPgEnv("DATABASE").isNullOrBlank()) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("readAskUserAt matches InMemoryKodexAgentStorage across PostgresAgentStorage and repeatable-read agentSnapshotStorage") {
        withAskGetPgDatabase("askgeteq") { db, root, settings ->
            val pg = PostgresAgentStorage.open(db, root)
            val mem = InMemoryKodexAgentStorage.empty(root)

            // 1) Empty timeline (headIndex == 0L): returns null on matching clock and throws on mismatch.
            val emptyHead = pg.currentHead()
            assertEquals(emptyHead, mem.currentHead())
            assertEquals(0L, emptyHead.headIndex)
            assertNull(pg.readAskUserAt(AskId(1), emptyHead))
            assertNull(mem.readAskUserAt(AskId(1), emptyHead))
            val wrongEmptyClock = RevertClock(emptyHead.revertClock.value + 1)
            assertFailsWith<RevertClockMismatchException> {
                pg.readAskUserAt(AskId(1), TimelineHead(wrongEmptyClock, 0L))
            }
            db.suspendTransaction {
                exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
                val snap = checkNotNull(agentSnapshotStorage(root) {})
                runBlocking {
                    assertNull(snap.readAskUserAt(AskId(1), emptyHead))
                    assertFailsWith<RevertClockMismatchException> {
                        snap.readAskUserAt(AskId(1), TimelineHead(wrongEmptyClock, 0L))
                    }
                }
            }

            // 2) Populate settings, answered ask A (1), synchronous pending ask B (2), pending ask C (3), withdraw B, append trailing note.
            for (store in listOf<MutableKodexAgentStorage>(pg, mem)) {
                store.commitInitial(store.currentHead().revertClock, listOf(settings), askGetTs(0))
                val askA = store.createAskUser(askGetQuestionArgs("a"), timestamp = askGetTs(10))
                val askB = store.createAskUser(
                    askGetQuestionArgs("b"),
                    timestamp = askGetTs(20),
                    deliveryMode = AskUserDeliveryMode.SynchronousCli,
                )
                store.answerAskUser(askA.askId, askGetAnswerResponse("a", "ok"), timestamp = askGetTs(30))
                store.createAskUser(askGetQuestionArgs("c"), timestamp = askGetTs(40))
                val withdrawn = store.removePendingAskUser(askB.askId, store.currentHead().revertClock, askGetTs(50))
                assertEquals(true, withdrawn)
                store.appendMessageCommit("trailing-progress", timestamp = askGetTs(60))
            }
            val head = pg.currentHead()
            assertEquals(head, mem.currentHead())

            val probeAskIds = listOf(AskId(1), AskId(2), AskId(3), AskId(999))
            for (idx in 0L..head.headIndex) {
                val boundary = TimelineHead(head.revertClock, idx)
                for (askId in probeAskIds) {
                    val expected = mem.readAskUserAt(askId, boundary)
                    val actualPg = pg.readAskUserAt(askId, boundary)
                    assertEquals(expected, actualPg, "PostgresAgentStorage mismatch at headIndex=$idx askId=$askId")
                }
            }
            // Ask B existed before withdrawal (commit 3..5) and is absent from latest snapshot (commit 6..head).
            assertEquals(AskId(2), pg.readAskUserAt(AskId(2), TimelineHead(head.revertClock, 5L))?.askId)
            assertNull(pg.readAskUserAt(AskId(2), head))

            // 3) Repeatable-read agentSnapshotStorage matches InMemory and clamps upperBound to snapshot.headIndex.
            db.suspendTransaction {
                exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
                val snap = checkNotNull(agentSnapshotStorage(root) {})
                val postSnapAsk = AskUserEntry(AskId(50), askGetQuestionArgs("after-snap"), createdAt = askGetTs(90))
                AgentCommitsTable.insert {
                    it[agentId] = root.value
                    it[commitIndex] = head.headIndex + 1L
                    it[partIndex] = 0
                    it[commitType] = CommitType.SnapshotAskUser.wireName
                    it[createdAt] = askGetTs(90)
                    it[payload] = AskUserSnapshot(listOf(postSnapAsk)).encodePayloadJson(OpenAiJsonCodec)
                }
                runBlocking {
                    for (idx in 0L..head.headIndex) {
                        val boundary = TimelineHead(head.revertClock, idx)
                        for (askId in probeAskIds) {
                            assertEquals(
                                mem.readAskUserAt(askId, boundary),
                                snap.readAskUserAt(askId, boundary),
                                "agentSnapshotStorage mismatch at headIndex=$idx askId=$askId",
                            )
                        }
                    }
                    // Passing headIndex beyond snap's captured headIndex must still clamp to snapshot.headIndex.
                    val beyond = TimelineHead(head.revertClock, head.headIndex + 1L)
                    assertNull(snap.readAskUserAt(AskId(50), beyond))
                    assertEquals(mem.readAskUserAt(AskId(1), head), snap.readAskUserAt(AskId(1), beyond))

                    val wrongClock = RevertClock(head.revertClock.value + 1)
                    assertFailsWith<RevertClockMismatchException> {
                        snap.readAskUserAt(AskId(1), TimelineHead(wrongClock, 0L))
                    }
                    assertFailsWith<RevertClockMismatchException> {
                        snap.readAskUserAt(AskId(1), TimelineHead(wrongClock, head.headIndex))
                    }
                }
                exec("DELETE FROM agent_commits WHERE agent_id = ${root.value} AND commit_index = ${head.headIndex + 1L}")
            }

            // 4) Standalone revertClock mismatch fails on headIndex == 0L and headIndex > 0L.
            val wrongClock = RevertClock(head.revertClock.value + 1)
            assertFailsWith<RevertClockMismatchException> {
                pg.readAskUserAt(AskId(1), TimelineHead(wrongClock, 0L))
            }
            assertFailsWith<RevertClockMismatchException> {
                pg.readAskUserAt(AskId(1), TimelineHead(wrongClock, head.headIndex))
            }

            // 5) Same-commit multi-part Snapshot.AskUser (picks max part_index) and duplicate ask_id within entries (picks first ordinal).
            val partCommitIndex = head.headIndex + 1L
            val part0Only = AskUserEntry(AskId(70), askGetQuestionArgs("part0"), createdAt = askGetTs(100))
            val dupFirst = AskUserEntry(AskId(71), askGetQuestionArgs("dup-first", "First?"), createdAt = askGetTs(101))
            val dupSecond = AskUserEntry(AskId(71), askGetQuestionArgs("dup-second", "Second?"), createdAt = askGetTs(102))
            db.transaction {
                AgentCommitsTable.insert {
                    it[agentId] = root.value
                    it[commitIndex] = partCommitIndex
                    it[partIndex] = 0
                    it[commitType] = CommitType.SnapshotAskUser.wireName
                    it[createdAt] = askGetTs(100)
                    it[payload] = AskUserSnapshot(listOf(part0Only)).encodePayloadJson(OpenAiJsonCodec)
                }
                AgentCommitsTable.insert {
                    it[agentId] = root.value
                    it[commitIndex] = partCommitIndex
                    it[partIndex] = 1
                    it[commitType] = CommitType.SnapshotAskUser.wireName
                    it[createdAt] = askGetTs(101)
                    it[payload] = AskUserSnapshot(listOf(dupFirst, dupSecond)).encodePayloadJson(OpenAiJsonCodec)
                }
            }
            val partHead = pg.currentHead()
            assertEquals(partCommitIndex, partHead.headIndex)
            val latestViaLastCommits = pg.getLastCommitsIn(
                1L..partHead.headIndex,
                setOf(CommitType.SnapshotAskUser),
                limit = 1,
                expectedRevertClock = partHead.revertClock,
            ).lastOrNull()?.commit as? AskUserSnapshot
            assertEquals(AskUserSnapshot(listOf(dupFirst, dupSecond)), latestViaLastCommits)
            assertNull(pg.readAskUserAt(AskId(70), partHead))
            assertEquals(dupFirst, pg.readAskUserAt(AskId(71), partHead))
            db.suspendTransaction {
                exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
                val snap = checkNotNull(agentSnapshotStorage(root) {})
                runBlocking {
                    assertNull(snap.readAskUserAt(AskId(70), partHead))
                    assertEquals(dupFirst, snap.readAskUserAt(AskId(71), partHead))
                }
            }
            val dupMem = InMemoryKodexAgentStorage.importCommits(
                agentId = root,
                commits = listOf(IndexedAgentCommit(1L, AskUserSnapshot(listOf(dupFirst, dupSecond)), askGetTs(101), 0)),
            )
            assertEquals(dupFirst, dupMem.readAskUserAt(AskId(71), dupMem.currentHead()))
        }
    }

    test("readAskUserAt does not decode unrelated corrupt entries in the same Snapshot.AskUser") {
        withAskGetPgDatabase("askgetcorrupt") { db, root, settings ->
            val pg = PostgresAgentStorage.open(db, root)
            pg.commitInitial(pg.currentHead().revertClock, listOf(settings), askGetTs(0))
            val initialHead = pg.currentHead()

            val validAnsweredA = AskUserEntry(
                askId = AskId(1),
                questions = askGetQuestionArgs("a1", "Valid answered question A?"),
                answer = AskUserAnswer(
                    response = askGetAnswerResponse("a1", "approved"),
                    answeredAt = askGetTs(15),
                    resolvedEpoch = initialHead.revertClock,
                ),
                createdAt = askGetTs(10),
                deliveryMode = AskUserDeliveryMode.SteerTurn,
            )
            val corruptTemplateB = AskUserEntry(
                askId = AskId(2),
                questions = askGetQuestionArgs("b2", "Corrupt unrelated question B?"),
                createdAt = askGetTs(20),
                deliveryMode = AskUserDeliveryMode.SteerTurn,
            )

            val validJsonA = OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), validAnsweredA).jsonObject
            val corruptJsonB = JsonObject(
                OpenAiJsonCodec.encodeToJsonElement(AskUserEntry.serializer(), corruptTemplateB).jsonObject +
                    ("questions" to buildJsonObject { put("corrupt", true) }),
            )

            // Confirm entry B strictly fails decoding if touched.
            assertFailsWith<SerializationException> {
                OpenAiJsonCodec.decodeFromString(AskUserEntry.serializer(), corruptJsonB.toString())
            }

            val snapshotPayload = buildJsonObject {
                put("type", "Snapshot.AskUser")
                put("entries", JsonArray(listOf(validJsonA, corruptJsonB)))
            }.toString()

            val snapshotIndex = initialHead.headIndex + 1L
            db.transaction {
                AgentCommitsTable.insert {
                    it[agentId] = root.value
                    it[commitIndex] = snapshotIndex
                    it[partIndex] = 0
                    it[commitType] = CommitType.SnapshotAskUser.wireName
                    it[createdAt] = askGetTs(30)
                    it[payload] = snapshotPayload
                }
            }
            val head = pg.currentHead()
            assertEquals(snapshotIndex, head.headIndex)

            // Full-snapshot fetch still fails because it decodes every entry in the snapshot.
            assertFailsWith<SerializationException> {
                pg.getLastCommitsIn(1L..head.headIndex, setOf(CommitType.SnapshotAskUser), 1, head.revertClock)
            }

            suspend fun verifyZeroDecode(storage: KodexAgentStorage, label: String) {
                assertEquals(validAnsweredA, storage.readAskUserAt(AskId(1), head), "$label: entry A must decode cleanly")
                assertNull(storage.readAskUserAt(AskId(999), head), "$label: absent ask must return null with 0 decodes")
                assertFailsWith<SerializationException>("$label: targeting corrupt entry B must still fail decoding") {
                    storage.readAskUserAt(AskId(2), head)
                }
            }

            verifyZeroDecode(pg, "PostgresAgentStorage")
            db.suspendTransaction {
                exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
                val snap = checkNotNull(agentSnapshotStorage(root) {})
                runBlocking {
                    verifyZeroDecode(snap, "agentSnapshotStorage")
                }
            }
        }
    }
}
