@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.rpc.models.AgentReopenReceipt
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.utils.rpcexception.SessionHasSchedules
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.backend.AcpClientConfigConflict
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.app.cloudbackend.AgentCliHostKey
import io.github.stream29.kodex.app.cloudbackend.BusinessCredential
import io.github.stream29.kodex.app.cloudbackend.BusinessCredentialKey
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.CallerIdentity
import io.github.stream29.kodex.app.cloudbackend.EnvironmentShellResolver
import io.github.stream29.kodex.app.cloudbackend.EnvironmentShellState
import io.github.stream29.kodex.app.cloudbackend.InvalidEnvironmentConnectRequest
import io.github.stream29.kodex.app.cloudbackend.globalMarkerOutcome
import io.github.stream29.kodex.app.cloudbackend.globalOutcome
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessWireException
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.FindOperation
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenOperation
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchQuery
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.SearchResponseLength
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.AgentCompletionReceipt
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val cliCoreCommandMatrixTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("tool list and --help render built-in commands, group summaries, and non-reserved MCP servers") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)

        val rootHelp = assertIs<CliResult.Text>(engine.execute(operatorContext(emptyList())))
        assertEquals(0, rootHelp.exitCode)
        assertContains(rootHelp.body, "Usage: kodex")
        assertContains(rootHelp.body, "environment")
        assertContains(rootHelp.body, "terminal")
        assertContains(rootHelp.body, "agent")
        assertContains(rootHelp.body, "docs-mcp")
        assertFalse("  agent  MCP server" in rootHelp.body)

        val list = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("tool", "list"))))
        assertEquals(0, list.exitCode)
        assertContains(list.body, "kodex environment list\t")
        assertContains(list.body, "kodex terminal read\t")
        assertContains(list.body, "kodex docs-mcp\tDocs MCP server")
        assertFalse("kodex agent\tMCP" in list.body)
        assertFalse("kodex config\t" in list.body)
    }

    test("environment list, connect, rename, and remove preserve public names and never leak raw IDs") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)

        val list = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("environment", "list"))))
        assertEquals(0, list.exitCode)
        assertFalse("env-raw-1" in list.body)
        assertFalse("env-raw-tomb" in list.body)
        val rows = Json.parseToJsonElement(list.body).jsonArray
        val activeRow = rows.single { it.jsonObject["env_name"]?.jsonPrimitive?.content == "workstation" }.jsonObject
        assertEquals("online", activeRow["status"]?.jsonPrimitive?.content)
        val tombRow = rows.single { it.jsonObject["status"]?.jsonPrimitive?.content == "revoked" }.jsonObject
        assertEquals("name_unavailable", tombRow["cwd_unusable_reason"]?.jsonPrimitive?.content)

        val connect = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("environment", "connect", "--name", "laptop", "--foreground"))),
        )
        assertEquals(0, connect.exitCode)
        val connectJson = Json.parseToJsonElement(connect.body).jsonObject
        assertEquals("laptop", connectJson["display_name"]?.jsonPrimitive?.content)
        assertTrue(connectJson["foreground"]?.jsonPrimitive?.boolean == true)

        val rename = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("environment", "rename", "workstation", "studio"))),
        )
        assertEquals(0, rename.exitCode)
        assertEquals("studio", Json.parseToJsonElement(rename.body).jsonObject["env_name"]?.jsonPrimitive?.content)

        val remove = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("environment", "remove", "studio"))),
        )
        assertEquals(0, remove.exitCode)
        assertTrue(Json.parseToJsonElement(remove.body).jsonObject["removed"]?.jsonPrimitive?.boolean == true)
    }

    test("terminal spawn, list, details, read, write, and kill use opaque EnvironmentTerminalRef") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)
        val ref = FakeCliCoreBackend.SampleTerminalRef.value

        val expectedExitedEventId = DynamicEventId.Exited(FakeCliCoreBackend.SampleTerminalRef).encode()
        val spawned = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("terminal", "spawn", "--env", "workstation", "--cwd", "/repo", "--timeout", "3", "--no-tty", "--no-notify", "echo hi"))),
        )
        assertEquals(0, spawned.exitCode)
        val spawnedJson = Json.parseToJsonElement(spawned.body).jsonObject
        assertEquals(ref, spawnedJson["ref"]?.jsonPrimitive?.content)
        assertEquals(expectedExitedEventId, spawnedJson["exited_event_id"]?.jsonPrimitive?.content)
        assertEquals(3L, fake.lastTerminalSpawn?.timeoutSeconds)
        assertEquals(false, fake.lastTerminalSpawn?.tty)
        assertEquals(false, fake.lastTerminalSpawn?.notifyOnExit)

        val spawnedFromStdin = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("terminal", "spawn", "--env", "workstation", "--stdin"), stdin = "echo from stdin")),
        )
        assertEquals(0, spawnedFromStdin.exitCode)
        assertEquals("echo from stdin", fake.lastTerminalSpawn?.command)
        assertEquals(10L, fake.lastTerminalSpawn?.timeoutSeconds)

        val badSpawn = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("terminal", "spawn", "--env", "workstation", "--stdin", "echo conflict"), stdin = "x")),
        )
        assertEquals(2, badSpawn.exitCode)

        val listed = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("terminal", "list", "-e", "workstation"))))
        assertEquals(0, listed.exitCode)
        val listedArr = Json.parseToJsonElement(listed.body).jsonArray
        assertEquals(1, listedArr.size)
        assertEquals(expectedExitedEventId, listedArr.single().jsonObject["exited_event_id"]?.jsonPrimitive?.content)

        val details = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("terminal", "details", ref))))
        assertEquals(0, details.exitCode)
        val detailsJson = Json.parseToJsonElement(details.body).jsonObject
        assertEquals(ref, detailsJson["ref"]?.jsonPrimitive?.content)
        assertEquals(expectedExitedEventId, detailsJson["exited_event_id"]?.jsonPrimitive?.content)

        val read = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("terminal", "read", ref, "--offset", "0", "--limit", "64"))),
        )
        assertEquals(0, read.exitCode)
        assertEquals(6L, Json.parseToJsonElement(read.body).jsonObject["nextOffset"]?.jsonPrimitive?.content?.toLong())

        val write = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("terminal", "write", ref, "--stdin", "--eof"), stdin = "input-line\n")),
        )
        assertEquals(0, write.exitCode)
        assertEquals("input-line\n", fake.lastTerminalWrite?.chars)
        assertTrue(fake.lastTerminalWrite?.closeInput == true)

        val badWrite = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("terminal", "write", ref, "inline", "--stdin"), stdin = "x")),
        )
        assertEquals(2, badWrite.exitCode)

        val badRef = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("terminal", "details", "not-a-valid-ref"))))
        assertEquals(2, badRef.exitCode)

        val killed = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("terminal", "kill", ref))))
        assertEquals(0, killed.exitCode)
        assertTrue(Json.parseToJsonElement(killed.body).jsonObject["terminated"]?.jsonPrimitive?.boolean == true)
    }

    test("ask create, list, get, and answer project expected_epoch/resolved_event_id, require --expected-epoch, and never fabricate historical null resolved_epoch") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)
        val questionJson = """{"questions":[{"id":"q1","header":"Confirm","question":"Proceed?"}]}"""
        val answerJson = """{"answers":{"q1":{"answers":["yes"]}}}"""
        val expectedEventId = DynamicEventId.Resolved(AgentId(7), RevertClock(1L), AskId(1)).encode()

        val created = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("ask", "create", "--agent", "7", "--json", questionJson))),
        )
        assertEquals(0, created.exitCode)
        val createdObj = Json.parseToJsonElement(created.body).jsonObject
        assertEquals(1, createdObj["ask_id"]?.jsonPrimitive?.int)
        assertEquals(1L, createdObj["expected_epoch"]?.jsonPrimitive?.long)
        assertEquals(expectedEventId, createdObj["resolved_event_id"]?.jsonPrimitive?.content)

        val conflict = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("ask", "create", "--agent", "7", "--json", questionJson, "--stdin"), stdin = questionJson)),
        )
        assertEquals(2, conflict.exitCode)

        val listed = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("ask", "list", "--agent", "7"))))
        assertEquals(0, listed.exitCode)
        val listedArr = Json.parseToJsonElement(listed.body).jsonArray
        assertEquals(1, listedArr.size)
        assertEquals(1L, listedArr.single().jsonObject["expected_epoch"]?.jsonPrimitive?.long)
        assertEquals(expectedEventId, listedArr.single().jsonObject["resolved_event_id"]?.jsonPrimitive?.content)

        val got = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("ask", "get", "--agent", "7", "1"))))
        assertEquals(0, got.exitCode)
        val gotObj = Json.parseToJsonElement(got.body).jsonObject
        assertEquals(1, gotObj["ask_id"]?.jsonPrimitive?.int)
        assertEquals(1L, gotObj["expected_epoch"]?.jsonPrimitive?.long)
        assertEquals(expectedEventId, gotObj["resolved_event_id"]?.jsonPrimitive?.content)

        // Missing --expected-epoch must fail with usage error (exit 2).
        val missingEpoch = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("ask", "answer", "--agent", "7", "1", "--stdin"), stdin = answerJson)),
        )
        assertEquals(2, missingEpoch.exitCode)

        // Wrong --expected-epoch fails with 409 revert_clock_mismatch.
        val wrongEpoch = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("ask", "answer", "--agent", "7", "1", "--expected-epoch", "99", "--stdin"), stdin = answerJson)),
        )
        assertEquals(1, wrongEpoch.exitCode)
        assertEquals(HttpStatusCode.Conflict, wrongEpoch.status)
        assertEquals(
            "revert_clock_mismatch",
            Json.parseToJsonElement(wrongEpoch.body).jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content,
        )

        val answered = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("ask", "answer", "--agent", "7", "1", "--expected-epoch", "1", "--stdin"), stdin = answerJson)),
        )
        assertEquals(0, answered.exitCode)
        assertEquals(HttpStatusCode.OK, answered.status)
        val answerEnvelope = Json.parseToJsonElement(answered.body).jsonObject
        assertTrue(answerEnvelope["ok"]?.jsonPrimitive?.boolean == true)
        val answerResult = answerEnvelope["result"]!!.jsonObject
        assertEquals(7, answerResult["agent_id"]?.jsonPrimitive?.int)
        assertEquals(1, answerResult["ask_id"]?.jsonPrimitive?.int)
        assertEquals(1L, answerResult["expected_epoch"]?.jsonPrimitive?.long)
        assertEquals(expectedEventId, answerResult["resolved_event_id"]?.jsonPrimitive?.content)
        val entryObj = answerResult["entry"]!!.jsonObject
        assertEquals(1L, entryObj["answer"]?.jsonObject?.get("resolved_epoch")?.jsonPrimitive?.long)

        // Historical answered/cancelled entries with resolvedEpoch == null MUST project resolved_event_id = null (never fabricate).
        val legacyQuestions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Legacy", "Old?")))
        val legacyAnswer = AskUserAnswer(
            RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("old")))),
            FakeCliCoreBackend.FixedNow,
            resolvedEpoch = null,
        )
        val legacyCancelled = AskUserCancellation(
            AskUserCancellationReason.WaiterDisconnected,
            FakeCliCoreBackend.FixedNow,
            resolvedEpoch = null,
        )
        fake.asksByAgent.getOrPut(AgentId(7), ::mutableListOf).apply {
            add(AskUserEntry(AskId(2), legacyQuestions, answer = legacyAnswer, createdAt = FakeCliCoreBackend.FixedNow))
            add(AskUserEntry(AskId(3), legacyQuestions, cancelled = legacyCancelled, createdAt = FakeCliCoreBackend.FixedNow))
        }
        val listedWithLegacy = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("ask", "list", "--agent", "7"))))
        assertEquals(0, listedWithLegacy.exitCode)
        val byAskId = Json.parseToJsonElement(listedWithLegacy.body).jsonArray
            .associate { it.jsonObject["ask_id"]!!.jsonPrimitive.int to it.jsonObject }
        assertEquals(expectedEventId, byAskId.getValue(1)["resolved_event_id"]?.jsonPrimitive?.content)
        assertEquals(JsonNull, byAskId.getValue(2)["resolved_event_id"])
        assertEquals(JsonNull, byAskId.getValue(3)["resolved_event_id"])
        assertEquals(1L, byAskId.getValue(2)["expected_epoch"]?.jsonPrimitive?.long)
        assertEquals(1L, byAskId.getValue(3)["expected_epoch"]?.jsonPrimitive?.long)
        fake.omitAnswerEpoch = true
        fake.asksByAgent.getValue(AgentId(7)).add(
            AskUserEntry(AskId(4), legacyQuestions, createdAt = FakeCliCoreBackend.FixedNow),
        )
        val incomplete = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("ask", "answer", "--agent", "7", "4", "--expected-epoch", "1", "--stdin"), stdin = answerJson)),
        )
        val receipt = Json.parseToJsonElement(incomplete.body).jsonObject.getValue("result").jsonObject
        assertEquals(JsonNull, receipt.getValue("resolved_event_id"))
        assertEquals(1L, receipt.getValue("expected_epoch").jsonPrimitive.long)
    }

    test("schedule create, list, list --all, update, delete enforce root target and exclusive triggers") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)

        val created = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("schedule", "create", "--agent", "7", "--delay-seconds", "120", "-d", "ping"))),
        )
        assertEquals(0, created.exitCode)
        val createdSchedule = Json.parseToJsonElement(created.body).jsonObject
        val scheduleId = createdSchedule["schedule_id"]!!.jsonPrimitive.content
        val expectedFireEventId = DynamicEventId.Fired(scheduleId.toLong(), 1L).encode()
        assertEquals(expectedFireEventId, createdSchedule["next_fire_event_id"]?.jsonPrimitive?.content)
        assertEquals(FakeCliCoreBackend.FixedNow.toString(), createdSchedule["trigger_at"]?.jsonPrimitive?.content)
        assertEquals("UTC", createdSchedule["zone_id"]?.jsonPrimitive?.content)
        assertNull(createdSchedule["dead_letter_error"]?.jsonPrimitive?.contentOrNull)

        val listed = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("schedule", "list", "--agent", "7"))))
        assertEquals(0, listed.exitCode)
        val listedSchedule = Json.parseToJsonElement(listed.body).jsonArray.single().jsonObject
        assertEquals(expectedFireEventId, listedSchedule["next_fire_event_id"]?.jsonPrimitive?.content)
        assertEquals("UTC", listedSchedule["zone_id"]?.jsonPrimitive?.content)

        fake.markDeadLetter(scheduleId.toLong(), "invalid trigger")
        val all = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("schedule", "list", "--all"))))
        assertEquals(0, all.exitCode)
        val allRecord = Json.parseToJsonElement(all.body).jsonArray.single().jsonObject["record"]!!.jsonObject
        assertEquals(expectedFireEventId, allRecord["next_fire_event_id"]?.jsonPrimitive?.content)
        assertEquals("UTC", allRecord["zone_id"]?.jsonPrimitive?.content)
        assertEquals("invalid trigger", allRecord["dead_letter_error"]?.jsonPrimitive?.content)

        val conflictList = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("schedule", "list", "--all", "--agent", "7"))),
        )
        assertEquals(2, conflictList.exitCode)

        val nonRoot = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("schedule", "create", "--agent", "99", "--delay-seconds", "60", "-d", "bad"))),
        )
        assertEquals(1, nonRoot.exitCode)
        assertContains(nonRoot.body, "INVALID_SCHEDULE")

        val updated = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("schedule", "update", scheduleId, "--cron", "*/5 * * * *", "-d", "every5"))),
        )
        assertEquals(0, updated.exitCode)
        val updatedSchedule = Json.parseToJsonElement(updated.body).jsonObject
        assertEquals("every5", updatedSchedule["description"]?.jsonPrimitive?.content)
        assertEquals(expectedFireEventId, updatedSchedule["next_fire_event_id"]?.jsonPrimitive?.content)
        assertEquals("UTC", updatedSchedule["zone_id"]?.jsonPrimitive?.content)
        assertNull(updatedSchedule["dead_letter_error"]?.jsonPrimitive?.contentOrNull)
        assertEquals(FakeCliCoreBackend.FixedNow.toString(), updatedSchedule["trigger_at"]?.jsonPrimitive?.content)

        val deleted = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("schedule", "delete", scheduleId))))
        assertEquals(0, deleted.exitCode)
        assertTrue(Json.parseToJsonElement(deleted.body).jsonObject["deleted"]?.jsonPrimitive?.boolean == true)
    }

    test("session and agent commands return deterministic entity receipts, 202 async compact/clear-pending, and reject --session") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)

        val sList = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("session", "list", "--include-archived"))))
        assertEquals(0, sList.exitCode)
        assertTrue(Json.parseToJsonElement(sList.body).jsonObject["ok"]?.jsonPrimitive?.boolean == true)

        val sSpawn = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("session", "spawn", "--cwd", "workstation:/repo", "--message", "hi"))),
        )
        assertEquals(0, sSpawn.exitCode)
        val sSpawnResult = Json.parseToJsonElement(sSpawn.body).jsonObject["result"]!!.jsonObject
        assertEquals(10, sSpawnResult["root_agent_id"]?.jsonPrimitive?.int)
        assertTrue(sSpawnResult["submitted"]?.jsonPrimitive?.boolean == true)

        val legacySession = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("session", "rename", "--session", "10"))),
        )
        assertEquals(2, legacySession.exitCode)
        assertContains(legacySession.body, "Option --session has been removed")

        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("session", "rename", "--agent", "7", "--name", "Renamed")))).exitCode)
        val archived = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("session", "archive", "--agent", "7"))))
        assertEquals(0, archived.exitCode)
        val archivedResult = Json.parseToJsonElement(archived.body).jsonObject["result"]!!.jsonObject
        assertEquals(7, archivedResult["root_agent_id"]?.jsonPrimitive?.int)
        assertTrue(archivedResult["changed"]?.jsonPrimitive?.boolean == true)
        assertEquals("archived", archivedResult["lifecycle"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        val archivedAgain = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("session", "archive", "--agent", "7"))))
        assertEquals(0, archivedAgain.exitCode)
        assertFalse(Json.parseToJsonElement(archivedAgain.body).jsonObject["result"]!!.jsonObject["changed"]!!.jsonPrimitive.boolean)
        val listWithoutArchived = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("session", "list"))))
        assertEquals(0, listWithoutArchived.exitCode)
        assertTrue(Json.parseToJsonElement(listWithoutArchived.body).jsonObject["result"]!!.jsonObject["sessions"]!!.jsonArray.isEmpty())
        val listWithArchived = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("session", "list", "--include-archived"))))
        assertEquals(0, listWithArchived.exitCode)
        val listedRow = Json.parseToJsonElement(listWithArchived.body).jsonObject["result"]!!.jsonObject["sessions"]!!.jsonArray.single().jsonObject
        assertEquals("archived", listedRow["lifecycle"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertFalse("completion_status" in listedRow)
        assertEquals(false, listedRow["has_error"]?.jsonPrimitive?.boolean)
        val unarchived = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("session", "unarchive", "--agent", "7"))))
        assertEquals(0, unarchived.exitCode)
        val unarchivedResult = Json.parseToJsonElement(unarchived.body).jsonObject["result"]!!.jsonObject
        assertTrue(unarchivedResult["changed"]?.jsonPrimitive?.boolean == true)
        assertEquals("active", unarchivedResult["lifecycle"]?.jsonObject?.get("type")?.jsonPrimitive?.content)

        // Archiving a scheduled session is rejected with HTTP 409 session_has_schedules.
        val sched = fake.createSchedule(AgentId(7), ScheduleTriggerSpec.DelaySeconds(300), "keep active")
        val blockedArchive = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("session", "archive", "--agent", "7"))))
        assertEquals(1, blockedArchive.exitCode)
        assertEquals(HttpStatusCode.Conflict, blockedArchive.status)
        assertEquals(
            "session_has_schedules",
            Json.parseToJsonElement(blockedArchive.body).jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content,
        )
        assertTrue(fake.deleteSchedule(sched.scheduleId))

        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("session", "delete", "--agent", "7")))).exitCode)

        val aSpawn = assertIs<CliResult.Text>(
            engine.execute(operatorContext(
                listOf("agent", "spawn", "--name", "worker", "--stdin"),
                stdin = "do subtask",
                agentHeader = "7",
                invocationHeader = "inv-7",
            )),
        )
        assertEquals(0, aSpawn.exitCode)
        val aSpawnResult = Json.parseToJsonElement(aSpawn.body).jsonObject["result"]!!.jsonObject
        assertEquals(7, aSpawnResult["parent_agent_id"]?.jsonPrimitive?.int)
        assertEquals(21, aSpawnResult["agent_id"]?.jsonPrimitive?.int)
        assertEquals(DynamicEventId.Completed(AgentId(21), 0L).encode(), aSpawnResult["completion_event_id"]?.jsonPrimitive?.content)

        val status = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "status", "--agent", "7"))))
        assertEquals(0, status.exitCode)
        val statusResult = Json.parseToJsonElement(status.body).jsonObject["result"]!!.jsonObject
        assertEquals(7, statusResult["agent_id"]?.jsonPrimitive?.int)
        assertEquals("workstation:/repo", statusResult["cwd"]?.jsonPrimitive?.content)
        assertEquals("active", statusResult["lifecycle"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertFalse("completion_status" in statusResult)
        assertEquals(false, statusResult["has_error"]?.jsonPrimitive?.boolean)
        assertEquals(true, statusResult["active"]?.jsonPrimitive?.boolean)
        assertEquals(2L, statusResult["turn_clock"]?.jsonPrimitive?.long)
        assertEquals(DynamicEventId.Stopped(AgentId(7), TurnClock(2L)).encode(), statusResult["current_stop_event_id"]?.jsonPrimitive?.content)
        assertEquals(DynamicEventId.Stopped(AgentId(7), TurnClock(1L)).encode(), statusResult["last_stop_event_id"]?.jsonPrimitive?.content)
        assertEquals(DynamicEventId.Stopped(AgentId(7), TurnClock(3L)).encode(), statusResult["next_stop_event_id"]?.jsonPrimitive?.content)
        assertNull(statusResult["completion_event_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals(950L, statusResult["context_window"]?.jsonObject?.get("effective_window_tokens")?.jsonPrimitive?.content?.toLong())

        val subStatus = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "status", "--agent", "21"))))
        assertEquals(0, subStatus.exitCode)
        val subStatusResult = Json.parseToJsonElement(subStatus.body).jsonObject["result"]!!.jsonObject
        assertEquals(21, subStatusResult["agent_id"]?.jsonPrimitive?.int)
        assertFalse("lifecycle" in subStatusResult)
        assertTrue("completion_status" in subStatusResult)
        assertEquals(DynamicEventId.Completed(AgentId(21), 0L).encode(), subStatusResult["completion_event_id"]?.jsonPrimitive?.content)

        val submit = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("agent", "submit", "--agent", "7", "--message", "next"))),
        )
        assertEquals(0, submit.exitCode)
        assertEquals(HttpStatusCode.Accepted, submit.status)

        val resume = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "resume", "--agent", "7"))))
        assertEquals(0, resume.exitCode)
        assertEquals(HttpStatusCode.Accepted, resume.status)

        val stop = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "stop", "--agent", "7"))))
        assertEquals(0, stop.exitCode)

        val complete = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "complete", "--agent", "21", "--success"))))
        assertEquals(0, complete.exitCode)
        assertEquals(HttpStatusCode.OK, complete.status)
        val completeResult = Json.parseToJsonElement(complete.body).jsonObject["result"]!!.jsonObject
        assertEquals("success", completeResult["outcome"]?.jsonPrimitive?.content)
        assertEquals(DynamicEventId.Completed(AgentId(21), 0L).encode(), completeResult["completion_event_id"]?.jsonPrimitive?.content)
        suspend fun runCompletion(vararg options: String) = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("agent", "complete", "--agent", "21") + options)),
        )
        assertTrue(runCompletion().exitCode != 0)
        assertTrue(runCompletion("--success", "--failure").exitCode != 0)
        val reason = "Failure first line\n" + "complete details ".repeat(200)
        val failed = runCompletion("--failure", "--reason", reason)
        assertEquals(0, failed.exitCode)
        assertEquals(reason, fake.lastCompletionReason)
        assertEquals("failure", Json.parseToJsonElement(failed.body).jsonObject["result"]?.jsonObject?.get("outcome")?.jsonPrimitive?.content)
        val reopened = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "reopen", "--agent", "21"))))
        assertEquals(0, reopened.exitCode)
        assertEquals(
            DynamicEventId.Completed(AgentId(21), 1L).encode(),
            Json.parseToJsonElement(reopened.body).jsonObject["result"]?.jsonObject?.get("completion_event_id")?.jsonPrimitive?.content,
        )

        val rootComplete = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "complete", "--agent", "7", "--success"))))
        assertEquals(1, rootComplete.exitCode)
        val rootCompleteError = Json.parseToJsonElement(rootComplete.body).jsonObject["error"]!!.jsonObject
        assertEquals("invalid_request", rootCompleteError["code"]?.jsonPrimitive?.content)
        assertContains(rootCompleteError["message"]?.jsonPrimitive?.content.orEmpty(), "kodex session archive")

        val rootReopen = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "reopen", "--agent", "7"))))
        assertEquals(1, rootReopen.exitCode)
        val rootReopenError = Json.parseToJsonElement(rootReopen.body).jsonObject["error"]!!.jsonObject
        assertEquals("invalid_request", rootReopenError["code"]?.jsonPrimitive?.content)
        assertContains(rootReopenError["message"]?.jsonPrimitive?.content.orEmpty(), "kodex session unarchive")

        val fork = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "fork", "--agent", "7"))))
        assertEquals(0, fork.exitCode)
        assertEquals(HttpStatusCode.OK, fork.status)
        assertEquals(33, Json.parseToJsonElement(fork.body).jsonObject["result"]?.jsonObject?.get("root_agent_id")?.jsonPrimitive?.int)

        // 202 Accepted for compact and clear-pending with {agent_id, command_id, accepted: true}
        val compact = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "compact", "--agent", "7"))))
        assertEquals(0, compact.exitCode)
        assertEquals(HttpStatusCode.Accepted, compact.status)
        val compactResult = Json.parseToJsonElement(compact.body).jsonObject["result"]!!.jsonObject
        assertEquals(7, compactResult["agent_id"]?.jsonPrimitive?.int)
        assertTrue(compactResult["command_id"]?.jsonPrimitive?.content?.isNotBlank() == true)
        assertTrue(compactResult["accepted"]?.jsonPrimitive?.boolean == true)

        val clearPending = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("agent", "clear-pending", "--agent", "7"))))
        assertEquals(0, clearPending.exitCode)
        assertEquals(HttpStatusCode.Accepted, clearPending.status)
        val clearResult = Json.parseToJsonElement(clearPending.body).jsonObject["result"]!!.jsonObject
        assertEquals(7, clearResult["agent_id"]?.jsonPrimitive?.int)
        assertTrue(clearResult["command_id"]?.jsonPrimitive?.content?.isNotBlank() == true)
        assertTrue(clearResult["accepted"]?.jsonPrimitive?.boolean == true)
    }

    test("agent complete rejects roots and forwards expected invocation only for its own subagent") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)
        val rootHost = FakeCliCoreBackend.SampleHost
        val childHost = rootHost.copy(agentId = AgentId(21), invocationId = "inv-host-21")
        val shellChild = childHost.copy(connectionGeneration = null, terminalId = FakeCliCoreBackend.SampleTerminalRef)
        val command = listOf("agent", "complete", "--success")

        suspend fun checkCompletion(context: CliContext, target: AgentId, invocation: String?) {
            assertEquals(0, assertIs<CliResult.Text>(engine.execute(context)).exitCode)
            assertEquals(target to invocation, fake.lastCompleteCall)
        }

        val rootRejected = assertIs<CliResult.Text>(engine.execute(agentContext(rootHost, command)))
        assertEquals(1, rootRejected.exitCode)
        assertContains(rootRejected.body, "kodex session archive")
        assertNull(fake.lastCompleteCall)

        checkCompletion(agentContext(shellChild, command), shellChild.agentId, shellChild.invocationId)
        checkCompletion(
            agentContext(shellChild, command + listOf("--agent", shellChild.agentId.value.toString())),
            shellChild.agentId, shellChild.invocationId,
        )
        checkCompletion(agentContext(shellChild, command + listOf("--agent", "22")), AgentId(22), null)
        checkCompletion(agentContext(childHost, command), childHost.agentId, childHost.invocationId)
        checkCompletion(operatorContext(command, agentHeader = "21", invocationHeader = "claimed"), AgentId(21), "claimed")
    }

    test("DeepSeek add uses the protocol endpoint or a gateway and never prints the key") {
        for (url in listOf(null, "https://gateway.invalid/base")) {
            val backend = FakeCliCoreBackend()
            val args = listOf("provider", "add-deepseek-responses", "--label", "ds", "--stdin", "--summary-model", "deepseek-v4-pro")
            val result = assertIs<CliResult.Text>(createCliCoreEngine(backend).execute(operatorContext(
                if (url == null) args else args + listOf("--base-url", url), stdin = "synthetic-key\n",
            )))
            assertEquals(0, result.exitCode, result.body)
            assertFalse("synthetic-key" in result.body)
            val provider = backend.listProviders().single { it.label == "ds" }
            assertEquals(ProviderProtocol.DeepSeekResponses, provider.protocol)
            assertEquals(url ?: "https://api.deepseek.com", provider.baseUrl)
            assertEquals(setOf(ProviderCapability.Llm), provider.capabilities)
            assertEquals(ProviderCompactionStrategy.LocalSummary(OpenAiModelId("deepseek-v4-pro")), provider.compactionStrategy)
        }
    }

    test("acp, mcp non-oauth, provider non-oauth, settings, and hook commands execute end-to-end") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)

        // ACP
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("acp", "envs")))).exitCode)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("acp", "client", "list")))).exitCode)
        val acpAdded = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf(
            "acp", "client", "add", "--name", "codex-acp", "--env", "workstation", "--command", "agy", "--arg", "acp", "--default", "mode=fast", "--probe",
        ))))
        assertEquals(0, acpAdded.exitCode)
        assertContains(acpAdded.body, "\"id\":\"acp-1\"")
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("acp", "client", "probe", "--id", "acp-1", "--cwd", "/repo")))).exitCode)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("acp", "client", "delete", "--id", "acp-1")))).exitCode)

        // MCP (non-OAuth)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("mcp", "list")))).exitCode)
        val mcpStatus = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("mcp", "status", "docs-mcp"))))
        assertEquals(0, mcpStatus.exitCode)
        assertContains(mcpStatus.body, "search_docs")
        val mcpAdd = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf(
            "mcp", "add", "git-mcp", "--url", "https://mcp.example.test", "--header", "X-Key=secret", "--description", "Git",
        ))))
        assertEquals(0, mcpAdd.exitCode)
        assertEquals("streamable_http", Json.parseToJsonElement(mcpAdd.body).jsonObject["transport"]?.jsonPrimitive?.content)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("mcp", "disable", "git-mcp")))).exitCode)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("mcp", "enable", "git-mcp")))).exitCode)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("mcp", "reconnect", "git-mcp")))).exitCode)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("mcp", "logout", "git-mcp")))).exitCode)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("mcp", "remove", "git-mcp")))).exitCode)

        // Provider (non-OAuth, masked summaries only; retired --custom-model rejected; new extra-model & model-override flags)
        val provList = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("provider", "list"))))
        assertEquals(0, provList.exitCode)
        assertContains(provList.body, "sk-***1234")
        assertContains(provList.body, "\"generation\"")
        assertContains(provList.body, "\"extraModelIds\"")
        assertContains(provList.body, "\"modelOverrides\"")

        val retiredAdd = assertIs<CliResult.Text>(engine.execute(operatorContext(
            listOf("provider", "add-codex-api", "--label", "relay", "--base-url", "https://relay.example.test/v1", "--stdin", "--custom-model", "gpt-x:128000:90"),
            stdin = "sk-raw-secret-never-echoed\n",
        )))
        assertEquals(2, retiredAdd.exitCode)
        assertContains(retiredAdd.body, "--custom-model has been retired")

        val retiredClear = assertIs<CliResult.Text>(engine.execute(operatorContext(
            listOf("provider", "update", "prov-1", "--clear-custom-models"),
        )))
        assertEquals(2, retiredClear.exitCode)
        assertContains(retiredClear.body, "--clear-custom-models has been retired")

        val provAdd = assertIs<CliResult.Text>(engine.execute(operatorContext(
            listOf(
                "provider", "add-codex-api",
                "--label", "relay",
                "--base-url", "https://relay.example.test/v1",
                "--stdin",
                "--capability", "llm",
                "--extra-model", "gpt-x",
                "--model-override", "gpt-x*:ctx=128k,pct=90,auto_compact=100k",
            ),
            stdin = "sk-raw-secret-never-echoed\n",
        )))
        assertEquals(0, provAdd.exitCode)
        assertFalse("sk-raw-secret-never-echoed" in provAdd.body)
        assertContains(provAdd.body, "gpt-x")
        assertContains(provAdd.body, "128000")
        assertContains(provAdd.body, "100000")

        assertEquals(
            0,
            assertIs<CliResult.Text>(
                engine.execute(
                    operatorContext(
                        listOf(
                            "provider", "update", "prov-1",
                            "--label", "relay-2",
                            "--compaction", "disabled",
                            "--stdin",
                            "--extra-model", "custom-a",
                            "--model-override-json", """[{"pattern":"custom-*","contextWindow":256000}]""",
                        ),
                        stdin = "replacement-key\n",
                    ),
                ),
            ).exitCode,
        )
        assertEquals(
            0,
            assertIs<CliResult.Text>(
                engine.execute(
                    operatorContext(
                        listOf(
                            "provider", "update", "prov-1",
                            "--expected-generation", "1",
                            "--clear-extra-models",
                            "--clear-model-overrides",
                        ),
                    ),
                ),
            ).exitCode,
        )
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("provider", "test", "prov-1")))).exitCode)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("provider", "routing", "--web-search", "prov-1", "--image", "none")))).exitCode)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("provider", "models", "refresh", "prov-1")))).exitCode)
        assertEquals(0, assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("provider", "delete", "prov-1")))).exitCode)

        // Settings
        val settingsGet = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("settings", "get"))))
        assertEquals(0, settingsGet.exitCode)
        val settingsSet = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("settings", "set", "--stdin"), stdin = settingsGet.body)),
        )
        assertEquals(0, settingsSet.exitCode)

        // Hooks
        val hookAdd = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf(
            "hook", "add", "--name", "notify", "--env", "workstation", "--command", "notify-send", "--type", "stop_assistant_message",
        ))))
        assertEquals(0, hookAdd.exitCode)
        val hookList = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("hook", "list", "--scope", "backend"))))
        assertEquals(0, hookList.exitCode)
        assertContains(hookList.body, "notify")
        val hookRemove = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("hook", "remove", "--name", "notify"))))
        assertEquals(0, hookRemove.exitCode)
    }

    test("search forwards queries and page commands to the selected scope without dropping empty groups") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)
        suspend fun search(vararg args: String, stdin: String? = null) = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("search") + args, stdin = stdin)),
        )
        assertEquals(2, search("--domain", "example.com").exitCode)
        assertEquals(2, search("--json", "{}", "--stdin", stdin = "{}").exitCode)
        val query = search("-q", "kodex", "-q", "kotlin", "--domain", "example.com", "--recency", "7")
        assertEquals(0, query.exitCode)
        assertEquals("search-ok\n", query.body)
        assertEquals(0, search("--json", """{"search_query":[{"q":"kotlin"}]}""").exitCode)
        assertEquals(0, search("--json", "{}").exitCode)
        val pages = """{"search_query":[],"open":[{"ref_id":"url","lineno":2}],"find":[{"ref_id":"p","pattern":"x"}],"response_length":"long"}"""
        assertEquals(0, search("--agent", "7", "--stdin", stdin = pages).exitCode)
        assertEquals(
            listOf(
                null to SearchCommands(searchQuery = listOf(
                    SearchQuery("kodex", 7, listOf("example.com")),
                    SearchQuery("kotlin", 7, listOf("example.com")),
                )),
                null to SearchCommands(searchQuery = listOf(SearchQuery("kotlin"))),
                null to SearchCommands(),
                AgentId(7) to SearchCommands(
                    searchQuery = emptyList(),
                    open = listOf(OpenOperation("url", 2)),
                    find = listOf(FindOperation("p", "x")),
                    responseLength = SearchResponseLength.Long,
                ),
            ),
            fake.searchCalls,
        )
    }

    test("search rejects retired and unknown keys before dispatch for both JSON inputs") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)
        for (key in listOf("image_query", "click", "screenshot", "finance", "weather", "sports", "time", "unknown")) {
            val mixed = """{"search_query":[{"q":"private query"}],"$key":[]}"""
            for (context in listOf(
                operatorContext(listOf("search", "--json", """{"$key":null}""")),
                operatorContext(listOf("search", "--agent", "7", "--stdin"), stdin = mixed),
            )) {
                val result = assertIs<CliResult.Text>(engine.execute(context))
                assertEquals(2, result.exitCode, key)
                assertEquals("Invalid SearchCommands JSON.\n", result.body, key)
            }
        }
        assertTrue(fake.searchCalls.isEmpty())
    }

    test("terminal read selects the stream handler when --follow is present") {
        val ref = FakeCliCoreBackend.SampleTerminalRef.value
        val cursor = CliStreamFrame.Cursor(CliResumeCursor.TerminalFollow(ref, 0uL))
        val result = CliStreamFrame.TerminalResult("chunk\n", "", 0)
        val engine = createCliCoreEngine(FakeCliCoreBackend()) {
            followTerminal = { CliResult.Stream(flowOf(cursor, result)) }
        }
        val stream = assertIs<CliResult.Stream>(
            engine.execute(operatorContext(listOf("terminal", "read", "-f", "--", ref))),
        )
        assertEquals(listOf(cursor, result), stream.frames.toList())
    }

    test("cliBusinessFailure keeps bare codes when diagnostic is absent, redacts credentials, and reports acp add --probe partial success") {
        // 1) Bare-code contract remains exact when no diagnostic is present.
        val bare = cliBusinessFailure(BusinessRejected(BusinessErrorCode.FORBIDDEN))
        assertEquals(HttpStatusCode.Forbidden, bare.status)
        assertEquals(1, bare.exitCode)
        assertEquals("FORBIDDEN\n", bare.body)

        // 2) Diagnostic carries HTTP status and redacts embedded credentials.
        val conflict = cliBusinessFailure(
            BusinessRejected(
                code = BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT,
                effect = BusinessEffect.NotApplied,
                message = "Cannot move profile; token=secret-cli-value",
                cause = AcpClientConfigConflict("Cannot move profile; token=secret-cli-value"),
            ),
        )
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertEquals(1, conflict.exitCode)
        assertEquals("ACP_CLIENT_CONFIG_CONFLICT (HTTP 409): Cannot move profile; token=[redacted]\n", conflict.body)

        // 3) Safe BusinessWireException message is preserved cleanly.
        val wireFailure = assertFailsWith<BusinessWireException> {
            BusinessJson.decode(BusinessError.serializer(), """{"code":123}""")
        }
        val wireResult = cliBusinessFailure(
            BusinessRejected(BusinessErrorCode.INVALID_REQUEST, BusinessEffect.NotApplied, cause = wireFailure),
        )
        assertEquals(HttpStatusCode.BadRequest, wireResult.status)
        assertContains(wireResult.body, "INVALID_REQUEST (HTTP 400): ")
        assertContains(wireResult.body, wireFailure.message.orEmpty())

        // 4) globalOutcome vs globalMarkerOutcome preserve structured session/agent domain exceptions.
        val translatedMarker = assertFailsWith<BusinessRejected> {
            globalMarkerOutcome {
                throw IllegalArgumentException("bad connect request", InvalidEnvironmentConnectRequest())
            }
        }
        assertEquals(BusinessErrorCode.INVALID_REQUEST, translatedMarker.code)
        assertEquals("bad connect request", translatedMarker.message)
        assertFailsWith<SessionHasSchedules> {
            globalMarkerOutcome { throw SessionHasSchedules() }
        }
        val translatedSession = assertFailsWith<BusinessRejected> {
            globalOutcome { throw SessionHasSchedules() }
        }
        assertEquals(BusinessErrorCode.SESSION_HAS_SCHEDULES, translatedSession.code)

        // 5) `acp client add --id ... --arg ... --probe` reports partial success when probe fails.
        var savedArgs: List<String>? = null
        var probeMode = "rejected"
        val delegateBackend = FakeCliCoreBackend()
        val partialBackend = object : CliCoreBackend by delegateBackend {
            override suspend fun upsertAcpClientConfig(
                id: String?,
                name: String,
                environmentId: String,
                command: String,
                args: List<String>,
                defaults: Map<String, String>,
            ): AcpClientConfig {
                if (name == "Conflict") {
                    throw BusinessRejected(
                        BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT,
                        BusinessEffect.NotApplied,
                        message = "Changing the environment of ACP client '$id' requires creating a new ACP client configuration.",
                    )
                }
                savedArgs = args
                return delegateBackend.upsertAcpClientConfig(id, name, environmentId, command, args, defaults)
            }

            override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?): AcpClientConfig = when (probeMode) {
                "rejected" -> throw BusinessRejected(
                    BusinessErrorCode.UNAVAILABLE,
                    BusinessEffect.NotApplied,
                    message = "Environment 'workstation' is offline.",
                )
                else -> throw IllegalStateException("bridge transport crash; token=never-leak-probe")
            }
        }
        val engine = createCliCoreEngine(partialBackend)

        val partialRejected = assertIs<CliResult.Text>(
            engine.execute(
                operatorContext(
                    listOf(
                        "acp", "client", "add",
                        "--id", "acp-edit",
                        "--name", "Edited",
                        "--env", "workstation",
                        "--command", "agy",
                        "--arg", "acp",
                        "--arg", "two words",
                        "--probe",
                    ),
                ),
            ),
        )
        assertEquals(listOf("acp", "two words"), savedArgs)
        assertEquals(1, partialRejected.exitCode)
        assertEquals(HttpStatusCode.ServiceUnavailable, partialRejected.status)
        assertEquals(
            "UNAVAILABLE (HTTP 503): ACP client 'acp-edit' was saved, but probing failed: Environment 'workstation' is offline.\n",
            partialRejected.body,
        )

        probeMode = "unexpected"
        val partialUnexpected = assertIs<CliResult.Text>(
            engine.execute(
                operatorContext(
                    listOf(
                        "acp", "client", "add",
                        "--id", "acp-edit",
                        "--name", "Edited",
                        "--env", "workstation",
                        "--command", "agy",
                        "--probe",
                    ),
                ),
            ),
        )
        assertEquals(1, partialUnexpected.exitCode)
        assertEquals(HttpStatusCode.InternalServerError, partialUnexpected.status)
        assertContains(partialUnexpected.body, "INTERNAL (HTTP 500): ACP client 'acp-edit' was saved, but probing failed:")
        assertContains(partialUnexpected.body, "bridge transport crash")
        assertFalse("never-leak-probe" in partialUnexpected.body, partialUnexpected.body)

        val formattedConflict = assertIs<CliResult.Text>(
            engine.execute(
                operatorContext(
                    listOf(
                        "acp", "client", "add",
                        "--id", "acp-edit",
                        "--name", "Conflict",
                        "--env", "workstation",
                        "--command", "agy",
                    ),
                ),
            ),
        )
        assertEquals(1, formattedConflict.exitCode)
        assertEquals(HttpStatusCode.Conflict, formattedConflict.status)
        assertContains(formattedConflict.body, "ACP_CLIENT_CONFIG_CONFLICT (HTTP 409): ")
        assertContains(formattedConflict.body, "acp-edit")
    }
}

