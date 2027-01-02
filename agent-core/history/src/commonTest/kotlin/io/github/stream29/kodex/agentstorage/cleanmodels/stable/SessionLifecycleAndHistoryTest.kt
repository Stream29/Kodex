package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import kotlinx.serialization.SerializationException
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

    test("Continuation round-trips Gemini and Invalid cursors, validates non-blank fields, and rejects retired cursor types") {
        val gemini = Continuation.Gemini(
            interactionId = "interaction-1",
            scope = "provider-1:gemini-2.5-pro",
            historyDigest = "sha256:digest",
        )
        val encodedGemini = OpenAiJsonCodec.encodeToString(Continuation.serializer(), gemini)
        assertEquals(gemini, OpenAiJsonCodec.decodeFromString(Continuation.serializer(), encodedGemini))
        assertEquals(gemini, CommitType.Continuation.decodePayloadJson(gemini.encodePayloadJson()))

        assertFailsWith<IllegalArgumentException> { gemini.copy(interactionId = " ") }
        assertFailsWith<IllegalArgumentException> { gemini.copy(scope = "") }
        assertFailsWith<IllegalArgumentException> { gemini.copy(historyDigest = "\t") }

        for (invalid in listOf(Continuation.Invalid(), Continuation.Invalid(SwitchLlmInvalidationReason))) {
            val encodedInvalid = OpenAiJsonCodec.encodeToString(Continuation.serializer(), invalid)
            assertEquals(invalid, OpenAiJsonCodec.decodeFromString(Continuation.serializer(), encodedInvalid))
            assertEquals(invalid, CommitType.Continuation.decodePayloadJson(invalid.encodePayloadJson()))
        }

        val retiredPayloads = listOf(
            """{"type":"Continuation.Acp","clientConfigId":"acp-1","cwd":{"environmentId":"env-1","path":"/repo"},"externalSessionId":"ext-1"}""",
            """{"type":"Continuation.Acp","clientConfigId":"acp-1","cwd":{"environmentId":"env-1","path":"/repo"},"externalSessionId":"ext-1","lastDispatchedCommitIndex":42}""",
            """{"type":"Continuation.Responses","providerId":"p-1","model":"gpt-5","cwd":{"environmentId":"env-1","path":"/repo"},"previousResponseId":"resp-1"}""",
        )
        for (retired in retiredPayloads) {
            assertFailsWith<SerializationException> {
                OpenAiJsonCodec.decodeFromString(Continuation.serializer(), retired)
            }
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

        assertNull(search.toFailedCommitOrNull("cancelled"))
    }
}
