package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.utils.applypatch.parsePatch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

private val pendingEventJson = Json

val pendingToolEventSerializationTest by testSuite {
    test("round trips typed pending events without duplicate raw calls") {
        val patchText = """
            *** Begin Patch
            *** Delete File: obsolete.txt
            *** End Patch
        """.trimIndent()
        val events: List<PendingToolCall> = listOf(
            PendingPatch(
                callId = "call_apply_patch",
                itemId = ResponseItemId("item_apply_patch"),
                diff = patchText.parsePatch(),
            ),
            PendingReadMedia(
                callId = "call_read_media",
                itemId = ResponseItemId("item_read_media"),
                arguments = ReadMediaToolArguments(path = "diagram.png"),
            ),
        )

        events.forEach { event ->
            val encoded = pendingEventJson.encodeToString(event)
            val element = pendingEventJson.parseToJsonElement(encoded).jsonObject
            assertEquals(true, "type" in element)
            assertEquals(event, pendingEventJson.decodeFromString<PendingToolCall>(encoded))
        }
    }

    test("failed pending plan_update produces a typed stable tool commit") {
        val plan = PendingPlanUpdate(
            callId = "call_plan",
            arguments = UpdatePlanArgs("exp", listOf(PlanItemArg("s1", StepStatus.Pending))),
        )
        val failedPlan = assertIs<StablePlanUpdate>(plan.toFailedToolEvent("interrupted"))
        assertEquals(StablePlanUpdateResult.Failure("interrupted"), failedPlan.result)
    }

    test("failures in both terminal spawn stages replay as spawn_terminal without losing the started terminal ID") {
        val args = SpawnTerminalArguments(cmd = "echo ready", name = "Run fixture", timeout = 5)
        val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val itemId = ResponseItemId("item_spawn")
        val oldPending = PendingSpawnTerminal("spawn", itemId, args)
        val newPending = PendingSpawnTerminalAwait(
            "spawn", itemId, args, terminal, Instant.fromEpochSeconds(10), Instant.fromEpochSeconds(15),
        )
        val cases = listOf(
            oldPending to "interrupted",
            newPending to "interrupted\nTerminal ${terminal.value} may still be running in the background.",
        )

        for ((pending, expectedMessage) in cases) {
            assertEquals("spawn_terminal", pending.toolName)
            assertNull(pending.toolNamespace)
            val failed = assertIs<StableSpawnTerminal>(pending.toFailedToolEvent("interrupted"))
            assertEquals("spawn", failed.callId)
            assertEquals(itemId, failed.itemId)
            assertEquals(args, failed.arguments)
            assertEquals(StableSpawnTerminalResult.Failure(expectedMessage), failed.result)
        }
    }

    test("preserves specialized tool identity and rejects malformed spawn payloads") {
        val cases: List<Pair<PendingToolCall, Pair<String, String?>>> = listOf(
            PendingReadMedia(
                callId = "call_read_media",
                arguments = ReadMediaToolArguments("image.png"),
            ) to ("read_media" to null),
            PendingAwait(
                callId = "call_await",
                arguments = AwaitEventArguments(listOf(AwaitEventInput.TerminalExited(7)), name = "Wait for terminal exit"),
            ) to ("await_event" to null),
            PendingSpawnTerminal(
                callId = "call_spawn",
                arguments = SpawnTerminalArguments(cmd = "pwd", name = "Inspect working directory", timeout = 10),
            ) to ("spawn_terminal" to null),
            PendingPlanUpdate(
                callId = "call_update_plan",
                arguments = UpdatePlanArgs(
                    explanation = null,
                    plan = listOf(PlanItemArg("Review", StepStatus.InProgress)),
                ),
            ) to ("update_plan" to null),
        )

        cases.forEach { (event, identity) ->
            assertEquals(identity.first, event.toolName)
            assertEquals(identity.second, event.toolNamespace)
        }

        assertFailsWith<SerializationException> {
            pendingEventJson.decodeFromString<PendingToolCall>(
                """{"type":"spawn_terminal","call_id":"call_spawn","arguments":{"cmd":"pwd","name":"Inspect working directory"}}""",
            )
        }
        assertFailsWith<SerializationException> {
            pendingEventJson.decodeFromString<PendingToolCall>(
                """{"type":"command_execution","call_id":"call_legacy","action":{"type":"exec_command","arguments":{"cmd":"pwd","name":"Inspect working directory","yield_time_ms":1000}}}""",
            )
        }
    }
}