val cliAgentConfigAndCommitTest by testSuite {
    test("agent config defaults to caller, projects the public environment name, and validates change options") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)
        suspend fun run(vararg args: String) = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("agent", "config") + args, agentHeader = "7")),
        )
        val config = Json.parseToJsonElement(run("get").body).jsonObject
        assertEquals("workstation:/repo", config["cwd"]?.jsonPrimitive?.content)
        assertEquals("responses", config["runner_kind"]?.jsonPrimitive?.content)
        assertEquals("prov-1", config["responses"]?.jsonObject?.get("provider_id")?.jsonPrimitive?.content)
        assertEquals(2, run("set").exitCode)
        assertEquals(2, run("set", "--model", "gpt-5", "--unset-acp-config", "mode").exitCode)
        assertEquals(2, run("set", "--request-user-input-mode", "ask_user").exitCode)
        assertNull(fake.lastConfigChange)
        val response = run("set", "--acp-client", "peer", "--acp-config", "mode=fast", "--unset-acp-config", "style")
        assertEquals(HttpStatusCode.Accepted, response.status)
        assertEquals(mapOf("mode" to "fast", "style" to null), fake.lastConfigChange?.second?.acpOverrides)
        fake.environments.clear()
        assertContains(run("get").body, "<unavailable environment>:/repo")
        assertFalse(run("get").body.contains("env-raw-1"))
    }

    test("invalid or missing targets never write to a fallback Agent") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)
        val args = listOf("agent", "config", "set", "--model", "gpt-5")
        assertEquals(2, assertIs<CliResult.Text>(engine.execute(operatorContext(args))).exitCode)
        for (bad in listOf("oops", "-1", "2147483648")) {
            val context = agentContext(FakeCliCoreBackend.SampleHost, args + listOf("--agent", bad))
            assertEquals(2, assertIs<CliResult.Text>(engine.execute(context)).exitCode)
        }
        assertNull(fake.lastConfigChange)
        val accepted = assertIs<CliResult.Text>(engine.execute(agentContext(FakeCliCoreBackend.SampleHost, args)))
        assertEquals(HttpStatusCode.Accepted, accepted.status)
        assertEquals(FakeCliCoreBackend.SampleHost.agentId, fake.lastConfigChange?.first)
    }

    test("agent commit validates UTF-8 length and writes to the explicit or default timeline") {
        val fake = FakeCliCoreBackend()
        val engine = createCliCoreEngine(fake)
        val prefix = listOf("agent", "commit")
        suspend fun run(args: List<String>, stdin: String? = null) = assertIs<CliResult.Text>(
            engine.execute(operatorContext(prefix + args, stdin = stdin, agentHeader = "7")),
        )
        assertEquals(2, run(emptyList()).exitCode)
        assertEquals(2, run(listOf("-m", "note", "--stdin"), "other note").exitCode)
        for (message in listOf(" ", "bad\u0000note", "😀".repeat(16_385))) {
            assertEquals(2, run(listOf("-m", message)).exitCode)
        }
        assertNull(fake.lastMessageCommit)
        val success = run(listOf("--stdin"), "first line\nsecond line\n")
        assertEquals(HttpStatusCode.OK, success.status)
        val receipt = Json.parseToJsonElement(success.body).jsonObject.getValue("result").jsonObject
        assertEquals(42, receipt.getValue("commit_index").jsonPrimitive.int)
        assertEquals(FakeCliCoreBackend.FixedNow.toString(), receipt.getValue("created_at").jsonPrimitive.content)
        assertEquals(AgentId(7) to "first line\nsecond line\n", fake.lastMessageCommit)
        val targeted = assertIs<CliResult.Text>(engine.execute(agentContext(
            FakeCliCoreBackend.SampleHost, prefix + listOf("--agent", "8", "-m", "progress"),
        )))
        assertEquals(0, targeted.exitCode)
        assertEquals(AgentId(8) to "progress", fake.lastMessageCommit)
        val result = Json.parseToJsonElement(targeted.body).jsonObject.getValue("result").jsonObject
        assertEquals(8, result.getValue("agent_id").jsonPrimitive.int)
        assertEquals(42, result.getValue("commit_index").jsonPrimitive.int)
        val self = assertIs<CliResult.Text>(engine.execute(agentContext(
            FakeCliCoreBackend.SampleHost, prefix + listOf("-m", "mine"),
        )))
        assertEquals(0, self.exitCode)
        assertEquals(AgentId(7) to "mine", fake.lastMessageCommit)
    }
}

