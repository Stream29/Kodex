package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableJsonTool
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemHeader
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

val setCwdHistoryPresentationTest by testSuite {
    test("same path on different environments uses the recorded public label on each side") {
        val event = setCwdEvent(buildJsonObject {
            put("previous_cwd", "/repo")
            put("previous_environment_id", "private-old")
            put("previous_environment_name", "ThinkPad Ubuntu")
            put("cwd", "/repo")
            put("environment_id", "private-new")
            put("environment_name", "host-b")
        })

        val presentation = assertNotNull(event.setCwdHistoryPresentation())
        assertEquals("Changed working directory to host-b:/repo", presentation.summary)
        assertEquals("ThinkPad Ubuntu:/repo", presentation.from)
        assertEquals("host-b:/repo", presentation.to)
        assertEquals(ToolHistoryItemHeader.Summary(presentation.summary, "completed", 12.milliseconds),
            event.toHistoryHeader(12.milliseconds))
    }

    test("a same-environment change retains both labels and the full Windows path") {
        val path = "C:\\Some Project\\" + "nested\\".repeat(50) + "repo"
        val event = setCwdEvent(buildJsonObject {
            put("previous_cwd", "C:\\")
            put("previous_environment_name", "win11")
            put("cwd", path)
            put("environment_name", "win11")
        })

        val presentation = assertNotNull(event.setCwdHistoryPresentation())
        assertEquals("win11:C:\\", presentation.from)
        assertEquals("win11:$path", presentation.to)
        assertEquals("Changed working directory to win11:$path", presentation.summary)
    }

    test("legacy and invalid names show only recorded paths without copying the other side's label") {
        val event = setCwdEvent(buildJsonObject {
            put("previous_cwd", "/old")
            put("previous_environment_id", "private-old")
            put("cwd", "/new")
            put("environment_id", "private-new")
        }, arguments = buildJsonObject {
            put("path", "~/unresolved")
            put("environment_id", "private-input")
            put("environment_name", "unverified input")
        })
        val expected = SetCwdHistoryPresentation("Changed working directory to /new", "/old", "/new")
        assertEquals(expected, event.setCwdHistoryPresentation())

        val partial = event.copy(result = buildJsonObject {
            put("previous_cwd", "/old")
            put("previous_environment_name", "   ")
            put("cwd", "/new")
            put("environment_name", 42)
        })
        assertEquals(expected, partial.setCwdHistoryPresentation())
        val onlyNewLabel = partial.copy(result = buildJsonObject {
            put("previous_cwd", "/old")
            put("cwd", "/new")
            put("environment_name", "host-b")
        })
        assertEquals(SetCwdHistoryPresentation("Changed working directory to host-b:/new", "/old", "host-b:/new"),
            onlyNewLabel.setCwdHistoryPresentation())
    }

    test("missing or non-string cwd fields are not replaced with invocation arguments or raw JSON") {
        val args = buildJsonObject {
            put("path", "~/not-the-committed-path")
            put("environment_id", "private-input")
        }
        val malformedFields = buildJsonObject {
            put("previous_cwd", JsonNull)
            put("cwd", buildJsonObject { put("environment_id", "private-nested") })
            put("environment_name", "host-b")
        }
        for (result in listOf(JsonNull, malformedFields)) {
            assertEquals(SetCwdHistoryPresentation("Changed working directory"),
                setCwdEvent(result, args).setCwdHistoryPresentation())
        }
    }

    test("failure title and reason replace the normal transition and raw payload") {
        val event = setCwdEvent(buildJsonObject {
            put("error", "Only a root Agent can change its Session environment.")
            put("cwd", "/not-committed")
        }, success = false)
        val expected = SetCwdHistoryPresentation(
            summary = "Failed to change working directory: Only a root Agent can change its Session environment.",
            failureReason = "Only a root Agent can change its Session environment.",
        )
        assertEquals(expected, event.setCwdHistoryPresentation())
        assertEquals(ToolHistoryItemHeader.Summary(expected.summary, "failed", 12.milliseconds),
            event.toHistoryHeader(12.milliseconds))
        assertEquals(SetCwdHistoryPresentation("Failed to change working directory"),
            event.copy(result = JsonNull).setCwdHistoryPresentation())
    }

    test("legacy errors preserve the actionable reason without quoting private IDs") {
        for ((raw, safe) in listOf(
            "Environment 'implicit-private' is offline." to "Environment is offline.",
            "Environment 'implicit-private' has been revoked." to "Environment has been revoked.",
            "Environment 'implicit-private' disconnected or reconnected during validation. Retry set_cwd." to
                "Environment disconnected or reconnected during validation. Retry set_cwd.",
            "Cannot use '/user\\'s project' on 'implicit-private': the path does not exist or is not a directory." to
                "Cannot use the requested directory: the path does not exist or is not a directory.",
            "Workspace change rejected on explicit-private." to "Workspace change rejected on [environment].",
        )) {
            val event = setCwdEvent(
                result = buildJsonObject { put("error", raw) },
                arguments = buildJsonObject { put("environment_id", " explicit-private ") },
                success = false,
            )
            assertEquals(safe, event.setCwdHistoryPresentation()?.failureReason)
        }
    }

    test("external tools with the same unqualified name keep their generic presentation") {
        val event = setCwdEvent(buildJsonObject { put("cwd", "/repo") }).copy(namespace = "fs")
        assertNull(event.setCwdHistoryPresentation())
        assertEquals(ToolHistoryItemHeader.Summary("fs.set_cwd", "completed", 12.milliseconds),
            event.toHistoryHeader(12.milliseconds))
    }

    test("structured SetCwdRecord projects environment names by recorded ID and omits IDs when missing") {
        val structured = setCwdEvent(
            arguments = buildJsonObject {
                put("target", buildJsonObject {
                    put("environment_id", "private-new")
                    put("path", "/new")
                })
            },
            result = buildJsonObject {
                put("previous_workspace", buildJsonObject {
                    put("environment_id", "private-old")
                    put("path", "/old")
                })
                put("workspace", buildJsonObject {
                    put("environment_id", "private-new")
                    put("path", "/new")
                })
            },
        )
        val initialNames = mapOf("private-old" to "ThinkPad", "private-new" to "macbook")
        assertEquals(
            SetCwdHistoryPresentation("Changed working directory to macbook:/new", "ThinkPad:/old", "macbook:/new"),
            structured.setCwdHistoryPresentation(initialNames),
        )
        // Renaming in the catalog updates projection without rewriting the stored binding/record.
        val renamedNames = mapOf("private-old" to "ThinkPad", "private-new" to "macbook-pro")
        assertEquals(
            SetCwdHistoryPresentation("Changed working directory to macbook-pro:/new", "ThinkPad:/old", "macbook-pro:/new"),
            structured.setCwdHistoryPresentation(renamedNames),
        )
        // Missing catalog names show bare paths and never leak internal IDs.
        val missingPresentation = assertNotNull(structured.setCwdHistoryPresentation(emptyMap()))
        assertEquals(SetCwdHistoryPresentation("Changed working directory to /new", "/old", "/new"), missingPresentation)
        assertNull(missingPresentation.failureReason)
        assertEquals(ToolHistoryItemHeader.Summary("Changed working directory to macbook:/new", "completed", 5.milliseconds),
            structured.toHistoryHeader(5.milliseconds, initialNames))

        val failed = setCwdEvent(
            result = buildJsonObject { put("error_code", "UnknownEnvironment") },
            success = false,
        )
        val failedPresentation = assertNotNull(failed.setCwdHistoryPresentation(initialNames))
        assertEquals("No environment is registered with that exact name.", failedPresentation.failureReason)
    }
}

private fun setCwdEvent(
    result: JsonElement,
    arguments: JsonElement = JsonObject(emptyMap()),
    success: Boolean = true,
): StableJsonTool = StableJsonTool(
    callId = "cwd-fixture",
    name = "set_cwd",
    arguments = arguments,
    result = result,
    success = success,
)
