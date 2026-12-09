package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwdResult
import io.github.stream29.kodex.app.history.contract.item.ToolHistoryItemHeader
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

val setCwdHistoryPresentationTest by testSuite {
    test("same path on different environments uses the registered public label on each side") {
        val event = StableSetCwd(
            callId = "cwd-1",
            result = StableSetCwdResult.Success(
                previous = SetCwdWorkspace("private-old", "/repo"),
                updated = SetCwdWorkspace("private-new", "/repo"),
            ),
        )
        val names = mapOf("private-old" to "ThinkPad Ubuntu", "private-new" to "host-b")

        val presentation = event.setCwdHistoryPresentation(names)
        assertEquals("Changed working directory to host-b:/repo", presentation.summary)
        assertEquals("ThinkPad Ubuntu:/repo", presentation.from)
        assertEquals("host-b:/repo", presentation.to)
        assertEquals(
            ToolHistoryItemHeader.Summary(presentation.summary, "completed", 12.milliseconds),
            event.toHistoryHeader(12.milliseconds, names),
        )
    }

    test("same-environment change retains both labels and full Windows path") {
        val path = "C:\\Some Project\\" + "nested\\".repeat(50) + "repo"
        val event = StableSetCwd(
            callId = "cwd-2",
            result = StableSetCwdResult.Success(
                previous = SetCwdWorkspace("win-id", "C:\\"),
                updated = SetCwdWorkspace("win-id", path),
            ),
        )
        val names = mapOf("win-id" to "win11")

        val presentation = event.setCwdHistoryPresentation(names)
        assertEquals("win11:C:\\", presentation.from)
        assertEquals("win11:$path", presentation.to)
        assertEquals("Changed working directory to win11:$path", presentation.summary)
    }

    test("missing environment names show bare paths without leaking internal IDs") {
        val event = StableSetCwd(
            callId = "cwd-3",
            result = StableSetCwdResult.Success(
                previous = SetCwdWorkspace("private-old", "/old"),
                updated = SetCwdWorkspace("private-new", "/new"),
            ),
        )
        assertEquals(
            SetCwdHistoryPresentation("Changed working directory to /new", "/old", "/new"),
            event.setCwdHistoryPresentation(emptyMap()),
        )
        assertEquals(
            SetCwdHistoryPresentation("Changed working directory to host-b:/new", "/old", "host-b:/new"),
            event.setCwdHistoryPresentation(mapOf("private-new" to "host-b")),
        )
    }

    test("missing workspaces fall back to generic changed summary") {
        val event = StableSetCwd(
            callId = "cwd-4",
            result = StableSetCwdResult.Success(previous = null, updated = null),
        )
        assertEquals(SetCwdHistoryPresentation("Changed working directory"), event.setCwdHistoryPresentation())
    }

    test("structured and fallback failures format reason cleanly without quoting private IDs") {
        val structured = StableSetCwd(
            callId = "cwd-5",
            result = StableSetCwdResult.Failure(failure = SetCwdFailure.UnknownEnvironment),
        )
        val structuredPresentation = structured.setCwdHistoryPresentation()
        assertEquals("No environment is registered with that exact name.", structuredPresentation.failureReason)
        assertEquals(
            ToolHistoryItemHeader.Summary(structuredPresentation.summary, "failed", 12.milliseconds),
            structured.toHistoryHeader(12.milliseconds),
        )

        val emptyFailure = StableSetCwd(
            callId = "cwd-6",
            result = StableSetCwdResult.Failure(),
        )
        assertEquals(SetCwdHistoryPresentation("Failed to change working directory"), emptyFailure.setCwdHistoryPresentation())

        for ((raw, safe) in listOf(
            "Environment 'implicit-private' is offline." to "Environment is offline.",
            "Environment 'implicit-private' has been revoked." to "Environment has been revoked.",
            "Environment 'implicit-private' disconnected or reconnected during validation. Retry set_cwd." to
                "Environment disconnected or reconnected during validation. Retry set_cwd.",
            "Cannot use '/user\\'s project' on 'implicit-private': the path does not exist or is not a directory." to
                "Cannot use the requested directory: the path does not exist or is not a directory.",
            "Workspace change rejected on explicit-private." to "Workspace change rejected on [environment].",
        )) {
            val event = StableSetCwd(
                callId = "cwd-legacy",
                target = SetCwdWorkspace("explicit-private", "/tmp"),
                result = StableSetCwdResult.Failure(message = raw),
                legacy = true,
            )
            assertEquals(safe, event.setCwdHistoryPresentation().failureReason)
        }
    }

    test("renaming an environment updates projection without rewriting stored commit") {
        val event = StableSetCwd(
            callId = "cwd-rename",
            result = StableSetCwdResult.Success(
                previous = SetCwdWorkspace("private-old", "/old"),
                updated = SetCwdWorkspace("private-new", "/new"),
            ),
        )
        val initialNames = mapOf("private-old" to "ThinkPad", "private-new" to "macbook")
        assertEquals(
            SetCwdHistoryPresentation("Changed working directory to macbook:/new", "ThinkPad:/old", "macbook:/new"),
            event.setCwdHistoryPresentation(initialNames),
        )
        val renamedNames = mapOf("private-old" to "ThinkPad", "private-new" to "macbook-pro")
        assertEquals(
            SetCwdHistoryPresentation("Changed working directory to macbook-pro:/new", "ThinkPad:/old", "macbook-pro:/new"),
            event.setCwdHistoryPresentation(renamedNames),
        )
        assertNull(event.setCwdHistoryPresentation(emptyMap()).failureReason)
    }
}