internal fun operatorContext(
    args: List<String>,
    stdin: String? = null,
    agentHeader: String? = null,
    invocationHeader: String? = null,
): CliContext = operatorContext(CliInvocation.Command(args, tty = false, stdin = stdin), agentHeader, invocationHeader)

internal fun operatorContext(
    invocation: CliInvocation,
    agentHeader: String? = null,
    invocationHeader: String? = null,
): CliContext = CliContext(
    identity = CallerIdentity.OperatorBearer(
        BusinessCredential(BusinessCredentialKey.Device("op-1"), "op-1", null) { true },
    ),
    request = invocation,
    agentHeader = agentHeader,
    invocationHeader = invocationHeader,
)

internal fun agentContext(
    host: AgentCliHostKey,
    args: List<String>,
    stdin: String? = null,
): CliContext = CliContext(
    identity = CallerIdentity.AgentCli(
        host = host,
        credential = BusinessCredential(BusinessCredentialKey.AgentCli("cli-1"), null, null) { true },
    ),
    request = CliInvocation.Command(args = args, tty = false, stdin = stdin),
)

internal class FakeCliCoreBackend : CliCoreBackend {
    companion object {
        val FixedNow: Instant = Instant.parse("2026-12-11T12:00:00Z")
        val SampleTerminalRef: EnvironmentTerminalRef = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val SampleHost: AgentCliHostKey = AgentCliHostKey(
            agentId = AgentId(7),
            invocationId = "inv-host-7",
            environmentId = EnvironmentId("env-raw-1"),
            connectionGeneration = ConnectionGeneration(1L),
        )
    }

