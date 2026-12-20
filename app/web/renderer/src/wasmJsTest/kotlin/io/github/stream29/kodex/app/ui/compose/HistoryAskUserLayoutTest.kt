@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.RequestUserInputHistoryItemViewModel
import io.github.stream29.kodex.cli.history.*
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.requestuserinput.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.skiko.wasm.onWasmReady
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration

val historyAskUserLayoutTest by testSuite {
    val ask = StableAskUserEvent(
        AskId(3),
        RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Color", "Which color?"))),
        RequestUserInputResponse(mapOf("q" to RequestUserInputAnswer(listOf("Blue")))),
    )
    val item = RequestUserInputHistoryItemViewModel(
        index = 1L,
        event = ask,
        elapsed = Duration.ZERO,
        agentId = AgentId(7),
    )

    test("Ask identifier sits above the first question at the same 8dp inset") {
        historyScene({ HistoryItemContent(item, rememberComposeHistoryItemRenderer()) }) { nodes ->
            val identifier = nodes.textBounds("Ask 7:3")
            val question = nodes.textBounds("Color: Which color? +${Duration.ZERO}")
            assertEquals(8f, identifier.left)
            assertEquals(identifier.left, question.left)
            assertTrue(identifier.bottom <= question.top, "$identifier overlaps $question")
        }
    }

    test("sidebar questions have no additional inset and history questions have 8dp") {
        for (sidebar in listOf(true, false)) {
            historyScene({
                val renderer = if (sidebar) rememberComposeHistoryFormRenderer() else ComposeAnsweredQuestionHistoryFormRenderer
                HistoryRequestUserInputContent(ask, null, renderer)
            }) { nodes ->
                assertEquals(if (sidebar) 0f else 8f, nodes.textBounds("Color: Which color?").left)
            }
        }
    }

    test("shared multi-line items and events place both children inside one frame") {
        val calls = mutableListOf<String>()
        historyScene({
            val renderer = FrameRecorder(rememberComposeHistoryItemRenderer(), calls)
            HistoryItemContent(item, renderer)
            HistoryEventContent(Work.Event.DynamicEventObserved("e", "Done"), renderer)
            HistoryEventContent(CompactionPoint.Summary("Summary"), renderer)
            HistoryEventContent(IndexEvent.Steer.TurnAborted(message = "Stopped", abortReason = TurnAbortReason.Interrupted), renderer)
        }) {
            assertEquals(
                listOf(
                    "[", "Ask 7:3", "event", "]",
                    "Done",
                    "[", "Context compacted", "Summary", "]",
                    "[", "Turn interrupted", "Stopped", "]",
                ),
                calls,
            )
        }
    }

    test("ProgressNote is rejected by generic HistoryEventContent to prevent duplicate Notice rendering") {
        assertFailsWith<IllegalArgumentException> {
            historyScene({
                HistoryEventContent(IndexEvent.NoSteer.ProgressNote("Done"), rememberComposeHistoryItemRenderer())
            }) {}
        }
    }

    test("successful read_media displays its decoded image below the tool row") {
        // 2x1 landscape PNG so 640dp max width yields 320dp height within AssistantMarkdownImage's 420dp cap.
        val png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg=="
        val event = StableReadMedia(
            callId = "read",
            arguments = ReadMediaToolArguments("sample.png"),
            result = StableReadMediaResult.Success(ReadMediaToolOutput(png, MediaDetail.High)),
        )
        historyScene({
            Box { rememberComposeHistoryItemRenderer().Event(event, Duration.ZERO, null) }
        }) { nodes ->
            val tool = nodes.descriptionBounds("History tool: Read media: sample.png")
            val image = nodes.descriptionBounds("sample.png")
            assertTrue(tool.bottom <= image.top, "$tool overlaps $image")
        }
    }
}

private suspend fun historyScene(content: @Composable () -> Unit, check: (List<SemanticsNode>) -> Unit) {
    withContext(Dispatchers.Default) {
        suspendCancellableCoroutine<Unit> { cont -> onWasmReady { cont.resume(Unit) } }
        val scene = ImageComposeScene(width = 720, height = 640, density = Density(1f)) {
            MaterialTheme { content() }
        }
        try {
            // Position the image, launch its visibility-triggered decode, then measure the bitmap.
            repeat(4) { scene.render(it * 16_000_000L).close() }
            check(scene.semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) })
        } finally {
            scene.close()
        }
    }
}

private fun List<SemanticsNode>.textBounds(value: String): Rect =
    single { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }
        .boundsInRoot.also { assertTrue(!it.isEmpty, "Empty text: $value") }

private fun List<SemanticsNode>.descriptionBounds(value: String): Rect =
    single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true }
        .boundsInRoot.also { assertTrue(!it.isEmpty, "Empty node: $value") }

private class FrameRecorder(
    base: HistoryItemRenderer,
    private val calls: MutableList<String>,
) : HistoryItemRenderer by base {
    @Composable override fun Entry(item: HistoryItemViewModel, storageIndex: Long, content: @Composable () -> Unit) = content()
    @Composable override fun Frame(content: @Composable () -> Unit) {
        calls += "["
        content()
        calls += "]"
    }
    @Composable override fun Text(value: String, style: HistoryTextStyle) { calls += value }
    @Composable override fun Heading(value: String, style: HistoryTextStyle) { calls += value }
    @Composable override fun Event(event: AgentCommit, elapsed: Duration, onCollapse: (() -> Unit)?) { calls += "event" }
}
