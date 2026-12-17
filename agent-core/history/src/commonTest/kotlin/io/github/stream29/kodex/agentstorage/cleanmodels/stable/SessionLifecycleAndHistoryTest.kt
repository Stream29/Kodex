package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val sessionLifecycleAndHistoryTest by testSuite {
    test("SessionLifecycleKind and SessionLifecycle preserve mutually exclusive states and archive invariant") {
        val archivedAt = Instant.parse("2026-12-13T10:00:00Z")
        val active = SessionLifecycle.fromFacts(archivedAt = null, hasSchedule = false)
        val scheduled = SessionLifecycle.fromFacts(archivedAt = null, hasSchedule = true)
        val archived = SessionLifecycle.fromFacts(archivedAt = archivedAt, hasSchedule = false)

        assertEquals(SessionLifecycle.Active, active)
        assertEquals(SessionLifecycleKind.Active, active.kind)
        assertTrue(active.isActive)
        assertFalse(active.isScheduled)
        assertFalse(active.isArchived)
        assertNull(active.archivedAt)

        assertEquals(SessionLifecycle.Scheduled, scheduled)
        assertEquals(SessionLifecycleKind.Scheduled, scheduled.kind)
        assertTrue(scheduled.isScheduled)
        assertNull(scheduled.archivedAt)

        assertEquals(SessionLifecycle.Archived(archivedAt), archived)
        assertEquals(SessionLifecycleKind.Archived, archived.kind)
        assertTrue(archived.isArchived)
        assertEquals(archivedAt, archived.archivedAt)

        assertFailsWith<IllegalArgumentException> {
            SessionLifecycle.fromFacts(archivedAt = archivedAt, hasSchedule = true)
        }

        for (kind in SessionLifecycleKind.entries) {
            assertEquals(kind, SessionLifecycleKind.fromWireName(kind.wireName))
            val encoded = Json.encodeToString(SessionLifecycleKind.serializer(), kind)
            assertEquals("\"${kind.wireName}\"", encoded)
            assertEquals(kind, Json.decodeFromString(SessionLifecycleKind.serializer(), encoded))
        }
        assertFailsWith<IllegalArgumentException> { SessionLifecycleKind.fromWireName("unknown") }

        for (state in listOf(active, scheduled, archived)) {
            val encoded = Json.encodeToString(SessionLifecycle.serializer(), state)
            assertEquals(state, Json.decodeFromString(SessionLifecycle.serializer(), encoded))
        }
    }

    test("AgentCommitType exposes exact StateHistoryTypes and InboundSteerTypes") {
        assertFalse(AgentCommitType.EventSubagentCreated in AgentCommitType.StateHistoryTypes)
        assertTrue(AgentCommitType.Error in AgentCommitType.StateHistoryTypes)
        assertTrue(AgentCommitType.AssistantMessageFinal in AgentCommitType.StateHistoryTypes)
        assertTrue(AgentCommitType.ToolPatch in AgentCommitType.StateHistoryTypes)
        assertFalse(AgentCommitType.SettingsSnapshot in AgentCommitType.StateHistoryTypes)
        assertFalse(AgentCommitType.UnstableSnapshot in AgentCommitType.StateHistoryTypes)
        assertFalse(AgentCommitType.AskUserSnapshot in AgentCommitType.StateHistoryTypes)

        assertEquals(
            setOf(
                AgentCommitType.UserMessage,
                AgentCommitType.AgentMessage,
                AgentCommitType.EventAskUser,
                AgentCommitType.EventSchedule,
                AgentCommitType.EventTerminalExited,
                AgentCommitType.EventSubagentCompleted,
                AgentCommitType.EventSubagentAsk,
            ),
            AgentCommitType.InboundSteerTypes,
        )
        assertFalse(AgentCommitType.AssistantMessageCommentary in AgentCommitType.InboundSteerTypes)
        assertFalse(AgentCommitType.AssistantMessageFinal in AgentCommitType.InboundSteerTypes)
        assertFalse(AgentCommitType.DeveloperMessage in AgentCommitType.InboundSteerTypes)
    }

    test("ContinuationCursor.Acp defaults legacy watermark to null and round-trips non-null watermark") {
        val legacyJson = """{"type":"acp","clientConfigId":"acp-1","cwd":{"environmentId":"env-1","path":"/repo"},"externalSessionId":"ext-1"}"""
        val decodedLegacy = assertIs<ContinuationCursor.Acp>(
            OpenAiJsonCodec.decodeFromString(ContinuationCursor.serializer(), legacyJson),
        )
        assertNull(decodedLegacy.lastDispatchedCommitIndex)

        val withWatermark = decodedLegacy.copy(lastDispatchedCommitIndex = 42)
        val encoded = OpenAiJsonCodec.encodeToString(ContinuationCursor.serializer(), withWatermark)
        assertEquals(withWatermark, OpenAiJsonCodec.decodeFromString(ContinuationCursor.serializer(), encoded))

        assertFailsWith<IllegalArgumentException> {
            decodedLegacy.copy(lastDispatchedCommitIndex = -1)
        }
    }

    test("PendingRecord.toFailedCommitOrNull covers local tool, ACP tool, and hosted server search") {
        val readMedia = PendingReadMedia("call-r", arguments = ReadMediaToolArguments("img.png"))
        val acp = PendingAcpToolCall("acp-1", title = "Read file", summary = "opening")
        val search = PendingServerToolSearch(ResponseItem.ServerToolSearchCall(arguments = JsonObject(emptyMap())))

        val failedRead = assertIs<StableReadMedia>(readMedia.toFailedCommitOrNull("cancelled"))
        assertEquals(StableReadMediaResult.Failure("cancelled"), failedRead.result)

        val failedAcp = assertIs<StableAcpToolCall>(acp.toFailedCommitOrNull("cancelled"))
        assertEquals("failed", failedAcp.status)
        assertEquals("opening (cancelled)", failedAcp.summary)

        assertNull(search.toFailedCommitOrNull("cancelled"))
    }
}
