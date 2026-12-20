package io.github.stream29.kodex.agentstorage.postgres.migration

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import kotlinx.serialization.json.*
import java.time.OffsetDateTime
import kotlin.test.*

internal data class Sample(val type: String, val expected: String, val json: String)

private const val cwd = """{"environmentId":"env","path":"/"}"""
private const val waitArgs = """{"message":"wait","event_ids":["agent:2:completed"]}"""
private const val failed = """{"type":"failure","message":"failed"}"""
private const val question = """"questions":{"questions":[]},"created_at":"2026-12-19T00:00:00Z""""
private const val acp = """"type":"acp","clientConfigId":"client","cwd":$cwd,"externalSessionId":"external""""
private const val settings = """"cwd":$cwd,"runner":{"type":"acp","providerConfig":{"clientConfigId":"client"}}"""
private const val plan = """{"plan":[{"step":"migrate","status":"pending"}]}"""

// Shared by the pure mapping assertions and the populated PostgreSQL rehearsal.
internal val samples = listOf(
    Sample("user_message", "IndexEvent.Steer.UserMessage",
        """{"type":"user_message","content":[{"type":"input_text","text":"a\u0000b\\u0000"}]}"""),
    Sample("agent_message", "IndexEvent.Steer.AgentMessage", """{"author":"a","recipient":"b","content":[]}"""),
    Sample("developer_message", "IndexEvent.NoSteer.LegacyDeveloperMessage", """{"content":[]}"""),
    Sample("event_ask_user", "IndexEvent.Steer.AskUserAnswered", """{"ask_id":2,"arguments":{"questions":[]},"response":{"answers":{}}}"""),
    Sample("event_schedule", "IndexEvent.Steer.Schedule", """{"schedule_id":9,"description":"nightly"}"""),
    Sample("event_terminal_exited", "Work.Event.TerminalExited", """{"session_id":37,"name":"task","command":"pwd","exit_code":0}"""),
    Sample("event_subagent_created", "IndexEvent.NoSteer.SubagentCreated", """{"child_agent_id":2}"""),
    Sample("event_subagent_ask", "IndexEvent.Steer.SubagentAsk", """{"child_agent_id":2,"ask_id":1,"expected_epoch":1}"""),
    Sample("event_subagent_completed", "IndexEvent.Steer.SubagentCompleted", """{"child_agent_id":2,"outcome":"success"}"""),
    Sample("assistant_message_commentary", "AssistantMessage.Commentary", """{"type":"assistant_message","phase":"commentary","content":[]}"""),
    Sample("assistant_message_final", "AssistantMessage.Final", """{"type":"assistant_message","content":[{"type":"output_text","text":"done"}]}"""),
    Sample("acp_plan_update", "IndexEvent.NoSteer.PlanUpdate", """{"arguments":$plan}"""),
    Sample("message_commit", "IndexEvent.NoSteer.ProgressNote", """{"message":"progress","todo":[]}"""),
    Sample("tool_spawn_terminal", "Work.CompletedTool.SpawnTerminal",
        """{"call_id":"t","arguments":{"cmd":"pwd","name":"show directory","timeout":1},"result":$failed}"""),
    Sample("tool_await_event", "Work.CompletedTool.AwaitEvent", """{"call_id":"w","arguments":$waitArgs,"result":$failed}"""),
    Sample("tool_patch", "Work.CompletedTool.Patch",
        """{"call_id":"p","diff":{"patch":"patch","hunks":[]},"result":{"type":"failure","reason":"conflict"}}"""),
    Sample("tool_read_media", "Work.CompletedTool.ReadMedia", """{"call_id":"m","arguments":{"path":"a.png"},"result":$failed}"""),
    Sample("acp_tool_call", "Work.CompletedTool.AcpToolCall", """{"tool_call_id":"a","title":"tool"}"""),
    Sample("tool_invalid_call", "Work.CompletedTool.InvalidToolCall",
        """{"call_id":"b","invocation":{"type":"function","name":"bad","arguments":"{}"},"message":"bad call"}"""),
    Sample("tool_server_search", "Work.CompletedTool.ServerToolSearch", """{"call":{"arguments":{}},"output":{"status":"completed","tools":[]}}"""),
    Sample("tool_hosted_web_search", "Work.CompletedTool.WebSearch", """{"item":{}}"""),
    Sample("tool_hosted_image_generation", "Work.CompletedTool.ImageGeneration", """{"item":{"status":"completed","result":"image"}}"""),
    Sample("plan_update", "Work.CompletedTool.LegacyPlanUpdate", """{"call_id":"plan","arguments":$plan}"""),
    Sample("fallback_json_tool", "Work.CompletedTool.FallbackJsonTool", """{"call_id":"f","name":"legacy","arguments":{},"result":true}"""),
    Sample("compaction_replay", "CompactionPoint.Native",
        """{"type":"context_compaction","encrypted_content":"cipher","retained_items":[{"type":"acp_plan_update","arguments":$plan}]}"""),
    Sample("summary_compaction", "CompactionPoint.Summary",
        """{"summary":"old","retained_items":[{"type":"message_commit","message":"progress","todo":[]}]}"""),
    Sample("switch_boundary", "CompactionPoint.Handoff",
        """{"type":"summary_compaction","summary":"old hint","handoff":{"readHistory":true,"through":{"index":25,"ordinal":0}}}"""),
    Sample("switch_handoff", "Log.Other.SwitchEvidence",
        """{"mode":"Clip","retriesRemaining":0,"accepted":true,"through":{"index":26,"ordinal":0},"clipped":[{"index":23,"ordinal":0}]}"""),
    Sample("continuation", "Continuation.Acp", """{"cursor":{$acp,"lastDispatchedCommitIndex":7},"revertClock":3}"""),
    Sample("reasoning", "Work.Reasoning", """{"item":{"encrypted_content":"reasoning"}}"""),
    Sample("continuation_invalid", "Continuation.Invalid", """{"reason":"switch"}"""),
    Sample("settings_snapshot", "Snapshot.LlmSettings", """{$settings,"plan":$plan}"""),
    Sample("unstable_snapshot", "Snapshot.PendingTools", """[{"type":"await_event","call_id":"wait","arguments":$waitArgs,"await_id":42}]"""),
    Sample("ask_user_snapshot", "Snapshot.AskUser",
        """[{"ask_id":1,$question},{"ask_id":2,$question,"answer":{"answered_at":"2026-12-19T01:00:00Z","response":{"answers":{}}}},
           {"ask_id":3,$question,"cancelled":{"reason":"reverted","cancelled_at":"2026-12-19T02:00:00Z"}}]"""),
    Sample("llm_request_meta_initialization", "Log.Other.MigrationMarker", """{"total_tokens":0}"""),
    Sample("llm_request_meta_compaction", "Log.ProviderRequest.Usage", """{"total_tokens":133}"""),
    Sample("llm_request_meta_usage", "Log.ProviderRequest.Usage", """{"total_tokens":21}"""),
    Sample("llm_request_meta_response", "Log.ProviderRequest.Response", """{"total_tokens":32,"elapsed_ns":55,"output_tokens":11}"""),
    Sample("retry", "Log.Other.Retry", """{"attempt":1,"message":"retry"}"""),
    Sample("responses_observation", "Log.Other.ResponsesObservation", """{"diagnostics":{}}"""),
    Sample("gemini_model_steps", "Log.Other.GeminiModelSteps", """{"scope":"s","steps":[{"signature":"private"}],"callIds":[],"readableMessageCount":0}"""),
    Sample("error", "Completed.Failure", """{"model_visible":true,"message":"stop","abort_reason":"cancelled"}"""),
    Sample("resume", "Resume", """{"command_id":"old","reason":"user_requested"}"""),
    Sample("agent_completed", "Completed.Success", """{"outcome":"success"}"""),
)

