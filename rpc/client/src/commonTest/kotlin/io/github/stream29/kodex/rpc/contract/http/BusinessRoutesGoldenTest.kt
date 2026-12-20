package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpAccountUsageSnapshot
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpQuotaBucket
import io.github.stream29.kodex.acp.contract.AcpQuotaGroup
import io.github.stream29.kodex.acp.contract.AcpQuotaRemaining
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesQuery
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.EnvironmentFileQuery
import io.github.stream29.kodex.utils.shellclient.ShellKind
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BusinessRoutesGoldenTest {
    @Test
    fun tabsCarryParentsAndRootPendingAsk() {
        val root = TabLookup.Found(AgentId(1), AgentId(1), null, "parent", AgentCwd("test", "/"),
            SessionLifecycle.Active, AgentStateValue.Empty, hasPendingAsk = true)
        val child = root.copy(agentId = AgentId(2), parentAgentId = root.agentId, lifecycle = null, hasPendingAsk = false)
        val snapshot = TabsSnapshot(listOf(child, TabLookup.NotFound(AgentId(3))), listOf(root))
        val wire = BusinessJson.encode(TabsSnapshot.serializer(), snapshot)
        assertTrue(wire.contains("\"parents\":[{"))
        assertTrue(wire.contains("\"hasPendingAsk\":true"))
        assertTrue(wire.contains("\"hasPendingAsk\":false"))
        assertEquals(snapshot, BusinessJson.decode(TabsSnapshot.serializer(), wire))
        val legacy = wire.substringBefore(",\"parents\":").replace(",\"hasPendingAsk\":false", "") + "}"
        assertEquals(TabsSnapshot(snapshot.entries), BusinessJson.decode(TabsSnapshot.serializer(), legacy))
    }

    @Test
    fun coversEachNumberedOperationAndOnlyOAuthExtensions() {
        val routes = BusinessRoutes.all
        val expectedIds = ((1..8) + (15..16) + (25..27) + listOf(30, 32, 33, 36, 37, 45, 50) +
            listOf(56, 57, 61, 62, 67, 70, 71, 73, 74) + (86..87) + (89..93) + (95..96) + (98..100) +
            (102..107) + (109..112) + 114 + (116..121)).map {
            "G" + it.toString().padStart(2, '0')
        } + (listOf(43) + (50..54) + (57..62) + 65 + (67..68)).map {
            "A" + it.toString().padStart(2, '0')
        } + listOf("OA-SSE", "OA-REL")
        assertEquals(expectedIds.toSet(), routes.map { it.id }.toSet())
        assertEquals(expectedIds.size, routes.size)
        assertEquals(14, routes.count { it.response.event != null })
        assertEquals(routes.size, routes.map { it.family to it.businessMethod }.toSet().size)
        assertEquals(routes.size * 2, routes.flatMap { listOf(it.positiveTestId, it.negativeTestId) }.toSet().size)
        assertEquals(routes.size, routes.map { it.method to it.pathTemplate }.toSet().size)
        assertEquals(
            setOf("A53", "G71"),
            routes.filter { it.response.event != null && it.method == BusinessHttpMethod.POST }.map { it.id }.toSet(),
        )
        with(GlobalBusinessRoutes.turnErrors) {
            assertEquals("A54", id)
            assertEquals(BusinessHttpMethod.GET, method)
            assertEquals("/api/turn/errors", pathTemplate)
            assertEquals(BusinessRecovery.FiniteStream, recovery)
            assertEquals(BusinessHttpResponse.Snapshot, response)
        }
        with(GlobalBusinessRoutes.followEnvironmentTerminalOutput) {
            assertEquals("G67", id)
            assertEquals(BusinessRecovery.FiniteStream, recovery)
        }
        assertTrue(routes.none { it.id == "G39" })
        with(GlobalBusinessRoutes.listSubagents) {
            assertEquals("G106", id)
            assertEquals("/api/session-catalog/agents/{agentId}/subagents", pathTemplate)
            assertEquals(BusinessHttpMethod.POST, method)
            assertTrue(BusinessErrorCode.AGENT_NOT_FOUND in domainErrors)
            assertTrue(BusinessErrorCode.INVALID_REQUEST in domainErrors)
        }
        for (row in routes) {
            assertTrue(row.pathTemplate.startsWith("/api/"), row.id)
            val holes = Regex("\\{([a-zA-Z]+)}").findAll(row.pathTemplate).map { it.groupValues[1] }.toList()
            assertEquals(holes, row.url.path.map { it.name }, row.id)
            if (row.method == BusinessHttpMethod.GET) assertNull(row.requestSerializer, row.id)
            if (row.requestSerializer == null) assertEquals(0, row.requestBytes, row.id)
            if (row.response.event != null) assertNotNull(row.budget.streamIdleTimeout, row.id)
        }
        for (control in StatelessAgentRoutes.controls) {
            assertEquals(202, control.successStatus, control.id)
            assertEquals(BusinessRecovery.TurnControl, control.recovery, control.id)
            assertTrue(BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT in control.domainErrors, control.id)
            assertFalse(control.domainErrors.any { it.name == "AGENT_COMPLETED" }, control.id)
        }
        assertTrue(routes.none { it.id == "G12" || it.id == "G13" || it.id == "G53" || it.id == "G54" })
        for (unregistered in listOf(
            "/api/invoke", "/api/events", "/rpc/v1", "/api/business/v1/models", "/agent/v1/connect",
            "/api/acp/configs", "/api/acp/sessions/{acpSessionId}/prompts",
            "/api/auth/openai", "/api/models", "/api/sessions", "/api/agents/{agentId}/environment",
            "/api/events/await", "/api/tools/web-search", "/api/tools/generate-image", "/api/acp/environments",
            "/api/agents/{agentId}/complete",
            "/api/settings/frontend/changes", "/api/settings/frontend/compare-and-set",
        )) {
            assertFalse(routes.any { it.pathTemplate == unregistered })
        }
        assertFalse(routes.any { "workspace" in it.pathTemplate.split('/') })
    }

    @Test
    fun projectionReadsAreRetryableJsonPosts() {
        val routes = listOf(
            AgentBusinessRoutes.snapshot, AgentBusinessRoutes.history, GlobalBusinessRoutes.readCatalog, GlobalBusinessRoutes.readTabs,
        )
        assertEquals(listOf("A67", "A68", "G120", "G121"), routes.map { it.id })
        assertEquals(
            listOf("/api/agents/{agentId}/snapshot", "/api/agents/{agentId}/history", "/api/session-catalog/read", "/api/session-catalog/tabs"),
            routes.map { it.pathTemplate },
        )
        assertEquals(listOf(BusinessBudget.QX, BusinessBudget.QX, BusinessBudget.QX, BusinessBudget.Q), routes.map { it.budget })
        for (route in routes) {
            assertEquals(BusinessHttpMethod.POST, route.method, route.id)
            assertEquals(BusinessHttpResponse.Json, route.response, route.id)
            assertNotNull(route.requestSerializer, route.id)
            assertEquals(BusinessRecovery.RetrySameQuery, route.recovery, route.id)
            assertEquals(BusinessCancellation.ReadWaitOnly, route.budget.cancellation, route.id)
            assertTrue(BusinessErrorCode.INVALID_REQUEST in route.domainErrors, route.id)
            if (route.family == BusinessFamily.Agent) {
                assertEquals(BusinessScope.HistoryWindow, route.scope)
                assertTrue(BusinessErrorCode.AGENT_NOT_INITIALIZED in route.domainErrors)
                assertTrue(BusinessErrorCode.INVALID_HISTORY_BOUNDARY in route.domainErrors)
                assertTrue(BusinessErrorCode.REVERT_CLOCK_MISMATCH in route.domainErrors)
            } else assertEquals(BusinessScope.Global, route.scope)
        }
        val latest = InitialWindow.Latest(192)
        val snapshot = assertNotNull(AgentBusinessRoutes.snapshot.requestSerializer)
        val history = assertNotNull(AgentBusinessRoutes.history.requestSerializer)
        val catalog = assertNotNull(GlobalBusinessRoutes.readCatalog.requestSerializer)
        val tabs = assertNotNull(GlobalBusinessRoutes.readTabs.requestSerializer)
        val open = """{"type":"open","window":{"type":"latest","size":192}}"""
        assertEquals(AgentSnapshotQuery.Open(latest), BusinessJson.decode(snapshot, open))
        assertEquals(
            AgentHistoryQuery.Window(latest),
            BusinessJson.decode(history, """{"type":"window","query":{"type":"latest","size":192}}"""),
        )
        assertFailsWith<SerializationException> { BusinessJson.decode(history, open) }
        assertEquals(CatalogReadQuery.GroupsOnly, BusinessJson.decode(catalog, """{"type":"groups_only"}"""))
        assertEquals(TabsQuery(listOf(AgentId(7), AgentId(2))), BusinessJson.decode(tabs, """{"agentIds":[7,2]}"""))
        assertFailsWith<SerializationException> { BusinessJson.decode(tabs, """{"agentIds":[7],"metadataOnly":true}""") }
    }

    @Test
    fun acpClientProfilesDeclareWriteConflictsOnGlobalRoutes() = with(GlobalBusinessRoutes) {
        val routes = listOf(listAcpClientConfigs, upsertAcpClientConfig, deleteAcpClientConfig, probeAcpClientConfigOptions)
        assertEquals(listOf("G102", "G103", "G104", "G105"), routes.map { it.id })
        assertEquals(
            listOf(
                "GET" to "/acp/clients",
                "POST" to "/acp/clients",
                "POST" to "/acp/clients/delete",
                "POST" to "/acp/clients/probe",
            ),
            routes.map { it.method.name to it.relativePath },
        )
        val upsert = assertNotNull(upsertAcpClientConfig.requestSerializer)
        val minimal = """{"name":"Custom","environmentId":"env","command":"acp-cli"}"""
        assertEquals(
            BusinessRequests.UpsertAcpClientConfig(name = "Custom", environmentId = "env", command = "acp-cli"),
            BusinessJson.decode(upsert, minimal),
        )
        assertTrue(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT in upsertAcpClientConfig.domainErrors)
        assertTrue(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT !in deleteAcpClientConfig.domainErrors)
    }

    @Test
    fun snapshotIncludesCurrentAcpOptions() {
        val route = AgentBusinessRoutes.snapshot
        val option = AcpConfigOption("model", "Model", currentValue = "live")
        val core = AgentCoreView(
            state = AgentStateSnapshot(AgentStateValue.Empty),
            settings = KodexAgentSettings(
                cwd = AgentCwd("local", "/tmp"), runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("client")),
            ),
            settingsCommitIndex = 1L, previousSettingsCwd = null, ask = null,
            llmRequestMeta = null, latestResponseTpsSample = null, lastStreamInvalidatingIndex = null,
            lastCompactionIndex = null, activeTurnStart = null, updatedAt = null,
        )
        assertEquals(emptyList(), core.acpConfigOptions)
        val snapshot = AgentSnapshotResult.Core(TimelineHead(RevertClock(0), 1L), core.copy(acpConfigOptions = listOf(option)))
        assertEquals(listOf(option), route.decodeValue(route.encodeValue(snapshot).encodeToByteArray()).core.acpConfigOptions)
    }

    @Test
    fun schedulesAndUsageReadOnceAndReturnRefreshResults() = runTest {
        val calls = mutableListOf<String>()
        val provider = SettingsAccountUsageState.Failed("provider probe failed")
        val acp = AcpAccountUsageState.Failed("client probe failed")
        val global = httpGlobalBusiness(object : BusinessHttpClient {
            override fun oauthAttemptStates(ref: AttemptRef): Nothing = error("Unexpected OAuth attempt")
            override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Nothing =
                error("Unexpected subscription: ${route.id}")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
            ): R {
                calls += route.id
                val value = with(GlobalBusinessRoutes) {
                    when (route.id) {
                        "G73" -> "[]"
                        "G98" -> getProviderAccountUsage.encodeValue(SettingsAccountUsageState.Unavailable)
                        "G99" -> refreshProviderAccountUsage.encodeValue(provider)
                        "G116" -> getAcpClientAccountUsage.encodeValue(AcpAccountUsageState.Idle)
                        "G117" -> {
                            assertEquals(BusinessRequests.RefreshAcpClientUsage(60L), body as Any?)
                            refreshAcpClientAccountUsage.encodeValue(acp)
                        }
                        else -> error("Unexpected call: ${route.id}")
                    }
                }
                return route.decodeValue(value.encodeToByteArray())
            }
        })
        assertEquals(emptyList(), global.listAllSchedules())
        assertEquals(SettingsAccountUsageState.Unavailable, global.getProviderAccountUsage("provider"))
        assertEquals(provider, global.refreshProviderAccountUsage("provider"))
        assertEquals(AcpAccountUsageState.Idle, global.getAcpClientAccountUsage("client"))
        assertEquals(acp, global.refreshAcpClientAccountUsage("client", 60L))
        assertEquals(listOf("G73", "G98", "G99", "G116", "G117"), calls)
    }

    @Test
    fun providerUsageReadAndRefreshAreUnary() = with(GlobalBusinessRoutes) {
        val routes = listOf(getProviderAccountUsage, refreshProviderAccountUsage)
        val prefix = "/api/providers/{providerId}/usage"
        assertEquals(listOf("G98", "G99"), routes.map { it.id })
        assertEquals(listOf(prefix, "$prefix/refresh"), routes.map { it.pathTemplate })
        assertEquals(listOf(BusinessHttpMethod.GET, BusinessHttpMethod.POST), routes.map { it.method })
        assertEquals(listOf(BusinessRecovery.RetrySameQuery, BusinessRecovery.NeverReplay), routes.map { it.recovery })
        assertTrue(routes.all { it.response == BusinessHttpResponse.Json && BusinessErrorCode.CREDENTIAL_NOT_FOUND in it.domainErrors })
    }

    @Test
    fun acpUsageRoutesAndStrictWireModel() = with(GlobalBusinessRoutes) {
        val routes = listOf(getAcpClientAccountUsage, refreshAcpClientAccountUsage)
        val prefix = "/api/acp/clients/{clientId}/usage"
        assertEquals(listOf("G116", "G117"), routes.map { it.id })
        assertEquals(listOf(prefix, "$prefix/refresh"), routes.map { it.pathTemplate })
        assertEquals(listOf(BusinessHttpMethod.GET, BusinessHttpMethod.POST), routes.map { it.method })
        assertEquals(listOf(BusinessBudget.Q, BusinessBudget.W), routes.map { it.budget })
        assertEquals(listOf(BusinessRecovery.RetrySameQuery, BusinessRecovery.NeverReplay), routes.map { it.recovery })
        assertEquals(listOf(BusinessHttpResponse.Json, BusinessHttpResponse.Json), routes.map { it.response })
        assertTrue(routes.all { it.scope == BusinessScope.AcpConfig && BusinessErrorCode.ACP_CLIENT_NOT_FOUND in it.domainErrors })
        assertEquals(setOf(BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.ACP_CLIENT_NOT_FOUND), routes.last().domainErrors)
        val balances = listOf(AcpQuotaRemaining.Fraction(0.0), AcpQuotaRemaining.Count(42, 0.6), AcpQuotaRemaining.Unavailable)
        val snapshot = AcpAccountUsageSnapshot(
            Instant.fromEpochMilliseconds(0), groups = listOf(AcpQuotaGroup("Model family",
                buckets = balances.mapIndexed { i, balance -> AcpQuotaBucket("$i", "Window $i", remaining = balance) })),
        )
        val states = listOf(
            AcpAccountUsageState.Idle, AcpAccountUsageState.Loading(snapshot), AcpAccountUsageState.Available(snapshot),
            AcpAccountUsageState.Failed("Process exited", snapshot),
            AcpAccountUsageState.Unavailable(AcpAccountUsageUnavailableReason.EnvironmentOffline, previous = snapshot),
        ) + AcpAccountUsageUnavailableReason.entries.map { AcpAccountUsageState.Unavailable(it) }
        val serializer = AcpAccountUsageState.serializer()
        states.forEach { assertEquals(it, BusinessJson.decode(serializer, BusinessJson.encode(serializer, it))) }
    }

    @Test
    fun environmentFilesUseExactTargetQueriesAndNonReplayableOpen() = with(GlobalBusinessRoutes) {
        val routes = listOf(validateEnvironmentDirectory, listEnvironmentEntries, openEnvironmentFileLocally)
        assertEquals(listOf("G08", "G107", "G109"), routes.map { it.id })
        assertEquals(
            listOf("validate", "list", "open-local").map { "/environments/{environmentId}/files/$it" },
            routes.map { it.relativePath },
        )
        assertEquals(listOf(BusinessBudget.QD, BusinessBudget.QD, BusinessBudget.W), routes.map { it.budget })
        for (route in routes) {
            assertEquals(BusinessHttpMethod.POST, route.method)
            assertEquals(BusinessScope.Environment, route.scope)
            val target = BusinessParameters.Environment(EnvironmentId("env-xiaoxin-ubuntu"))
            val url = route.url.encode(target)
            assertEquals(mapOf("environmentId" to target.environmentId.value), url.path)
            assertEquals(target, route.url.decode(url.path.mapValues { listOf(it.value) }, emptyMap()))
        }
        assertEquals(
            EnvironmentEntriesQuery("docs", "/repo"),
            BusinessJson.decode(
                assertNotNull(listEnvironmentEntries.requestSerializer),
                """{"directory":"docs","workingDirectory":"/repo"}""",
            ),
        )
        val file = EnvironmentFileQuery("docs/index.html", "/repo")
        val body = """{"path":"docs/index.html","workingDirectory":"/repo"}"""
        val entriesRequest = assertNotNull(listEnvironmentEntries.requestSerializer)
        val openRequest = assertNotNull(openEnvironmentFileLocally.requestSerializer)
        assertEquals(file, BusinessJson.decode(openRequest, body))
        assertEquals(
            EnvironmentFileQuery("/repo/docs/index.html"),
            BusinessJson.decode(openRequest, """{"path":"/repo/docs/index.html"}"""),
        )
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                entriesRequest,
                """{"directory":"/repo/docs","rootDirectory":"/repo"}""",
            )
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                openRequest,
                """{"path":"/repo/docs/index.html","rootDirectory":"/repo"}""",
            )
        }
        assertEquals(
            EnvironmentDirectoryPage("/repo/docs", "/repo", emptyList(), truncated = false, totalCount = 0),
            BusinessJson.decode(
                listEnvironmentEntries.responseSerializer,
                """{"type":"entries","directory":"/repo/docs","parentPath":"/repo","entries":[],"truncated":false,"totalCount":0}""",
            ),
        )
        assertEquals(
            EnvironmentFileOpenLocalResult(started = true),
            BusinessJson.decode(openEnvironmentFileLocally.responseSerializer, """{"started":true}"""),
        )
        assertEquals(BusinessRecovery.NeverReplay, openEnvironmentFileLocally.recovery)
    }

    @Test
    fun environmentShellCatalogRoutesUseStableIdsAndWireShapes() = with(GlobalBusinessRoutes) {
        val routes = listOf(
            listEnvironmentShells,
            upsertEnvironmentShell,
            deleteEnvironmentShell,
            refreshEnvironmentShells,
        )
        assertEquals(listOf("G110", "G111", "G112", "G114"), routes.map { it.id })
        assertEquals(
            listOf(
                "GET" to "/environments/{environmentId}/shells",
                "POST" to "/environments/shells",
                "POST" to "/environments/shells/delete",
                "POST" to "/environments/{environmentId}/shells/refresh",
            ),
            routes.map { it.method.name to it.relativePath },
        )
        assertEquals(listOf(BusinessBudget.Q, BusinessBudget.W, BusinessBudget.W, BusinessBudget.W), routes.map { it.budget })
        for (route in routes) {
            assertEquals(BusinessScope.Environment, route.scope, route.id)
        }
        val envId = EnvironmentId("env-workstation")
        assertEquals(
            BusinessParameters.Environment(envId),
            listEnvironmentShells.url.decode(mapOf("environmentId" to listOf("env-workstation")), emptyMap()),
        )
        val upsertReq = UpsertEnvironmentShellRequest(
            environmentId = envId,
            name = "ml-py",
            base = "bash",
            script = "exec /venv/bin/python -c \"\$KODEX_CMD\"",
            description = "ML Python environment",
            mode = UpsertEnvironmentShellMode.CreateOnly,
        )
        val upsertSer = assertNotNull(upsertEnvironmentShell.requestSerializer)
        assertEquals(upsertReq, BusinessJson.decode(upsertSer, BusinessJson.encode(upsertSer, upsertReq)))
        val deleteReq = DeleteEnvironmentShellRequest(environmentId = envId, name = "ml-py")
        val deleteSer = assertNotNull(deleteEnvironmentShell.requestSerializer)
        assertEquals(deleteReq, BusinessJson.decode(deleteSer, BusinessJson.encode(deleteSer, deleteReq)))

        val catalog = EnvironmentShellCatalog(
            environmentId = envId,
            osPlatform = OsPlatform.Linux,
            defaultShell = "bash",
            shells = listOf(
                EnvironmentShellDescriptor(
                    name = "bash",
                    spec = EnvironmentShellSpec.Direct(ShellKind.Bash, "/bin/bash", version = "5.2.26"),
                    isDefault = true,
                ),
                EnvironmentShellDescriptor(
                    name = upsertReq.name,
                    spec = EnvironmentShellSpec.Derived(upsertReq.base, upsertReq.script),
                    description = upsertReq.description,
                ),
            ),
        )
        val encodedCatalog = listEnvironmentShells.encodeValue(catalog)
        assertEquals(catalog, listEnvironmentShells.decodeValue(encodedCatalog.encodeToByteArray()))
    }

    @Test
    fun agentAskAnswerAndRenameRoutesHaveStableShapes() = with(AgentBusinessRoutes) {
        val answer = StatelessAgentRoutes.submitAskUserAnswer
        assertEquals("A58", answer.id)
        assertEquals("/api/agents/{agentId}/asks/{askId}/answer", answer.pathTemplate)
        assertEquals(200, answer.successStatus)
        assertTrue(StatelessAgentRoutes.controls.none { it.id == answer.id })
        assertTrue(BusinessErrorCode.ASK_UNAVAILABLE in answer.domainErrors)
        assertTrue(BusinessErrorCode.REVERT_CLOCK_MISMATCH in answer.domainErrors)
        assertTrue(BusinessErrorCode.GENERATION_EXHAUSTED in answer.domainErrors)
        for (value in listOf(0L, 3L, 2_147_483_648L, Long.MAX_VALUE)) {
            val parameters = BusinessParameters.Ask(AgentId(3556), AskId(value))
            val tokens = answer.url.encode(parameters)
            assertEquals(mapOf("agentId" to "3556", "askId" to value.toString()), tokens.path)
            assertTrue(tokens.query.isEmpty())
            assertEquals(parameters, answer.url.decode(tokens.path.mapValues { listOf(it.value) }, emptyMap()))
        }
        assertEquals("A43", renameAgent.id)
        assertEquals("renameAgent", renameAgent.businessMethod)
        assertEquals(BusinessHttpMethod.POST, renameAgent.method)
        assertEquals("/agents/{agentId}/rename", renameAgent.relativePath)
        assertEquals(BusinessScope.PersistentAgent, renameAgent.scope)
        assertEquals(setOf(BusinessErrorCode.AGENT_NOT_FOUND, BusinessErrorCode.INVALID_REQUEST), renameAgent.domainErrors)
        assertEquals(BusinessRequests.RenameAgent("项目"), BusinessJson.decode(
            assertNotNull(renameAgent.requestSerializer), """{"name":"项目"}""",
        ))
    }

    @Test
    fun sessionSpawnAcceptsAnOptionalName() = with(GlobalBusinessRoutes.spawnSession) {
        assertEquals("G45", id)
        assertEquals(BusinessHttpMethod.POST, method)
        assertEquals("/sessions/spawn", relativePath)
        val body = assertNotNull(requestSerializer)
        assertEquals(SessionSpawnRequest(), BusinessJson.decode(body, "{}"))
        assertEquals(SessionSpawnRequest(name = "项目"), BusinessJson.decode(body, """{"name":"项目"}"""))
    }

    @Test
    fun scheduleRoutesUseUnifiedAgentIdWireFormat() {
        val createdAt = Instant.parse("2026-12-06T00:00:00Z")
        val triggerAt = Instant.parse("2026-12-06T00:01:00Z")
        val record = ScheduleRecord(
            9_007_199_254_740_997L, AgentId(7), triggerAt, description = "wake", message = "Read mail", createdAt = createdAt,
        )
        val wire = """{"schedule_id":"9007199254740997","agent_id":7,"trigger_at":"2026-12-06T00:01:00Z","cron":null,"description":"wake","message":"Read mail","enabled":true,"created_at":"2026-12-06T00:00:00Z"}"""
        with(GlobalBusinessRoutes) {
            assertEquals(wire, BusinessJson.encode(updateSchedule.responseSerializer, record))
            assertEquals(record, BusinessJson.decode(updateSchedule.responseSerializer, wire))
            val catalogWire = """[{"record":$wire}]"""
            val detailedWire = """[{"record":$wire,"sessionAwaitingEvent":true,"sessionHasError":true}]"""
            assertEquals(listOf(ManagedScheduleEntry(record)), BusinessJson.decode(listAllSchedules.responseSerializer, catalogWire))
            assertEquals(
                listOf(ManagedScheduleEntry(record, sessionAwaitingEvent = true, sessionHasError = true)),
                BusinessJson.decode(listAllSchedules.responseSerializer, detailedWire),
            )
        }
    }

    @Test
    fun unifiedCatalogQueriesHaveStableWireShapes() = with(GlobalBusinessRoutes) {
        assertEquals(
            CatalogReadQuery.GroupPage(UnifiedSessionGroupQuery("env", null)),
            BusinessJson.decode(
                assertNotNull(readCatalog.requestSerializer),
                """{"type":"group_page","query":{"environmentId":"env","cwd":null}}""",
            ),
        )
        assertEquals(UnifiedTasksQuery(), BusinessJson.decode(assertNotNull(listTaskSessions.requestSerializer), "{}"))
        assertTrue(BusinessErrorCode.INVALID_SCHEDULE in updateSchedule.domainErrors)
    }

    @Test
    fun globalSchedulesHaveStablePathsAndPartialEditWireFormat() {
        val catalog = GlobalBusinessRoutes.listAllSchedules
        val update = GlobalBusinessRoutes.updateSchedule
        assertEquals(listOf("G73", "G74"), listOf(catalog.id, update.id))
        assertEquals("/schedules", catalog.relativePath)
        assertEquals("/schedules/update", update.relativePath)
        assertEquals(BusinessHttpMethod.GET, catalog.method)
        assertEquals(BusinessHttpResponse.Json, catalog.response)
        assertEquals(BusinessRecovery.RetrySameQuery, catalog.recovery)
        assertNull(catalog.response.event)
        assertEquals(setOf(BusinessErrorCode.INVALID_SCHEDULE, BusinessErrorCode.SCHEDULE_NOT_FOUND), update.domainErrors)
        val serializer = assertNotNull(update.requestSerializer)
        val create = BusinessRequests.CreateSchedule(ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 1 * * 1-5"), "wake", "Read mail")
        assertEquals(
            """{"trigger":{"type":"cron","expression":"CRON_TZ=UTC 0 1 * * 1-5"},"description":"wake","message":"Read mail"}""",
            BusinessJson.encode(BusinessRequests.CreateSchedule.serializer(), create),
        )
        val edit = BusinessRequests.UpdateSchedule(9_007_199_254_740_993L, message = "Read reports", enabled = false)
        assertEquals(edit, BusinessJson.decode(serializer, """{"scheduleId":"9007199254740993","message":"Read reports","enabled":false}"""))
        assertEquals(
            """{"scheduleId":"9007199254740993","trigger":null,"description":null,"message":"Read reports","enabled":false}""",
            BusinessJson.encode(serializer, edit),
        )
        assertEquals(
            BusinessRequests.UpdateSchedule(edit.scheduleId, description = "new name"),
            BusinessJson.decode(serializer, """{"scheduleId":"9007199254740993","description":"new name"}"""),
        )
    }

    @Test
    fun typedUrlBoundsAndStrictMultiplicity() {
        val ask = StatelessAgentRoutes.submitAskUserAnswer.url
        assertEquals(
            BusinessParameters.Ask(AgentId(Int.MAX_VALUE), AskId(2_147_483_648L)),
            ask.decode(mapOf("agentId" to listOf("2147483647"), "askId" to listOf("2147483648")), emptyMap()),
        )
        assertFailsWith<SerializationException> {
            ask.decode(mapOf("agentId" to listOf("2147483648"), "askId" to listOf("3")), emptyMap())
        }
        assertFailsWith<SerializationException> {
            ask.decode(mapOf("agentId" to listOf("1"), "askId" to listOf("3", "4")), emptyMap())
        }
        for (bad in listOf("-1", "-0", "+1", "01", "9223372036854775808", "1e0", "١")) {
            assertFailsWith<SerializationException> {
                ask.decode(mapOf("agentId" to listOf("1"), "askId" to listOf(bad)), emptyMap())
            }
        }
        assertEquals(AgentId(1), StatelessAgentRoutes.headChanges.url.decode(mapOf("agentId" to listOf("1")), emptyMap()).agentId)
        assertEquals(Unit, GlobalBusinessRoutes.listPasskeys.url.decode(emptyMap(), emptyMap()))
        val follow = GlobalBusinessRoutes.followEnvironmentTerminalOutput.url
        val followParams = BusinessParameters.TerminalFollow(EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"), ULong.MAX_VALUE)
        val followTokens = follow.encode(followParams)
        assertEquals("18446744073709551615", followTokens.query["offset"])
        assertEquals(
            followParams,
            follow.decode(followTokens.path.mapValues { listOf(it.value) }, followTokens.query.mapValues { listOf(it.value) }),
        )
    }

    @Test
    fun approvedDefaultsAndExistingDomainValues() {
        val directories = GlobalBusinessRoutes.listEnvironmentEntries
        val request = assertNotNull(GlobalBusinessRoutes.validateEnvironmentDirectory.requestSerializer)
        assertEquals(DirectoryQuery("子", "/tmp"), BusinessJson.decode(request, """{"path":"子","launchBaseDirectory":"/tmp"}"""))
        val directoryRequest = assertNotNull(directories.requestSerializer)
        assertEquals(
            EnvironmentEntriesQuery("子", "/tmp", directoriesOnly = true),
            BusinessJson.decode(directoryRequest, """{"directory":"子","workingDirectory":"/tmp","directoriesOnly":true}"""),
        )
        val failure = DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
        assertEquals(200, directories.successStatus)
        assertEquals("""{"type":"failure","reason":"EnvironmentOffline","parentDirectory":null}""", directories.encodeValue(failure))
        assertEquals("false", GlobalBusinessRoutes.compareAndSetSettings.encodeValue(false))
        val submitRoute = StatelessAgentRoutes.submit
        val submit = assertNotNull(submitRoute.requestSerializer)
        val largerThanLoginLimit = "{\"commandId\":\"large-message\",\"content\":[{\"type\":\"input_text\",\"text\":\"${"中".repeat(6000)}\"}]}"
        assertTrue(largerThanLoginLimit.encodeToByteArray().size in 16385..submitRoute.budget.requestBytes)
        assertEquals(1, BusinessJson.decode(submit, largerThanLoginLimit).content.size)
    }

    @Test
    fun sessionArchiveAndUnarchiveRoutesHaveStableIdsPathsErrorsAndReceiptWireFormat() = with(GlobalBusinessRoutes) {
        assertEquals("G118", archiveSession.id)
        assertEquals(BusinessHttpMethod.POST, archiveSession.method)
        assertEquals("/api/sessions/{rootAgentId}/archive", archiveSession.pathTemplate)
        assertEquals(BusinessScope.SessionRoot, archiveSession.scope)
        assertEquals(BusinessBudget.W, archiveSession.budget)
        assertNull(archiveSession.requestSerializer)
        assertEquals(setOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.SESSION_HAS_SCHEDULES), archiveSession.domainErrors)

        assertEquals("G119", unarchiveSession.id)
        assertEquals(BusinessHttpMethod.POST, unarchiveSession.method)
        assertEquals("/api/sessions/{rootAgentId}/unarchive", unarchiveSession.pathTemplate)
        assertEquals(BusinessScope.SessionRoot, unarchiveSession.scope)
        assertEquals(BusinessBudget.W, unarchiveSession.budget)
        assertNull(unarchiveSession.requestSerializer)
        assertEquals(setOf(BusinessErrorCode.SESSION_NOT_FOUND), unarchiveSession.domainErrors)

        val archivedAt = Instant.parse("2026-12-13T12:00:00Z")
        val archived = SessionArchiveReceipt(AgentId(7), SessionLifecycle.Archived(archivedAt), changed = true)
        val archivedWire = """{"rootAgentId":7,"lifecycle":{"type":"archived","at":"$archivedAt"},"changed":true}"""
        assertEquals(archivedWire, archiveSession.encodeValue(archived))
        assertEquals(archived, archiveSession.decodeValue(archivedWire.encodeToByteArray()))

        val restored = SessionArchiveReceipt(AgentId(7), SessionLifecycle.Active, changed = false)
        val restoredWire = """{"rootAgentId":7,"lifecycle":{"type":"active"},"changed":false}"""
        assertEquals(restoredWire, unarchiveSession.encodeValue(restored))
        assertEquals(restored, unarchiveSession.decodeValue(restoredWire.encodeToByteArray()))
    }

    @Test
    fun stopRouteForwardsLiveAndParkedTargetsAndAllStopResults() = runTest {
        val route = StatelessAgentRoutes.stop
        assertEquals("A65", route.id)
        assertEquals(BusinessHttpMethod.POST, route.method)
        assertEquals("/api/agents/{agentId}/controls/stop", route.pathTemplate)
        val requestSerializer = assertNotNull(route.requestSerializer)

        val liveRequest = AgentControlStopRequest(expectedLeaseId = TurnLeaseId("lease-42"))
        assertEquals(
            liveRequest,
            BusinessJson.decode(requestSerializer, BusinessJson.encode(requestSerializer, liveRequest)),
        )
        val parkedRequest = AgentControlStopRequest(
            epoch = RevertClock(3L),
            pendingSnapshotIndex = 9_007_199_254_740_993L,
        )
        assertEquals(
            parkedRequest,
            BusinessJson.decode(requestSerializer, BusinessJson.encode(requestSerializer, parkedRequest)),
        )

        val allResults = listOf(
            StopResult.Requested,
            StopResult.AlreadyRequested,
            StopResult.NoActiveLease,
            StopResult.LeaseChanged,
            StopResult.SettledParked,
            StopResult.TargetChanged,
            StopResult.NoActiveWork,
        )
        assertEquals(allResults.toSet(), StopResult.entries.toSet())
        for (result in allResults) {
            assertEquals(result, route.decodeValue(route.encodeValue(result).encodeToByteArray()))
        }

        val recorded = mutableListOf<Pair<AgentId, AgentControlStopRequest>>()
        val replies = ArrayDeque(listOf(StopResult.Requested, StopResult.SettledParked, StopResult.TargetChanged))
        val business = httpAgentBusiness(object : BusinessHttpClient {
            override fun oauthAttemptStates(ref: AttemptRef): Nothing = error("Unexpected OAuth attempt")
            override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Nothing =
                error("Unexpected subscription: ${route.id}")
            override suspend fun <P, B, R> unary(
                route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
            ): R {
                assertEquals(StatelessAgentRoutes.stop.id, route.id)
                recorded += (parameters as BusinessParameters.Agent).agentId to (body as AgentControlStopRequest)
                val reply = replies.removeFirst()
                return route.decodeValue(StatelessAgentRoutes.stop.encodeValue(reply).encodeToByteArray())
            }
        })

        assertEquals(StopResult.Requested, business.stop(AgentId(7), liveRequest))
        assertEquals(StopResult.SettledParked, business.stop(AgentId(7), parkedRequest))
        assertEquals(StopResult.TargetChanged, business.stop(AgentId(7), parkedRequest))
        assertEquals(
            listOf(AgentId(7) to liveRequest, AgentId(7) to parkedRequest, AgentId(7) to parkedRequest),
            recorded,
        )
    }

    @Test
    fun backendSettingsRoutesEncodeNewLineKeyAndFrontendErrorHooks() = with(GlobalBusinessRoutes) {
        assertEquals("G15", getSettingsFlow.id)
        assertEquals("/api/settings/backend/changes", getSettingsFlow.pathTemplate)
        assertEquals("G16", compareAndSetSettings.id)
        assertEquals("/api/settings/backend/compare-and-set", compareAndSetSettings.pathTemplate)

        val expect = BackendSettings(
            contextSources = AgentContextSourceSettings(),
            newSession = KodexNewSessionSettings(),
            sessionTitle = SessionTitleSettings(),
            mcpServers = emptyMap(),
            newLineKey = NewLineKey.ShiftEnter,
            frontendErrorHooks = emptyList(),
        )
        val update = expect.copy(
            newLineKey = NewLineKey.Enter,
            frontendErrorHooks = listOf(
                NotificationHook(
                    name = "fe-error",
                    types = setOf(NotificationHookType.StopUnhandledError),
                    command = "echo fe",
                    environmentId = "env-1",
                ),
            ),
        )
        val encodedSnapshot = getSettingsFlow.encodeValue(update)
        assertTrue("\"newLineKey\":\"enter\"" in encodedSnapshot)
        assertTrue("\"frontendErrorHooks\":[{" in encodedSnapshot)
        assertEquals(update, getSettingsFlow.decodeValue(encodedSnapshot.encodeToByteArray()))

        val casSerializer = assertNotNull(compareAndSetSettings.requestSerializer)
        val casPayload = BusinessRequests.CompareAndSet(expect, update)
        val encodedCas = BusinessJson.encode(casSerializer, casPayload)
        assertEquals(casPayload, BusinessJson.decode(casSerializer, encodedCas))
    }
}