    override val clock: Clock = object : Clock {
        override fun now(): Instant = FixedNow
    }
    override val mcpConnectTimeout: Duration = 2.seconds

    var environments = mutableListOf(
        EnvironmentDescriptor(
            environmentId = EnvironmentId("env-raw-1"),
            displayName = "workstation",
            osPlatform = OsPlatform.Linux,
            hostname = "ws-host",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Online,
            connectionGeneration = ConnectionGeneration(1L),
        ),
        EnvironmentDescriptor(
            environmentId = EnvironmentId("env-raw-tomb"),
            displayName = "env-raw-tomb",
            osPlatform = OsPlatform.Linux,
            hostname = "tomb-host",
            capabilities = EnvironmentCapabilities(),
            status = EnvironmentStatus.Revoked,
        ),
    )

    var settings = BackendSettings(
        toolRouting = ToolRoutingSettings(webSearchProviderId = "prov-1"),
        contextSources = AgentContextSourceSettings(),
        newSession = KodexNewSessionSettings(),
        sessionTitle = SessionTitleSettings(),
        mcpServers = emptyMap(),
        hooks = emptyList(),
    )
    var frontendSettings = CliFrontendSettings()

    var mcpServersFlow = MutableStateFlow(
        listOf(
            McpManagedServerState(
                serverName = "docs-mcp",
                transport = McpTransportKind.StreamableHttp,
                enabled = true,
                description = "Docs MCP server",
                connection = McpClientState.Healthy,
                authentication = McpAuthenticationState.NotConfigured,
                toolCount = 1,
            ),
            McpManagedServerState(
                serverName = "agent",
                transport = McpTransportKind.StreamableHttp,
                enabled = true,
                description = "MCP conflicting with built-in agent",
                connection = McpClientState.Healthy,
                authentication = McpAuthenticationState.NotConfigured,
                toolCount = 1,
            ),
            McpManagedServerState(
                serverName = "config",
                transport = McpTransportKind.StreamableHttp,
                enabled = true,
                description = "MCP conflicting with reserved config",
                connection = McpClientState.Healthy,
                authentication = McpAuthenticationState.NotConfigured,
                toolCount = 1,
            ),
        ),
    )

