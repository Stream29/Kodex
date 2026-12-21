package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.readAgentCommits
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.CallerIdentity

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent.NoSteer.ProgressNote
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.cli.server.core.CliAgentSnapshot
import io.github.stream29.kodex.cli.server.core.CliContext
import io.github.stream29.kodex.cli.server.core.CliCoreBackend
import io.github.stream29.kodex.cli.server.core.CliEngine
import io.github.stream29.kodex.cli.server.core.CliMediaGateway
import io.github.stream29.kodex.cli.server.core.CliMediaFiles
import io.github.stream29.kodex.cli.server.core.CliMediaTarget
import io.github.stream29.kodex.cli.server.core.CliHandlers
import io.github.stream29.kodex.cli.server.core.CliResult
import io.github.stream29.kodex.cli.server.core.registerCoreSessionAndAgentCommands
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.agentsession.toAgentStateValue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

// Fail on unexpected I/O, including attempts to contact providers or a real environment.
internal val unusedPorts = Proxy.newProxyInstance(
    CliCoreBackend::class.java.classLoader, arrayOf(CliCoreBackend::class.java),
) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as CliCoreBackend

internal fun CliCoreBackend.testMedia(files: Map<String, String>) = CliMediaGateway(this, object : CliMediaFiles {
    override suspend fun read(target: CliMediaTarget, path: String, maxBytes: Long): ByteArray? =
        files.getValue(path).encodeToByteArray().takeIf { it.size <= maxBytes }
    override suspend fun save(target: CliMediaTarget, homeRelativePath: String, bytes: ByteArray): String = error("Unexpected write")
})

internal fun CliCoreBackend.engine(files: Map<String, String> = emptyMap()) = CliEngine(
    CliHandlers().apply { registerCoreSessionAndAgentCommands(this@engine) }, testMedia(files),
)

internal fun cliTestContext(vararg args: String, caller: AgentId? = null): CliContext {
    val credential = BusinessCredential(BusinessCredentialKey.Device("test"), null, null) { true }
    val identity = if (caller == null) CallerIdentity.OperatorBearer(credential)
    else CallerIdentity.AgentCli(AgentCliHostKey(caller, "invocation", EnvironmentId("test")), credential)
    val request = CliInvocation.Command(args.toList(), cwd = "/work")
    return CliContext(identity, request)
}

internal suspend fun CliEngine.runCliText(
    vararg args: String, caller: AgentId? = null, exit: Int = 0,
): String {
    val result = assertIs<CliResult.Text>(execute(cliTestContext(*args, caller = caller)))
    assertEquals(exit, result.exitCode, result.body)
    return result.body
}

private suspend fun CliEngine.runCommand(
    vararg args: String, caller: AgentId? = null, exit: Int = 0,
): JsonObject {
    val body = runCliText(*args, caller = caller, exit = exit)
    if (exit == 2) return JsonObject(emptyMap())
    val envelope = Json.parseToJsonElement(body).jsonObject
    assertEquals(JsonPrimitive(exit == 0), envelope["ok"])
    return envelope.getValue(if (exit == 0) "result" else "error").jsonObject
}

