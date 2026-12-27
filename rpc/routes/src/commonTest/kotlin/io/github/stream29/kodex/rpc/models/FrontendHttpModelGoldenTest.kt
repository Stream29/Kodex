package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpSecretDraft
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.contract.http.decodeValue
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class FrontendHttpModelGoldenTest {
    @Test
    fun anonymousAndAuthenticatedIdentityAreDisjoint() {
        val codec = AuthSession.serializer()
        val public = """{"authenticated":false,"business_protocol":"v","passkey_available":true}"""
        assertJsonEquals(public, BusinessJson.encode(codec, AuthSession(false, "v", passkeyAvailable = true)))
        val private = """{"authenticated":true,"business_protocol":"v","passkey_available":false,"backend_instance_id":"b",
            "user_id":"u","display_name":"","tenant_id":"t","tenant_name":"Tenant","role":"member"}"""
        val session = AuthSession(true, "v", backendInstanceId = "b", userId = UserId("u"), displayName = "",
            tenantId = TenantId("t"), tenantName = "Tenant", role = TenantRole.Member)
        assertEquals(session, BusinessJson.decode(codec, private))
        assertJsonEquals(private, BusinessJson.encode(codec, session))
        val adminWire = private.replace(""""role":"member"""", """"role":"admin"""")
        val adminSession = session.copy(role = TenantRole.Admin)
        assertEquals(adminSession, BusinessJson.decode(codec, adminWire))
        assertJsonEquals(adminWire, BusinessJson.encode(codec, adminSession))
        val transfer = TransferTenantOwnershipRequest(UserId("next-owner"))
        val transferWire = """{"targetUserId":"next-owner"}"""
        assertEquals(transfer, BusinessJson.decode(TransferTenantOwnershipRequest.serializer(), transferWire))
        assertJsonEquals(transferWire, BusinessJson.encode(TransferTenantOwnershipRequest.serializer(), transfer))
        assertFailsWith<SerializationException> { BusinessJson.decode(codec, private.replace("true", "false")) }
        assertFailsWith<SerializationException> { BusinessJson.decode(codec, public.replace("false", "true")) }
        assertJsonEquals("""{"user_id":"u","password":"sample"}""",
            BusinessJson.encode(PasswordLoginRequest.serializer(), PasswordLoginRequest(UserId("u"), "sample")))
    }

    @Test
    fun resourceScopeTransferUsesClosedResourceRefCoproduct() {
        val codec = BusinessRequests.TransferResourceScope.serializer()
        val cases = listOf(
            ResourceRef.Provider("p-1") to """{"type":"provider","providerId":"p-1"}""",
            ResourceRef.Environment(EnvironmentId("env-1")) to """{"type":"environment","environmentId":"env-1"}""",
            ResourceRef.McpServer("mcp-1") to """{"type":"mcp_server","serverName":"mcp-1"}""",
            ResourceRef.AcpClient("acp-1") to """{"type":"acp_client","clientId":"acp-1"}""",
        )
        for ((ref, refJson) in cases) {
            for ((scope, scopeJson) in listOf(ResourceScope.User to "user", ResourceScope.Tenant to "tenant")) {
                val request = BusinessRequests.TransferResourceScope(ref, scope)
                val wire = """{"resource":$refJson,"targetScope":"$scopeJson"}"""
                assertJsonEquals(wire, BusinessJson.encode(codec, request))
                assertEquals(request, BusinessJson.decode(codec, wire))
            }
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(codec, """{"resource":{"type":"unknown","id":"x"},"targetScope":"tenant"}""")
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(codec, """{"resource":{"type":"provider","providerId":"p-1"},"targetScope":"platform"}""")
        }
        val ownerCodec = ResourceOwner.serializer()
        val tenantOwner = ResourceOwner.Tenant(TenantId("w"))
        assertEquals(tenantOwner, BusinessJson.decode(ownerCodec, """{"type":"tenant","tenantId":"w"}"""))
        assertJsonEquals("""{"type":"tenant","tenantId":"w"}""", BusinessJson.encode(ownerCodec, tenantOwner))
        val userOwner = ResourceOwner.User(UserId("u"), TenantId("w"))
        assertEquals(userOwner, BusinessJson.decode(ownerCodec, """{"type":"user","userId":"u","tenantId":"w"}"""))
        assertJsonEquals("""{"type":"user","userId":"u","tenantId":"w"}""", BusinessJson.encode(ownerCodec, userOwner))
    }

    @Test
    fun hookKindsAreNotEventFilters() {
        val codec = SaveUserNotificationHookRequest.serializer()
        for ((kind, tag) in listOf(UserNotificationHookKind.Notification to "notification", UserNotificationHookKind.TuiLocalError to "tui_local_error")) {
            val wire = """{"kind":"$tag","name":"h","environmentId":"e","command":"run","enabled":true,"hookId":null}"""
            val request = SaveUserNotificationHookRequest(kind, "h", "e", "run", true)
            assertJsonEquals(wire, BusinessJson.encode(codec, request))
            assertEquals(request, BusinessJson.decode(codec, wire))
            assertFailsWith<SerializationException> { BusinessJson.decode(codec, wire.dropLast(1) + ",\"types\":[] }") }
        }
    }

    @Test
    fun mcpDraftHasAnExplicitEditTargetAndWriteOnlySecretOperations() {
        val codec = SaveMcpServerRequest.serializer()
        val draftWire = """{"type":"streamable_http","serverName":"next","description":"","enabled":true,
            "configuration":{"url":"https://example.invalid","oauth":null,
                "headers":{"A":{"type":"keep"},"B":{"type":"replace","value":"sample"}}}}"""
        for (generation in listOf(0L, 9_007_199_254_740_993L, -1L)) {
            val wire = """{"expected":{"target":{"serverName":"old","serverId":"s"},"generation":"$generation"},"scope":"tenant","draft":$draftWire}"""
            val request = BusinessJson.decode(codec, wire)
            assertEquals(ResourceScope.Tenant, request.scope)
            assertEquals(McpServerExpectation(McpServerTarget("old", "s"), generation), request.expected)
            val draft = assertIs<McpServerDraft.StreamableHttp>(request.draft)
            assertEquals(McpSecretDraft.Keep, draft.configuration.headers["A"])
            assertEquals(McpSecretDraft.Replace("sample"), draft.configuration.headers["B"])
            assertJsonEquals(wire, BusinessJson.encode(codec, request))
        }
        val createDraft = BusinessJson.decode(codec, """{"draft":$draftWire}""")
        assertEquals(null, createDraft.expected)
        assertEquals(null, createDraft.scope)
        val explicitNullCreate = BusinessJson.decode(codec, """{"expected":null,"scope":null,"draft":$draftWire}""")
        assertEquals(null, explicitNullCreate.expected)
        assertEquals(null, explicitNullCreate.scope)
        assertJsonEquals("""{"expected":null,"scope":null,"draft":$draftWire}""", BusinessJson.encode(codec, createDraft))
        for (invalidExpected in listOf(
            """{"serverName":"old","serverId":"s"}""",
            """{"target":{"serverName":"old","serverId":"s"},"generation":0}""",
            """{"target":{"serverName":"old","serverId":"s"}}""",
            """{"target":{"serverName":"old","serverId":"s"},"generation":null}""",
            """{"generation":"0"}""",
            """{"target":null,"generation":"0"}""",
            """{"target":{"serverName":"old"},"generation":"0"}""",
            """{"target":{"serverId":"s"},"generation":"0"}""",
            """{"target":{"serverName":"old","serverId":null},"generation":"0"}""",
            """{"target":{"serverName":null,"serverId":"s"},"generation":"0"}""",
        )) {
            assertFailsWith<SerializationException>(invalidExpected) {
                BusinessJson.decode(codec, """{"expected":$invalidExpected,"scope":"tenant","draft":$draftWire}""")
            }
        }
    }

    @Test
    @OptIn(ExperimentalSerializationApi::class)
    fun mcpManagedServerStateEditGenerationOmitsNullAndUsesDecimalStrings() {
        val codec = McpManagedServerState.serializer()
        val strictJson = Json {
            encodeDefaults = true
            explicitNulls = true
            ignoreUnknownKeys = false
        }
        val state = McpManagedServerState(
            serverName = "example",
            transport = McpTransportKind.StreamableHttp,
            enabled = true,
            authentication = McpAuthenticationState.NotConfigured,
            connection = null,
            toolCount = 0,
        )
        val strictWire = strictJson.encodeToString(codec, state)
        assertFalse("editGeneration" in Json.parseToJsonElement(strictWire).jsonObject)
        assertEquals(state, strictJson.decodeFromString(codec, strictWire))
        val businessNullWire = BusinessJson.encode(codec, state)
        assertFalse("editGeneration" in Json.parseToJsonElement(businessNullWire).jsonObject)
        assertEquals(state, BusinessJson.decode(codec, businessNullWire))
        for (generation in listOf(0L, 9_007_199_254_740_993L, -1L)) {
            val versioned = state.copy(editGeneration = generation)
            val wire = BusinessJson.encode(codec, versioned)
            val node = Json.parseToJsonElement(wire).jsonObject.getValue("editGeneration").jsonPrimitive
            assertTrue(node.isString)
            assertEquals(generation.toString(), node.content)
            assertEquals(versioned, BusinessJson.decode(codec, wire))
        }
        val bareNumberWire = JsonObject(
            Json.parseToJsonElement(businessNullWire).jsonObject + ("editGeneration" to JsonPrimitive(0)),
        ).toString()
        assertFailsWith<SerializationException> { BusinessJson.decode(codec, bareNumberWire) }
    }

    @Test
    fun mcpCommandsRequireBothPartsOfTheSelectedTarget() {
        val command = BusinessRequests.McpServerCommand.serializer()
        val toggle = BusinessRequests.SetMcpServerEnabled.serializer()
        for (id in listOf("a", "b")) {
            val target = McpServerTarget("same", id)
            val wire = """{"serverName":"same","serverId":"$id"}"""
            val scoped = """{"target":$wire,"scope":"tenant"}"""
            val enabled = """{"target":$wire,"enabled":true,"scope":"tenant"}"""
            val request = BusinessRequests.McpServerCommand(target, ResourceScope.Tenant)
            val update = BusinessRequests.SetMcpServerEnabled(target, true, ResourceScope.Tenant)
            assertEquals(request, BusinessJson.decode(command, scoped))
            assertJsonEquals(scoped, BusinessJson.encode(command, request))
            assertEquals(update, BusinessJson.decode(toggle, enabled))
            assertJsonEquals(enabled, BusinessJson.encode(toggle, update))
            assertEquals(request.copy(scope = null), BusinessJson.decode(command, """{"target":$wire}"""))
            assertEquals(update.copy(scope = null), BusinessJson.decode(toggle, """{"target":$wire,"enabled":true}"""))
        }
        for (invalid in listOf(
            "",
            """"serverName":"same",""",
            """"target":null,""",
            """"target":{"serverName":"same"},""",
            """"target":{"serverId":"a"},""",
            """"target":{"serverName":"same","serverId":null},""",
            """"target":{"serverName":null,"serverId":"a"},""",
        )) {
            assertFailsWith<SerializationException> { BusinessJson.decode(command, """{${invalid}"scope":"user"}""") }
            assertFailsWith<SerializationException> { BusinessJson.decode(toggle, """{${invalid}"enabled":false,"scope":"user"}""") }
        }
    }

    @Test
    fun terminalSpawnNotifiesByDefaultAndAllowsOptOut() {
        val serializer = EnvironmentTerminalSpawnRequest.serializer()
        val default = EnvironmentTerminalSpawnRequest(command = "echo done")
        assertEquals(true, default.notifyOnExit)
        assertEquals(default, BusinessJson.decode(serializer, """{"command":"echo done"}"""))
        val prefix = """{"environmentName":null,"command":"echo done","name":null,"cwd":"~","shell":null,"timeoutSeconds":"10","maxOutputTokens":null,"tty":true,"login":true,"ttlSeconds":null,"notify_on_exit":"""
        for (notifyOnExit in listOf(true, false)) {
            val request = default.copy(notifyOnExit = notifyOnExit)
            val wire = "$prefix$notifyOnExit}"
            assertJsonEquals(wire, BusinessJson.encode(serializer, request))
            assertEquals(request, BusinessJson.decode(serializer, wire))
        }
    }

    @Test
    fun readOnlyWorkspaceRemainsAnAgentCwd() {
        val serializer = AgentCwd.serializer()
        val cwd = AgentCwd("env-remote", "/repo")
        val wire = """{"environmentId":"env-remote","path":"/repo"}"""
        assertJsonEquals(wire, BusinessJson.encode(serializer, cwd))
        assertEquals(cwd, BusinessJson.decode(serializer, wire))
    }

    @Test
    fun executionReconfigurationAcceptsWorkspaceAndBatchAcpPatches() {
        val serializer = TurnControlRequests.SwitchLlm.serializer()
        val epoch = RevertClock(7)
        for ((intent, intentWire) in listOf(
            ExecutionConfigurationIntent.Workspace(AgentCwd("env-remote", "/repo")) to
                """{"type":"workspace","cwd":{"path":"/repo","environmentId":"env-remote"}}""",
            ExecutionConfigurationIntent.RunnerPatch.AcpOptions(mapOf("mode" to "plan", "model" to null)) to
                """{"type":"acp_options","overrides":{"mode":"plan","model":null}}""",
            ExecutionConfigurationIntent.AutoCompactionTokenLimit(120_000L) to
                """{"type":"auto_compaction_token_limit","limit":"120000"}""",
        )) {
            val request = TurnControlRequests.SwitchLlm("configure", epoch, intent, resume = false)
            val wire = """{"commandId":"configure","targetEpoch":"7","intent":$intentWire,"resume":false}"""
            assertJsonEquals(wire, BusinessJson.encode(serializer, request))
            assertEquals(request, BusinessJson.decode(serializer, wire))
        }
    }

    @Test
    fun agentStopRoundTripsThroughAwaitEvents() {
        val serializer = AwaitTriggeredEvent.serializer()
        val stopped = AwaitTriggeredEvent.AgentStopped(12, AwaitAgentPhase.AssistantMessage, 9_007_199_254_740_993L)
        val wire = """{"type":"agent_stopped","agent_id":12,"state":"assistant_message","cache_nonce":"9007199254740993"}"""
        assertJsonEquals(wire, BusinessJson.encode(serializer, stopped))
        assertEquals(stopped, BusinessJson.decode(serializer, wire))
    }

    @Test
    fun currentStateHasNoLiveExecution() {
        val ser = AgentStateValue.serializer()
        for ((kind, state) in listOf(
            "empty" to AgentStateValue.Empty,
            "user_message" to AgentStateValue.UserMessage,
            "assistant_message" to AgentStateValue.AssistantMessage,
            "completed_success" to AgentStateValue.Completed.Success,
            "tool_completed" to AgentStateValue.ToolCompleted,
            "resuming" to AgentStateValue.Resuming,
        )) {
            val golden = """{"type":"$kind"}"""
            assertJsonEquals(golden, BusinessJson.encode(ser, state))
            assertEquals(state, BusinessJson.decode(ser, golden))
        }
        for ((canResume, canCompact) in listOf(false to false, false to true, true to true)) {
            val state = AgentStateSnapshot(AgentStateValue.Completed.Failure("failure", false),
                canResume = canResume, canCompact = canCompact)
            val snapshot = AgentStateSnapshot.serializer()
            assertEquals(state, BusinessJson.decode(snapshot, BusinessJson.encode(snapshot, state)))
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(ser, """{"type":"error"}""")
        }
        assertJsonEquals(
            """{"type":"request_message","nonce":42}""",
            Json.encodeToString(AgentStateValue.serializer(), AgentStateValue.RequestResponse.Message(42)),
        )
    }

    @Test
    fun oauthExactStateAndOnlyStartHasChallenge() {
        val start = OAuthAttemptStarted(
            AttemptRef("AAAAAAAAAAAAAAAAAAAAAA"),
            OAuthChallenge.BrowserRedirect("https://example.invalid/?state=x"),
        )
        val startJson = """{"ref":"AAAAAAAAAAAAAAAAAAAAAA","challenge":{"type":"browser_redirect","url":"https://example.invalid/?state=x"}}"""
        assertJsonEquals(startJson, BusinessJson.encode(OAuthAttemptStarted.serializer(), start))
        assertEquals(start, BusinessJson.decode(OAuthAttemptStarted.serializer(), startJson))
        val deviceStart = OAuthAttemptStarted(
            AttemptRef("AAAAAAAAAAAAAAAAAAAAAA"),
            OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "ABCD-1234"),
        )
        val deviceStartJson = """{"ref":"AAAAAAAAAAAAAAAAAAAAAA","challenge":{"type":"device_code","verificationUrl":"https://auth.openai.com/codex/device","userCode":"ABCD-1234"}}"""
        assertJsonEquals(deviceStartJson, BusinessJson.encode(OAuthAttemptStarted.serializer(), deviceStart))
        assertEquals(deviceStart, BusinessJson.decode(OAuthAttemptStarted.serializer(), deviceStartJson))
        val ser = OAuthAttemptState.serializer()
        val done = OAuthAttemptState.Failed(OAuthAttemptFailureReason.PersistenceFailed)
        val wire = """{"type":"failed","reason":"persistence_failed"}"""
        assertJsonEquals(wire, BusinessJson.encode(ser, done))
        assertEquals(done, BusinessJson.decode(ser, wire))
        assertIs<OAuthAttemptState.Terminal>(BusinessJson.decode(ser, """{"type":"outcome_unknown"}"""))
        assertEquals(OAuthAttemptState.WaitingForCallback, BusinessJson.decode(ser, """{"type":"waiting_for_callback"}"""))
    }

    @Test
    fun sessionReceiptsAndSubagentsSnapshotWireShapes() {
        val created = SessionSpawnResult.Created(AgentId(7), "", RevertClock(9_007_199_254_740_993L))
        val createdWire = """{"rootAgentId":7,"invocationId":"","initialRevertClock":"9007199254740993"}"""
        assertJsonEquals(createdWire, BusinessJson.encode(SessionSpawnResult.Created.serializer(), created))
        assertEquals(created, BusinessJson.decode(SessionSpawnResult.Created.serializer(), createdWire))

        val archivedAtText = "2026-12-13T09:30:00Z"
        val archivedAt = Instant.parse(archivedAtText)
        val archivedReceipt = SessionArchiveReceipt(AgentId(7), SessionLifecycle.Archived(archivedAt), changed = true)
        val archivedWire = """{"rootAgentId":7,"lifecycle":{"type":"archived","at":"$archivedAtText"},"changed":true}"""
        assertJsonEquals(archivedWire, BusinessJson.encode(SessionArchiveReceipt.serializer(), archivedReceipt))
        assertEquals(archivedReceipt, BusinessJson.decode(SessionArchiveReceipt.serializer(), archivedWire))

        val activeReceipt = SessionArchiveReceipt(AgentId(7), SessionLifecycle.Active, changed = true)
        val activeWire = """{"rootAgentId":7,"lifecycle":{"type":"active"},"changed":true}"""
        assertJsonEquals(activeWire, BusinessJson.encode(SessionArchiveReceipt.serializer(), activeReceipt))
        assertEquals(activeReceipt, BusinessJson.decode(SessionArchiveReceipt.serializer(), activeWire))

        val query = SubagentsQuery()
        val queryWire = """{"includeCompleted":false,"completedLimit":20}"""
        assertJsonEquals(queryWire, BusinessJson.encode(SubagentsQuery.serializer(), query))
        assertEquals(query, BusinessJson.decode(SubagentsQuery.serializer(), queryWire))

        val completedQuery = SubagentsQuery(includeCompleted = true, completedLimit = 0)
        val completedQueryWire = """{"includeCompleted":true,"completedLimit":0}"""
        assertJsonEquals(completedQueryWire, BusinessJson.encode(SubagentsQuery.serializer(), completedQuery))
        assertEquals(completedQuery, BusinessJson.decode(SubagentsQuery.serializer(), completedQueryWire))
        assertFailsWith<SerializationException> {
            BusinessJson.decode(SubagentsQuery.serializer(), """{"includeArchived":false}""")
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(SubagentsQuery.serializer(), """{"includeCompleted":false,"idleLimit":10}""")
        }

        val summary = SubagentSummary(
            agentId = AgentId(11),
            parentAgentId = AgentId(7),
            rootAgentId = AgentId(7),
            name = "Worker",
            cwd = AgentCwd("env-1", "/repo"),
            providerConfig = AgentProviderConfig.Acp("acp-1"),
            state = AgentStateValue.Completed.Failure("failed", false),
            updatedAt = archivedAt,
            online = true,
            createdAt = archivedAt,
            hasPendingAsk = false,
        )

        val summarySer = SubagentSummary.serializer()
        val summaryWire = BusinessJson.encode(summarySer, summary)
        assertEquals(summary, BusinessJson.decode(summarySer, summaryWire))
        val summaryNode = Json.parseToJsonElement(summaryWire).jsonObject
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                summarySer,
                JsonObject(summaryNode + ("status" to JsonPrimitive("Error"))).toString(),
            )
        }

        val rootSnapshot = SubagentsSnapshot(
            children = listOf(summary),
            hiddenCompletedCount = 3,
            selectedCwd = AgentCwd("env-1", "/repo"),
        )
        val snapSer = SubagentsSnapshot.serializer()
        assertEquals(rootSnapshot, BusinessJson.decode(snapSer, BusinessJson.encode(snapSer, rootSnapshot)))

        val emptySnapshot = SubagentsSnapshot(children = emptyList())
        val emptyWire = """{"children":[],"hiddenCompletedCount":0,"selectedCwd":null}"""
        assertJsonEquals(emptyWire, BusinessJson.encode(snapSer, emptySnapshot))
        assertEquals(emptySnapshot, BusinessJson.decode(snapSer, emptyWire))

        val snapshotNode = Json.parseToJsonElement(BusinessJson.encode(snapSer, rootSnapshot)).jsonObject
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                snapSer,
                JsonObject(snapshotNode + ("hiddenIdleCount" to JsonPrimitive(0))).toString(),
            )
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                snapSer,
                JsonObject(snapshotNode + ("selectedSessionLifecycle" to JsonNull)).toString(),
            )
        }
    }

    @Test
    fun agentCoreViewUsesStatePendingAsSingleSourceAndPreservesRunningCapabilities() {
        val waiting = PendingAwait(
            "wait-1",
            arguments = AwaitEventArguments("event", 5),
            timeoutAt = Instant.parse("2026-12-13T09:30:00Z"),
        )
        val core = AgentCoreView(
            state = AgentStateSnapshot(
                value = AgentStateValue.Running(AgentStateValue.AwaitPending(listOf(waiting))),
                pending = listOf(waiting),
                canResume = true,
                canCompact = true,
            ),
            settings = KodexAgentSettings(
                cwd = AgentCwd("env-1", "/repo"),
                runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp-1")),
            ),
            settingsCommitIndex = 1L,
            previousSettingsCwd = null,
            pendingAsk = null,
            llmRequestMeta = null,
            latestResponseTpsSample = null,
            lastStreamInvalidatingIndex = null,
            lastCompactionIndex = null,
            activeTurnStart = null,
            updatedAt = null,
        )
        val serializer = AgentCoreView.serializer()
        val wire = BusinessJson.encode(serializer, core)
        val root = Json.parseToJsonElement(wire).jsonObject
        assertFalse("pending" in root, "AgentCoreView must not duplicate top-level pending: $wire")
        assertFalse("ask" in root, "AgentCoreView must not carry legacy ask field: $wire")
        assertTrue("pendingAsk" in root, "AgentCoreView must explicitly emit pendingAsk: $wire")
        assertTrue("pending" in root.getValue("state").jsonObject)
        assertEquals(core, BusinessJson.decode(serializer, wire))
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, JsonObject(root + ("pending" to JsonArray(emptyList()))).toString())
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, JsonObject(root - "pendingAsk").toString())
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, JsonObject((root - "pendingAsk") + ("ask" to JsonNull)).toString())
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, JsonObject(root + ("ask" to JsonNull)).toString())
        }

        val largeAskId = AskId(9_007_199_254_740_993L)
        val pendingEntry = AskUserEntry(
            askId = largeAskId,
            questions = RequestUserInputArgs(
                listOf(RequestUserInputQuestion("q1", "Header", "Question?")),
            ),
            createdAt = Instant.parse("2026-12-13T09:31:00Z"),
        )
        val pendingCore = core.copy(pendingAsk = pendingEntry)
        val pendingWire = BusinessJson.encode(serializer, pendingCore)
        val askIdWire = Json.parseToJsonElement(pendingWire).jsonObject
            .getValue("pendingAsk").jsonObject.getValue("ask_id").jsonPrimitive
        assertTrue(askIdWire.isString)
        assertEquals("9007199254740993", askIdWire.content)
        assertEquals(pendingCore, BusinessJson.decode(serializer, pendingWire))

        val answeredEntry = pendingEntry.copy(
            answer = AskUserAnswer(
                response = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes")))),
                answeredAt = Instant.parse("2026-12-13T09:32:00Z"),
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            core.copy(pendingAsk = answeredEntry)
        }
        val answeredEntryWire = BusinessJson.encode(AskUserEntry.serializer(), answeredEntry)
        val answeredCoreWire = JsonObject(root + ("pendingAsk" to Json.parseToJsonElement(answeredEntryWire))).toString()
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, answeredCoreWire)
        }

        val parkedCore = core.copy(
            state = AgentStateSnapshot(
                value = AgentStateValue.AwaitPending(listOf(waiting)),
                pending = listOf(waiting),
            ),
            pendingSnapshotIndex = 9_007_199_254_740_993L,
        )
        val parkedWire = BusinessJson.encode(serializer, parkedCore)
        val parkedIndexWire = Json.parseToJsonElement(parkedWire).jsonObject
            .getValue("pendingSnapshotIndex").jsonPrimitive
        assertTrue(parkedIndexWire.isString)
        assertEquals("9007199254740993", parkedIndexWire.content)
        assertEquals(parkedCore, BusinessJson.decode(serializer, parkedWire))

        val withoutPendingIndex = JsonObject(root - "pendingSnapshotIndex").toString()
        assertEquals(core, BusinessJson.decode(serializer, withoutPendingIndex))
    }

    @Test
    fun agentControlStopRequestEnforcesMutualExclusionAndRoundTrips() {
        val serializer = AgentControlStopRequest.serializer()
        val legacyIdle = AgentControlStopRequest()
        val legacyWire = """{"expectedLeaseId":null,"epoch":null,"pendingSnapshotIndex":null}"""
        assertJsonEquals(legacyWire, BusinessJson.encode(serializer, legacyIdle))
        assertEquals(legacyIdle, BusinessJson.decode(serializer, legacyWire))
        assertEquals(legacyIdle, BusinessJson.decode(serializer, "{}"))
        assertEquals(legacyIdle, BusinessJson.decode(serializer, """{"expectedLeaseId":null}"""))

        val live = AgentControlStopRequest(expectedLeaseId = TurnLeaseId("lease-1"))
        val liveWire = """{"expectedLeaseId":"lease-1","epoch":null,"pendingSnapshotIndex":null}"""
        assertJsonEquals(liveWire, BusinessJson.encode(serializer, live))
        assertEquals(live, BusinessJson.decode(serializer, liveWire))
        assertEquals(live, BusinessJson.decode(serializer, """{"expectedLeaseId":"lease-1"}"""))

        val parked = AgentControlStopRequest(
            epoch = RevertClock(7L),
            pendingSnapshotIndex = 9_007_199_254_740_993L,
        )
        val parkedWire = """{"expectedLeaseId":null,"epoch":"7","pendingSnapshotIndex":"9007199254740993"}"""
        assertJsonEquals(parkedWire, BusinessJson.encode(serializer, parked))
        assertEquals(parked, BusinessJson.decode(serializer, parkedWire))
        assertEquals(
            parked,
            BusinessJson.decode(serializer, """{"epoch":"7","pendingSnapshotIndex":"9007199254740993"}"""),
        )

        assertFailsWith<IllegalArgumentException> {
            AgentControlStopRequest(epoch = RevertClock(1L), pendingSnapshotIndex = null)
        }
        assertFailsWith<IllegalArgumentException> {
            AgentControlStopRequest(epoch = null, pendingSnapshotIndex = 4L)
        }
        assertFailsWith<IllegalArgumentException> {
            AgentControlStopRequest(
                expectedLeaseId = TurnLeaseId("lease-1"),
                epoch = RevertClock(1L),
                pendingSnapshotIndex = 4L,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            AgentControlStopRequest(epoch = RevertClock(1L), pendingSnapshotIndex = 0L)
        }
        assertFailsWith<IllegalArgumentException> {
            AgentControlStopRequest(epoch = RevertClock(1L), pendingSnapshotIndex = -3L)
        }

        for (invalidWire in listOf(
            """{"epoch":"1"}""",
            """{"pendingSnapshotIndex":"4"}""",
            """{"expectedLeaseId":"lease-1","epoch":"1","pendingSnapshotIndex":"4"}""",
            """{"epoch":"1","pendingSnapshotIndex":"0"}""",
            """{"epoch":"1","pendingSnapshotIndex":"-3"}""",
        )) {
            assertFailsWith<SerializationException>(invalidWire) {
                BusinessJson.decode(serializer, invalidWire)
            }
        }

        val route = StatelessAgentRoutes.stop
        val wireTags = mapOf(
            StopResult.Requested to "Requested",
            StopResult.AlreadyRequested to "AlreadyRequested",
            StopResult.NoActiveLease to "NoActiveLease",
            StopResult.LeaseChanged to "LeaseChanged",
            StopResult.SettledParked to "SettledParked",
            StopResult.TargetChanged to "TargetChanged",
            StopResult.NoActiveWork to "NoActiveWork",
        )
        assertEquals(StopResult.entries.toSet(), wireTags.keys)
        for ((value, wire) in wireTags) {
            val expected = "\"$wire\""
            assertJsonEquals(expected, route.encodeValue(value))
            assertEquals(value, route.decodeValue(expected.encodeToByteArray()))
        }
    }

    private fun assertJsonEquals(expected: String, actual: String) {
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(actual))
    }
}
