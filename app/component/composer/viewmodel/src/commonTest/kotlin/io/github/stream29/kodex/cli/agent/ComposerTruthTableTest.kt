package io.github.stream29.kodex.cli.agent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerSubmissionState
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val composerTruthTableTest by testSuite {
    test("draft-only Composer remains editable but never admits an Agent submission") {
        runTest {
            val draft = createComposerDraft(ComposerOwnerId("new-session"), backgroundScope)
            val revision = draft.update(" \t ")
            assertFalse(draft.state.value.submitEnabled)
            draft.submit(revision)
            assertEquals(" \t ", draft.state.value.text)
            assertEquals(ComposerSubmissionState.Editing, draft.state.value.submission)
            assertEquals(revision, draft.state.value.revision)
            assertTrue(draft.clear(revision))
            assertFalse(draft.clear(revision))
            draft.close()
            assertEquals(ComposerLifecycle.Closed, draft.state.value.lifecycle)
        }
    }

    test("owner identity must not be blank") {
        assertFailsWith<IllegalArgumentException> { ComposerOwnerId(" ") }
    }
}