val agentCliCommitTest by testSuite {
    test("commit takes one atomic progress snapshot and rejects invalid input before calling the backend") {
        val caller = AgentId(7)
        val notes = mutableListOf<ProgressNote>()
        val snapshot = """[{"step":"Review","status":"in_progress"}]"""
        val large = "界".repeat(22_000)
        val engine = object : CliCoreBackend by unusedPorts {
            override suspend fun appendMessageCommit(agentId: AgentId, message: String, todo: List<PlanItemArg>?): IndexedAgentCommit {
                assertEquals(caller, agentId)
                val note = ProgressNote(message, todo = todo)
                notes += note
                return IndexedAgentCommit(notes.size.toLong(), note, Instant.fromEpochSeconds(0))
            }
        }.engine(mapOf("todo" to snapshot, "empty" to "", "blank" to " ", "nul" to "[]\u0000", "large" to large))
        suspend fun commit(vararg args: String, exit: Int = 0) =
            engine.runCommand("agent", "commit", *args, caller = caller, exit = exit)
        val result = commit("-m", "--file")
        assertEquals(setOf("agent_id", "commit_index", "created_at"), result.keys)
        assertEquals(JsonPrimitive(1), result["commit_index"])
        commit("-a", "7", "-m", "inline", "--todo", snapshot)
        commit("--message=file", "--file=todo")
        engine.runCommand("agent", "commit", "--agent=7", "-m", "clear", "--todo=[]")
        val todo = listOf(PlanItemArg("Review", StepStatus.InProgress))
        val expected = listOf(
            ProgressNote("--file"), ProgressNote("inline", todo = todo),
            ProgressNote("file", todo = todo), ProgressNote("clear", todo = emptyList()),
        )
        assertEquals(expected, notes)
        engine.runCommand("agent", "commit", "-m", "missing target", exit = 2)
        commit("--agent=8", "-m", "other", "--file=never-read", exit = 2)
        commit("--file=never-read", exit = 2)
        commit("-m", "both", "--file=never-read", "--todo=[]", exit = 2)
        for (file in listOf("empty", "blank", "nul", "large")) commit("-m", "bad", "--file=$file", exit = 2)
        for (message in listOf(" ", "a\u0000b", large)) commit("-m", message, exit = 2)
        for (source in listOf(
            "null", "{}", "[", "[1]", "[{}]", large, """[{"step":1,"status":"pending"}]""",
            """[{"step":" ","status":"pending"}]""", """[{"step":"\u0000","status":"pending"}]""",
            """[{"step":"x","status":"pending","extra":true}]""", """[{"step":"x","status":"done"}]""",
            snapshot.dropLast(1) + "," + snapshot.drop(1),
        )) commit("-m", "bad", "--todo", source, exit = 2)
        assertEquals(expected, notes)
    }
}

val agentCliSpawnTest by testSuite {
    test("caller identity selects a child unless --root or session spawn is used") {
        val roots = mutableListOf<SessionSpawnRequest>()
        val children = mutableListOf<SubagentSpawnRequest>()
        val submitted = mutableListOf<Pair<AgentId, List<ContentItem>>>()
        val engine = object : CliCoreBackend by unusedPorts {
            override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult {
                roots += request
                return SessionSpawnResult.Created(AgentId(10 + roots.size), "", RevertClock(1))
            }

            override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult {
                children += request
                return SubagentSpawnResult.Created(AgentId(1), request.source.agentId, AgentId(3))
            }

            override suspend fun submitAgentMessage(
                agentId: AgentId, commandId: String, content: List<ContentItem>, expectedInvocationId: String?,
            ): TurnControlAccepted {
                submitted += agentId to content
                return TurnControlAccepted(commandId)
            }
        }.engine(mapOf("blank" to " ", "task" to "task"))
        val parent = AgentId(2)
        engine.runCommand("agent", "spawn", "--message=task", caller = parent, exit = 2)
        engine.runCommand("agent", "spawn", "--name=worker", caller = parent, exit = 2)
        engine.runCommand("agent", "spawn", "--name=worker", "--file=blank", caller = parent, exit = 2)
        val child = engine.runCommand("agent", "spawn", "--name=worker", "--file=task", caller = parent)
        assertEquals("task", children.single().message)
        assertEquals("worker", children.single().name)
        assertEquals(JsonPrimitive("Subagent"), child["session_type"])
        assertEquals(JsonPrimitive(2), child["parent_agent_id"])
        assertEquals(JsonPrimitive(1), child["root_agent_id"])
        assertEquals(JsonPrimitive(3), child["agent_id"])
        assertEquals(JsonPrimitive(true), child["submitted"])
        assertEquals(JsonPrimitive("agent:3:completed"), child["completion_event_id"])

        val root = engine.runCommand("agent", "spawn")
        assertEquals(JsonNull, root["parent_agent_id"])
        assertEquals(JsonPrimitive("Root.Active"), root["session_type"])
        assertEquals(JsonPrimitive(11), root["agent_id"])
        assertEquals(root["agent_id"], root["root_agent_id"])
        assertEquals(JsonPrimitive("agent:11:completed"), root["completion_event_id"])
        assertEquals(JsonPrimitive(false), root["submitted"])
        assertEquals(SessionSpawnRequest(), roots.single())
        val named = engine.runCommand("agent", "spawn", "--root", "--name= Title ", "--message=begin", caller = parent)
        assertEquals(JsonPrimitive(true), named["submitted"])
        assertEquals("Title", roots[1].name)
        assertEquals(parent, roots[1].source?.agentId)
        assertEquals("invocation", roots[1].source?.invocationId)
        assertEquals(AgentId(12), submitted.single().first)
        assertEquals(listOf<ContentItem>(ContentItem.InputText("begin")), submitted.single().second)
        engine.runCommand("session", "spawn", "--name=compat", caller = parent)
        assertEquals("compat", roots[2].name)
        assertEquals(parent, roots[2].source?.agentId)
    }
}

