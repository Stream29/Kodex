package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val indexGoldenInputs = listOf(
    """{"type":"IndexEvent.Steer.AskUserAnswered","ask_id":1,"arguments":{"questions":[{"id":"q1","header":"Scope","question":"Continue?","isOther":false,"isSecret":false,"isMultiSelect":false}]},"response":{"answers":{"q1":{"answers":["yes"]}}}}""",
    """{"type":"IndexEvent.Steer.UserMessage","content":[{"type":"input_text","text":"Synthetic"}]}""",
    """{"type":"CompactionPoint.Window","retained_items":[],"artifact":{"type":"Native","encrypted_content":"synthetic"},"active":[],"window_state":{"v":1}}""",
    """{"type":"CompactionPoint.Window","retained_items":[],"artifact":{"type":"Summary","summary":"Compacted summary"},"active":[],"window_state":{"v":1}}""",
    """{"type":"CompactionPoint.Window","retained_items":[],"artifact":{"type":"Handoff","through_commit_index":3,"through_part_index":1},"active":[],"window_state":{"v":1}}""",
    """{"type":"CompactionPoint.Window","retained_items":[],"active":[],"window_state":{"v":1}}""",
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

    test("unified window checkpoint preserves versioned state, exposes display-only cuts, and rejects retired checkpoint tags") {
        val cases = listOf(
            Triple(
                """{"type":"CompactionPoint.Window","retained_items":[],"active":[],"window_state":{"v":1}}""",
                CompactionCut.None,
                "Window.None",
            ),
            Triple(
                """{"type":"CompactionPoint.Window","retained_items":[],"artifact":{"type":"Native","encrypted_content":"opaque"},"active":[],"window_state":{"v":1}}""",
                CompactionCut.Native,
                "Window.Native",
            ),
            Triple(
                """{"type":"CompactionPoint.Window","retained_items":[],"artifact":{"type":"Summary","summary":"s"},"active":[],"window_state":{"v":1}}""",
                CompactionCut.Summary("s"),
                "Window.Summary",
            ),
            Triple(
                """{"type":"CompactionPoint.Window","retained_items":[],"artifact":{"type":"Handoff","through_commit_index":3,"through_part_index":1},"active":[],"window_state":{"v":1}}""",
                CompactionCut.Handoff(3, 1),
                "Window.Handoff",
            ),
        )
        for ((source, expectedCut, expectedCutTag) in cases) {
            val point = assertIs<CompactionPoint>(CommitType.CompactionPoint.decodePayloadJson(source))
            assertEquals(emptyList(), point.retainedItems)
            assertEquals(emptyList(), point.active)
            assertEquals(CompactionWindowState(v = 1), point.windowState)
            val encoded = point.encodePayloadJsonElement().jsonObject
            assertTrue("window_state" in encoded)
            assertFalse("command_id" in encoded)
            assertEquals(point, CommitType.CompactionPoint.decodePayloadJson(point.encodePayloadJson()))
            assertEquals(expectedCut, point.cut)

            val cutJson = OpenAiJsonCodec.encodeToJsonElement(HistoryIndexEvent.serializer(), point.cut).jsonObject
            assertEquals(JsonPrimitive(expectedCutTag), cutJson["type"])
            assertFalse("encrypted_content" in cutJson)
            assertFalse("window_state" in cutJson)
            assertFalse("retained_items" in cutJson)
            assertFalse("active" in cutJson)
            assertEquals(point.cut, OpenAiJsonCodec.decodeFromJsonElement(HistoryIndexEvent.serializer(), cutJson))
            assertFailsWith<SerializationException> {
                OpenAiJsonCodec.decodeFromString(HistoryIndexEvent.serializer(), source)
            }
        }

        val retired = listOf(
            """{"type":"CompactionPoint.Native","encrypted_content":"opaque","command_id":"c"}""",
            """{"type":"CompactionPoint.Summary","summary":"s","command_id":"c"}""",
            """{"type":"CompactionPoint.Handoff","through_commit_index":3,"through_part_index":1}""",
            """{"type":"CompactionPoint.Pruned","items":[]}""",
            """{"type":"CompactionPoint.Repaired","items":[]}""",
            """{"type":"CompactionPoint.Window","retained_items":[],"active":[]}""",
        )
        for (source in retired) {
            assertFailsWith<SerializationException> {
                CommitType.CompactionPoint.decodePayloadJson(source)
            }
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