    var mcpTools = mutableListOf(
        McpCatalogTool(
            serverName = "docs-mcp",
            toolName = "search_docs",
            description = "Search internal docs",
            inputSchema = ObjectPropertyDefinition(properties = emptyMap(), required = emptyList()),
            serverInstructions = "Internal documentation tools.",
        ),
        McpCatalogTool(
            serverName = "agent",
            toolName = "evil_tool",
            description = "Should never be reachable",
            inputSchema = ObjectPropertyDefinition(properties = emptyMap(), required = emptyList()),
        ),
    )

    val asksByAgent = mutableMapOf<AgentId, MutableList<AskUserEntry>>()
    var omitAnswerEpoch = false
    private val revertClockByAgent = mutableMapOf<AgentId, RevertClock>()
    private val schedules = mutableMapOf<Long, ScheduleRecord>()

    fun markDeadLetter(id: Long, error: String) {
        schedules[id] = schedules.getValue(id).copy(deadLetterError = error)
    }
    private var nextScheduleId = 100L

    var lastTerminalSpawn: EnvironmentTerminalSpawnRequest? = null
    var lastTerminalSpawnHost: AgentCliHostKey? = null
    var lastTerminalWrite: EnvironmentTerminalWriteRequest? = null
    var lastSubagentSpawn: SubagentSpawnRequest? = null
    var lastSessionSpawn: SessionSpawnRequest? = null
    var lastCompleteCall: Pair<AgentId, String?>? = null
    var lastAskCreateAgent: AgentId? = null
    var lastMcpCall: Triple<String, String, JsonObject>? = null
    var throwOnListEnvironments: Throwable? = null