private fun history() = V17History(3) { index, ordinal -> HistoryPosition(index, ordinal) }
private fun old(type: String, json: String = samples.single { it.type == type }.json, id: Long = 1) =
    OldRow(id, type, Json.parseToJsonElement(json), 0, OffsetDateTime.MIN, activeSwitch = true)

internal val v17HistoryTest by testSuite {
    test("44 v17 columns map to decodable v18 leaves and preserve decision IDs") {
        assertEquals(44, samples.map { it.type }.toSet().size)
        val history = history()
        for ((i, sample) in samples.withIndex()) {
            val parts = history.convert(i + 1L, listOf(old(sample.type, sample.json, i + 1L)))
            val kept = parts.single { it.keepId }
            assertEquals(i + 1L, kept.row.id)
            val json = Json.parseToJsonElement(kept.commit.encodePayloadJson()).jsonObject
            assertEquals(sample.expected, json.getValue("type").jsonPrimitive.content, sample.type)
            parts.forEach { it.commit.commitType.decodePayloadJson(it.commit.encodePayloadJson()) }
            when (sample.type) {
                "user_message" -> assertEquals("a\uFFFDb\\u0000", json.getValue("content").jsonArray.first().jsonObject.getValue("text").jsonPrimitive.content)
                "switch_handoff" -> assertEquals(CompactionPoint.Handoff(27, 0), parts.last().commit)
                "continuation" -> assertEquals(8L, assertIs<Continuation.Acp>(kept.commit).lastDispatchedCommitIndex)
                "reasoning" -> assertEquals(8L, assertIs<Continuation.Invalid>(parts.last().commit).historyUpperBound)
                "unstable_snapshot" -> assertFalse("await_id" in json.toString())
                "ask_user_snapshot" -> assertEquals(listOf(true, false), assertIs<Snapshot.AskUser>(kept.commit).entries.map { it.isPending })
                "summary_compaction" -> assertIs<IndexEvent.NoSteer.ProgressNote>(assertIs<CompactionPoint.Summary>(kept.commit).retainedItems.single())
                "resume" -> assertEquals(Resume(ResumeReason.UserRequest), kept.commit)
                "error" -> {
                    assertIs<IndexEvent.Steer.TurnAborted>(parts[0].commit)
                    assertEquals(kept, parts[1])
                    assertEquals(Snapshot.PendingTools(emptyList()), parts[2].commit)
                }
            }
        }
        assertFailsWith<IllegalStateException> { history.convert(45, listOf(old("unsupported", "{}"))) }
    }

    test("group semantics: explicit clears, silent seals, failure siblings and no synthetic usage") {
        val h = history()
        h.convert(1, listOf(old("unstable_snapshot")))
        val silent = h.convert(2, listOf(old("assistant_message_final", """{"content":[]}""")))
        assertEquals(listOf(Completed.Success, Snapshot.PendingTools(emptyList())), silent.map { it.commit })
        assertTrue(silent.first().keepId)
        val alert = old("assistant_message_final", """{"content":[],"alert_kind":"notice"}""")
        assertIs<AssistantMessage.Final>(h.convert(3, listOf(alert)).single().commit)
        val failed = h.convert(4, listOf(old("agent_completed", """{"outcome":"failure","reason":"oops"}""")))
        assertEquals(listOf(IndexEvent.NoSteer.FailureNotice("oops"), Completed.Failure("oops")), failed.map { it.commit })
        assertTrue(failed.last().keepId)
        val compact = old("llm_request_meta_compaction", """{"total_tokens":0}""")
        val receipt = old("message_commit", """{"message":"ok","compaction":{"command_id":"cmd","status":"committed"}}""")
        val result = h.convert(5, listOf(receipt, compact, old("summary_compaction")))
        assertEquals("cmd", assertIs<CompactionPoint.Summary>(result.single().commit).commandId)
        val rejected = old("message_commit", """{"message":"no","compaction":{"command_id":"cmd","status":"rejected"}}""")
        assertIs<IndexEvent.NoSteer.CompactionRejected>(h.convert(6, listOf(rejected)).single().commit)
        assertIs<ArchivedLog.LegacyToolArchive>(h.convert(7, listOf(old("fallback_json_tool", """{"name":"lost"}"""))).single().commit)
        val legacyAgentMsg = assertIs<StableAgentMessage>(
            h.convert(8, listOf(old("agent_message", """{"type":"agent_message","content":[{"type":"input_text","text":"legacy notice"}]}"""))).single().commit,
        )
        assertEquals("agent", legacyAgentMsg.author)
        assertEquals("parent", legacyAgentMsg.recipient)
    }

    test("only changed settings plans emit a note; failed or stale cursor is explicitly invalid") {
        val h = history()
        val initial = old("settings_snapshot")
        val changed = old("settings_snapshot", """{$settings,"plan":{"plan":[]}}""")
        assertIs<IndexEvent.NoSteer.PlanUpdate>(h.convert(1, listOf(initial)).last().commit)
        assertIs<KodexAgentSettings>(h.convert(2, listOf(initial)).single().commit)
        assertIs<IndexEvent.NoSteer.PlanUpdate>(h.convert(3, listOf(changed)).last().commit)
        val missing = old("continuation", """{"cursor":{$acp},"revertClock":3}""")
        assertIs<Continuation.Invalid>(h.convert(4, listOf(missing)).single().commit)
        val stale = old("continuation", """{"cursor":{$acp,"lastDispatchedCommitIndex":1},"revertClock":2}""")
        assertIs<Continuation.Invalid>(h.convert(5, listOf(stale)).single().commit)
        val pair = h.convert(6, listOf(old("continuation"), old("assistant_message_commentary")))
        assertIs<Continuation.Invalid>(pair.last().commit)
        assertEquals(1, h.convert(7, listOf(old("assistant_message_commentary"))).size)
    }
}
