package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.app.agent.contract.*
import io.github.stream29.kodex.cli.agent.MosaicUserInputFocus
import io.github.stream29.kodex.cli.agent.UserInputFocusTarget
import io.github.stream29.kodex.cli.components.TuiPopupHostInteractionState
import io.github.stream29.kodex.tool.requestuserinput.*
import kotlin.test.*

private class Interaction : TuiPopupHostInteractionState {
    override var interactionGeneration = 0L
    override var activeInteractiveOverlays = 0
}

val mosaicAskFocusTest by testSuite {
    val pending = RequestUserInputState.Pending(
        AskId(1), RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "", "?"))),
        mapOf("q" to RequestUserInputDraftAnswer.FreeForm("yes")),
    )
    test("frozen return survives disabled button but not later input, replacement or overlays") {
        val host = Interaction()
        var live: RequestUserInputState = pending
        val ask = MosaicAskFocus(host) { live }
        ask.focusChanged(true)
        host.interactionGeneration++
        ask.submit { live = pending.copy(submission = RequestUserInputSubmissionState.Submitting) }
        ask.focusChanged(false)
        live = pending.copy(submission = RequestUserInputSubmissionState.Accepted)
        assertFalse(ask.depart())
        live = RequestUserInputState.Idle
        assertTrue(ask.depart())
        assertTrue(ask.canReturn())
        live = pending.copy(instanceId = 2)
        assertFalse(ask.canReturn())
        live = RequestUserInputState.Idle
        host.activeInteractiveOverlays++
        assertFalse(ask.canReturn())
        host.activeInteractiveOverlays--
        host.interactionGeneration++
        assertFalse(ask.canReturn())
    }
    test("editing follows subtree ownership and failure forfeits frozen eligibility") {
        val host = Interaction()
        var live: RequestUserInputState = pending
        val ask = MosaicAskFocus(host) { live }
        ask.focusChanged(true)
        host.interactionGeneration++
        live = RequestUserInputState.Idle
        ask.focusChanged(false)
        assertTrue(ask.depart() && ask.canReturn())
        live = pending
        val failed = MosaicAskFocus(host) { live }
        failed.focusChanged(true)
        failed.submit { live = pending.copy(submission = RequestUserInputSubmissionState.Submitting) }
        failed.focusChanged(false)
        live = pending.copy(submission = RequestUserInputSubmissionState.Failed("retry"))
        failed.update(true)
        live = RequestUserInputState.Idle
        assertFalse(failed.depart())
    }
    test("pending option requests use post-edit revisions and expire on interaction") {
        val host = Interaction()
        var revision = 1L
        val focus = MosaicUserInputFocus(0, null, host) { revision }
        val target = UserInputFocusTarget.Option(0)
        focus.request(target)
        val first = assertNotNull(focus.pending)
        focus.request(target)
        assertFalse(focus.retry(first))
        val second = assertNotNull(focus.pending)
        assertTrue(focus.retry(second))
        revision++
        assertFalse(focus.retry(second))
        focus.request(target)
        val last = assertNotNull(focus.pending)
        assertEquals(2L, last.revision)
        host.interactionGeneration++
        assertFalse(focus.retry(last))
    }
}
