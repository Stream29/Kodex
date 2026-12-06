package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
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
        assertEquals(140, routes.size)
        val expectedIds = ((1..68) + (70..79)).map { "G" + it.toString().padStart(2, '0') } +
            ((1..26) + (32..36)).map { "A" + it.toString().padStart(2, '0') } +
            (1..28).map { "P" + it.toString().padStart(2, '0') } +
            listOf("OA-GET", "OA-SSE", "OA-REL")
        assertEquals(expectedIds.toSet(), routes.map { it.id }.toSet())
        assertEquals(94, routes.mapNotNull { row -> row.legacyMethod?.let { row.family to it } }.toSet().size)
        assertEquals(140, routes.map { it.family to it.businessMethod }.toSet().size)
        assertEquals(280, routes.flatMap { listOf(it.positiveTestId, it.negativeTestId) }.toSet().size)
        assertEquals(140, routes.map { it.method to it.pathTemplate }.toSet().size)
        assertEquals(25, routes.count { it.response.event != null })
        assertEquals(setOf("A14"), routes.filter { it.response == BusinessHttpResponse.Text }.map { it.id }.toSet())
        assertEquals(setOf("G41", "G71", "G79"), routes.filter { it.response.event != null && it.method == BusinessHttpMethod.POST }.map { it.id }.toSet())
        val await = GlobalBusinessRoutes.awaitEvents
        assertEquals("/api/events/await", await.pathTemplate)
        assertEquals(BusinessHttpResponse.Snapshot, await.response)
        assertEquals(BusinessRecovery.SingleSnapshot, await.recovery)
        for (row in routes) {
            assertTrue(row.pathTemplate.startsWith("/api/"), row.id)
            assertEquals("0.10.1", row.businessProtocol, row.id)
            val holes = Regex("\\{([a-zA-Z]+)}").findAll(row.pathTemplate).map { it.groupValues[1] }.toList()
            assertEquals(holes, row.url.path.map { it.name }, row.id)
            if (row.method == BusinessHttpMethod.GET) assertNull(row.requestSerializer, row.id)
            if (row.requestSerializer == null) assertEquals(0, row.requestBytes, row.id)
            if (row.response.event != null) assertNotNull(row.budget.streamIdleTimeout, row.id)
            assertEquals(
                row.policy in setOf(
                    BusinessPolicy.AgentCliOwnAgentScoped,
                    BusinessPolicy.AcpCliOwnSessionScoped,
                    BusinessPolicy.CliOwnScheduleTargetScoped,
                ),
                row.agentCliScope != BusinessAgentCliScope.None,
                row.id,
            )
        }
        for (unregistered in listOf("/api/invoke", "/api/events", "/rpc/v1", "/api/business/v1/models", "/agent/v1/connect")) {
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
            assertEquals(BusinessAgentCliScope.None, route.agentCliScope)
            assertEquals(BusinessRecovery.NeverReplay, route.recovery)
            assertNull(route.legacyMethod)
            for (caller in BusinessCaller.entries) {
                val expected = when (caller) {
                    BusinessCaller.EnvironmentAgent -> BusinessAuthorization.Forbidden
                    BusinessCaller.Unauthenticated -> BusinessAuthorization.Unauthenticated
                    else -> BusinessAuthorization.Allowed
                }
                assertEquals(expected, route.policy.authorizationFor(caller), "$id $caller")
            }
        }
    }

    @Test
    fun awaitEventBodyPreservesStrictNumericJsonAcrossBusinessTransport() {
        val serializer = assertNotNull(GlobalBusinessRoutes.awaitEvents.requestSerializer)
        val body = """{"events":[{"type":"agent_stopped","agent_id":0,"expected_cache_nonce":9007199254740997},{"type":"timeout","duration_ms":1000}]}"""
        val request = AwaitEventsRequest(listOf(
            CliAwaitEventInput.AgentStopped(0, 9_007_199_254_740_997L), CliAwaitEventInput.Timeout(1000),
        ))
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
    fun acpClientProfileRoutesAndSpawnAreWireCompatible() {
        val routes = AcpBusinessRoutes.all.slice(16..19)
        assertEquals(listOf("P17", "P18", "P19", "P20"), routes.map { it.id })
        assertEquals(
            listOf("GET" to "/acp/clients", "POST" to "/acp/clients", "POST" to "/acp/clients/delete", "POST" to "/acp/clients/probe"),
            routes.map { it.method.name to it.pathTemplate.substring(it.pathTemplate.indexOf("/acp/")) },
        )
        val upsert = assertNotNull(AcpBusinessRoutes.upsertClientConfig.requestSerializer)
        val minimal = """{"name":"Custom","environmentId":"env","command":"acp-cli"}"""
        assertEquals(BusinessRequests.UpsertAcpClientConfig(name = "Custom", environmentId = "env", command = "acp-cli"),
            BusinessJson.decode(upsert, minimal))
        val spawn = assertNotNull(AcpBusinessRoutes.spawnSession.requestSerializer)
        val legacy = BusinessRequests.SpawnAcpSession(cwd = "/work")
        assertEquals(legacy, BusinessJson.decode(spawn, """{"cwd":"/work"}"""))
        assertFalse("clientConfigId" in BusinessJson.encode(spawn, legacy))
        val withClient = legacy.copy(clientConfigId = "custom")
        assertEquals(withClient, BusinessJson.decode(spawn, BusinessJson.encode(spawn, withClient)))
    }

    @Test
    fun authorizationMatchesExistingPolicyOnAllRouteIds() {
        val sql = setOf("G46", "G47")
        val acpSql = setOf("P15", "P16")
        val acpSession = (1..14).map { "P" + it.toString().padStart(2, '0') }.toSet() + setOf("P22", "P23")
        val readOnly = setOf("G17", "G18", "G35", "G36")
        val mcp = setOf("G29", "G30", "G51", "G52")
        val envConnect = setOf("G62")
        val envTerminal = setOf("G63", "G64", "G65", "G66", "G67", "G68", "G70", "G71")
        val ownGlobal = setOf("G43", "G48", "G49")
        val ownSchedule = setOf("G50", "G74")
        val operatorAgent = setOf("A11", "A15", "A16", "A22", "A23", "A24", "A25", "A26", "A34", "A35", "A36")
        for (route in BusinessRoutes.all) {
            val expected = when {
                route.id in sql -> BusinessPolicy.OperatorBearerSqlOnly
                route.id in acpSql -> BusinessPolicy.AgentCliAllowedAcpSql
                route.id in acpSession -> BusinessPolicy.AgentCliAllowedAcpSession
                route.id in readOnly -> BusinessPolicy.AgentCliAllowedReadOnly
                route.id in mcp -> BusinessPolicy.AgentCliAllowedMcp
                route.id in envConnect -> BusinessPolicy.AgentCliAllowedEnvironmentConnect
                route.id in envTerminal -> BusinessPolicy.AgentCliAllowedEnvironmentTerminal
                route.id in setOf("G72", "G73") -> BusinessPolicy.OperatorOnly
                route.id in ownSchedule -> BusinessPolicy.CliOwnScheduleTargetScoped
                route.id in setOf("G75", "G76") -> BusinessPolicy.AuthenticatedOperatorOrCli
                route.id in setOf("G77", "G78", "P24", "P26", "P27", "P28") -> BusinessPolicy.AcpCliOwnSessionScoped
                route.id == "G79" -> BusinessPolicy.CliAllowedEventAwait
                route.id in ownGlobal || (route.family == BusinessFamily.Agent && route.id !in operatorAgent) ->
                    BusinessPolicy.AgentCliOwnAgentScoped
                else -> BusinessPolicy.OperatorOnly
            }
            assertEquals(expected, route.policy, route.id)
            assertEquals(BusinessAuthorization.Allowed, route.policy.authorizationFor(BusinessCaller.OperatorBearer))
            assertEquals(BusinessAuthorization.Forbidden, route.policy.authorizationFor(BusinessCaller.EnvironmentAgent))
            assertEquals(BusinessAuthorization.Unauthenticated, route.policy.authorizationFor(BusinessCaller.Unauthenticated))
            assertEquals(
                if (route.id in sql || route.id in acpSql) BusinessAuthorization.SqlRequiresOperatorBearer else BusinessAuthorization.Allowed,
                route.policy.authorizationFor(BusinessCaller.OperatorCookie),
            )
            assertEquals(
                when (expected) {
                    BusinessPolicy.OperatorOnly, BusinessPolicy.OperatorBearerSqlOnly, BusinessPolicy.AcpCliOwnSessionScoped ->
                        BusinessAuthorization.Forbidden
                    BusinessPolicy.AgentCliAllowedReadOnly,
                    BusinessPolicy.AgentCliAllowedMcp,
                    BusinessPolicy.AgentCliAllowedEnvironmentConnect,
                    BusinessPolicy.AgentCliAllowedEnvironmentTerminal,
                    BusinessPolicy.AgentCliAllowedAcpSession,
                    BusinessPolicy.AgentCliAllowedAcpSql,
                    BusinessPolicy.AuthenticatedOperatorOrCli,
                    BusinessPolicy.CliAllowedEventAwait,
                    -> BusinessAuthorization.Allowed
                    BusinessPolicy.AgentCliOwnAgentScoped, BusinessPolicy.CliOwnScheduleTargetScoped -> BusinessAuthorization.CheckBoundAgent
                },
                route.policy.authorizationFor(BusinessCaller.AgentCli),
            )
            val acpDecision = when (route.id) {
                "G72", "G73" -> BusinessAuthorization.Forbidden
                "G74", "G77", "G78" -> BusinessAuthorization.CheckBoundAcpSession
                "G75", "G76", "G79" -> BusinessAuthorization.Allowed
                else -> null
            }
            if (acpDecision != null) {
                assertEquals(acpDecision, route.authorizationFor(BusinessCaller.AcpCli), route.id)
            }
            if (expected == BusinessPolicy.AgentCliOwnAgentScoped) {
                val scope = when (route.id) {
                    "A01" -> BusinessAgentCliScope.SpawnSourceAndInvocation
                    "A02" -> BusinessAgentCliScope.PathAgentAndInvocation
                    else -> BusinessAgentCliScope.PathAgent
                }
                assertEquals(scope, route.agentCliScope)
            }
        }
    }

    @Test
    fun acpAsksAndCommitRangesHaveIndependentRoutesAndBoundCredentials() {
        val routes = AcpBusinessRoutes.all.takeLast(5)
        assertEquals(listOf("P24", "P25", "P26", "P27", "P28"), routes.map { it.id })
        assertEquals(listOf(
            "createAcpAskUser", "submitAcpAskUserAnswer", "awaitAcpAskUserAnswer", "countCommitsIn", "queryCommits",
        ), routes.map { it.businessMethod })
        for (route in routes) {
            assertEquals(BusinessFamily.Acp, route.family)
            assertTrue(route.relativePath.startsWith("/acp/sessions/{acpSessionId}/"))
            assertEquals(
                if (route == AcpBusinessRoutes.submitAcpAskUserAnswer) BusinessAuthorization.Forbidden
                else BusinessAuthorization.CheckBoundAcpSession,
                route.authorizationFor(BusinessCaller.AcpCli),
            )
        }
        val await = AcpBusinessRoutes.awaitAcpAskUserAnswer
        assertEquals(BusinessRecovery.FiniteStream, await.recovery)
        assertEquals(BusinessParameters.AcpAsk(AcpSessionId(4), 0),
            await.url.decode(mapOf("acpSessionId" to listOf("4"), "askId" to listOf("0")), emptyMap()))
        assertFailsWith<SerializationException> {
            await.url.decode(mapOf("acpSessionId" to listOf("4"), "askId" to listOf("-1")), emptyMap())
        }
        val query = assertNotNull(AcpBusinessRoutes.queryCommits.requestSerializer)
        assertEquals(
            BusinessRequests.QueryAcpCommits(0, 12, setOf(AcpCommitType.Reasoning), AcpCommitDirection.Desc, 2),
            BusinessJson.decode(query, """{"fromInclusive":0,"toInclusive":12,"types":["reasoning"],"direction":"Desc","limit":2}"""),
        )
    }

    @Test
    fun scheduleRoutesRetainLegacyWireAndBindAcpTargetsSeparately() {
        val createdAt = Instant.parse("2026-12-06T00:00:00Z")
        val triggerAt = Instant.parse("2026-12-06T00:01:00Z")
        val legacy = ScheduleRecord(9_007_199_254_740_997L, AgentId(7), triggerAt, null, "wake", createdAt)
        val legacyWire = """{"schedule_id":"9007199254740997","agent_id":7,"trigger_at":"2026-12-06T00:01:00Z","cron":null,"description":"wake","created_at":"2026-12-06T00:00:00Z"}"""
        with(GlobalBusinessRoutes) {
            assertEquals(legacyWire, BusinessJson.encode(createSchedule.responseSerializer, legacy))
            assertEquals("[$legacyWire]", BusinessJson.encode(listSchedules.responseSerializer, listOf(legacy)))
            assertEquals(legacy, BusinessJson.decode(createSchedule.responseSerializer, legacyWire))
            assertEquals(BusinessAuthorization.Forbidden, createSchedule.authorizationFor(BusinessCaller.AcpCli))
            assertEquals(BusinessAuthorization.Forbidden, listSchedules.authorizationFor(BusinessCaller.AcpCli))

            val sessionId = AcpSessionId(7)
            val record = legacy.copy(target = ScheduleTarget.AcpSession(sessionId))
            val acpWire = """{"schedule_id":"9007199254740997","trigger_at":"2026-12-06T00:01:00Z","cron":null,"description":"wake","created_at":"2026-12-06T00:00:00Z","acp_session_id":7}"""
            assertEquals(acpWire, BusinessJson.encode(createAcpSessionSchedule.responseSerializer, record))
            assertEquals(listOf(record), BusinessJson.decode(listAcpSessionSchedules.responseSerializer, "[$acpWire]"))
            for (route in listOf(createAcpSessionSchedule, listAcpSessionSchedules)) {
                assertEquals("/acp/sessions/{acpSessionId}/schedules", route.relativePath)
                assertEquals(BusinessAgentCliScope.PathAcpSession, route.agentCliScope)
                assertEquals(BusinessAuthorization.CheckBoundAcpSession, route.authorizationFor(BusinessCaller.AcpCli))
                assertEquals(
                    BusinessParameters.AcpSession(sessionId),
                    route.url.decode(mapOf("acpSessionId" to listOf("7")), emptyMap()),
                )
                for (bad in listOf(listOf("0"), listOf("2147483648"), listOf("7", "8"))) {
                    assertFailsWith<SerializationException> {
                        route.url.decode(mapOf("acpSessionId" to bad), emptyMap())
                    }
                }
            }
            val catalogWire = """[{"record":$acpWire}]"""
            for (route in listOf(listAllSchedules, getSchedulesFlow)) {
                assertEquals(listOf(ManagedScheduleEntry(record)), BusinessJson.decode(route.responseSerializer, catalogWire))
                assertEquals(BusinessAuthorization.Forbidden, route.authorizationFor(BusinessCaller.AgentCli))
                assertEquals(BusinessAuthorization.Forbidden, route.authorizationFor(BusinessCaller.AcpCli))
            }
            for (route in listOf(deleteSchedule, updateSchedule)) {
                assertEquals(BusinessAgentCliScope.StoredScheduleTarget, route.agentCliScope)
                assertEquals(BusinessAuthorization.CheckBoundAgent, route.authorizationFor(BusinessCaller.AgentCli))
                assertEquals(BusinessAuthorization.CheckBoundAcpSession, route.authorizationFor(BusinessCaller.AcpCli))
            }
        }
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
        assertEquals("""{"offset":"0","limit":4294967295}""",
            BusinessJson.encode(termRead, BusinessRequests.EnvironmentTerminalRead()))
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
