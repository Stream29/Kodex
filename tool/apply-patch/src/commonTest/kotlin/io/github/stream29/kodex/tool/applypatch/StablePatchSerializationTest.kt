package io.github.stream29.kodex.tool.applypatch

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.PatchAffectedPaths
import io.github.stream29.kodex.utils.applypatch.PatchApplyResult
import io.github.stream29.kodex.utils.applypatch.parsePatch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals

private val json = Json

val stablePatchToolEventSerializationTest by testSuite {
    test("round trips successful patch tool event") {
        val patchText = """
            *** Begin Patch
            *** Update File: old.txt
            *** Move to: new.txt
            @@ heading
            -old
            +new
            *** End Patch
        """.trimIndent()
        val event = StablePatch(
            callId = "call_apply_patch",
            itemId = ResponseItemId("item_apply_patch"),
            diff = patchText.parsePatch(),
            result = StablePatchToolExecutionResult.Success(
                applyResult = PatchApplyResult(
                    affectedPaths = PatchAffectedPaths(
                        added = emptyList(),
                        modified = listOf("new.txt"),
                        deleted = emptyList(),
                    ),
                ),
            ),
        )

        assertEquals(CommitType.WorkCompletedTool, event.commitType)
        assertEquals(event, event.commitType.decodePayloadJson(event.encodePayloadJson()))
        val encoded = json.encodeToString(event)
        val element = json.parseToJsonElement(encoded).jsonObject

        assertEquals(
            setOf("call_id", "item_id", "diff", "result"),
            element.keys,
        )
        val firstHunkType = element["diff"]
            ?.jsonObject
            ?.get("hunks")
            ?.jsonArray
            ?.first()
            ?.jsonObject
            ?.get("type")
        assertEquals(JsonPrimitive("update_file"), firstHunkType)
        assertEquals(JsonPrimitive("success"), element["result"]?.jsonObject?.get("type"))
        assertEquals(
            setOf("affected_paths"),
            element["result"]
                ?.jsonObject
                ?.get("apply_result")
                ?.jsonObject
                ?.keys,
        )
        assertEquals(event, json.decodeFromString<StablePatch>(encoded))
        assertEquals(
            listOf(
                ResponseItem.CustomToolCall(
                    id = event.itemId,
                    callId = event.callId,
                    name = "apply_patch",
                    input = event.diff.patch,
                ),
                ResponseItem.CustomToolCallOutput(
                    callId = event.callId,
                    output = FunctionCallOutputPayload(
                        body = FunctionCallOutputBody.Text("Success. Patch applied."),
                        success = true,
                    ),
                ),
            ),
            event.toResponseHistoryItems(),
        )
    }

    test("ignores legacy full-content delta while decoding") {
        val event = successfulPatchEvent()
        val encoded = json.encodeToJsonElement(StablePatch.serializer(), event).jsonObject
        val result = encoded.getValue("result").jsonObject
        val applyResult = result.getValue("apply_result").jsonObject
        val legacyDelta = json.parseToJsonElement(
            """
            {
              "changes": [
                {
                  "path": "large.txt",
                  "change": {
                    "type": "update",
                    "move_path": null,
                    "old_content": "legacy old content",
                    "overwritten_move_content": null,
                    "new_content": "legacy new content"
                  }
                }
              ],
              "exact": true
            }
            """.trimIndent(),
        )
        val legacy = JsonObject(
            encoded + (
                "result" to JsonObject(
                    result + (
                        "apply_result" to JsonObject(
                            applyResult + ("delta" to legacyDelta),
                        )
                    ),
                )
            ),
        )

        assertEquals(
            event,
            OpenAiJsonCodec.decodeFromJsonElement(StablePatch.serializer(), legacy),
        )
    }

    test("round trips failed patch tool event") {
        val patchText = """
                *** Begin Patch
                *** Delete File: missing.txt
                *** End Patch
                """.trimIndent()
        val event = StablePatch(
            callId = "call_apply_patch",
            diff = patchText.parsePatch(),
            result = StablePatchToolExecutionResult.Failure("File does not exist: missing.txt"),
        )

        assertEquals(CommitType.WorkCompletedTool, event.commitType)
        assertEquals(event, event.commitType.decodePayloadJson(event.encodePayloadJson()))
        val encoded = json.encodeToString(event)
        val element = json.parseToJsonElement(encoded).jsonObject

        assertEquals(JsonPrimitive("failure"), element["result"]?.jsonObject?.get("type"))
        assertEquals(event, json.decodeFromString<StablePatch>(encoded))
        assertEquals(
            ResponseItem.CustomToolCallOutput(
                callId = event.callId,
                output = FunctionCallOutputPayload(
                    body = FunctionCallOutputBody.Text("File does not exist: missing.txt"),
                    success = false,
                ),
            ),
            event.toResponseHistoryItems().last(),
        )
    }
}

private fun successfulPatchEvent(
    patch: Patch = updatePatch(),
    applyResult: PatchApplyResult = PatchApplyResult(
        PatchAffectedPaths(
            added = emptyList(),
            modified = listOf("large.txt"),
            deleted = emptyList(),
        ),
    ),
): StablePatch =
    StablePatch(
        callId = "call_apply_patch",
        diff = patch,
        result = StablePatchToolExecutionResult.Success(applyResult),
    )

private fun updatePatch(): Patch =
    """
        *** Begin Patch
        *** Update File: large.txt
        @@
        -old
        +new
        *** End Patch
    """.trimIndent().parsePatch()