private fun PostgresKodexSessionRepository.cli(): CliEngine {
    val sessions = this
    return object : CliCoreBackend by unusedPorts {
        override val clock: Clock get() = Clock.System
        override suspend fun getEnvironments() = emptyList<EnvironmentDescriptor>()
        override suspend fun getEnvironmentsForCwdDisplay() = emptyList<EnvironmentDescriptor>()
        override suspend fun getProviderCatalogs() = emptyList<io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry>()
        override suspend fun listProviders() = emptyList<io.github.stream29.kodex.app.settings.contract.ProviderSummary>()
        override suspend fun listAgents(query: AgentCatalogQuery) = sessions.listAgents(query)
        override suspend fun isRootAgent(agentId: AgentId) = sessions.isRootAgent(agentId)
        override suspend fun renameAgent(agentId: AgentId, name: String) = sessions.renameAgent(agentId, name)
        override suspend fun renameSession(rootAgentId: AgentId, name: String) = sessions.renameSession(rootAgentId, name)
        override suspend fun readAgentCommits(
            agentId: AgentId, types: Set<CommitType>, from: Long, to: Long?,
            first: Int?, last: Int?, expectedEpoch: RevertClock?,
        ) = sessions.readAgentCommits(agentId, types, from, to, first, last, expectedEpoch)

        override suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot {
            val storage = checkNotNull(sessions.getAgentStorage(agentId))
            val head = storage.currentHead()
            return CliAgentSnapshot(
                latestIndex = head.headIndex,
                settings = storage.getSettingsAt(head.headIndex).copy(name = sessions.getAgentName(agentId).orEmpty()),
                state = checkNotNull(sessions.readAgentState(agentId)).toAgentStateValue(),
                lifecycle = if (isRootAgent(agentId)) sessions.getEntry(agentId).lifecycle else null,
                revertClock = head.revertClock,
            )
        }
    }.engine()
}

