package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCut
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Boundary
import io.github.stream29.kodex.agentstorage.contract.HistoryDisplayRow
import io.github.stream29.kodex.agentstorage.contract.PageContinuation
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.UnitRow
import io.github.stream29.kodex.agentstorage.contract.WindowView
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseFrame
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.contract.http.encodeExpectedSubject
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class BusinessV015GoldenTest {
    @Test
    fun expectedSubjectPreservesUtf8AndFieldBoundaries() {
        val user = UserId("00000000-0000-4000-8000-000000000001")
        val otherUser = UserId("00000000-0000-4000-8000-000000000002")
        val tenant = TenantId("00000000-0000-4000-8000-000000000011")
        assertEquals(
            "8:YTrwn4yQ48:MDAwMDAwMDAtMDAwMC00MDAwLTgwMDAtMDAwMDAwMDAwMDAx48:MDAwMDAwMDAtMDAwMC00MDAwLTgwMDAtMDAwMDAwMDAwMDEx",
            encodeExpectedSubject("a:🌐", user, tenant),
        )
        assertNotEquals(
            encodeExpectedSubject("a:b", user, tenant),
            encodeExpectedSubject("a", user, tenant),
        )
        assertNotEquals(
            encodeExpectedSubject("a:${user.value}", otherUser, tenant),
            encodeExpectedSubject("a:${otherUser.value}", user, tenant),
        )
        assertNotEquals(
            encodeExpectedSubject("48:MDAwMDAwMDAtMDAwMC00MDAwLTgwMDAtMDAwMDAwMDAwMDAx", otherUser, tenant),
            encodeExpectedSubject("a", user, tenant),
        )
        assertNotEquals(
            encodeExpectedSubject("a", user, tenant),
            encodeExpectedSubject("a", otherUser, tenant),
        )
    }

    private val patch = SharedSettingsPatch(defaultWorkspace = SettingChoice.Unset, gitRoot = SettingChoice.Set(false))
    private val patchWire = """{
            "newLineKey":{"type":"default"},"defaultWorkspace":{"type":"unset"},
            "defaultRunner":{"type":"default"},"sessionTitle":{"type":"default"},
            "webSearchProvider":{"type":"default"},"imageProvider":{"type":"default"},
            "environmentAgentsHome":{"type":"default"},"gitRoot":{"type":"set","value":false}
        }"""

    @Test
    fun layerRevisionsAreDecimalStringsAndDirectoryListsCannotCrossLayers() {
        val user = CompareAndSetUserSettingsRequest.serializer()
        val tenant = CompareAndSetTenantSettingsRequest.serializer()
        val workspace = AgentCwd("env-w", "/work ")
        val workspacePatch = patch.copy(defaultWorkspace = SettingChoice.Set(workspace))
        val workspacePatchWire = patchWire.replace(
            """"defaultWorkspace":{"type":"unset"}""",
            """"defaultWorkspace":{"type":"set","value":{"environmentId":"env-w","path":"/work "}}""",
        )
        val tenantDir = AgentCwd("env-t", "/t")
        val tenantHome = AgentCwd("env-t", "~/work")
        val userDir = AgentCwd("env-u", "/u ")
        val userWire = """{"expectedRevision":"9223372036854775807","patch":$workspacePatchWire,"rejectedTenantContextDirs":[{"environmentId":"env-t","path":"/t"}],"userCustomContextDirs":[{"environmentId":"env-u","path":"/u "}]}"""
        val tenantWire = """{"expectedRevision":"0","patch":$patchWire,"tenantContextDirs":[{"environmentId":"env-t","path":"/t"},{"environmentId":"env-t","path":"~/work"}]}"""
        golden(user, CompareAndSetUserSettingsRequest(Long.MAX_VALUE, workspacePatch, listOf(tenantDir), listOf(userDir)), userWire)
        golden(tenant, CompareAndSetTenantSettingsRequest(0, patch, listOf(tenantDir, tenantHome)), tenantWire)
        assertFailsWith<IllegalArgumentException> { BusinessJson.decode(user, tenantWire) }
        assertFailsWith<IllegalArgumentException> { BusinessJson.decode(tenant, userWire) }
        assertFailsWith<IllegalArgumentException> { BusinessJson.decode(tenant, tenantWire.replace("\"0\"", "0")) }
        assertFailsWith<IllegalArgumentException> {
            BusinessJson.decode(tenant, tenantWire.replace("""[{"environmentId":"env-t","path":"/t"},{"environmentId":"env-t","path":"~/work"}]""", """["/t"]"""))
        }
        assertFailsWith<IllegalArgumentException> {
            BusinessJson.decode(tenant, tenantWire.replace("defaultWorkspace", "defaultEnvironment"))
        }
        for (invalidPath in listOf("   ", "/a\\u0000b", "relative/dir")) {
            assertFailsWith<IllegalArgumentException>(invalidPath) {
                BusinessJson.decode(
                    user,
                    """{"expectedRevision":"0","patch":$patchWire,"rejectedTenantContextDirs":[],"userCustomContextDirs":[{"environmentId":"env-u","path":"$invalidPath"}]}""",
                )
            }
            assertFailsWith<IllegalArgumentException>(invalidPath) {
                BusinessJson.decode(
                    tenant,
                    """{"expectedRevision":"0","patch":$patchWire,"tenantContextDirs":[{"environmentId":"env-t","path":"$invalidPath"}]}""",
                )
            }
        }
    }

    @Test
    fun sharedSnapshotHasExactlySevenRequiredInputsAndOneSnapshotFrameEnvelope() {
        val serializer = SharedSettingsSnapshot.serializer()
        val snapshot = SharedSettingsSnapshot(
            userPatch = patch, tenantPatch = patch.copy(gitRoot = SettingChoice.Set(true)),
            tenantContextDirs = listOf(AgentCwd("env-a", "/t"), AgentCwd("env-b", "/t")),
            rejectedTenantContextDirs = listOf(AgentCwd("env-t", "/gone"), AgentCwd("env-a", "/t")),
            userCustomContextDirs = listOf(AgentCwd("env-u", "/目录"), AgentCwd("env-u", "/\""), AgentCwd("env-u", "/dir ")),
            userRevision = Long.MAX_VALUE,
            tenantRevision = 9_007_199_254_740_993_001L,
        )
        val tenantWire = patchWire.replace("false", "true")
        val wire = """{
            "userPatch":$patchWire,"tenantPatch":$tenantWire,
            "tenantContextDirs":[{"environmentId":"env-a","path":"/t"},{"environmentId":"env-b","path":"/t"}],
            "rejectedTenantContextDirs":[{"environmentId":"env-t","path":"/gone"},{"environmentId":"env-a","path":"/t"}],
            "userCustomContextDirs":[{"environmentId":"env-u","path":"/目录"},{"environmentId":"env-u","path":"/\""},{"environmentId":"env-u","path":"/dir "}],
            "userRevision":"9223372036854775807","tenantRevision":"9007199254740993001"
        }"""
        golden(serializer, snapshot, wire)
        val expected = Json.parseToJsonElement(wire).jsonObject
        val body = BusinessJson.encode(serializer, snapshot)
        assertEquals(snapshot, BusinessJson.decode(serializer, body))
        val frame = BusinessSse.frame(BusinessSseEvent.Snapshot, serializer, snapshot).encodeToByteArray()
        assertEquals(expected.toString().encodeToByteArray().size + 24, frame.size)
        assertEquals(BusinessSseFrame.Value(snapshot), BusinessSse.decodeFrame(frame, BusinessSseEvent.Snapshot, serializer))

        fun reject(fields: JsonObject) {
            assertFailsWith<IllegalArgumentException> { BusinessJson.decode(serializer, fields.toString()) }
        }
        for (key in expected.keys) reject(JsonObject(expected - key))
        reject(JsonObject(expected + ("effective" to expected.getValue("userPatch"))))
        reject(JsonObject(expected + ("effectiveContextDirs" to expected.getValue("userCustomContextDirs"))))
        for (key in listOf("userRevision", "tenantRevision")) {
            reject(JsonObject(expected + (key to JsonPrimitive(1))))
        }
    }

    @Test
    fun orthogonalStreamsAndAcceptedReceiptHaveSeparatePayloads() {
        val clock = RevertClock(9_007_199_254_740_993L)
        val stream = TurnStream(clock, TurnClock(6), "flow-1", 8)
        golden(TimelineHead.serializer(), TimelineHead(clock, 9), """{"revertClock":"9007199254740993","headIndex":"9"}""")
        golden(
            TurnState.serializer(),
            TurnState.Active(TurnLeaseId("lease-1"), stream.turnClock, TurnPhase.RequestLlm(stream)),
            """{"type":"active","leaseId":"lease-1","turnClock":"6","phase":{"type":"request_llm","stream":{"revertClock":"9007199254740993","turnClock":"6","flowId":"flow-1","mainTrackIndex":"8"}}}""",
        )
        assertFailsWith<IllegalArgumentException> {
            BusinessJson.decode(
                TurnState.serializer(),
                """{"type":"active","leaseId":"lease-1","turnClock":"6","phase":{"type":"request_llm","stream":{"revertClock":"9007199254740993","turnClock":"6","flowId":"flow-1","mainTrackIndex":"8"}},"geminiDrainFrontier":null}""",
            )
        }
        golden(
            ControlsSnapshot.serializer(),
            ControlsSnapshot(4, listOf(TurnControl.Compact("cmd-1", clock, resume = false))),
            """{"version":"4","commands":[{"type":"compact","commandId":"cmd-1","targetRevertClock":"9007199254740993","resume":false,"traceparent":null,"enqueuedAtEpochMs":null}]}""",
        )
        golden(TurnControlAccepted.serializer(), TurnControlAccepted("cmd-2"), """{"commandId":"cmd-2"}""")
        golden(
            TurnControlRequests.RevertTo.serializer(), TurnControlRequests.RevertTo("cmd-3", clock, 2, resume = false),
            """{"commandId":"cmd-3","targetRevertClock":"9007199254740993","untilExclusive":"2","resume":false}""",
        )
    }

    @Test
    fun queueSnapshotCarriesAwaitTimeoutHandoffResumeAndProgressNote() {
        val clock = RevertClock(7)
        golden(
            ControlsSnapshot.serializer(),
            ControlsSnapshot(
                4,
                listOf(
                    TurnControl.AwaitTimeout("timeout-1", clock, anchor = AwaitTimeoutAnchor.Builtin(7, "await-1"), enqueuedAtEpochMs = 123),
                    TurnControl.Resume("resume-1", clock, reason = ResumeReason.Handoff),
                    TurnControl.ProgressNote("note-1", clock, message = "tests passed"),
                ),
            ),
            """{"version":"4","commands":[""" +
                """{"type":"await_timeout","commandId":"timeout-1","targetRevertClock":"7","anchor":{"type":"builtin","revertClock":"7","callId":"await-1"},"traceparent":null,"enqueuedAtEpochMs":"123"},""" +
                """{"type":"resume","commandId":"resume-1","targetRevertClock":"7","interruptedAtIndex":null,"reason":"Handoff","traceparent":null,"enqueuedAtEpochMs":null},""" +
                """{"type":"progress_note","commandId":"note-1","targetRevertClock":"7","message":"tests passed","traceparent":null,"enqueuedAtEpochMs":null}]}""",
        )
        assertFailsWith<IllegalArgumentException> {
            BusinessJson.decode(
                ControlsSnapshot.serializer(),
                """{"version":"4","commands":[{"type":"auto_compaction_token_limit","commandId":"old","targetRevertClock":"7","limit":"120000"}]}""",
            )
        }
    }

    @Test
    fun orderedContentUsesOneCursorForAllDeltaKinds() {
        val ser = StreamingContentFrame.serializer()
        val cursor = StreamingCursor(RevertClock(7), TurnClock(6), "flow-1", 9_007_199_254_740_993uL)
        val cursorJson = """{"revertClock":"7","turnClock":"6","flowId":"flow-1","offset":"9007199254740993"}"""
        golden(
            ser, StreamingContentFrame.Snapshot(cursor),
            """{"type":"snapshot","cursor":$cursorJson}""",
        )
        for ((delta, payload) in listOf(
            StreamingDelta.PartStarted(2u) to """{"type":"part_started","partIndex":2}""",
            StreamingDelta.PartStarted(2u, pendingTool = true) to """{"type":"part_started","partIndex":2,"pendingTool":true}""",
            StreamingDelta.ReasoningDelta(2u, "思考") to """{"type":"reasoning_delta","partIndex":2,"text":"思考"}""",
            StreamingDelta.MessageDelta(2u, MessagePhase.Commentary, "Update") to
                """{"type":"message_delta","partIndex":2,"phase":"commentary","text":"Update"}""",
            StreamingDelta.MessageDelta(2u, MessagePhase.FinalAnswer, "Done") to
                """{"type":"message_delta","partIndex":2,"phase":"final_answer","text":"Done"}""",
            StreamingDelta.ToolCallDelta(2u, "call-1", "run", "{") to
                """{"type":"tool_call_delta","partIndex":2,"callId":"call-1","toolName":"run","argsDelta":"{"}""",
            StreamingDelta.PartEnded(2u) to """{"type":"part_ended","partIndex":2}""",
        )) {
            val value = StreamingContentFrame.Deltas(cursor, listOf(delta))
            val body = """{"type":"deltas","cursor":$cursorJson,"deltas":[$payload]}"""
            golden(ser, value, body)
            val frame = BusinessSse.frame(BusinessSseEvent.Snapshot, ser, value)
            assertTrue(frame.endsWith("\n\n"))
            val lines = frame.removeSuffix("\n\n").split("\n")
            assertEquals(2, lines.size)
            assertEquals("event: snapshot", lines[0])
            assertTrue(lines[1].startsWith("data: "))
            assertEquals(Json.parseToJsonElement(body), Json.parseToJsonElement(lines[1].removePrefix("data: ")))
            assertEquals(BusinessSseFrame.Value(value), BusinessSse.decodeFrame(frame.encodeToByteArray(), BusinessSseEvent.Snapshot, ser))
        }
        assertEquals(
            StreamingContentFrame.Deltas(cursor, listOf(StreamingDelta.PartStarted(2u, pendingTool = false))),
            BusinessJson.decode(
                ser,
                """{"type":"deltas","cursor":$cursorJson,"deltas":[{"type":"part_started","partIndex":2}]}""",
            ),
        )
        val finished = StreamingContentFrame.Finished(cursor, 9_007_199_254_740_993L, 9_007_199_254_740_995L)
        val finishedWire = """{"type":"finished","cursor":$cursorJson,"commitIndex":"9007199254740993","sealedThrough":"9007199254740995"}"""
        golden(ser, finished, finishedWire)
        val finishedSse = BusinessSse.frame(BusinessSseEvent.Snapshot, ser, finished)
        assertEquals(
            BusinessSseFrame.Value(finished),
            BusinessSse.decodeFrame(finishedSse.encodeToByteArray(), BusinessSseEvent.Snapshot, ser),
        )
        val maxCursor = cursor.copy(offset = ULong.MAX_VALUE)
        val maxFinished = StreamingContentFrame.Finished(maxCursor, 1L, 1L)
        golden(
            ser,
            maxFinished,
            """{"type":"finished","cursor":{"revertClock":"7","turnClock":"6","flowId":"flow-1","offset":"${ULong.MAX_VALUE}"},"commitIndex":"1","sealedThrough":"1"}""",
        )
        assertFailsWith<IllegalArgumentException> { StreamingContentFrame.Finished(cursor, 0L, 1L) }
        assertFailsWith<IllegalArgumentException> { StreamingContentFrame.Finished(cursor, 5L, 4L) }
        assertFailsWith<IllegalArgumentException> { StreamingContentFrame.Deltas(cursor, emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            StreamingContentFrame.Deltas(cursor.copy(offset = ULong.MAX_VALUE - 1uL),
                listOf(StreamingDelta.PartStarted(0u), StreamingDelta.PartEnded(0u)))
        }
    }

    @Test
    fun mixedPendingIsToolPendingAndAwaitOnlyIsAwaitPending() {
        val ser = AgentStateValue.serializer()
        val startedAt = Instant.parse("2026-12-11T00:00:00Z")
        val timeoutAt = Instant.parse("2026-12-11T00:00:05Z")
        val awaits: List<PendingAwaitRecord> = listOf(
            PendingAwait("await", arguments = AwaitEventArguments("Wait for input", 5), timeoutAt = timeoutAt),
            PendingSpawnTerminalAwait(
                callId = "spawn",
                arguments = SpawnTerminalArguments(
                    cmd = "echo done",
                    name = "fixture",
                    timeout = 5,
                    notifyOnExit = true,
                    workdir = null,
                    shell = null,
                    maxOutputTokens = 12_345,
                ),
                terminalId = ScriptRunRef("AAAAAAAAAAAAAAAAAAAAAA"),
                startedAt = startedAt,
                timeoutAt = timeoutAt,
            ),
        )
        golden(
            ser,
            AgentStateValue.AwaitPending(awaits),
            """{"type":"await_pending","events":[""" +
                """{"type":"await_event","call_id":"await","item_id":null,"arguments":{"message":"Wait for input","timeout":5},"timeout_at":"2026-12-11T00:00:05Z","toolName":"await_event","toolNamespace":null},""" +
                """{"type":"spawn_terminal_await","call_id":"spawn","item_id":null,"arguments":{"cmd":"echo done","name":"fixture","timeout":"5","notify_on_exit":true,"workdir":null,"shell":null,"max_output_tokens":"12345"},"terminal_id":"AAAAAAAAAAAAAAAAAAAAAA","started_at":"2026-12-11T00:00:00Z","timeout_at":"2026-12-11T00:00:05Z"}]}""",
        )
        val invalid = PendingInvalidToolCall(
            callId = "invalid",
            invocation = PendingInvalidToolInvocation.Function("fixture", arguments = "{}"),
            message = "Invalid argument",
        )
        val tools = AgentStateValue.ToolPending(awaits + invalid)
        assertEquals(tools, BusinessJson.decode(ser, BusinessJson.encode(ser, tools)))
        for (records in listOf(emptyList(), awaits, listOf(awaits[0]), listOf(awaits[1]))) {
            assertFailsWith<IllegalArgumentException> { AgentStateValue.ToolPending(records) }
        }
        assertFailsWith<IllegalArgumentException> { AgentStateValue.AwaitPending(emptyList()) }
    }

    @Test
    fun awaitPendingAcceptsHistoricalArgumentsWithoutADeadline() {
        val legacy = """{"type":"await_pending","events":[{"type":"await_event","call_id":"legacy","arguments":{"name":"Wait for input","events":[{"type":"user_message"}]}}]}"""
        val await = PendingAwait(
            callId = "legacy",
            arguments = AwaitEventArguments(message = "Wait for input", events = listOf(AwaitEventInput.UserMessage)),
        )
        assertEquals(
            AgentStateValue.AwaitPending(listOf(await)),
            BusinessJson.decode(AgentStateValue.serializer(), legacy),
        )
    }

    @Test
    fun cachedOlderQueryAndResultEnforceStrictWireContract() {
        val querySer = AgentHistoryQuery.serializer()
        val resultSer = AgentHistoryResult.serializer()
        val head = TimelineHead(RevertClock(7L), 100L)
        val anchorPos = HistoryPosition(80L, 0)
        val olderAnchorPos = HistoryPosition(30L, 0)
        val candidate = AgentHistoryQuery.CachedOlder.Candidate(
            anchorPosition = anchorPos,
            firstPosition = HistoryPosition(40L, 1),
            lastPosition = HistoryPosition(79L, 2),
        )
        val query: AgentHistoryQuery = AgentHistoryQuery.CachedOlder(
            atHead = head,
            beforeInclusive = 90L,
            size = 32,
            candidates = listOf(candidate),
        )
        val queryWire = """{"type":"cached_older","atHead":{"revertClock":"7","headIndex":"100"},"beforeInclusive":"90","size":32,"candidates":[{"anchorPosition":{"commitIndex":"80","partIndex":0},"firstPosition":{"commitIndex":"40","partIndex":1},"lastPosition":{"commitIndex":"79","partIndex":2}}]}"""
        golden(querySer, query, queryWire)

        val tooManyCandidates = (1..33).joinToString(",") { idx ->
            val base = (idx * 2).toLong()
            """{"anchorPosition":{"commitIndex":"${base + 1}","partIndex":0},"firstPosition":{"commitIndex":"$base","partIndex":0},"lastPosition":{"commitIndex":"$base","partIndex":0}}"""
        }
        for (invalidQueryWire in listOf(
            queryWire.replace("""[{"anchorPosition":{"commitIndex":"80","partIndex":0},"firstPosition":{"commitIndex":"40","partIndex":1},"lastPosition":{"commitIndex":"79","partIndex":2}}]""", "[]"),
            """{"type":"cached_older","atHead":{"revertClock":"7","headIndex":"100"},"beforeInclusive":"90","size":32,"candidates":[$tooManyCandidates]}""",
            queryWire.replace(
                """}]}""",
                """},{"anchorPosition":{"commitIndex":"80","partIndex":0},"firstPosition":{"commitIndex":"41","partIndex":0},"lastPosition":{"commitIndex":"78","partIndex":0}}]}""",
            ),
            queryWire.replace(""""firstPosition":{"commitIndex":"40","partIndex":1}""", """"firstPosition":{"commitIndex":"79","partIndex":3}"""),
            queryWire.replace(""""lastPosition":{"commitIndex":"79","partIndex":2}""", """"lastPosition":{"commitIndex":"80","partIndex":0}"""),
            queryWire.replace(""""anchorPosition":{"commitIndex":"80","partIndex":0}""", """"anchorPosition":{"commitIndex":"91","partIndex":0}"""),
            queryWire.replace(""""beforeInclusive":"90"""", """"beforeInclusive":"101""""),
            queryWire.replace(""""beforeInclusive":"90"""", """"beforeInclusive":90"""),
            queryWire.replace(""""size":32""", """"size":0"""),
            queryWire.replace(""""size":32""", """"size":129"""),
            queryWire.replace(""""lastPosition":{"commitIndex":"79","partIndex":2}""", """"lastPosition":{"commitIndex":"79","partIndex":2},"itemCount":32"""),
        )) {
            assertFailsWith<IllegalArgumentException>(invalidQueryWire) {
                BusinessJson.decode(querySer, invalidQueryWire)
            }
        }

        val ts = Instant.parse("2026-12-31T00:00:00Z")
        val newestStable = UnitRow.Stable(HistoryDisplayRow(80L, CompactionCut.Native, ts, 0), 4.seconds, null)
        val olderStable = UnitRow.Stable(HistoryDisplayRow(30L, CompactionCut.Native, ts, 0), 2.seconds, null)
        val window = WindowView(
            items = listOf(newestStable, olderStable),
            scannedRange = Span(1L, 90L),
            older = PageContinuation.Exhausted,
            newer = PageContinuation.MoreVisible(90L),
            openBoundary = Boundary(sealedThrough = anchorPos),
            targetResolution = null,
            expandedGroups = emptyList(),
        )
        val hitResult: AgentHistoryResult = AgentHistoryResult.CachedOlder(
            head = head,
            window = window,
            lastStreamInvalidatingIndex = 80L,
            reusedAnchors = listOf(anchorPos, olderAnchorPos),
        )
        val hitWire = BusinessJson.encode(resultSer, hitResult)
        val hitNode = Json.parseToJsonElement(hitWire).jsonObject
        assertEquals(JsonPrimitive("cached_older"), hitNode["type"])
        assertEquals(hitResult, BusinessJson.decode(resultSer, hitWire))

        val missResult: AgentHistoryResult = AgentHistoryResult.CachedOlder(
            head = head,
            window = window,
            lastStreamInvalidatingIndex = null,
            reusedAnchors = emptyList(),
        )
        val missWire = BusinessJson.encode(resultSer, missResult)
        assertTrue("reusedAnchors" in Json.parseToJsonElement(missWire).jsonObject)
        assertEquals(missResult, BusinessJson.decode(resultSer, missWire))

        assertFailsWith<IllegalArgumentException> {
            BusinessJson.decode(resultSer, JsonObject(hitNode - "reusedAnchors").toString())
        }
        assertFailsWith<IllegalArgumentException> {
            BusinessJson.decode(resultSer, JsonObject(hitNode - "lastStreamInvalidatingIndex").toString())
        }
        assertFailsWith<IllegalArgumentException> {
            AgentHistoryResult.CachedOlder(head, window, 80L, listOf(olderAnchorPos, anchorPos))
        }
        assertFailsWith<IllegalArgumentException> {
            AgentHistoryResult.CachedOlder(head, window, 80L, listOf(anchorPos, anchorPos))
        }
        assertFailsWith<IllegalArgumentException> {
            AgentHistoryResult.CachedOlder(head, window, 80L, listOf(HistoryPosition(50L, 0)))
        }
        val collidingWindow = window.copy(
            items = listOf(
                newestStable,
                UnitRow.WorkGroup(candidate.positionRange, itemCount = 32, elapsed = 3.seconds, anchorPosition = anchorPos),
                olderStable,
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            AgentHistoryResult.CachedOlder(head, collidingWindow, 80L, listOf(anchorPos))
        }
        assertFailsWith<IllegalArgumentException> {
            AgentHistoryResult.CachedOlder(
                head,
                window.copy(openBoundary = Boundary(sealedThrough = olderAnchorPos)),
                80L,
                listOf(anchorPos),
            )
        }
    }

    private fun <T> golden(serializer: KSerializer<T>, value: T, wire: String) {
        assertEquals(Json.parseToJsonElement(wire), Json.parseToJsonElement(BusinessJson.encode(serializer, value)))
        assertEquals(value, BusinessJson.decode(serializer, wire))
    }
}
