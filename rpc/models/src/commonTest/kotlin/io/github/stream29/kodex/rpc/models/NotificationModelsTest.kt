@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.rpc.models.Notification.AcpSessionStopped.Outcome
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
import kotlin.test.assertNull
import kotlin.time.Instant

val notificationModelsTest by testSuite {
    val message = StableAssistantMessage(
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
            assertEquals(encoded, Json.encodeToString<Notification.Stop>(stop))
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

    test("ACP outcomes serialize without Agent IDs and select existing hook types") {
        val outcomes = listOf(
            Triple(Outcome.TurnCompleted("end_turn", "Done."), "turn_completed", NotificationHookType.StopAssistantMessage),
            Triple(Outcome.AwaitingAnswer(listOf("Which target?")), "awaiting_answer", NotificationHookType.AskUserCreated),
            Triple(Outcome.TurnFailed("Connection closed."), "turn_failed", NotificationHookType.StopUnhandledError),
        )
        for ((outcome, tag, hookType) in outcomes) {
            val notification: Notification = Notification.AcpSessionStopped(5, "turn-1", outcome)
            assertEquals(hookType, notification.hookType)
            assertNull(notification.agentId)
            assertNull(notification.rootAgentId)
            val payload = Json.encodeToJsonElement<Notification>(notification).jsonObject
            assertEquals(setOf("type", "acp_session_id", "turn_id", "outcome"), payload.keys)
            assertEquals(JsonPrimitive("acp_session_stopped"), payload["type"])
            assertEquals(JsonPrimitive(5), payload["acp_session_id"])
            assertEquals(JsonPrimitive("turn-1"), payload["turn_id"])
            assertEquals(JsonPrimitive(tag), payload.getValue("outcome").jsonObject["type"])
            assertEquals(notification, Json.decodeFromString<Notification>(payload.toString()))
        }
    }

    test("ACP ask creation uses the existing hook without requiring a running turn") {
        val ask = AcpAskUserEntry(
            2, AcpAskUserArgs(listOf(AcpAskUserQuestion("target", "Target", "Which target?"))),
            source = AcpAskUserSource.AcpNative, createdAt = askEntry.createdAt,
        )
        val notification = Notification.AcpAskUserCreated(AcpSessionId(5), ask)
        val payload = Json.encodeToJsonElement<Notification>(notification).jsonObject
        assertEquals(NotificationHookType.AskUserCreated, notification.hookType)
        assertEquals(setOf("type", "acp_session_id", "entry"), payload.keys)
        assertEquals(JsonPrimitive("acp_ask_user_created"), payload["type"])
        assertEquals(JsonPrimitive(5), payload["acp_session_id"])
        assertEquals(notification, Json.decodeFromString<Notification>(payload.toString()))
    }

    test("unknown kinds retired branches and missing or null required fields are rejected") {
        for (encoded in listOf(
            """{"type":"unknown"}""",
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
