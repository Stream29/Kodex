package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.rpc.client.http.isConflatableStream
import io.github.stream29.kodex.rpc.client.http.isMultiplexableStream
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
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
        val expectedIds = ((1..16) + (25..27) + (29..57) + (61..68) + (70..76) + listOf(79) + (82..106) - setOf(38, 44)).map {
            "G" + it.toString().padStart(2, '0')
        } + ((1..26) + (32..49)).map {
            "A" + it.toString().padStart(2, '0')
        } + listOf("OA-GET", "OA-SSE", "OA-REL")
        assertEquals(expectedIds.toSet(), routes.map { it.id }.toSet())
        assertEquals(routes.size, routes.map { it.family to it.businessMethod }.toSet().size)
        assertEquals(routes.size * 2, routes.flatMap { listOf(it.positiveTestId, it.negativeTestId) }.toSet().size)
        assertEquals(routes.size, routes.map { it.method to it.pathTemplate }.toSet().size)
        assertEquals(setOf("A14"), routes.filter { it.response == BusinessHttpResponse.Text }.map { it.id }.toSet())
        assertEquals(
            setOf("G41", "G71", "G79", "G82"),
            routes.filter { it.response.event != null && it.method == BusinessHttpMethod.POST }.map { it.id }.toSet(),
        )
        val await = GlobalBusinessRoutes.awaitEvents
        assertEquals("/api/events/await", await.pathTemplate)
        assertEquals(BusinessHttpResponse.Snapshot, await.response)
        assertEquals(BusinessRecovery.SingleSnapshot, await.recovery)
        assertEquals(
            routes.filter { it.response.event != null }.map { it.id }.toSet() - setOf("G79", "G82"),
            routes.filter { it.isMultiplexableStream() }.map { it.id }.toSet(),
        )
        assertTrue(GlobalBusinessRoutes.unifiedSessionCatalogNonce.isConflatableStream())
        with(GlobalBusinessRoutes.listSubagents) {
            assertEquals("G106", id)
            assertEquals("/api/session-catalog/agents/{agentId}/subagents", pathTemplate)
            assertEquals(BusinessHttpMethod.GET, method)
            assertTrue(BusinessErrorCode.AGENT_NOT_FOUND in domainErrors)
            assertNull(legacyMethod)
        }
        for (row in routes) {
            assertTrue(row.pathTemplate.startsWith("/api/"), row.id)
            assertEquals("0.14.0", row.businessProtocol, row.id)
            val holes = Regex("\\{([a-zA-Z]+)}").findAll(row.pathTemplate).map { it.groupValues[1] }.toList()
            assertEquals(holes, row.url.path.map { it.name }, row.id)
            if (row.method == BusinessHttpMethod.GET) assertNull(row.requestSerializer, row.id)
            if (row.requestSerializer == null) assertEquals(0, row.requestBytes, row.id)
            if (row.response.event != null) assertNotNull(row.budget.streamIdleTimeout, row.id)
        }
        for (unregistered in listOf(
            "/api/invoke", "/api/events", "/rpc/v1", "/api/business/v1/models", "/agent/v1/connect",
            "/api/acp/configs", "/api/acp/sessions/{acpSessionId}/prompts",
            "/api/auth/openai", "/api/models", "/api/sessions", "/api/agents/{agentId}/environment",
        )) {
            assertFalse(routes.any { it.pathTemplate == unregistered })
        }
    }

    @Test
    fun globalProviderToolsUseUnboundNonReplayableRoutes() {
        for ((route, id, path) in listOf(
            Triple(GlobalBusinessRoutes.runGlobalWebSearch, "G75", "/api/tools/web-search"),
            Triple(GlobalBusinessRoutes.generateGlobalImage, "G76", "/api/tools/generate-image"),
        )) {
            assertEquals(id, route.id)
            assertEquals(path, route.pathTemplate)
            assertEquals(BusinessHttpMethod.POST, route.method)
            assertEquals(BusinessRecovery.NeverReplay, route.recovery)
            assertNull(route.legacyMethod)
        }
    }

    @Test
    fun awaitEventBodyPreservesStrictNumericJsonAcrossBusinessTransport() {
        val serializer = assertNotNull(GlobalBusinessRoutes.awaitEvents.requestSerializer)
        val body = """{"events":[{"type":"agent_stopped","agent_id":0,"expected_cache_nonce":9007199254740997},{"type":"timeout","duration_ms":1000}]}"""
        val request = AwaitEventsRequest(
            listOf(
                CliAwaitEventInput.AgentStopped(0, 9_007_199_254_740_997L),
                CliAwaitEventInput.Timeout(1000),
            ),
        )
        assertEquals(request, BusinessJson.decode(serializer, body))
        assertEquals(body, BusinessJson.encode(serializer, request))
        for (invalid in listOf(
            body.replace("9007199254740997", "\"9007199254740997\""),
            body.replace("1000", "\"1000\""),
            body.replace("1000", "1000,\"duration_ms\":2000"),
            body.replace("1000", "1000,\"unknown\":1"),
        )) {
            assertFailsWith<SerializationException> { BusinessJson.decode(serializer, invalid) }
        }
    }

    @Test
    fun acpClientProfilesDeclareWriteConflictsOnGlobalRoutes() = with(GlobalBusinessRoutes) {
        val routes = listOf(listAcpEnvironments, listAcpClientConfigs, upsertAcpClientConfig, deleteAcpClientConfig, probeAcpClientConfigOptions)
        assertEquals(listOf("G101", "G102", "G103", "G104", "G105"), routes.map { it.id })
        assertEquals(
            listOf(
                "GET" to "/acp/environments",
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
    fun onlyAgentSqlRoutesRetainBearerTransportRequirement() {
        assertEquals(setOf("G46", "G47"), BusinessRoutes.all.filter { it.requiresBearer }.map { it.id }.toSet())
    }

    @Test
    fun unifiedAgentAskAwaitAndReconfigureRoutesAreRegistered() = with(AgentBusinessRoutes) {
        assertEquals("A39", awaitAskUserAnswer.id)
        assertEquals(BusinessRecovery.FiniteStream, awaitAskUserAnswer.recovery)
        assertEquals(
            BusinessParameters.Ask(AgentId(4), AskId(0)),
            awaitAskUserAnswer.url.decode(mapOf("agentId" to listOf("4"), "askId" to listOf("0")), emptyMap()),
        )
        assertEquals("A38", reconfigureAgentExecution.id)
        assertEquals("/agents/{agentId}/execution/reconfigure", reconfigureAgentExecution.relativePath)
        val cwd = AgentCwd("env-remote", "/repo")
        assertEquals("""{"environmentId":"env-remote","path":"/repo"}""", getWorkspace.encodeValue(cwd))
        assertEquals(
            ReconfigureAgentExecutionRequest(targetCwd = cwd, targetProviderConfig = AgentProviderConfig.Acp("client-1")),
            BusinessJson.decode(
                assertNotNull(reconfigureAgentExecution.requestSerializer),
                """{"targetCwd":{"environmentId":"env-remote","path":"/repo"},"targetProviderConfig":{"type":"acp","clientConfigId":"client-1"}}""",
            ),
        )
        assertEquals("A43", renameSession.id)
        assertEquals("/agents/{agentId}/rename", renameSession.relativePath)
    }

    @Test
    fun scheduleRoutesUseUnifiedAgentIdWireFormat() {
        val createdAt = Instant.parse("2026-12-06T00:00:00Z")
        val triggerAt = Instant.parse("2026-12-06T00:01:00Z")
        val record = ScheduleRecord(9_007_199_254_740_997L, AgentId(7), triggerAt, null, "wake", createdAt)
        val wire = """{"schedule_id":"9007199254740997","agent_id":7,"trigger_at":"2026-12-06T00:01:00Z","cron":null,"description":"wake","created_at":"2026-12-06T00:00:00Z"}"""
        with(GlobalBusinessRoutes) {
            assertEquals(wire, BusinessJson.encode(createSchedule.responseSerializer, record))
            assertEquals("[$wire]", BusinessJson.encode(listSchedules.responseSerializer, listOf(record)))
            assertEquals(record, BusinessJson.decode(createSchedule.responseSerializer, wire))
            val catalogWire = """[{"record":$wire}]"""
            for (route in listOf(listAllSchedules, getSchedule)) {
                assertEquals(listOf(ManagedScheduleEntry(record)), BusinessJson.decode(route.responseSerializer, catalogWire))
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
        assertTrue(BusinessErrorCode.INVALID_SCHEDULE in listSchedules.domainErrors)
    }

    @Test
    fun globalSchedulesHaveStablePathsAndPartialEditWireFormat() {
        val list = GlobalBusinessRoutes.listAllSchedules
        val changes = GlobalBusinessRoutes.getSchedule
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
        val text = AgentBusinessRoutes.followText.url
        val params = BusinessParameters.Output(AgentId(0), Long.MIN_VALUE, TextKey("AAAAAAAAAAAAAAAAAAAAAA"), UInt.MAX_VALUE)
        val tokens = text.encode(params)
        assertEquals("-9223372036854775808", tokens.path["nonce"])
        assertEquals("4294967295", tokens.query["offset"])
        assertEquals(params, text.decode(tokens.path.mapValues { listOf(it.value) }, tokens.query.mapValues { listOf(it.value) }))
        assertFailsWith<SerializationException> {
            text.decode(tokens.path.mapValues { listOf(it.value) }, mapOf("offset" to listOf("4", "5")))
        }
        val catalog = GlobalBusinessRoutes.getSessionCatalog.url
        assertEquals(BusinessParameters.Catalog(true), catalog.decode(emptyMap(), mapOf("includeArchived" to listOf("true"))))
        for (bad in listOf(emptyMap(), mapOf("includeArchived" to listOf("True")), mapOf("legacy" to listOf("true")))) {
            assertFailsWith<SerializationException> { catalog.decode(emptyMap(), bad) }
        }
        assertEquals(AgentId(1), GlobalBusinessRoutes.listSchedules.url.decode(mapOf("agentId" to listOf("1")), emptyMap()).agentId)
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
        val group = assertNotNull(GlobalBusinessRoutes.listSessionsInGroup.requestSerializer)
        assertEquals(BusinessRequests.SessionGroupQuery(null, false), BusinessJson.decode(group, """{"cwd":null,"includeArchived":false}"""))
        assertFailsWith<SerializationException> { BusinessJson.decode(group, """{"includeArchived":false}""") }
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
        val submit = assertNotNull(AgentBusinessRoutes.submit.requestSerializer)
        val largerThanLoginLimit = "{\"content\":[{\"type\":\"input_text\",\"text\":\"${"中".repeat(6000)}\"}]}"
        assertTrue(largerThanLoginLimit.encodeToByteArray().size in 16385..AgentBusinessRoutes.submit.requestBytes)
        assertEquals(1, BusinessJson.decode(submit, largerThanLoginLimit).content.size)
    }

    @Test
    fun sqlEncodingIsExplicitExceptionAndRetainsDomainError() {
        val route = GlobalBusinessRoutes.queryAgentSql
        val result = AgentSqlQueryResult(7, error = AgentSqlDiagnostic(AgentSqlError.TIMEOUT, "bounded read timed out"))
        val golden = """{"elapsed_ms":7,"error":{"code":"TIMEOUT","message":"bounded read timed out"},"engine":"sqlite","query_model_version":2}"""
        assertEquals(200, route.response.status)
        assertEquals(golden, route.encodeValue(result))
        assertEquals(result, route.decodeValue(golden.encodeToByteArray()))
        assertEquals(BusinessRecovery.ExplicitReadOnly, route.recovery)
    }
}
