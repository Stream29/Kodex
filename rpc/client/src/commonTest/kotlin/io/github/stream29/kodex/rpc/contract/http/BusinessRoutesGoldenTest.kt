package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpAccountUsageSnapshot
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.acp.contract.AcpQuotaBucket
import io.github.stream29.kodex.acp.contract.AcpQuotaGroup
import io.github.stream29.kodex.acp.contract.AcpQuotaRemaining
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.client.http.isConflatableStream
import io.github.stream29.kodex.rpc.client.http.isMultiplexableStream
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesQuery
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileQuery
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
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
    fun coversEachNumberedOperationAndOnlyOAuthExtensions() {
        val routes = BusinessRoutes.all
        val expectedIds = ((1..9) + (11..16) + (25..27) + (29..33) + (35..37) + listOf(43, 45, 46, 47, 50) +
            (56..57) + (61..68) + (70..74) + (82..100) + (102..119)).map {
            "G" + it.toString().padStart(2, '0')
        } + ((8..11) + listOf(16, 34, 35, 37, 40, 41, 43, 44)).map {
            "A" + it.toString().padStart(2, '0')
        } + listOf("OA-GET", "OA-SSE", "OA-REL")
        assertEquals(expectedIds.toSet(), routes.map { it.id }.toSet())
        assertEquals(routes.size, routes.map { it.family to it.businessMethod }.toSet().size)
        assertEquals(routes.size * 2, routes.flatMap { listOf(it.positiveTestId, it.negativeTestId) }.toSet().size)
        assertEquals(routes.size, routes.map { it.method to it.pathTemplate }.toSet().size)
        assertFalse(routes.any { it.response == BusinessHttpResponse.Text })
        assertEquals(
            setOf("G71", "G82"),
            routes.filter { it.response.event != null && it.method == BusinessHttpMethod.POST }.map { it.id }.toSet(),
        )
        assertEquals(
            routes.filter { it.response.event != null }.map { it.id }.toSet() - setOf("G82"),
            routes.filter { it.isMultiplexableStream() }.map { it.id }.toSet(),
        )
        assertTrue(GlobalBusinessRoutes.unifiedSessionCatalogNonce.isConflatableStream())
        with(GlobalBusinessRoutes.followEnvironmentTerminalOutput) {
            assertEquals("G67", id)
            assertEquals(BusinessRecovery.FiniteStream, recovery)
            assertTrue(isMultiplexableStream())
            assertFalse(isConflatableStream())
        }
        assertTrue(routes.none { it.id == "G39" })
        with(GlobalBusinessRoutes.listSubagents) {
            assertEquals("G106", id)
            assertEquals("/api/session-catalog/agents/{agentId}/subagents", pathTemplate)
            assertEquals(BusinessHttpMethod.POST, method)
            assertTrue(BusinessErrorCode.AGENT_NOT_FOUND in domainErrors)
            assertTrue(BusinessErrorCode.INVALID_REQUEST in domainErrors)
            assertNull(legacyMethod)
        }
        for (row in routes) {
            assertTrue(row.pathTemplate.startsWith("/api/"), row.id)
            val holes = Regex("\\{([a-zA-Z]+)}").findAll(row.pathTemplate).map { it.groupValues[1] }.toList()
            assertEquals(holes, row.url.path.map { it.name }, row.id)
            if (row.method == BusinessHttpMethod.GET) assertNull(row.requestSerializer, row.id)
            if (row.requestSerializer == null) assertEquals(0, row.requestBytes, row.id)
            if (row.response.event != null) assertNotNull(row.budget.streamIdleTimeout, row.id)
        }
        assertEquals("A64", StatelessAgentRoutes.completeAgent.id)
        assertEquals(
            setOf(BusinessErrorCode.AGENT_NOT_FOUND, BusinessErrorCode.INVALID_REQUEST),
            StatelessAgentRoutes.completeAgent.domainErrors,
        )
        assertEquals("A66", StatelessAgentRoutes.reopenAgent.id)
        assertEquals(BusinessHttpMethod.POST, StatelessAgentRoutes.reopenAgent.method)
        assertEquals("/api/agents/{agentId}/reopen", StatelessAgentRoutes.reopenAgent.pathTemplate)
        assertEquals(
            setOf(BusinessErrorCode.AGENT_NOT_FOUND, BusinessErrorCode.INVALID_REQUEST),
            StatelessAgentRoutes.reopenAgent.domainErrors,
        )
        for (control in StatelessAgentRoutes.controls) {
            assertTrue(BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT in control.domainErrors, control.id)
            assertFalse(control.domainErrors.any { it.name == "AGENT_COMPLETED" }, control.id)
        }
        assertTrue(routes.none { it.id == "G53" || it.id == "G54" })
        for (unregistered in listOf(
            "/api/invoke", "/api/events", "/rpc/v1", "/api/business/v1/models", "/agent/v1/connect",
            "/api/acp/configs", "/api/acp/sessions/{acpSessionId}/prompts",
            "/api/auth/openai", "/api/models", "/api/sessions", "/api/agents/{agentId}/environment",
            "/api/events/await", "/api/tools/web-search", "/api/tools/generate-image", "/api/acp/environments",
            "/api/agents/{agentId}/workspace/compare-and-set",
        )) {
            assertFalse(routes.any { it.pathTemplate == unregistered })
        }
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
        for (route in listOf(upsertAcpClientConfig, deleteAcpClientConfig)) {
            assertTrue(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT in route.domainErrors)
        }
    }

    @Test
    fun acpUsageRoutesAndStrictWireModel() = with(GlobalBusinessRoutes) {
        val routes = listOf(getAcpClientAccountUsage, getAcpClientAccountUsageFlow, refreshAcpClientAccountUsage)
        val prefix = "/api/acp/clients/{clientId}/usage"
        assertEquals(listOf("G115", "G116", "G117"), routes.map { it.id })
        assertEquals(listOf(prefix, "$prefix/changes", "$prefix/refresh"), routes.map { it.pathTemplate })
        assertEquals(listOf(BusinessHttpMethod.GET, BusinessHttpMethod.GET, BusinessHttpMethod.POST), routes.map { it.method })
        assertEquals(listOf(BusinessBudget.Q, BusinessBudget.S, BusinessBudget.W), routes.map { it.budget })
        assertEquals(listOf(BusinessRecovery.RetrySameQuery, BusinessRecovery.RefreshSnapshot, BusinessRecovery.NeverReplay), routes.map { it.recovery })
        assertEquals(listOf(BusinessHttpResponse.Json, BusinessHttpResponse.Snapshot, BusinessHttpResponse.NoContent), routes.map { it.response })
        assertTrue(routes.all { it.scope == BusinessScope.AcpConfig && BusinessErrorCode.ACP_CLIENT_NOT_FOUND in it.domainErrors })
        assertEquals(setOf(BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.ACP_CLIENT_NOT_FOUND), routes.last().domainErrors)
        assertTrue(getAcpClientAccountUsageFlow.isMultiplexableStream())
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
    fun workspaceFilesUseExactTargetQueriesAndNonReplayableOpen() = with(GlobalBusinessRoutes) {
        val routes = listOf(listWorkspaceEntries, readWorkspaceFile, openWorkspaceFileLocally)
        assertEquals(listOf("G107", "G108", "G109"), routes.map { it.id })
        assertEquals(
            listOf("/workspace/entries/list", "/workspace/files/read", "/workspace/files/open-local"),
            routes.map { it.relativePath },
        )
        assertEquals(listOf(BusinessBudget.QD, BusinessBudget.QD, BusinessBudget.W), routes.map { it.budget })
        for (route in routes) {
            assertEquals(BusinessHttpMethod.POST, route.method)
            assertEquals(BusinessScope.Directory, route.scope)
            assertNull(route.legacyMethod)
        }
        assertEquals(
            WorkspaceEntriesQuery("env", "docs", "/repo"),
            BusinessJson.decode(
                assertNotNull(listWorkspaceEntries.requestSerializer),
                """{"environmentId":"env","directory":"docs","workingDirectory":"/repo"}""",
            ),
        )
        val file = WorkspaceFileQuery("env", "docs/index.html", "/repo")
        val body = """{"environmentId":"env","path":"docs/index.html","workingDirectory":"/repo"}"""
        val entriesRequest = assertNotNull(listWorkspaceEntries.requestSerializer)
        val readRequest = assertNotNull(readWorkspaceFile.requestSerializer)
        val openRequest = assertNotNull(openWorkspaceFileLocally.requestSerializer)
        assertEquals(file, BusinessJson.decode(readRequest, body))
        assertEquals(file, BusinessJson.decode(openRequest, body))
        assertEquals(
            WorkspaceFileQuery("env", "/repo/docs/index.html"),
            BusinessJson.decode(readRequest, """{"environmentId":"env","path":"/repo/docs/index.html"}"""),
        )
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                entriesRequest,
                """{"environmentId":"env","directory":"/repo/docs","rootDirectory":"/repo"}""",
            )
        }
        for (serializer in listOf(readRequest, openRequest)) {
            assertFailsWith<SerializationException> {
                BusinessJson.decode(
                    serializer,
                    """{"environmentId":"env","path":"/repo/docs/index.html","rootDirectory":"/repo"}""",
                )
            }
        }
        assertEquals(
            WorkspaceEntriesResult("/repo/docs", "/repo", emptyList(), truncated = false, totalCount = 0),
            BusinessJson.decode(
                listWorkspaceEntries.responseSerializer,
                """{"directory":"/repo/docs","parentPath":"/repo","entries":[],"truncated":false,"totalCount":0}""",
            ),
        )
        val hash = "a".repeat(64)
        assertEquals(
            WorkspaceFileReadResult(
                "/repo/docs/index.html", "text/html", WorkspaceFileKind.Html, 6L,
                textContent = "<p>hi!", contentSha256 = hash,
            ),
            BusinessJson.decode(
                readWorkspaceFile.responseSerializer,
                """{"canonicalPath":"/repo/docs/index.html","mimeType":"text/html","kind":"Html","sizeBytes":"6","textContent":"<p>hi!","contentSha256":"$hash"}""",
            ),
        )
        assertEquals(
            WorkspaceFileOpenLocalResult(started = true),
            BusinessJson.decode(openWorkspaceFileLocally.responseSerializer, """{"started":true}"""),
        )
        assertEquals(BusinessRecovery.NeverReplay, openWorkspaceFileLocally.recovery)
    }

    @Test
    fun environmentShellCatalogRoutesUseLockedG110ToG114IdsAndWireShapes() = with(GlobalBusinessRoutes) {
        val routes = listOf(
            listEnvironmentShells,
            upsertEnvironmentShell,
            deleteEnvironmentShell,
            setEnvironmentDefaultShell,
            refreshEnvironmentShells,
        )
        assertEquals(listOf("G110", "G111", "G112", "G113", "G114"), routes.map { it.id })
        assertEquals(
            listOf(
                "GET" to "/environments/{environmentId}/shells",
                "POST" to "/environments/shells",
                "POST" to "/environments/shells/delete",
                "POST" to "/environments/shells/set-default",
                "POST" to "/environments/{environmentId}/shells/refresh",
            ),
            routes.map { it.method.name to it.relativePath },
        )
        assertEquals(listOf(BusinessBudget.Q, BusinessBudget.W, BusinessBudget.W, BusinessBudget.W, BusinessBudget.W), routes.map { it.budget })
        for (route in routes) {
            assertEquals(BusinessScope.Environment, route.scope, route.id)
            assertNull(route.legacyMethod, route.id)
        }
        val envId = EnvironmentId("env-workstation")
        assertEquals(
            BusinessParameters.Environment(envId),
            listEnvironmentShells.url.decode(mapOf("environmentId" to listOf("env-workstation")), emptyMap()),
        )
        val upsertReq = UpsertEnvironmentShellRequest(
            environmentId = envId,
            name = "ml-py",
            kind = ShellKind.Python,
            spec = ShellLaunchSpec.Derived(base = "bash", script = "source /venv/bin/activate && exec python -u -i"),
            description = "ML Python environment",
            mode = UpsertEnvironmentShellMode.CreateOnly,
        )
        val upsertSer = assertNotNull(upsertEnvironmentShell.requestSerializer)
        assertEquals(upsertReq, BusinessJson.decode(upsertSer, BusinessJson.encode(upsertSer, upsertReq)))
        val deleteReq = DeleteEnvironmentShellRequest(environmentId = envId, name = "ml-py")
        val deleteSer = assertNotNull(deleteEnvironmentShell.requestSerializer)
        assertEquals(deleteReq, BusinessJson.decode(deleteSer, BusinessJson.encode(deleteSer, deleteReq)))
        val setDefaultReq = SetEnvironmentDefaultShellRequest(environmentId = envId, name = null)
        val setDefaultSer = assertNotNull(setEnvironmentDefaultShell.requestSerializer)
        assertEquals(setDefaultReq, BusinessJson.decode(setDefaultSer, BusinessJson.encode(setDefaultSer, setDefaultReq)))

        val catalog = EnvironmentShellCatalog(
            environmentId = envId,
            osPlatform = OsPlatform.Linux,
            defaultShell = "bash",
            hostDefaultShell = "bash",
            defaultShellOverride = null,
            shells = listOf(
                EnvironmentShellDescriptor(
                    name = "bash",
                    kind = ShellKind.Bash,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct(executable = "/bin/bash"),
                    version = "5.2.26",
                    isDefault = true,
                ),
            ),
        )
        val encodedCatalog = listEnvironmentShells.encodeValue(catalog)
        assertEquals(catalog, listEnvironmentShells.decodeValue(encodedCatalog.encodeToByteArray()))
    }

    @Test
    fun onlyAgentSqlRoutesRetainBearerTransportRequirement() {
        assertEquals(setOf("G46", "G47"), BusinessRoutes.all.filter { it.requiresBearer }.map { it.id }.toSet())
    }

    @Test
    fun agentAskAnswerWorkspaceAndRenameRoutesHaveStableShapes() = with(AgentBusinessRoutes) {
        assertEquals("A16", submitAskUserAnswer.id)
        assertEquals(submitAskUserAnswer.pathTemplate, StatelessAgentRoutes.submitAskUserAnswer.pathTemplate)
        assertEquals(200, StatelessAgentRoutes.submitAskUserAnswer.successStatus)
        assertTrue(StatelessAgentRoutes.controls.none { it.id == StatelessAgentRoutes.submitAskUserAnswer.id })
        assertTrue(BusinessErrorCode.ASK_ALREADY_CANCELLED in StatelessAgentRoutes.submitAskUserAnswer.domainErrors)
        assertTrue(BusinessErrorCode.REVERT_CLOCK_MISMATCH in StatelessAgentRoutes.submitAskUserAnswer.domainErrors)
        assertTrue(BusinessErrorCode.GENERATION_EXHAUSTED in StatelessAgentRoutes.submitAskUserAnswer.domainErrors)
        assertEquals(
            BusinessParameters.Ask(AgentId(4), AskId(0)),
            submitAskUserAnswer.url.decode(mapOf("agentId" to listOf("4"), "askId" to listOf("0")), emptyMap()),
        )
        assertEquals("A35", getWorkspace.id)
        assertEquals(BusinessHttpMethod.GET, getWorkspace.method)
        assertEquals("/agents/{agentId}/workspace", getWorkspace.relativePath)
        assertNull(getWorkspace.requestSerializer)
        val cwd = AgentCwd("env-remote", "/repo")
        assertEquals("""{"environmentId":"env-remote","path":"/repo"}""", getWorkspace.encodeValue(cwd))
        assertEquals("A43", renameSession.id)
        assertEquals("/agents/{agentId}/rename", renameSession.relativePath)
        assertTrue(BusinessErrorCode.SESSION_NOT_FOUND in renameSession.domainErrors)
        assertEquals("A44", getSessionName.id)
        assertEquals(BusinessHttpMethod.GET, getSessionName.method)
        assertEquals("/agents/{agentId}/session-name", getSessionName.relativePath)
        assertEquals(BusinessScope.PersistentAgent, getSessionName.scope)
        assertNull(getSessionName.requestSerializer)
        assertEquals(setOf(BusinessErrorCode.AGENT_NOT_FOUND, BusinessErrorCode.SESSION_NOT_FOUND), getSessionName.domainErrors)
        assertEquals("""{"name":null}""", getSessionName.encodeValue(BusinessRequests.SessionName(null)))
        assertEquals("""{"name":"Named"}""", getSessionName.encodeValue(BusinessRequests.SessionName("Named")))
    }

    @Test
    fun scheduleRoutesUseUnifiedAgentIdWireFormat() {
        val createdAt = Instant.parse("2026-12-06T00:00:00Z")
        val triggerAt = Instant.parse("2026-12-06T00:01:00Z")
        val record = ScheduleRecord(9_007_199_254_740_997L, AgentId(7), triggerAt, null, "wake", createdAt)
        val wire = """{"schedule_id":"9007199254740997","agent_id":7,"trigger_at":"2026-12-06T00:01:00Z","cron":null,"description":"wake","created_at":"2026-12-06T00:00:00Z"}"""
        with(GlobalBusinessRoutes) {
            assertEquals(wire, BusinessJson.encode(updateSchedule.responseSerializer, record))
            assertEquals(record, BusinessJson.decode(updateSchedule.responseSerializer, wire))
            val catalogWire = """[{"record":$wire}]"""
            val detailedWire = """[{"record":$wire,"sessionAwaitingEvent":true,"sessionHasError":true}]"""
            for (route in listOf(listAllSchedules, getSchedulesFlow)) {
                assertEquals(listOf(ManagedScheduleEntry(record)), BusinessJson.decode(route.responseSerializer, catalogWire))
                assertEquals(
                    listOf(ManagedScheduleEntry(record, sessionAwaitingEvent = true, sessionHasError = true)),
                    BusinessJson.decode(route.responseSerializer, detailedWire),
                )
            }
        }
    }

    @Test
    fun unifiedCatalogQueriesHaveStableWireShapes() = with(GlobalBusinessRoutes) {
        assertEquals(
            UnifiedSessionGroupQuery("env", null),
            BusinessJson.decode(
                assertNotNull(listUnifiedSessionsInGroup.requestSerializer),
                """{"environmentId":"env","cwd":null}""",
            ),
        )
        assertEquals(UnifiedTasksQuery(), BusinessJson.decode(assertNotNull(listTaskSessions.requestSerializer), "{}"))
        assertTrue(BusinessErrorCode.INVALID_SCHEDULE in updateSchedule.domainErrors)
    }

    @Test
    fun globalSchedulesHaveStablePathsAndPartialEditWireFormat() {
        val list = GlobalBusinessRoutes.listAllSchedules
        val changes = GlobalBusinessRoutes.getSchedulesFlow
        val update = GlobalBusinessRoutes.updateSchedule
        assertEquals(listOf("G72", "G73", "G74"), listOf(list.id, changes.id, update.id))
        assertEquals("/schedules", list.relativePath)
        assertEquals("/schedules/changes", changes.relativePath)
        assertEquals("/schedules/update", update.relativePath)
        assertEquals(BusinessHttpMethod.GET, changes.method)
        assertNotNull(changes.response.event)
        assertEquals(setOf(BusinessErrorCode.INVALID_SCHEDULE, BusinessErrorCode.SCHEDULE_NOT_FOUND), update.domainErrors)
        val serializer = assertNotNull(update.requestSerializer)
        val descriptionOnly = """{"scheduleId":"9007199254740993","description":""}"""
        val edit = BusinessRequests.UpdateSchedule(9_007_199_254_740_993L, description = "")
        assertEquals(edit, BusinessJson.decode(serializer, descriptionOnly))
        assertEquals(
            """{"scheduleId":"9007199254740993","trigger":null,"description":""}""",
            BusinessJson.encode(serializer, edit),
        )
    }

    @Test
    fun typedUrlBoundsAndStrictMultiplicity() {
        val ask = AgentBusinessRoutes.submitAskUserAnswer.url
        assertEquals(
            BusinessParameters.Ask(AgentId(Int.MAX_VALUE), AskId(0)),
            ask.decode(mapOf("agentId" to listOf("2147483647"), "askId" to listOf("0")), emptyMap()),
        )
        for (bad in listOf("-1", "-0", "+1", "01", "2147483648", "1e0", "١")) {
            assertFailsWith<SerializationException> {
                ask.decode(mapOf("agentId" to listOf("1"), "askId" to listOf(bad)), emptyMap())
            }
        }
        assertEquals(AgentId(1), StatelessAgentRoutes.head.url.decode(mapOf("agentId" to listOf("1")), emptyMap()).agentId)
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
        val termRead = assertNotNull(GlobalBusinessRoutes.readEnvironmentTerminalOutput.requestSerializer)
        assertEquals(BusinessRequests.EnvironmentTerminalRead(), BusinessJson.decode(termRead, "{}"))
        assertEquals(
            """{"offset":"0","limit":4294967295}""",
            BusinessJson.encode(termRead, BusinessRequests.EnvironmentTerminalRead()),
        )
        val history = assertNotNull(AgentBusinessRoutes.getLastCommitsIn.requestSerializer)
        assertEquals(
            BusinessRequests.HistoryPage(Long.MAX_VALUE, 0, 5, AgentCommitType.All, Int.MAX_VALUE),
            BusinessJson.decode(history, """{"cacheNonce":"9223372036854775807","fromInclusive":0,"toInclusive":5}"""),
        )
        val registerSlice = StdoutSlice(byteArrayOf(0, -1), byteArrayOf(), 0uL, 0uL, 2uL, ULong.MAX_VALUE)
        val output = GlobalBusinessRoutes.readEnvironmentTerminalOutput
        val sliceWire = """{"head":"AP8=","tail":"","omittedByteCount":"0","offset":"0","nextOffset":"2","totalByteCount":"18446744073709551615"}"""
        assertEquals(sliceWire, output.encodeValue(registerSlice))
        assertEquals(registerSlice, output.decodeValue(sliceWire.encodeToByteArray()))
        val directories = GlobalBusinessRoutes.listDirectories
        val request = assertNotNull(directories.requestSerializer)
        assertEquals(DirectoryQuery("子", "/tmp"), BusinessJson.decode(request, """{"path":"子","launchBaseDirectory":"/tmp"}"""))
        val failure = DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
        assertEquals(200, directories.response.status)
        assertEquals("""{"type":"failure","reason":"EnvironmentOffline","parentDirectory":null}""", directories.encodeValue(failure))
        assertEquals("false", GlobalBusinessRoutes.compareAndSetSettings.encodeValue(false))
        val submitRoute = StatelessAgentRoutes.submit
        val submit = submitRoute.requestSerializer
        val largerThanLoginLimit = "{\"commandId\":\"large-message\",\"content\":[{\"type\":\"input_text\",\"text\":\"${"中".repeat(6000)}\"}]}"
        assertTrue(largerThanLoginLimit.encodeToByteArray().size in 16385..submitRoute.budget.requestBytes)
        assertEquals(1, BusinessJson.decode(submit, largerThanLoginLimit).content.size)
    }

    @Test
    fun sqlEncodingIsExplicitExceptionAndRetainsDomainError() {
        val route = GlobalBusinessRoutes.queryAgentSql
        val result = AgentSqlQueryResult(7, error = AgentSqlDiagnostic(AgentSqlError.TIMEOUT, "bounded read timed out"))
        val golden = """{"elapsed_ms":7,"error":{"code":"TIMEOUT","message":"bounded read timed out"},"engine":"postgresql","query_model_version":2}"""
        assertEquals(200, route.response.status)
        assertEquals(golden, route.encodeValue(result))
        assertEquals(result, route.decodeValue(golden.encodeToByteArray()))
        assertEquals(BusinessRecovery.ExplicitReadOnly, route.recovery)
    }

    @Test
    fun sessionArchiveAndUnarchiveRoutesHaveStableIdsPathsErrorsAndReceiptWireFormat() = with(GlobalBusinessRoutes) {
        assertEquals("G118", archiveSession.id)
        assertEquals(BusinessHttpMethod.POST, archiveSession.method)
        assertEquals("/api/sessions/{rootAgentId}/archive", archiveSession.pathTemplate)
        assertEquals(BusinessScope.SessionRoot, archiveSession.scope)
        assertEquals(BusinessBudget.W, archiveSession.budget)
        assertNull(archiveSession.legacyMethod)
        assertNull(archiveSession.requestSerializer)
        assertEquals(setOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.SESSION_HAS_SCHEDULES), archiveSession.domainErrors)

        assertEquals("G119", unarchiveSession.id)
        assertEquals(BusinessHttpMethod.POST, unarchiveSession.method)
        assertEquals("/api/sessions/{rootAgentId}/unarchive", unarchiveSession.pathTemplate)
        assertEquals(BusinessScope.SessionRoot, unarchiveSession.scope)
        assertEquals(BusinessBudget.W, unarchiveSession.budget)
        assertNull(unarchiveSession.legacyMethod)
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
}