val postgresAgentCliTest by testSuite(
    testConfig = if (System.getenv("KODEX_TEST_PG_DATABASE") == null) TestConfig.disable() else TestConfig,
) {
    test("directory filters before pagination and sorts by activity, then descending ID, nulls last") {
        withAgentTree { db, sessions, root, child ->
            val engine = sessions.cli()
            val settings = PostgresAgentStorage.open(db, root).getSettingsAt(1L)
            suspend fun create(name: String) = sessions.create(settings.cwd, settings.runner.providerConfig, name)
            val scheduled = create("scheduled")
            val archived = create("archived")
            val empty = create("empty")
            val grandchild = sessions.createChild(child, settings.cwd, settings.runner.providerConfig).agentId
            val time = Instant.fromEpochSeconds(2)
            val storage = PostgresAgentStorage.open(db, scheduled)
            storage.commitInitial(storage.currentHead().revertClock, listOf(settings), time)
            PostgresAgentStorage.open(db, root).appendMessageCommit("tie", timestamp = time)
            db.transaction { exec("UPDATE agents SET session_type = 'Root.Scheduled' WHERE agent_id = ${scheduled.value}") }
            sessions.archiveSession(archived)
            suspend fun page(vararg args: String) = engine.runCommand("agent", "list", *args)
            fun JsonObject.ids() = getValue("items").jsonArray.map { it.jsonObject.getValue("agent_id").jsonPrimitive.content }
            assertEquals(listOf(scheduled, root, empty).map { it.toString() }, page().ids())
            assertEquals(listOf(scheduled, root, empty), sessions.listEntries(false).map { it.rootAgentId })
            val first = page("--limit=1")
            assertEquals(listOf(scheduled.toString()), first.ids())
            assertEquals(JsonPrimitive(true), first["has_more"])
            val last = page("--limit=2", "--offset=1")
            assertEquals(listOf(root.toString(), empty.toString()), last.ids())
            assertEquals(JsonPrimitive(false), last["has_more"])
            assertEquals(listOf(child.toString()), page("--parent=$root").ids())
            assertEquals(emptyList(), page("--parent=$root", "--types=Root.Active").ids())
            assertEquals(listOf(archived.toString()), page("--types=Root.Archived").ids())
            assertEquals(listOf(child, grandchild).map { it.toString() }, page("--types=Subagent").ids())
            val nested = page("--parent=$child", "--types=Subagent,Root.Active").getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(root.value), nested["root_agent_id"])
            assertEquals(JsonPrimitive(child.value), nested["parent_agent_id"])
            assertEquals(listOf(scheduled, archived).map { it.toString() }, page("--types=Root.Scheduled", "--types=Root.Archived").ids())
            assertEquals(JsonPrimitive("Root.Scheduled"), engine.runCommand("agent", "status", "--agent=$scheduled")["session_type"])
        }
    }

    test("status identifies roots and children; only agent rename accepts children without changing history") {
        withAgentTree { db, sessions, root, child ->
            val engine = sessions.cli()
            for ((id, type) in listOf(root to "Root.Active", child to "Subagent")) {
                val storage = PostgresAgentStorage.open(db, id)
                val before = storage.currentHead()
                engine.runCommand("agent", "rename", "--agent=$id", "--name= renamed-$id ")
                val status = engine.runCommand("agent", "status", "--agent=$id")
                assertEquals(JsonPrimitive(type), status["session_type"])
                assertEquals(JsonPrimitive("renamed-$id"), status["name"])
                assertEquals(id == root, "lifecycle" in status)
                assertEquals(before, storage.currentHead())
            }
            val error = engine.runCommand("session", "rename", "--agent=$child", "--name=invalid", exit = 1)
            assertEquals(JsonPrimitive("target_not_found"), error["code"])
            assertEquals("renamed-$child", sessions.getAgentName(child))
            sessions.archiveSession(root)
            assertIs<SessionLifecycle.Archived>(sessions.getEntry(root).lifecycle)
            assertEquals(JsonPrimitive("Root.Archived"), engine.runCommand("agent", "status", "--agent=$root")["session_type"])
        }
    }

    test("read preserves groups, payloads and parts, clips the selected end and fences empty reads") {
        withAgentTree { db, sessions, _, child ->
            val engine = sessions.cli()
            val storage = PostgresAgentStorage.open(db, child)
            val turn = storage.beginTurn().second
            val middle = storage.commitIfAt(
                turn.revertClock, turn.turnClock, turn.mainTrackIndex,
                listOf(ProgressNote("one"), ProgressNote("two")),
            )
            assertTrue(storage.stopTurn(turn.turnClock))
            val end = storage.appendMessageCommit("end").commitIndex
            suspend fun read(vararg args: String, exit: Int = 0) =
                engine.runCommand("agent", "read", "--agent=$child", *args, exit = exit)
            fun JsonObject.indices() = getValue("groups").jsonArray.map { it.jsonObject["commit_index"] }
            val first = read("--first=2", "--expected-epoch=${turn.revertClock.value}")
            assertEquals(listOf(JsonPrimitive(1), JsonPrimitive(middle)), first.indices())
            assertEquals(JsonPrimitive(true), first["has_more"])
            val last = read("--last=2")
            assertEquals(listOf(JsonPrimitive(middle), JsonPrimitive(end)), last.indices())
            assertEquals(JsonPrimitive(true), last["has_more"])
            val group = read("--from=$middle", "--to=$middle").getValue("groups").jsonArray.single().jsonObject
            val rows = group.getValue("commits").jsonArray.map { it.jsonObject }
            assertEquals(listOf(JsonPrimitive(0), JsonPrimitive(1)), rows.map { it["part_index"] })
            assertTrue(rows.all { it["commit_type"] == JsonPrimitive("IndexEvent.NoSteer") })
            assertEquals(listOf("one", "two"), rows.map { it.getValue("payload").jsonObject.getValue("message").jsonPrimitive.content })
            val filtered = read("--types=IndexEvent.NoSteer", "--first=1", "--to=999")
            assertEquals(listOf(JsonPrimitive(middle)), filtered.indices())
            assertEquals(JsonPrimitive(end), filtered["to"])
            assertEquals(JsonPrimitive(true), filtered["has_more"])
            assertEquals(JsonPrimitive(false), read("--from=999")["has_more"])
            val reverted = storage.revertTo(turn.revertClock, turn.turnClock, 0L, resume = false)
            val empty = read("--expected-epoch=${reverted.revertClock.value}")
            assertTrue(empty.indices().isEmpty())
            assertEquals(JsonPrimitive(0), empty["head_index"])
            assertEquals(JsonPrimitive(false), empty["has_more"])
            val error = read("--expected-epoch=${turn.revertClock.value}", exit = 1)
            assertEquals(JsonPrimitive("revert_clock_mismatch"), error["code"])
            assertTrue("kodex agent status" in error.getValue("message").jsonPrimitive.content)
        }
    }
}