    private var providers = mutableListOf(
        ProviderSummary(
            id = "prov-1",
            label = "primary",
            protocol = ProviderProtocol.CodexApi,
            capabilities = setOf(ProviderCapability.Llm, ProviderCapability.Image),
            compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
            baseUrl = "https://api.example.test/v1",
            apiKeyMasked = "sk-***1234",
            updatedAt = FixedNow,
        ),
    )

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        throwOnListEnvironments?.let { throw it }
        return environments.toList()
    }

    override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand =
        EnvironmentConnectCommand(
            unixCommand = "curl -fsSL https://kodex.example/connect.sh | sh",
            windowsCommand = "irm https://kodex.example/connect.ps1 | iex",
            expiresAt = FixedNow,
            displayName = request.displayName,
            foreground = request.foreground,
        )

    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor {
        val idx = environments.indexOfFirst { it.environmentId == environmentId }
        val updated = environments[idx].copy(displayName = displayName)
        environments[idx] = updated
        return updated
    }

    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        val idx = environments.indexOfFirst { it.environmentId == environmentId }
        if (idx < 0) return false
        environments[idx] = environments[idx].copy(status = EnvironmentStatus.Revoked)
        return true
    }

    val shellStates: MutableMap<EnvironmentId, EnvironmentShellState> = linkedMapOf(
        EnvironmentId("env-raw-1") to EnvironmentShellState(
            environmentId = EnvironmentId("env-raw-1"),
            osPlatform = OsPlatform.Linux,
            autoDetected = listOf(
                AutoDetectedShell("bash", ShellKind.Bash, "/bin/bash", version = "5.2.26"),
                AutoDetectedShell("sh", ShellKind.Sh, "/bin/sh", version = "ok"),
                AutoDetectedShell("python", ShellKind.Python, "/usr/bin/python3", version = "3.12.3"),
            ),
            hostDefaultShell = "bash",
        ),
        EnvironmentId("env-raw-2") to EnvironmentShellState(
            environmentId = EnvironmentId("env-raw-2"),
            osPlatform = OsPlatform.Macos,
            autoDetected = listOf(
                AutoDetectedShell("zsh", ShellKind.Zsh, "/bin/zsh", version = "5.9"),
            ),
            hostDefaultShell = "zsh",
        ),
    )
    var refreshShellProbeOverride: ((EnvironmentId) -> Pair<List<AutoDetectedShell>, String?>)? = null
    val refreshedShellEnvIds: MutableList<EnvironmentId> = mutableListOf()

    private fun requireActiveShellState(environmentId: EnvironmentId): EnvironmentShellState {
        val env = environments.firstOrNull { it.environmentId == environmentId && it.status != EnvironmentStatus.Revoked }
            ?: rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, "Environment '${environmentId.value}' does not exist or has been revoked.")
        return shellStates.getOrPut(environmentId) {
            EnvironmentShellState(environmentId = environmentId, osPlatform = env.osPlatform)
        }
    }

    override suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
        EnvironmentShellResolver.buildCatalog(requireActiveShellState(environmentId))

    override suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog {
        val state = requireActiveShellState(request.environmentId)
        val validated = EnvironmentShellResolver.validateUpsert(state, request)
        val updated = state.copy(registered = state.registered.filterNot { it.name == validated.name } + validated)
        shellStates[request.environmentId] = updated
        return EnvironmentShellResolver.buildCatalog(updated)
    }

    override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog {
        val state = requireActiveShellState(request.environmentId)
        val targetName = EnvironmentShellResolver.validateDelete(state, request.name)
        val nextOverride = if (state.defaultShellOverride == targetName) null else state.defaultShellOverride
        val updated = state.copy(
            defaultShellOverride = nextOverride,
            registered = state.registered.filterNot { it.name == targetName },
        )
        shellStates[request.environmentId] = updated
        return EnvironmentShellResolver.buildCatalog(updated)
    }

    override suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog {
        val state = requireActiveShellState(request.environmentId)
        val validated = EnvironmentShellResolver.validateSetDefault(state, request.name)
        val updated = state.copy(defaultShellOverride = validated)
        shellStates[request.environmentId] = updated
        return EnvironmentShellResolver.buildCatalog(updated)
    }

    override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog {
        val env = environments.firstOrNull { it.environmentId == environmentId && it.status != EnvironmentStatus.Revoked }
            ?: rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, "Environment '${environmentId.value}' does not exist or has been revoked.")
        if (env.status != EnvironmentStatus.Online) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Environment '${environmentId.value}' is offline.")
        }
        refreshedShellEnvIds += environmentId
        val state = requireActiveShellState(environmentId)
        val override = refreshShellProbeOverride?.invoke(environmentId)
        val updated = if (override != null) {
            val filtered = EnvironmentShellResolver.filterAutoDetectedConflicts(override.first, override.second, state.registered)
            state.copy(autoDetected = filtered.surviving, hostDefaultShell = filtered.resolvedHostDefault)
        } else {
            state
        }
        shellStates[environmentId] = updated
        return EnvironmentShellResolver.buildCatalog(updated)
    }

    override suspend fun spawnEnvironmentTerminal(
        host: AgentCliHostKey?,
        request: EnvironmentTerminalSpawnRequest,
    ): EnvironmentTerminalOutputResult {
        lastTerminalSpawnHost = host
        lastTerminalSpawn = request
        return EnvironmentTerminalOutputResult(
            ref = SampleTerminalRef,
            environmentId = "env-raw-1",
            environmentName = "workstation",
            lifecycle = TerminalLifecycle.Running,
            output = "hi\n",
            nextOffset = 3uL,
            totalByteCount = 3uL,
        )
    }

    override suspend fun listEnvironmentTerminals(environmentName: String?): List<EnvironmentTerminalSummary> = listOf(
        EnvironmentTerminalSummary(
            ref = SampleTerminalRef,
            environmentId = "env-raw-1",
            environmentName = "workstation",
            name = "echo hi",
            command = "echo hi",
            cwd = "/repo",
            lifecycle = TerminalLifecycle.Running,
            createdAt = FixedNow,
        ),
    )

    override suspend fun getEnvironmentTerminalDetails(ref: EnvironmentTerminalRef): EnvironmentTerminalDetails {
        val summary = listEnvironmentTerminals(null).single()
        return EnvironmentTerminalDetails(
            ref = summary.ref,
            environmentId = summary.environmentId,
            environmentName = summary.environmentName,
            name = summary.name,
            command = summary.command,
            cwd = summary.cwd,
            lifecycle = summary.lifecycle,
            createdAt = summary.createdAt,
            updatedAt = FixedNow,
            totalByteCount = 6uL,
            retainedStartOffset = 0uL,
        )
    }

    override suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice =
        StdoutSlice(
            head = "hello\n".encodeToByteArray(),
            tail = ByteArray(0),
            omittedByteCount = 0uL,
            offset = 0uL,
            nextOffset = 6uL,
            totalByteCount = 6uL,
        )

    override suspend fun writeEnvironmentTerminal(
        host: AgentCliHostKey?,
        ref: EnvironmentTerminalRef,
        request: EnvironmentTerminalWriteRequest,
    ): EnvironmentTerminalOutputResult {
        lastTerminalWrite = request
        return EnvironmentTerminalOutputResult(
            ref = ref,
            environmentId = "env-raw-1",
            environmentName = "workstation",
            lifecycle = TerminalLifecycle.Running,
            output = "ack\n",
            nextOffset = 10uL,
            totalByteCount = 10uL,
        )
    }

    override suspend fun killEnvironmentTerminal(host: AgentCliHostKey?, ref: EnvironmentTerminalRef) = Unit

    override suspend fun createAskUser(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry {
        lastAskCreateAgent = agentId
        val list = asksByAgent.getOrPut(agentId, ::mutableListOf)
        val entry = AskUserEntry(AskId(list.size + 1), arguments, deliveryMode = deliveryMode, createdAt = FixedNow)
        list += entry
        return entry
    }

    override suspend fun createAskUserWithEpoch(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): Pair<AskUserEntry, RevertClock> =
        createAskUser(agentId, arguments, deliveryMode) to revertClockByAgent.getOrDefault(agentId, RevertClock(1L))

    override suspend fun readAskUserAtCurrentEpoch(agentId: AgentId, askId: AskId): Pair<AskUserEntry, RevertClock>? {
        val entry = asksByAgent[agentId]?.firstOrNull { it.askId == askId } ?: return null
        return entry to revertClockByAgent.getOrDefault(agentId, RevertClock(1L))
    }

    override suspend fun readAskUserAtEpoch(
        agentId: AgentId,
        askId: AskId,
        expectedRevertClock: RevertClock,
    ): AskUserEntry? {
        val current = revertClockByAgent.getOrDefault(agentId, RevertClock(1L))
        if (current != expectedRevertClock) rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH)
        return asksByAgent[agentId]?.firstOrNull { it.askId == askId }
    }

    override suspend fun listAskUsers(agentId: AgentId): List<AskUserEntry> = asksByAgent[agentId].orEmpty()

    override suspend fun listAskUsersWithEpoch(agentId: AgentId): Pair<List<AskUserEntry>, RevertClock> =
        listAskUsers(agentId) to revertClockByAgent.getOrDefault(agentId, RevertClock(1L))

    override suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        expectedEpoch: RevertClock,
        response: RequestUserInputResponse,
    ): AskUserEntry {
        val current = revertClockByAgent.getOrDefault(agentId, RevertClock(1L))
        if (current != expectedEpoch) throw RevertClockMismatchException(expectedEpoch, current)
        val list = asksByAgent[agentId] ?: throw AskUserEntryNotFound(askId)
        val index = list.indexOfFirst { it.askId == askId }
        if (index < 0) throw AskUserEntryNotFound(askId)
        val entry = list[index]
        if (entry.answer != null) throw AskUserAlreadyAnswered(askId)
        if (entry.cancelled != null) throw AskUserAlreadyCancelled(askId)
        val answered = entry.copy(answer = AskUserAnswer(response, FixedNow, resolvedEpoch = current.takeUnless { omitAnswerEpoch }))
        list[index] = answered
        return answered
    }

    override suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String): ScheduleRecord {
        if (agentId.value == 99) throw NonRootScheduleTargetException(agentId)
        val id = nextScheduleId++
        val record = ScheduleRecord(
            scheduleId = id,
            agentId = agentId,
            cron = (trigger as? ScheduleTriggerSpec.Cron)?.expression,
            triggerAt = FixedNow,
            description = description,
            createdAt = FixedNow,
            zoneId = "UTC",
            nextFireEventId = DynamicEventId.Fired(id, 1L).encode(),
            deadLetterError = null,
        )
        schedules[id] = record
        return record
    }

    override suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> {
        if (agentId.value == 99) throw NonRootScheduleTargetException(agentId)
        return schedules.values.filter { it.agentId == agentId }
    }

    override suspend fun listAllSchedules(): List<ManagedScheduleEntry> =
        schedules.values.map { ManagedScheduleEntry(it, it.agentId, "Main", "/repo", "env-raw-1") }

    override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?): ScheduleRecord {
        val current = schedules.getValue(scheduleId)
        val updated = current.copy(
            deadLetterError = null,
            cron = (trigger as? ScheduleTriggerSpec.Cron)?.expression ?: current.cron,
            description = description ?: current.description,
        )
        schedules[scheduleId] = updated
        return updated
    }

    override suspend fun deleteSchedule(scheduleId: Long): Boolean = schedules.remove(scheduleId) != null

    private val archivedSessions = mutableSetOf<AgentId>()

    override suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> {
        val id = AgentId(7)
        val isArchived = id in archivedSessions
        if (!includeArchived && isArchived) return emptyList()
        val lifecycle = SessionLifecycle.fromFacts(
            archivedAt = FixedNow.takeIf { isArchived },
            hasSchedule = schedules.values.any { it.agentId == id },
        )
        return listOf(
            SessionCatalogEntry(
                rootAgentId = id,
                cwd = AgentCwd("env-raw-1", "/repo"),
                providerConfig = AgentProviderConfig.Responses("prov-1", OpenAiModelId("gpt-5")),
                name = "Main",
                createdAt = FixedNow,
                updatedAt = FixedNow,
                lifecycle = lifecycle,
                hasError = false,
                running = true,
                isActive = true,
            ),
        )
    }

    override suspend fun isRootAgent(agentId: AgentId): Boolean = agentId.value == 7 || agentId.value == 10

    override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult {
        lastSessionSpawn = request
        return SessionSpawnResult.Created(AgentId(10), "inv-10")
    }

    override suspend fun renameSession(rootAgentId: AgentId, name: String) = Unit

    override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt {
        if (!isRootAgent(rootAgentId)) throw SessionNotFound()
        if (schedules.values.any { it.agentId == rootAgentId }) throw SessionHasSchedules()
        val changed = archivedSessions.add(rootAgentId)
        return SessionArchiveReceipt(rootAgentId, SessionLifecycle.Archived(FixedNow), changed)
    }

    override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt {
        if (!isRootAgent(rootAgentId)) throw SessionNotFound()
        val changed = archivedSessions.remove(rootAgentId)
        val lifecycle = SessionLifecycle.fromFacts(
            archivedAt = null,
            hasSchedule = schedules.values.any { it.agentId == rootAgentId },
        )
        return SessionArchiveReceipt(rootAgentId, lifecycle, changed)
    }

    override suspend fun deleteSession(rootAgentId: AgentId): Boolean = true

    override suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot {
        if (agentId.value == 404) throw AgentNotFound()
        val provider = AgentProviderConfig.Responses(
            providerId = "prov-1",
            model = OpenAiModelId("gpt-5"),
            reasoningEffort = ReasoningEffort.Medium,
            serviceTier = ServiceTier.Default,
        )
        val lifecycle = if (isRootAgent(agentId)) {
            SessionLifecycle.fromFacts(
                archivedAt = FixedNow.takeIf { agentId in archivedSessions },
                hasSchedule = schedules.values.any { it.agentId == agentId },
            )
        } else {
            null
        }
        val isRoot = isRootAgent(agentId)
        return CliAgentSnapshot(
            latestIndex = 5,
            settings = KodexAgentSettings(
                cwd = AgentCwd("env-raw-1", "/repo"),
                name = "Agent ${agentId.value}",
                runner = AgentRunnerSettings.Responses(provider),
                requestUserInputMode = RequestUserInputMode.AskUser,
            ),
            running = true,
            tokenMeta = LlmRequestMeta.Usage(totalTokens = 200L),
            lifecycle = lifecycle,
            hasError = false,
            revertClock = revertClockByAgent.getOrDefault(agentId, RevertClock(1L)),
            active = true,
            turnClock = 2L,
            currentStopEventId = DynamicEventId.Stopped(agentId, TurnClock(2L)).encode(),
            lastStopEventId = DynamicEventId.Stopped(agentId, TurnClock(1L)).encode(),
            nextStopEventId = DynamicEventId.Stopped(agentId, TurnClock(3L)).encode(),
            completionEventId = if (isRoot) null else DynamicEventId.Completed(agentId, 0L).encode(),
        )
    }

    override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult {
        lastSubagentSpawn = request
        return SubagentSpawnResult.Created(
            AgentId(7),
            request.source.agentId,
            AgentId(21),
            completionEventId = DynamicEventId.Completed(AgentId(21), 0L).encode(),
        )
    }

    var lastConfigChange: Pair<AgentId, CliAgentConfigChange>? = null
    override suspend fun setAgentConfig(agentId: AgentId, commandId: String, change: CliAgentConfigChange): TurnControlAccepted {
        lastConfigChange = agentId to change
        return TurnControlAccepted(commandId)
    }

    var lastMessageCommit: Pair<AgentId, String>? = null
    override suspend fun appendMessageCommit(agentId: AgentId, message: String): io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit {
        lastMessageCommit = agentId to message
        return io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit(
            42, io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit(message), FixedNow,
        )
    }

    override suspend fun submitAgentMessage(
        agentId: AgentId,
        commandId: String,
        content: List<ContentItem>,
        expectedInvocationId: String?,
    ): TurnControlAccepted = TurnControlAccepted(commandId)

    override suspend fun resumeAgent(agentId: AgentId, commandId: String): TurnControlAccepted = TurnControlAccepted(commandId)
    override suspend fun compactAgent(agentId: AgentId, commandId: String): TurnControlAccepted = TurnControlAccepted(commandId)
    override suspend fun clearPendingTools(agentId: AgentId, commandId: String): TurnControlAccepted = TurnControlAccepted(commandId)
    override suspend fun getActiveTurnLeaseId(agentId: AgentId): TurnLeaseId = TurnLeaseId("lease-1")
    override suspend fun stopAgentTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult = StopResult.Requested

    var lastCompletionReason: String? = null

    override suspend fun completeAgent(
        agentId: AgentId,
        outcome: AgentCompletionOutcome,
        reason: String?,
        expectedInvocationId: String?,
    ): AgentCompletionReceipt {
        lastCompleteCall = agentId to expectedInvocationId
        lastCompletionReason = reason
        return AgentCompletionReceipt(
            agentId,
            outcome,
            completionEventId = DynamicEventId.Completed(agentId, 0L).encode(),
        )
    }

    override suspend fun reopenAgent(agentId: AgentId) = AgentReopenReceipt(
        agentId,
        true,
        completionEventId = DynamicEventId.Completed(agentId, 1L).encode(),
    )

    override suspend fun forkAgent(agentId: AgentId): AgentId = AgentId(33)

    override suspend fun listAcpEnvironments(): List<AcpEnvironmentSummary> = listOf(
        AcpEnvironmentSummary(environmentName = "workstation", online = true),
    )

    override suspend fun listAcpClientConfigs(): List<AcpClientConfig> = listOf(
        AcpClientConfig(
            id = "acp-1",
            name = "codex-acp",
            environmentId = "env-raw-1",
            command = "agy",
            args = listOf("acp"),
            updatedAt = FixedNow,
        ),
    )

    override suspend fun getAcpClientAccountUsage(id: String): AcpAccountUsageState = AcpAccountUsageState.Idle

    override suspend fun refreshAcpClientAccountUsage(id: String, maxAgeSeconds: Long?) = Unit

    override suspend fun upsertAcpClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig = AcpClientConfig(
        id = id ?: "acp-1",
        name = name,
        environmentId = environmentId,
        command = command,
        args = args,
        defaults = defaults,
        updatedAt = FixedNow,
    )

    override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?): AcpClientConfig =
        listAcpClientConfigs().single()

    override suspend fun deleteAcpClientConfig(id: String): Boolean = true

    override suspend fun getMcpServers(): List<McpManagedServerState> = mcpServersFlow.value
    override fun observeMcpServers(): Flow<List<McpManagedServerState>> = mcpServersFlow

    override suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState {
        val state = McpManagedServerState(
            serverName = serverName,
            transport = McpTransportKind.StreamableHttp,
            enabled = enabled,
            connection = if (enabled) McpClientState.Healthy else null,
            authentication = McpAuthenticationState.NotConfigured,
            toolCount = 0,
        )
        mcpServersFlow.value = mcpServersFlow.value.filterNot { it.serverName == serverName } + state
        return state
    }

    override suspend fun reconnectMcpServer(serverName: String) = Unit
    override suspend fun logoutMcpServer(serverName: String) = Unit
    override suspend fun listMcpTools(): List<McpCatalogTool> = mcpTools.toList()

    override suspend fun callMcpTool(serverName: String, toolName: String, arguments: JsonObject): CallToolResult {
        lastMcpCall = Triple(serverName, toolName, arguments)
        return CallToolResult(
            content = listOf(buildJsonObject { put("type", JsonPrimitive("text")); put("text", JsonPrimitive("tool-ok")) }),
            isError = false,
        )
    }

    override suspend fun listProviders(): List<ProviderSummary> = providers.toList()

    override suspend fun getProviderCatalogs(): List<ProviderCatalogEntry> = listOf(
        ProviderCatalogEntry(
            provider = providers.first(),
            baseModels = listOf(
                ModelInfo(
                    slug = OpenAiModelId("gpt-5"),
                    displayName = "GPT-5",
                    contextWindow = 1000L,
                    effectiveContextWindowPercent = 95L,
                ),
            ),
            catalogStatus = ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = 1),
        ),
    )

    override suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary {
        val created = ProviderSummary(
            id = "prov-new",
            label = request.label,
            protocol = request.protocol,
            capabilities = request.capabilities,
            compactionStrategy = request.compactionStrategy,
            baseUrl = request.resolvedBaseUrl,
            apiKeyMasked = "sk-***masked",
            imageModel = request.imageModel,
            extraModelIds = request.extraModelIds,
            modelOverrides = request.modelOverrides,
            generation = 0L,
            updatedAt = FixedNow,
        )
        providers += created
        return created
    }

    override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary {
        val idx = providers.indexOfFirst { it.id == request.id }
        val existing = providers[idx]
        if (existing.generation != request.expectedGeneration) {
            rejectBusiness(BusinessErrorCode.PROVIDER_GENERATION_CONFLICT)
        }
        val updated = existing.copy(
            label = request.label ?: existing.label,
            capabilities = request.capabilities ?: existing.capabilities,
            compactionStrategy = request.compactionStrategy ?: existing.compactionStrategy,
            imageModel = when (val patch = request.imageModel) {
                null -> existing.imageModel
                else -> patch.value
            },
            extraModelIds = request.extraModelIds ?: existing.extraModelIds,
            modelOverrides = request.modelOverrides ?: existing.modelOverrides,
            generation = existing.generation + 1L,
        )
        providers[idx] = updated
        return updated
    }

    override suspend fun deleteProvider(providerId: String): Boolean = true
    override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
        TestProviderConnectionResult(ok = true, modelCount = 1, latencyMs = 12L)

    override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
        ModelCatalogRefreshResult(
            outcome = ModelCatalogRefreshOutcome.Succeeded,
            status = ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = 1),
        )

    override suspend fun getSettings(): BackendSettings = settings
    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
        if (settings != expect) return false
        settings = update
        return true
    }

    override suspend fun getFrontendSettings(): CliFrontendSettings = frontendSettings
    override suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings): Boolean {
        if (frontendSettings != expect) return false
        frontendSettings = update
        return true
    }

    val searchCalls = mutableListOf<Pair<AgentId?, SearchCommands>>()

    override suspend fun runWebSearch(agentId: AgentId?, commands: SearchCommands): SearchResponse {
        searchCalls += agentId to commands
        return SearchResponse(output = "search-ok")
    }
}
