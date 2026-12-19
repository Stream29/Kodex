@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import io.github.stream29.kodex.app.history.contract.item.NoticeHistoryItemViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.cli.history.HistoryEventContent
import io.github.stream29.kodex.cli.history.HistoryItemContent
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import kotlinx.coroutines.Dispatchers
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
    test("top-level progress notes show inline steps without a plan heading") {
        val text = noteScene { TodoNote(steps) }
        assertTrue(text.getValue("Progress").bottom <= text.getValue("Review").top)
        assertTrue(text.getValue("Review").bottom <= text.getValue("Ship").top)
        assertFalse(text.keys.any { "Update Plan" in it || "1/2" in it })
    }
    test("cleared and absent snapshots have distinct labels") {
        val cleared = noteScene { TodoNote(emptyList()) }
        assertTrue(cleared.keys.any { it.startsWith("Todo cleared") })
        assertFalse(cleared.keys.any { "0/0" in it || "no steps provided" in it })
        assertEquals(setOf("Progress"), noteScene { TodoNote(null) }.keys)
    }
    test("direct event fallback places steps below its text") {
        val text = noteScene {
            HistoryEventContent(IndexEvent.NoSteer.ProgressNote("Progress", todo = steps), rememberComposeHistoryItemRenderer())
        }
        assertTrue(text.getValue("Progress").bottom <= text.getValue("Review").top)
    }
}

@Composable
private fun TodoNote(steps: List<PlanItemArg>?) {
    val item = NoticeHistoryItemViewModel(1L, IndexEvent.NoSteer.ProgressNote("Progress", steps), Duration.ZERO)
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
