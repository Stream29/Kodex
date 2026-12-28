package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

private val indexGoldenInputs = listOf(
    """{"type":"IndexEvent.Steer.AskUserAnswered","ask_id":1,"arguments":{"questions":[{"id":"q1","header":"Scope","question":"Continue?","isOther":false,"isSecret":false,"isMultiSelect":false}]},"response":{"answers":{"q1":{"answers":["yes"]}}}}""",
    """{"type":"IndexEvent.Steer.UserMessage","content":[{"type":"input_text","text":"Synthetic"}]}""",
    """{"type":"CompactionPoint.Native","encrypted_content":"synthetic","retained_items":[]}""",
    """{"type":"CompactionPoint.Summary","summary":"Compacted summary","retained_items":[]}""",
    """{"type":"IndexEvent.Steer.TurnAborted","abort_reason":"cancelled","message":"User cancelled"}""",
)

val stableTimelineGoldenTest by testSuite {
    test("legacy prefix tags are unchanged and titles are never timeline records") {
        val sources = indexGoldenInputs.take(2) + listOf(
            """{"type":"IndexEvent.Steer.Schedule","schedule_id":1,"description":"sample"}""",
            """{"type":"IndexEvent.NoSteer.ProgressNote","message":"sample"}""",
            """{"type":"IndexEvent.NoSteer.SubagentCreated","child_agent_id":1,"child_name":"x","prompt":""}""",
        )
        for (source in sources) {
            val leaf = OpenAiJsonCodec.decodeFromString(CompactionRetainedItem.serializer(), source)
            assertEquals(OpenAiJsonCodec.parseToJsonElement(source), OpenAiJsonCodec.encodeToJsonElement(
                CompactionRetainedItem.serializer(), leaf,
            ))
        }
        val title = """{"type":"ToolIntentTitle","title":"sample"}"""
        val leaf = OpenAiJsonCodec.decodeFromString(CompactionRetainedItem.serializer(), title)
        assertEquals(ToolIntentTitle("sample"), leaf)
        assertIs<ResponseItem.Message>(leaf.toCompactionRetainedResponseHistoryItems().single())
        assertFailsWith<SerializationException> { OpenAiJsonCodec.decodeFromString(AgentCommit.serializer(), title) }
    }

    test("absent state stays absent and a versioned state survives all five checkpoint codecs") {
        val old = listOf(
            """{"type":"CompactionPoint.Native","encrypted_content":"opaque","command_id":"c"}""",
            """{"type":"CompactionPoint.Summary","summary":"s","command_id":"c"}""",
            """{"type":"CompactionPoint.Handoff","through_commit_index":3,"through_part_index":1}""",
            """{"type":"CompactionPoint.Pruned","items":[]}""",
            """{"type":"CompactionPoint.Repaired","items":[]}""",
        )
        for (source in old) {
            val point = assertIs<CompactionPoint>(CommitType.CompactionPoint.decodePayloadJson(source))
            assertEquals(emptyList(), point.retainedItems)
            assertFalse("window_state" in point.encodePayloadJsonElement().jsonObject)
            val versioned = source.dropLast(1) + ""","window_state":{"v":1}}"""
            val decoded = assertIs<CompactionPoint>(CommitType.CompactionPoint.decodePayloadJson(versioned))
            assertEquals(CompactionWindowState(v = 1), decoded.windowState)
            assertEquals(decoded, CommitType.CompactionPoint.decodePayloadJson(decoded.encodePayloadJson()))
            assertEquals(point.cut, decoded.cut)
            assertEquals(point.commandId, decoded.commandId)
        }
    }

    test("index and retained serializers agree") {
        for (source in indexGoldenInputs) {
            val event = OpenAiJsonCodec.decodeFromString(AgentCommit.serializer(), source)
            val canonical = OpenAiJsonCodec.encodeToJsonElement(AgentCommit.serializer(), event)
            assertEquals(OpenAiJsonCodec.parseToJsonElement(source), canonical)
            assertEquals(event, OpenAiJsonCodec.decodeFromJsonElement(AgentCommit.serializer(), canonical))
            if (event is CompactionRetainedItem) {
                assertEquals(canonical, OpenAiJsonCodec.encodeToJsonElement(CompactionRetainedItem.serializer(), event))
                val message = assertIs<ResponseItem.Message>(event.toResponseHistoryItems().single())
                assertEquals(MessageRole.User, message.role)
                assertIs<ContentItem.InputText>(message.content.single())
            }
        }
    }

    test("work timeline serialization") {
        for (source in listOf(
            """{"type":"Work.CompletedTool.FallbackJsonTool","call_id":"tool","name":"fixture","arguments":{},"result":"OK","success":true}""",
            """{"type":"Work.CompletedTool.AcpToolCall","tool_call_id":"acp_1","title":"Read file","kind":"read","status":"completed","summary":"Read README"}""",
            """{"type":"Work.CompletedTool.ReadMedia","call_id":"media","arguments":{"path":"/tmp/image.png","detail":"original"},"result":{"type":"success","output":{"image_url":"data:image/png;base64,aW1hZ2U=","detail":"original"}}}""",
            """{"type":"Work.CompletedTool.SpawnTerminal","call_id":"command","arguments":{"cmd":"echo synthetic","name":"Check synthetic output","timeout":10,"notify_on_exit":true,"max_output_tokens":10000},"result":{"type":"failure","message":"Synthetic failure"}}""",
            """{"type":"Work.CompletedTool.SpawnTerminal","call_id":"command","arguments":{"cmd":"echo ok","name":"Run synthetic command","timeout":0,"notify_on_exit":false,"max_output_tokens":10000},"result":{"type":"output","value":{"chunk_id":"chunk","wall_time_seconds":0.5,"exit_code":0,"original_token_count":1,"output":"OK"}}}""",
        )) {
            val event = OpenAiJsonCodec.decodeFromString(WorkCommit.serializer(), source)
            val canonical = OpenAiJsonCodec.encodeToJsonElement(WorkCommit.serializer(), event)
            assertEquals(OpenAiJsonCodec.parseToJsonElement(source), canonical)
            assertEquals(event, OpenAiJsonCodec.decodeFromJsonElement(WorkCommit.serializer(), canonical))
        }
    }
}
