@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage.Final
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Instant

val notificationModelsTest by testSuite {
    val message = Final(
        content = listOf(ContentItem.OutputText("完成。\nSecond line")),
    )
    val askEntry = AskUserEntry(
        askId = AskId(1),
        questions = RequestUserInputArgs(
            questions = listOf(
                RequestUserInputQuestion("scope", "Scope", "Which scope?"),
                RequestUserInputQuestion("target", "Target", "Which target?", isOther = true),
            ),
            autoResolutionMs = 60_000,
        ),
        createdAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
    )
    val stops = listOf(
        Notification.Stop.AssistantMessage(AgentId(7), message, agentId = AgentId(90)),
        Notification.Stop.UnhandledError(AgentId(8), "Final fixture failure", agentId = AgentId(91)),
    )
    val notifications: List<Notification> = stops + Notification.AskUserCreated(AgentId(7), askEntry)

    test("all notification and stop branches round trip through sealed levels") {
        for (notification in notifications) {
            val encoded = Json.encodeToString<Notification>(notification)
            assertEquals(notification, Json.decodeFromString<Notification>(encoded))
        }
        for (stop in stops) {
            val encoded = Json.encodeToString<Notification>(stop)
            assertEquals(
                Json.encodeToJsonElement<Notification>(stop),
                Json.encodeToJsonElement<Notification.Stop>(stop),
            )
            assertEquals(stop, Json.decodeFromString<Notification.Stop>(encoded))
        }
        assertEquals(
            3,
            notifications.map { Json.encodeToJsonElement<Notification>(it).jsonObject.getValue("type") }.toSet().size,
        )
    }

    test("notification payloads retain the original domain value encoding") {
        val assistant = Json.encodeToJsonElement<Notification>(stops[0]).jsonObject
        assertEquals(setOf("type", "rootAgentId", "agentId", "message"), assistant.keys)
        assertEquals(Json.encodeToJsonElement(message), assistant.getValue("message"))
        val askCreated = Json.encodeToJsonElement<Notification>(Notification.AskUserCreated(AgentId(7), askEntry, agentId = AgentId(90))).jsonObject
        assertEquals(setOf("type", "rootAgentId", "agentId", "entry"), askCreated.keys)
        assertEquals(Json.encodeToJsonElement(askEntry), askCreated.getValue("entry"))
        val decoded = assertIs<Notification.AskUserCreated>(
            Json.decodeFromString<Notification>(askCreated.toString()),
        )
        assertEquals(2, decoded.entry.questions.questions.size)
        assertEquals(AgentId(90), decoded.agentId)
    }

    test("error diagnostics preserve absence and JSON looking text without Throwable fields") {
        for (diagnostic in listOf(null, "", "failure\n诊断", """{"type":"not.an.exception.protocol"}""")) {
            val event = Notification.Stop.UnhandledError(AgentId(7), diagnostic)
            val payload = Json.encodeToJsonElement<Notification>(event).jsonObject
            assertEquals(setOf("type", "rootAgentId", "agentId", "message"), payload.keys)
            if (diagnostic == null) assertEquals(JsonNull, payload.getValue("message"))
            assertEquals(event, Json.decodeFromString<Notification>(payload.toString()))
        }
    }

    test("notification event discriminators and agent identity survive round trip") {
        val expectedIdentities = listOf(
            Triple("stop_assistant_message", AgentId(7), AgentId(90)),
            Triple("stop_unhandled_error", AgentId(8), AgentId(91)),
            Triple("ask_user_created", AgentId(7), AgentId(7)),
        )
        assertEquals(expectedIdentities.size, notifications.size)
        for ((notification, identity) in notifications.zip(expectedIdentities)) {
            val (kind, rootAgentId, agentId) = identity
            val encoded = Json.encodeToString<Notification>(notification)
            val wire = Json.parseToJsonElement(encoded).jsonObject
            assertEquals(JsonPrimitive(kind), wire.getValue("type"))
            val decoded = Json.decodeFromString<Notification>(encoded)
            assertEquals(rootAgentId, decoded.rootAgentId)
            assertEquals(agentId, decoded.agentId)
        }
    }

    test("unknown kinds retired branches and missing or null required fields are rejected") {
        for (encoded in listOf(
            """{"type":"unknown"}""",
            """{"type":"acp_session_stopped","acp_session_id":5,"turn_id":"turn-1","outcome":{"type":"turn_completed"}}""",
            """{"type":"acp_ask_user_created","acp_session_id":5,"entry":{}}""",
            """{"type":"stop_request_user_input","rootAgentId":7,"requests":[]}""",
            """{"type":"stop_suggest_subagent","rootAgentId":7,"requests":[]}""",
            """{"type":"stop_unhandled_error","message":"failure"}""",
            """{"type":"stop_unhandled_error","rootAgentId":7}""",
            """{"type":"stop_unhandled_error","rootAgentId":7,"message":null}""",
            """{"type":"stop_unhandled_error","rootAgentId":null,"message":"failure"}""",
            """{"type":"stop_assistant_message","rootAgentId":7,"message":null}""",
            """{"type":"ask_user_created","rootAgentId":7,"entry":null}""",
            """{"type":"ask_user_created","rootAgentId":7}""",
        )) {
            assertFailsWith<SerializationException> {
                Json.decodeFromString<Notification>(encoded)
            }
        }
    }
}
