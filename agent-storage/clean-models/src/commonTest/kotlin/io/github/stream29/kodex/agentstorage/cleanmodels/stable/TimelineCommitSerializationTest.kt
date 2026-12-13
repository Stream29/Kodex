package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

private val stableEventJson = Json

val stableCleanEventSerializationTest by testSuite {
    test("round trips exact message metadata through the index union") {
        val item = ResponseItem.Message(
            id = ResponseItemId("assistant_1"),
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("done")),
            phase = MessagePhase.FinalAnswer,
        )
        val event: IndexCommit = StableAssistantMessage(
            content = item.content,
            id = item.id,
            phase = item.phase,
        )

        val encoded = stableEventJson.encodeToString(event)
        val element = stableEventJson.parseToJsonElement(encoded).jsonObject

        assertEquals(JsonPrimitive("assistant_message"), element["type"])
        assertEquals(setOf("type", "content", "id", "phase"), element.keys)
        assertEquals(event, stableEventJson.decodeFromString<IndexCommit>(encoded))
        assertEquals(listOf(item), event.toResponseHistoryItems())
    }

    test("round trips content-only user and developer messages") {
        val events: List<IndexCommit> = listOf(
            StableUserMessage(
                listOf(ContentItem.InputText("user content")),
            ),
            StableDeveloperMessage(
                listOf(ContentItem.InputText("host context")),
            ),
        )

        events.forEach { event ->
            val encoded = stableEventJson.encodeToString(event)

            assertEquals(
                setOf("type", "content"),
                stableEventJson.parseToJsonElement(encoded).jsonObject.keys,
            )
            assertEquals(event, stableEventJson.decodeFromString<IndexCommit>(encoded))
        }
    }

    test("round trips a silent final without projecting a Responses message") {
        val event: IndexCommit = StableAssistantMessage(emptyList(), phase = MessagePhase.FinalAnswer)
        val encoded = stableEventJson.encodeToString(event)
        val decoded = assertIs<StableAssistantMessage>(stableEventJson.decodeFromString<IndexCommit>(encoded))
        assertEquals(event, decoded)
        assertEquals(AgentCommitType.AssistantMessageFinal, decoded.commitType)
        assertEquals(emptyList(), decoded.toResponseHistoryItems())
    }

    test("round trips flattened inter-agent fields") {
        val event: IndexCommit = StableAgentMessage(
            author = "/root/worker",
            recipient = "/root",
            content = listOf(
                AgentMessageInputContent.InputText("Message metadata"),
                AgentMessageInputContent.EncryptedContent("encrypted"),
            ),
        )

        val encoded = stableEventJson.encodeToString(event)
        val element = stableEventJson.parseToJsonElement(encoded).jsonObject

        assertEquals(setOf("type", "author", "recipient", "content"), element.keys)
        assertEquals(event, stableEventJson.decodeFromString<IndexCommit>(encoded))
        assertEquals(
            listOf(
                ResponseItem.AgentMessage(
                    author = "/root/worker",
                    recipient = "/root",
                    content = listOf(
                        AgentMessageInputContent.InputText("Message metadata"),
                        AgentMessageInputContent.EncryptedContent("encrypted"),
                    ),
                ),
            ),
            event.toResponseHistoryItems(),
        )
    }

    test("round trips hosted completed tools through the work union") {
        val serverSearchCall = ResponseItem.ServerToolSearchCall(
            status = "completed",
            arguments = kotlinx.serialization.json.JsonObject(emptyMap()),
        )
        val serverSearchOutput = ResponseItem.ServerToolSearchOutput(
            status = "completed",
            tools = emptyList(),
        )
        val webSearch = ResponseItem.WebSearchCall(status = "completed")
        val imageGeneration = ResponseItem.ImageGenerationCall(
            status = "completed",
            result = "base64",
        )
        val events: List<WorkCommit> = listOf(
            StableServerToolSearch(serverSearchCall, serverSearchOutput),
            StableWebSearchCall(webSearch),
            StableImageGenerationCall(imageGeneration),
        )

        events.forEach { event ->
            val encoded = stableEventJson.encodeToString<WorkCommit>(event)

            assertEquals(
                event,
                stableEventJson.decodeFromString<WorkCommit>(encoded),
            )
        }
        assertEquals(
            listOf(serverSearchCall, serverSearchOutput),
            events.first().toResponseHistoryItems(),
        )
        assertEquals(listOf(webSearch), events[1].toResponseHistoryItems())
        assertEquals(listOf(imageGeneration), events[2].toResponseHistoryItems())
    }

    test("round trips index events and context compaction through the index union") {
        val compaction = ResponseItem.Compaction(encryptedContent = "encrypted")
        val entries: List<IndexCommit> = listOf(
            StableUserMessage(
                listOf(ContentItem.InputText("retained")),
            ),
            StableAssistantMessage(
                listOf(ContentItem.OutputText("answer")),
            ),
            StableContextCompaction(
                id = compaction.id,
                encryptedContent = compaction.encryptedContent,
            ),
        )

        entries.forEach { entry ->
            val encoded = stableEventJson.encodeToString<IndexCommit>(entry)

            assertEquals(
                entry,
                stableEventJson.decodeFromString<IndexCommit>(encoded),
            )
        }
        assertIs<StableUserMessage>(entries[0])
        assertIs<StableAssistantMessage>(entries[1])
        assertIs<StableContextCompaction>(entries[2])
        assertEquals(
            JsonPrimitive("context_compaction"),
            stableEventJson
                .parseToJsonElement(
                    stableEventJson.encodeToString<IndexCommit>(entries[2]),
                )
                .jsonObject["type"],
        )
        assertEquals(
            listOf(compaction),
            entries[2].toResponseHistoryItems(),
        )
    }
}
