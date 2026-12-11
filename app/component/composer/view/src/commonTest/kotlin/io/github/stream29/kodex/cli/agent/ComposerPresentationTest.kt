package io.github.stream29.kodex.cli.agent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.agent.contract.ComposerFailure
import io.github.stream29.kodex.app.agent.contract.ComposerOperation
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerQueueStatus
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPresentation
import io.github.stream29.kodex.app.agent.contract.ComposerState
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import kotlin.test.assertEquals
import kotlin.test.assertNull

val composerPresentationTest by testSuite {
    test("submit uses the acknowledged revision before its renderer echo") {
        val owner = ComposerOwnerId("fixture")
        val current = ComposerState(owner, text = "latest", cursorOffset = 6, revision = 7)
        assertEquals(7L, composerSubmissionRevision(owner, "latest", 6, current))
    }
    test("old widget buffers cannot submit a changed draft or another owner") {
        val owner = ComposerOwnerId("fixture")
        val current = ComposerState(owner, text = "latest", cursorOffset = 6, revision = 7)
        assertNull(composerSubmissionRevision(owner, "older", 5, current))
        assertNull(composerSubmissionRevision(owner, "latest", 0, current))
        assertNull(composerSubmissionRevision(ComposerOwnerId("replaced"), "latest", 6, current))
    }
    test("preview preserves Unicode and hard-line content before renderer truncation") {
        val pending = listOf(StableUserMessage(listOf(ContentItem.InputText("  你好\n世界  "))))
        assertEquals(listOf("Pending steer (1)", "  ↳ 你好 世界"), pendingSteerPreviewContent(pending, 4))
        assertEquals(emptyList(), pendingSteerPreviewContent(pending, 0))
        assertEquals(listOf("Pending steer (1)"), pendingSteerPreviewContent(pending, 1))
    }
    test("terminal exit preview includes the terminal ID, intent, and exit code on one line") {
        val id = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val exit = StableTerminalExitedEvent(
            terminalId = id, name = "build", command = "compile\n --offline",
            status = StableTerminalExitedEvent.Status.Exited, exitCode = 1,
        )
        assertEquals(
            listOf("Pending steer (1)", "  ↳ Terminal ${id.value} (build) exited with code 1: compile --offline"),
            pendingSteerPreviewContent(listOf(exit), 2),
        )
    }
    test("disconnected terminal preview shows that the exit code is unknown") {
        val id = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val exit = StableTerminalExitedEvent(
            terminalId = id, name = "build", command = "compile",
            status = StableTerminalExitedEvent.Status.Disconnected,
        )
        assertEquals(
            listOf("Pending steer (1)", "  ↳ Terminal ${id.value} (build) disconnected (exit code unknown): compile"),
            pendingSteerPreviewContent(listOf(exit), 2),
        )
    }
    test("legacy terminal exit preview uses the session ID") {
        val exit = StableTerminalExitedEvent(7, "build", "compile\n --offline", 1)
        assertEquals(
            listOf("Pending steer (1)", "  ↳ Terminal #7 (build) exited with code 1: compile --offline"),
            pendingSteerPreviewContent(listOf(exit), 2),
        )
    }
    test("preview reports omitted entries only when there is room") {
        val pending = (0..4).map { StableUserMessage(listOf(ContentItem.InputText("message $it"))) }
        assertEquals(
            listOf("Pending steer (5)", "  ↳ message 0", "  … 4 more"),
            pendingSteerPreviewContent(pending, 3),
        )
        assertEquals(listOf("Pending steer (5)", "  ↳ message 0"), pendingSteerPreviewContent(pending, 2))
    }
    test("status never manufactures a hint for a blank or idle draft") {
        val state = ComposerState(ComposerOwnerId("fixture"), running = true)
        assertNull(composerStatusLine(state))
        assertEquals("Submit to steer", composerStatusLine(state.copy(text = "继续", cursorOffset = 2)))
        assertNull(composerStatusLine(state.copy(running = false)))
    }
    test("admission, queue evidence and rejection are distinct even while submission is disabled") {
        val state = ComposerState(ComposerOwnerId("fixture"), submitEnabled = false)
        fun status(queue: ComposerQueueStatus) =
            composerStatusLine(state.copy(submission = ComposerSubmissionState.Accepted("command", queue)))

        assertEquals("Input accepted for processing", status(ComposerQueueStatus.Unobserved))
        assertEquals("Input queued", status(ComposerQueueStatus.Queued))
        assertEquals("Input no longer queued; result unknown", status(ComposerQueueStatus.OutcomeUnknown))
        assertEquals(
            "Input rejected",
            composerStatusLine(state.copy(submission = ComposerSubmissionState.Failed(
                ComposerFailure(ComposerOperation.Steer, "Input\nrejected"),
            ))),
        )
        assertEquals(
            "Input requested: Pick one (1)",
            composerStatusLine(state.copy(
                requestInput = ComposerRequestInputPresentation.Pending("Pick one", 1),
                submission = ComposerSubmissionState.Accepted("command", ComposerQueueStatus.OutcomeUnknown),
            )),
        )
    }
}
