@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.cli.history.HistoryEventContent
import io.github.stream29.kodex.cli.history.HistoryItemContent
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

val historyMessageTodoTest by testSuite {
    val steps = listOf(PlanItemArg("Review", StepStatus.Completed), PlanItemArg("Ship", StepStatus.InProgress))
    test("leaf, open and expanded notes place steps below the heading and before actions") {
        val expanded = Note.Expanded(listOf(ReasoningHistoryItemViewModel(2, Duration.ZERO, "Action")))
        for (state in listOf(Note.Leaf, Note.Open(committedWorkCount = 1), expanded)) {
            val text = noteScene { TodoNote(state, steps) }
            val heading = text.getValue("Progress")
            assertEquals(24f, heading.left)
            assertTrue(heading.bottom <= text.getValue("Review").top)
            assertTrue(text.getValue("Review").bottom <= text.getValue("Ship").top)
            if (state == expanded) {
                val action = text.entries.single { "Action" in it.key }.value
                assertTrue(text.getValue("Ship").bottom <= action.top)
            }
            assertFalse(text.keys.any { "Update Plan" in it || "1/2" in it })
        }
    }
    test("hidden actions keep compact progress during loading and failure, including a live-only tail") {
        val states = listOf(
            Note.Collapsed, Note.Open(expanded = false, committedWorkCount = 1),
            Note.Expanding(Job().apply { complete() }), Note.Failed(HistoryReadFailure(IllegalStateException("offline"))),
        )
        for (state in states) {
            val text = noteScene { TodoNote(state, steps) }
            assertTrue(text.keys.any { it.startsWith("1/2 1 action") }, text.keys.toString())
            assertFalse("Review" in text || "Ship" in text)
        }
        val live = noteScene { TodoNote(Note.Open(expanded = false, hasLiveTail = true), steps) }
        assertTrue("1/2" in live)
    }
    test("cleared and absent snapshots have distinct labels") {
        for (state in listOf(Note.Leaf, Note.Collapsed)) {
            val cleared = noteScene { TodoNote(state, emptyList()) }
            assertTrue(cleared.keys.any { it.startsWith("Todo cleared") })
            assertFalse(cleared.keys.any { "0/0" in it || "no steps provided" in it })
        }
        assertEquals(setOf("Progress"), noteScene { TodoNote(Note.Leaf, null) }.keys)
    }
    test("direct event fallback places steps below its text") {
        val text = noteScene {
            HistoryEventContent(StableMessageCommit("Progress", todo = steps), rememberComposeHistoryItemRenderer())
        }
        assertTrue(text.getValue("Progress").bottom <= text.getValue("Review").top)
    }
}

@Composable
private fun TodoNote(initial: Note, steps: List<PlanItemArg>?) {
    val item = object : MessageCommitHistoryItemViewModel {
        override val commitIndex = 1
        override val message = "Progress"
        override val todo = steps
        override val workItemCount = if (initial == Note.Leaf) 0 else 1
        override val elapsed = Duration.ZERO
        override val state = MutableStateFlow(initial)
        override fun toggle() = Unit
    }
    HistoryItemContent(item, rememberComposeHistoryItemRenderer())
}

private suspend fun noteScene(content: @Composable () -> Unit): Map<String, Rect> = withContext(Dispatchers.Default) {
    suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
    val scene = ImageComposeScene(width = 720, height = 480, density = Density(1f)) {
        MaterialTheme { content() }
    }
    try {
        repeat(2) { scene.render(it * 16_000_000L).close() }
        buildMap {
            for (owner in scene.semanticsOwners) for (node in owner.getAllSemanticsNodes(mergingEnabled = false)) {
                node.config.getOrNull(SemanticsProperties.Text)?.forEach { text ->
                    put(text.text, node.boundsInRoot)
                }
            }
        }
    } finally {
        scene.close()
    }
}
