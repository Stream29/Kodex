package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

val subagentHistoryEventsTest by testSuite {
    test("creation reads legacy empty metadata and round-trips the name and prompt without changing model input") {
        val legacy = """{"type":"IndexEvent.NoSteer.SubagentCreated","child_agent_id":91}"""
        val old = assertIs<IndexEvent.NoSteer.SubagentCreated>(CommitType.IndexEventNoSteer.decodePayloadJson(legacy))
        assertEquals("", old.childName)
        assertEquals("", old.prompt)
        assertEquals("Subagent #91 created", old.notice)
        val created = IndexEvent.NoSteer.SubagentCreated(AgentId(91), "Reviewer", "first line\nsecond line")
        assertEquals(created, created.commitType.decodePayloadJson(created.encodePayloadJson()))
        assertEquals("Subagent Reviewer created", created.notice)
        assertEquals(old.toResponseHistoryItems(), created.toResponseHistoryItems())
    }

    test("both child notices are Index; completion keeps its old payload, turn boundary and steer identity") {
        val created = IndexEvent.NoSteer.SubagentCreated(AgentId(91))
        val completed = StableSubagentCompletedEvent(AgentId(92))
        for ((event, id) in listOf(created to 91, completed to 92)) {
            val json = event.encodePayloadJson()
            val payload = Json.parseToJsonElement(json).jsonObject
            val expectedKeys = setOf("type", "child_agent_id") +
                if (event == created) setOf("child_name", "prompt") else setOf("outcome")
            assertEquals(expectedKeys, payload.keys)
            assertEquals(JsonPrimitive(id), payload["child_agent_id"])
            assertEquals(event, event.commitType.decodePayloadJson(json))
            val modelMessage = assertIs<ResponseItem.Message>(event.toResponseHistoryItems().single())
            assertTrue(assertIs<ContentItem.InputText>(modelMessage.content.single()).text.contains("#$id"))
        }
        assertTrue(created.commitType in CommitType.IndexCommitTypes)
        assertFalse(created.commitType in CommitType.WorkCommitTypes)
        assertFalse(completed.commitType in CommitType.WorkCommitTypes)
        assertTrue(completed.commitType in CommitType.IndexCommitTypes)
        assertTrue(completed.commitType in CommitType.StateHistoryCommitTypes)
        assertFalse(completed.commitType in CommitType.NonMainTrackCommitTypes)
        val oldPayload = """{"type":"IndexEvent.Steer.SubagentCompleted","child_agent_id":92}"""
        val newPayload = """{"type":"IndexEvent.Steer.SubagentCompleted","child_agent_id":92,"outcome":"success"}"""
        assertEquals(newPayload, completed.encodePayloadJson())
        assertEquals(completed, CommitType.IndexEventSteer.decodePayloadJson(oldPayload))
        val steerableJson = Json.encodeToString(AgentCommit.Steerable.serializer(), completed)
        assertEquals(oldPayload, steerableJson)
        assertEquals(completed, Json.decodeFromString(AgentCommit.Steerable.serializer(), oldPayload))
        val reason = "First failure line\n" + "details ".repeat(1000) + "\nLast failure line"
        val failed = StableSubagentCompletedEvent(AgentId(92), AgentCompletionOutcome.Failure, reason)
        assertEquals(failed, CommitType.IndexEventSteer.decodePayloadJson(failed.encodePayloadJson()))
        assertEquals("Subagent #92 failed\n$reason", failed.notice)
    }
}
