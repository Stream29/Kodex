@file:OptIn(androidx.compose.ui.InternalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.ReasoningHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.app.ui.BrowserDensity
import io.github.stream29.kodex.app.ui.BrowserUiTheme
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.cli.history.HistoryDisclosureState
import io.github.stream29.kodex.cli.history.HistoryHeadingRole
import io.github.stream29.kodex.cli.history.HistoryItemContent
import io.github.stream29.kodex.cli.history.HistoryPlanModel
import io.github.stream29.kodex.cli.history.HistoryTextStyle
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.PatchAffectedPaths
import io.github.stream29.kodex.utils.applypatch.PatchApplyResult
import io.github.stream29.kodex.utils.applypatch.UpdateFileChunk
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk
import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skiko.wasm.onWasmReady
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.js.JsAny
import kotlin.js.js
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private fun historyFallbacksReady(): Boolean = js("""
    ['Kodex Browser Math', 'Kodex Symbols', 'Kodex Symbols 2', 'Kodex Emoji'].every(
        name => Array.from(document.fonts).some(face => face.family === name && face.status === 'loaded'))
""")

private data class MeasuredTextNode(
    val text: String,
    val bounds: Rect,
    val layout: TextLayoutResult,
)

private class HistorySceneSnapshot(
    val unmerged: List<SemanticsNode>,
    val texts: List<MeasuredTextNode>,
    val sansFamily: FontFamily?,
    val monoFamily: FontFamily,
) {
    fun textExact(value: String): MeasuredTextNode =
        texts.firstOrNull { it.text == value }
            ?: error("Missing text node '$value'; found=${texts.map { it.text }}")

    fun textTrimmed(value: String): MeasuredTextNode =
        texts.firstOrNull { it.text.trim() == value }
            ?: error("Missing trimmed text node '$value'; found=${texts.map { it.text }}")

    fun textContaining(substring: String): MeasuredTextNode =
        texts.firstOrNull { substring in it.text }
            ?: error("Missing text containing '$substring'; found=${texts.map { it.text }}")

    fun tagNodes(tag: String): List<SemanticsNode> =
        unmerged.filter { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

    fun tagNode(tag: String): SemanticsNode =
        tagNodes(tag).singleOrNull()
            ?: error("Expected single testTag '$tag', found ${tagNodes(tag).size}")

    fun assertNoMiddleDot() {
        for (node in texts) {
            assertFalse(node.text.any { it.code == 183 }, "Unexpected middle dot in '${node.text}'")
        }
    }
}

private suspend fun renderHistoryOffscreen(
    density: Density = Density(1f),
    profile: BrowserDensity = BrowserDensity.Desktop,
    width: Int = 900,
    height: Int = 2400,
    content: @Composable () -> Unit,
    inspect: (HistorySceneSnapshot) -> Unit,
) = withContext(Dispatchers.Default) {
    val skiko = CompletableDeferred<Unit>()
    onWasmReady { skiko.complete(Unit) }
    withTimeout(15_000L) { skiko.await() }
    val image = ImageBitmap(width, height)
    val canvas = Canvas(image)
    val owners = mutableListOf<SemanticsOwner>()
    val platformContext = object : PlatformContext.Empty() {
        override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
            override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) {
                owners.add(semanticsOwner)
            }

            override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) {
                owners.remove(semanticsOwner)
            }

            override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit
            override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
        }
    }
    val scene = CanvasLayersComposeScene(
        density = density,
        size = IntSize(width, height),
        platformContext = platformContext,
    )
    try {
        var mounted = false
        var sansFamily: FontFamily? = null
        var monoFamily: FontFamily? = null
        scene.setContent {
            BrowserUiTheme(profile) {
                sansFamily = MaterialTheme.typography.bodyLarge.fontFamily
                monoFamily = browserMonospaceFontFamily()
                SideEffect { mounted = true }
                content()
            }
        }
        var time = 0L
        fun frame() {
            time += 16_666_667L
            scene.render(canvas, time)
        }
        withTimeout(15_000L) {
            do {
                frame()
                delay(16)
            } while (!mounted || !historyFallbacksReady())
        }
        frame()
        delay(16)
        frame()
        val unmerged = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }
        val measured = buildList {
            for (node in unmerged) {
                val label = node.config.getOrNull(SemanticsProperties.Text)
                    ?.joinToString("\n") { it.text }
                    ?: continue
                val results = mutableListOf<TextLayoutResult>()
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
                val layout = results.firstOrNull() ?: continue
                add(MeasuredTextNode(label, node.boundsInRoot, layout))
            }
        }
        inspect(
            HistorySceneSnapshot(
                unmerged = unmerged,
                texts = measured,
                sansFamily = sansFamily,
                monoFamily = assertNotNull(monoFamily),
            ),
        )
    } finally {
        scene.close()
        image.asSkiaBitmap().close()
    }
}

private fun MeasuredTextNode.assertRole(
    fontSize: TextUnit,
    lineHeight: TextUnit,
    weight: Int,
    fontFamily: FontFamily? = null,
    notFontFamily: FontFamily? = null,
    tnum: Boolean = false,
) {
    val style = layout.layoutInput.style
    val label = "'$text'"
    assertEquals(fontSize, style.fontSize, "$label fontSize")
    assertEquals(lineHeight, style.lineHeight, "$label lineHeight")
    assertEquals(weight, style.fontWeight?.weight, "$label fontWeight")
    assertEquals(0.sp, style.letterSpacing, "$label letterSpacing")
    if (fontFamily != null) {
        assertEquals(fontFamily, style.fontFamily, "$label fontFamily")
    }
    if (notFontFamily != null) {
        assertNotEquals(notFontFamily, style.fontFamily, "$label must not use unexpected fontFamily")
    }
    if (tnum) {
        assertEquals("tnum", style.fontFeatureSettings, "$label fontFeatureSettings")
    }
}

private fun assertNear(expected: Float, actual: Float, tolerance: Float, message: String) {
    assertTrue(abs(expected - actual) <= tolerance, "$message: expected=$expected actual=$actual tol=$tolerance")
}

private class FakeWorkGroupItem(
    override val indexRange: IntRange = 0..2,
    override val itemCount: Int = 3,
    initialState: WorkGroupHistoryItemState = WorkGroupHistoryItemState.Collapsed(5.seconds),
) : WorkGroupHistoryItemViewModel {
    private val backing = MutableStateFlow(initialState)
    override val state: StateFlow<WorkGroupHistoryItemState> = backing
    override fun expand() = Unit
    override fun collapse() = Unit
}

private class FakeReasoningItem(
    override val index: Int,
    override val elapsed: Duration = 1.seconds,
    override val summary: String = "Nested reasoning child",
) : ReasoningHistoryItemViewModel {
    private val backing = MutableStateFlow(false)
    override val expanded: StateFlow<Boolean> = backing
    override fun toggleExpanded() {
        backing.value = !backing.value
    }
}

private class FakeMessageCommitItem(
    override val commitIndex: Int,
    override val message: String,
    override val workItemCount: Int,
    override val elapsed: Duration,
    initialState: MessageCommitHistoryItemState,
) : MessageCommitHistoryItemViewModel {
    private val backing = MutableStateFlow(initialState)
    override val state: StateFlow<MessageCommitHistoryItemState> = backing
    override fun toggle() = Unit
}

val historyDensityOffscreenTest by testSuite {
    test("headings inside and outside buttons keep bodyLarge roles across collapsed and expanded states") {
        val workGroup = FakeWorkGroupItem()
        val rowHeights = mutableMapOf<String, Int>()
        val longSummary = "Long collapsed tool summary ".repeat(8).trim()
        val multilineExpanded = "Expanded tool title line one\nExpanded tool title line two"
        renderHistoryOffscreen(
            profile = BrowserDensity.Desktop,
            width = 480,
            height = 2400,
            content = {
                val itemRenderer = rememberComposeHistoryItemRenderer()
                val collapsedTool = rememberComposeHistoryContentRenderer(
                    elapsed = 4.seconds,
                    expanded = false,
                    onToggleExpanded = {},
                )
                val expandedTool = rememberComposeHistoryContentRenderer(
                    elapsed = 6.seconds,
                    expanded = true,
                    onToggleExpanded = {},
                )
                Column(Modifier.fillMaxWidth()) {
                    itemRenderer.Heading("Outside Normal Heading", HistoryTextStyle.Normal)
                    itemRenderer.Heading("Outside Bold Heading", HistoryTextStyle.Bold)
                    itemRenderer.Heading("Outside Reasoning Heading", HistoryTextStyle.Dim, HistoryHeadingRole.Reasoning)
                    itemRenderer.ItemHeading("Item Bold Heading", 2.seconds, HistoryTextStyle.Bold)
                    itemRenderer.GroupHeading(workGroup, "Take 3 actions", 5.seconds, HistoryDisclosureState.Collapsed) {}
                    itemRenderer.CompactionHeading("Context compacted", 1.seconds, expanded = false) {}
                    Box(Modifier.fillMaxWidth().onGloballyPositioned { rowHeights["collapsedTool"] = it.size.height }) {
                        itemRenderer.Collapsed("Collapsed Tool Title", "succeeded", 3.seconds) {}
                    }
                    CompositionLocalProvider(LocalHistoryPatchTitle provides true) {
                        itemRenderer.Collapsed("Edit Main.kt", "completed", 2.seconds) {}
                    }
                    collapsedTool.Tool(
                        summary = longSummary,
                        rawName = "exec",
                        status = "succeeded",
                        expansionKey = "tool-collapsed",
                        detailStyle = HistoryTextStyle.Normal,
                        expandedSummary = null,
                    ) {}
                    expandedTool.Tool(
                        summary = "Short tool summary",
                        rawName = null,
                        status = "succeeded",
                        expansionKey = "tool-expanded-normal",
                        detailStyle = HistoryTextStyle.Normal,
                        expandedSummary = multilineExpanded,
                    ) { details ->
                        details.Section("Normal Section Title") {}
                    }
                    expandedTool.Tool(
                        summary = "Bold section owner",
                        rawName = null,
                        status = "succeeded",
                        expansionKey = "tool-expanded-bold",
                        detailStyle = HistoryTextStyle.Bold,
                        expandedSummary = null,
                    ) { details ->
                        details.Section("Bold Section Title") {}
                    }
                }
            },
        ) { scene ->
            scene.assertNoMiddleDot()
            val sans = scene.sansFamily
            val mono = scene.monoFamily

            scene.textExact("Outside Normal Heading").assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Outside Bold Heading").assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Outside Reasoning Heading").assertRole(14.sp, 19.sp, 500, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Item Bold Heading").assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)

            // Button-hosted headings must not inherit CompactTextButton's labelLarge (13sp).
            scene.textExact("Take 3 actions").assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Context compacted").assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Normal Section Title").assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Bold Section Title").assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)

            val collapsedToolNode = scene.textExact("Collapsed Tool Title")
            collapsedToolNode.assertRole(14.sp, 19.sp, 600, fontFamily = sans, notFontFamily = mono)
            assertEquals(1, collapsedToolNode.layout.layoutInput.maxLines)
            assertEquals(TextOverflow.Ellipsis, collapsedToolNode.layout.layoutInput.overflow)

            val collapsedPatchNode = scene.textExact("Edit Main.kt")
            collapsedPatchNode.assertRole(14.sp, 19.sp, 600, fontFamily = sans, notFontFamily = mono)
            assertEquals(1, collapsedPatchNode.layout.layoutInput.maxLines)
            assertEquals(TextOverflow.Ellipsis, collapsedPatchNode.layout.layoutInput.overflow)

            val longCollapsed = scene.textExact(longSummary)
            longCollapsed.assertRole(14.sp, 19.sp, 600, fontFamily = sans, notFontFamily = mono)
            assertEquals(1, longCollapsed.layout.lineCount)
            assertEquals(1, longCollapsed.layout.layoutInput.maxLines)
            assertEquals(TextOverflow.Ellipsis, longCollapsed.layout.layoutInput.overflow)
            assertTrue(
                longCollapsed.layout.isLineEllipsized(0) || longCollapsed.layout.hasVisualOverflow || longCollapsed.layout.getLineEnd(0, visibleEnd = true) < longSummary.length,
                "Long collapsed tool title should ellipsize or truncate (width=${longCollapsed.layout.size.width})",
            )

            val expandedTitle = scene.textExact(multilineExpanded)
            expandedTitle.assertRole(14.sp, 19.sp, 600, fontFamily = sans, notFontFamily = mono)
            assertEquals(Int.MAX_VALUE, expandedTitle.layout.layoutInput.maxLines)
            assertEquals(TextOverflow.Clip, expandedTitle.layout.layoutInput.overflow)
            assertEquals(2, expandedTitle.layout.lineCount)
            assertFalse(expandedTitle.layout.hasVisualOverflow)

            scene.textExact(" +5s").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono, tnum = true)
            scene.textExact(" +3s").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono, tnum = true)
            scene.textExact(" +6s").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono, tnum = true)

            val markBounds = scene.tagNodes("history-tool-disclosure-Collapsed").first().boundsInRoot
            assertNear(19f, markBounds.height, 1f, "HistoryToolDisclosureMark height tracks bodyLarge lineHeight")
            assertEquals(
                BrowserDensity.Desktop.minHeight.value.toInt(),
                rowHeights["collapsedTool"],
                "Single-line collapsed tool row respects desktop density minHeight",
            )
        }
    }

    test("tool detail entries use bodyMedium mono while preserving defaults, errors, and metadata") {
        renderHistoryOffscreen(
            profile = BrowserDensity.Desktop,
            width = 720,
            height = 2400,
            content = {
                val renderer = rememberComposeHistoryContentRenderer(
                    elapsed = 1.seconds,
                    expanded = true,
                    onToggleExpanded = {},
                )
                Column(Modifier.fillMaxWidth()) {
                    renderer.Text("Default plain normal", HistoryTextStyle.Normal)
                    renderer.Text("Default plain bold", HistoryTextStyle.Bold)
                    renderer.RecordedError("Recorded error stays bodyLarge", HistoryTextStyle.Normal)
                    renderer.RecordedMetadata("Top recorded metadata", HistoryTextStyle.Normal)
                    renderer.RecordedJson("{\"kind\":\"normal\"}", HistoryTextStyle.Normal)
                    renderer.RecordedJson("{\"kind\":\"bold\"}", HistoryTextStyle.Bold)
                    renderer.RecordedJson("{\"kind\":\"dim\"}", HistoryTextStyle.Dim)
                    renderer.Tool(
                        summary = "Run shell command",
                        rawName = "spawn_terminal",
                        status = "succeeded",
                        expansionKey = "tool-three-entries",
                        detailStyle = HistoryTextStyle.Normal,
                        expandedSummary = null,
                    ) { details ->
                        details.RecordedMetadata("output(exit_code=0):", HistoryTextStyle.Normal)
                        details.Text("tool detail normal text", HistoryTextStyle.Normal)
                        details.Text("tool detail bold text", HistoryTextStyle.Bold)
                        details.RecordedOutput("recorded output normal", HistoryTextStyle.Normal)
                        details.RecordedOutput("recorded output bold", HistoryTextStyle.Bold)
                        renderer.RecordedError("Inside tool error stays bodyLarge", HistoryTextStyle.Normal)
                    }
                }
            },
        ) { scene ->
            scene.assertNoMiddleDot()
            val sans = scene.sansFamily
            val mono = scene.monoFamily

            scene.textExact("Default plain normal").assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Default plain bold").assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Recorded error stays bodyLarge").assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Inside tool error stays bodyLarge").assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)

            scene.textExact("Top recorded metadata").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Tool: spawn_terminal").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("output(exit_code=0):").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono)

            val jsonNormal = scene.textExact("{\"kind\":\"normal\"}")
            jsonNormal.assertRole(13.sp, 17.5.sp, 400, fontFamily = mono)
            assertTrue(jsonNormal.layout.layoutInput.softWrap)

            scene.textExact("{\"kind\":\"bold\"}").assertRole(13.sp, 17.5.sp, 700, fontFamily = mono)
            scene.textExact("{\"kind\":\"dim\"}").assertRole(13.sp, 17.5.sp, 400, fontFamily = mono)

            val detailTextNormal = scene.textExact("tool detail normal text")
            detailTextNormal.assertRole(13.sp, 17.5.sp, 400, fontFamily = mono)
            assertTrue(detailTextNormal.layout.layoutInput.softWrap)
            scene.textExact("tool detail bold text").assertRole(13.sp, 17.5.sp, 700, fontFamily = mono)

            val outputNormal = scene.textExact("recorded output normal")
            outputNormal.assertRole(13.sp, 17.5.sp, 400, fontFamily = mono)
            assertTrue(outputNormal.layout.layoutInput.softWrap)
            scene.textExact("recorded output bold").assertRole(13.sp, 17.5.sp, 700, fontFamily = mono)
        }
    }

    test("reasoning detail shrinks to bodyMedium while headings, assistant, streaming, and raw stay accurate") {
        renderHistoryOffscreen(
            profile = BrowserDensity.Desktop,
            width = 720,
            height = 2400,
            content = {
                val itemRenderer = rememberComposeHistoryItemRenderer()
                val streamingAssistantHost = remember { AssistantStreamingMarkdownHost() }
                Column(Modifier.fillMaxWidth()) {
                    itemRenderer.ReasoningHeading(
                        title = "Think",
                        summary = "Reasoning summary preview",
                        elapsed = 2.seconds,
                        expanded = false,
                        onClick = {},
                    )
                    ComposeStreamingReasoningHeading("Streaming Think Heading")
                    ComposeStreamingMessageHeading("Streaming Assistant Heading")

                    itemRenderer.AssistantText("Assistant markdown body paragraph")
                    itemRenderer.ReasoningDetail(
                        "Reasoning markdown body paragraph\n\n```kotlin\nval reasoningCode = 42\n```",
                    )

                    CompositionLocalProvider(LocalAssistantMarkdownRaw provides true) {
                        itemRenderer.AssistantText("Raw assistant fallback body")
                        itemRenderer.ReasoningDetail("Raw reasoning fallback body")
                    }

                    CompositionLocalProvider(LocalInsideStreamingItem provides true) {
                        AssistantMarkdownText("Streaming assistant markdown body", streamingAssistantHost)
                        itemRenderer.ReasoningDetail("Streaming reasoning markdown body")
                    }

                    // Edge-case malformed delimiters must still honor bodyLarge vs bodyMedium.
                    itemRenderer.AssistantText("Malformed assistant $$ \\invalid [unclosed(")
                    itemRenderer.ReasoningDetail("Malformed reasoning $$ \\invalid [unclosed(")
                }
            },
        ) { scene ->
            scene.assertNoMiddleDot()
            val sans = scene.sansFamily
            val mono = scene.monoFamily

            val reasoningHeading = scene.textExact("Think: Reasoning summary preview")
            reasoningHeading.assertRole(14.sp, 19.sp, 500, fontFamily = sans, notFontFamily = mono)
            assertEquals(1, reasoningHeading.layout.layoutInput.maxLines)
            assertEquals(TextOverflow.Ellipsis, reasoningHeading.layout.layoutInput.overflow)
            scene.textExact(" +2s").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono, tnum = true)

            scene.textExact("Streaming Think Heading").assertRole(14.sp, 19.sp, 500, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Streaming Assistant Heading").assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)

            scene.textTrimmed("Assistant markdown body paragraph")
                .assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textTrimmed("Reasoning markdown body paragraph")
                .assertRole(13.sp, 17.5.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textContaining("val reasoningCode = 42")
                .assertRole(13.sp, 17.5.sp, 400, fontFamily = mono)

            scene.textExact("Raw assistant fallback body")
                .assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Raw reasoning fallback body")
                .assertRole(13.sp, 17.5.sp, 400, fontFamily = sans, notFontFamily = mono)

            scene.textTrimmed("Streaming assistant markdown body")
                .assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textTrimmed("Streaming reasoning markdown body")
                .assertRole(13.sp, 17.5.sp, 400, fontFamily = sans, notFontFamily = mono)

            scene.textContaining("Malformed assistant")
                .assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textContaining("Malformed reasoning")
                .assertRole(13.sp, 17.5.sp, 400, fontFamily = sans, notFontFamily = mono)
        }
    }

    test("plan, patch, and turn divider preserve roles, icon slots, pagination, and tnum") {
        val largeOld = List(110) { idx -> "old_line_$idx" }
        val largeNew = List(110) { idx -> "new_line_$idx" }
        val largePatch = StablePatch(
            callId = "patch-1",
            diff = Patch(
                patch = "*** Begin Patch",
                hunks = listOf(
                    UpdateFileHunk(
                        path = "src/Main.kt",
                        chunks = listOf(
                            UpdateFileChunk(
                                changeContext = "fun main()",
                                oldLines = largeOld,
                                newLines = largeNew,
                            ),
                        ),
                    ),
                ),
                workdir = "/workspace",
                environmentId = "local",
            ),
            result = StablePatchToolExecutionResult.Success(
                PatchApplyResult(PatchAffectedPaths(emptyList(), listOf("src/Main.kt"), emptyList())),
            ),
        )
        val failedPatch = StablePatch(
            callId = "patch-2",
            diff = Patch(
                patch = "*** Begin Patch",
                hunks = listOf(
                    UpdateFileHunk(
                        path = "src/Fail.kt",
                        chunks = listOf(UpdateFileChunk(null, listOf("a"), listOf("b"))),
                    ),
                ),
            ),
            result = StablePatchToolExecutionResult.Failure("patch context mismatch"),
        )
        renderHistoryOffscreen(
            profile = BrowserDensity.Desktop,
            width = 860,
            height = 5600,
            content = {
                val itemRenderer = rememberComposeHistoryItemRenderer()
                val expandedRenderer = rememberComposeHistoryContentRenderer(
                    elapsed = 2.seconds,
                    expanded = true,
                    onToggleExpanded = {},
                )
                Column(Modifier.fillMaxWidth()) {
                    itemRenderer.Plan(
                        HistoryPlanModel(
                            explanation = "Compact plan explanation",
                            steps = listOf(
                                PlanItemArg("Completed step item", StepStatus.Completed),
                                PlanItemArg("Active step item", StepStatus.InProgress),
                                PlanItemArg("Pending step item", StepStatus.Pending),
                            ),
                            pending = false,
                            emptyLabel = null,
                        ),
                    )
                    itemRenderer.Plan(
                        HistoryPlanModel(
                            explanation = null,
                            steps = listOf(PlanItemArg("Draft failed step", StepStatus.InProgress)),
                            pending = false,
                            emptyLabel = null,
                            failureMessage = "Plan update error stays bodyLarge",
                        ),
                    )
                    itemRenderer.TurnMarker(65.seconds)
                    expandedRenderer.StablePatch(largePatch)
                    expandedRenderer.StablePatch(failedPatch)
                }
            },
        ) { scene ->
            scene.assertNoMiddleDot()
            val sans = scene.sansFamily
            val mono = scene.monoFamily

            // Plan checks
            scene.textExact("Update Plan").assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Compact plan explanation").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("1/3").assertRole(12.sp, 16.sp, 600, fontFamily = sans, notFontFamily = mono, tnum = true)

            val doneStep = scene.textExact("Completed step item")
            val activeStep = scene.textExact("Active step item")
            val pendingStep = scene.textExact("Pending step item")
            doneStep.assertRole(13.sp, 17.5.sp, 400, fontFamily = sans, notFontFamily = mono)
            activeStep.assertRole(13.sp, 17.5.sp, 600, fontFamily = sans, notFontFamily = mono)
            pendingStep.assertRole(13.sp, 17.5.sp, 400, fontFamily = sans, notFontFamily = mono)

            assertNear(3f, activeStep.bounds.top - doneStep.bounds.bottom, 1f, "Plan step vertical spacing")
            assertNear(3f, pendingStep.bounds.top - activeStep.bounds.bottom, 1f, "Plan step vertical spacing")

            for (tag in listOf("history-plan-icon-completed", "history-plan-icon-pending")) {
                val iconBounds = scene.tagNode(tag).boundsInRoot
                assertNear(16f, iconBounds.width, 0.5f, "$tag width")
                assertNear(17.5f, iconBounds.height, 0.5f, "$tag height tracks bodyMedium lineHeight")
            }
            val activeIconBounds = scene.tagNodes("history-plan-icon-in-progress").first().boundsInRoot
            assertNear(16f, activeIconBounds.width, 0.5f, "in-progress icon width")
            assertNear(17.5f, activeIconBounds.height, 0.5f, "in-progress icon height")

            scene.textExact("Plan update failed").assertRole(14.sp, 19.sp, 600, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Unapplied").assertRole(12.sp, 16.sp, 500, fontFamily = sans, notFontFamily = mono, tnum = true)
            scene.textExact("Plan update error stays bodyLarge")
                .assertRole(14.sp, 19.sp, 400, fontFamily = sans, notFontFamily = mono)

            // Turn divider check
            scene.textExact("Worked for 1m 5s").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono, tnum = true)
            assertEquals(1, scene.tagNodes("history-turn-divider").size)

            // Patch checks
            scene.textExact("Edit Main.kt").assertRole(14.sp, 19.sp, 600, fontFamily = sans, notFontFamily = mono)
            scene.textExact("apply_patch").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono)
            assertTrue(scene.texts.none { it.text == "Tool: apply_patch" }, "apply_patch must omit Tool: prefix")
            scene.textExact("Working directory: /workspace")
                .assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono)
            scene.textExact("Environment: local")
                .assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono)

            val fileLine = scene.textExact("M src/Main.kt")
            fileLine.assertRole(13.sp, 17.5.sp, 700, fontFamily = mono)
            assertTrue(fileLine.layout.layoutInput.softWrap)

            scene.textExact("@@ fun main()").assertRole(13.sp, 17.5.sp, 400, fontFamily = mono)
            val removalLine = scene.textExact("- old_line_0")
            removalLine.assertRole(13.sp, 17.5.sp, 400, fontFamily = mono)
            assertTrue(removalLine.layout.layoutInput.softWrap)
            val additionLine = scene.textExact("+ new_line_0")
            additionLine.assertRole(13.sp, 17.5.sp, 400, fontFamily = mono)
            assertTrue(additionLine.layout.layoutInput.softWrap)

            // 200-line paging check: 224 total lines -> 200 shown, 24 remaining.
            val pagingButton = scene.textContaining("Show next 24 lines (24 remaining)")
            pagingButton.assertRole(13.sp, 17.5.sp, 500, fontFamily = sans, notFontFamily = mono)

            // Failed patch failure reason
            scene.textExact("Error: patch context mismatch")
                .assertRole(13.sp, 17.5.sp, 400, fontFamily = sans, notFontFamily = mono)
        }
    }

    for (profile in listOf(BrowserDensity.Desktop, BrowserDensity.Relaxed)) {
        test("MessageCommitHeading aligns Leaf and disclosure across depths, states, and multiline text on $profile") {
            val rowHeights = mutableMapOf<String, Int>()
            val leafShort0 = FakeMessageCommitItem(1, "Leaf short depth0", 0, Duration.ZERO, MessageCommitHistoryItemState.Leaf)
            val leafShort1 = FakeMessageCommitItem(2, "Leaf short depth1", 0, Duration.ZERO, MessageCommitHistoryItemState.Leaf)
            val leafMultiline = FakeMessageCommitItem(
                3,
                "Leaf multiline first\nLeaf multiline second\nLeaf multiline third",
                0,
                Duration.ZERO,
                MessageCommitHistoryItemState.Leaf,
            )
            val collapsed0 = FakeMessageCommitItem(
                4,
                "Collapsed commit depth0",
                3,
                4.seconds,
                MessageCommitHistoryItemState.Collapsed,
            )
            val collapsed1 = FakeMessageCommitItem(
                5,
                "Collapsed commit depth1",
                2,
                5.seconds,
                MessageCommitHistoryItemState.Collapsed,
            )
            val longCollapsedText = "Collapsed long commit note ".repeat(8).trim()
            val collapsedLong = FakeMessageCommitItem(
                6,
                longCollapsedText,
                1,
                2.seconds,
                MessageCommitHistoryItemState.Collapsed,
            )
            val loadingText = "Loading commit note ".repeat(8).trim()
            val loadingItem = FakeMessageCommitItem(
                7,
                loadingText,
                4,
                3.seconds,
                MessageCommitHistoryItemState.Expanding(Job()),
            )
            val expandedMultilineText = "Expanded commit first\nExpanded commit second\nExpanded commit third"
            val expandedItem = FakeMessageCommitItem(
                8,
                expandedMultilineText,
                1,
                8.seconds,
                MessageCommitHistoryItemState.Expanded(listOf(FakeReasoningItem(index = 9))),
            )
            val openCollapsedText = "Open collapsed pending note ".repeat(8).trim()
            val openCollapsedPending = FakeMessageCommitItem(
                10,
                openCollapsedText,
                0,
                Duration.ZERO,
                MessageCommitHistoryItemState.Open(
                    expanded = false,
                    committedWorkCount = 0,
                    pendingWorkCount = 2,
                    hasLiveTail = false,
                    elapsed = Duration.ZERO,
                ),
            )
            val openLiveTailOnlyText = "Open live tail first\nOpen live tail second\nOpen live tail third"
            val openLiveTailOnly = FakeMessageCommitItem(
                11,
                openLiveTailOnlyText,
                0,
                Duration.ZERO,
                MessageCommitHistoryItemState.Open(
                    expanded = true,
                    committedWorkCount = 0,
                    pendingWorkCount = 0,
                    hasLiveTail = true,
                    elapsed = Duration.ZERO,
                ),
            )
            val openMixedText = "Open mixed first\nOpen mixed second\nOpen mixed third"
            val openMixed = FakeMessageCommitItem(
                12,
                openMixedText,
                2,
                7.seconds,
                MessageCommitHistoryItemState.Open(
                    expanded = true,
                    committedWorkCount = 2,
                    pendingWorkCount = 1,
                    hasLiveTail = true,
                    elapsed = 7.seconds,
                ),
            )

            renderHistoryOffscreen(
                density = Density(1f),
                profile = profile,
                width = 420,
                height = 2400,
                content = {
                    val itemRenderer = rememberComposeHistoryItemRenderer()
                    Column(Modifier.width(420.dp)) {
                        Box(Modifier.fillMaxWidth().onGloballyPositioned { rowHeights["leafShort0"] = it.size.height }) {
                            HistoryItemContent(leafShort0, itemRenderer)
                        }
                        Box(Modifier.fillMaxWidth().onGloballyPositioned { rowHeights["collapsed0"] = it.size.height }) {
                            HistoryItemContent(collapsed0, itemRenderer)
                        }
                        itemRenderer.NestedItems {
                            Box(Modifier.fillMaxWidth().onGloballyPositioned { rowHeights["leafShort1"] = it.size.height }) {
                                HistoryItemContent(leafShort1, itemRenderer)
                            }
                            Box(Modifier.fillMaxWidth().onGloballyPositioned { rowHeights["collapsed1"] = it.size.height }) {
                                HistoryItemContent(collapsed1, itemRenderer)
                            }
                        }
                        Box(Modifier.fillMaxWidth().onGloballyPositioned { rowHeights["leafMultiline"] = it.size.height }) {
                            HistoryItemContent(leafMultiline, itemRenderer)
                        }
                        HistoryItemContent(collapsedLong, itemRenderer)
                        HistoryItemContent(loadingItem, itemRenderer)
                        HistoryItemContent(expandedItem, itemRenderer)
                        HistoryItemContent(openCollapsedPending, itemRenderer)
                        HistoryItemContent(openLiveTailOnly, itemRenderer)
                        HistoryItemContent(openMixed, itemRenderer)
                    }
                },
            ) { scene ->
                scene.assertNoMiddleDot()
                val sans = scene.sansFamily
                val mono = scene.monoFamily
                val expectedMinHeight = profile.minHeight.value.toInt()

                assertEquals(expectedMinHeight, rowHeights["leafShort0"], "Leaf depth0 height on $profile")
                assertEquals(expectedMinHeight, rowHeights["collapsed0"], "Collapsed depth0 height on $profile")
                assertEquals(expectedMinHeight, rowHeights["leafShort1"], "Leaf depth1 height on $profile")
                assertEquals(expectedMinHeight, rowHeights["collapsed1"], "Collapsed depth1 height on $profile")

                // Leaf never shows zero-action metadata.
                assertTrue(scene.texts.none { "0 action" in it.text }, "Leaf must not show 0 actions")

                val leafMarkers = scene.tagNodes("history-message-commit-leaf-marker")
                val disclosureMarkers = scene.tagNodes("history-message-commit-disclosure")
                assertEquals(3, leafMarkers.size, "Expected 3 leaf markers")
                assertEquals(8, disclosureMarkers.size, "Expected 8 disclosure markers")

                fun markerAlignedWith(textNode: MeasuredTextNode, candidates: List<SemanticsNode>): Rect =
                    candidates.map { it.boundsInRoot }
                        .minByOrNull { abs(it.top - textNode.bounds.top) }
                        ?: error("No marker aligned with '${textNode.text}'")

                // Depth 0: marker center x=14.0dp, text x=24.0dp, zero drift between Leaf and disclosure.
                val leafText0 = scene.textExact("Leaf short depth0")
                val collapsedText0 = scene.textExact("Collapsed commit depth0")
                leafText0.assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)
                collapsedText0.assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)

                val leafMarker0 = markerAlignedWith(leafText0, leafMarkers)
                val disclosureMarker0 = markerAlignedWith(collapsedText0, disclosureMarkers)
                assertNear(8f, leafMarker0.left, 0.5f, "Leaf depth0 marker left")
                assertNear(12f, leafMarker0.width, 0.5f, "Leaf depth0 marker width")
                assertNear(14f, (leafMarker0.left + leafMarker0.right) / 2f, 0.5f, "Leaf depth0 center")
                assertNear(19f, leafMarker0.height, 0.5f, "Leaf depth0 firstLineHeight")
                assertNear(8f, disclosureMarker0.left, 0.5f, "Disclosure depth0 marker left")
                assertNear(12f, disclosureMarker0.width, 0.5f, "Disclosure depth0 marker width")
                assertNear(14f, (disclosureMarker0.left + disclosureMarker0.right) / 2f, 0.5f, "Disclosure depth0 center")
                assertNear(19f, disclosureMarker0.height, 0.5f, "Disclosure depth0 firstLineHeight")
                assertNear(24f, leafText0.bounds.left, 0.5f, "Leaf depth0 text left")
                assertNear(24f, collapsedText0.bounds.left, 0.5f, "Disclosure depth0 text left")
                assertNear(leafText0.bounds.left, collapsedText0.bounds.left, 0.1f, "Zero drift at depth 0")

                // Depth 1: marker center x=30.0dp, text x=40.0dp, zero drift between Leaf and disclosure.
                val leafText1 = scene.textExact("Leaf short depth1")
                val collapsedText1 = scene.textExact("Collapsed commit depth1")
                val leafMarker1 = markerAlignedWith(leafText1, leafMarkers)
                val disclosureMarker1 = markerAlignedWith(collapsedText1, disclosureMarkers)
                assertNear(24f, leafMarker1.left, 0.5f, "Leaf depth1 marker left")
                assertNear(30f, (leafMarker1.left + leafMarker1.right) / 2f, 0.5f, "Leaf depth1 center")
                assertNear(24f, disclosureMarker1.left, 0.5f, "Disclosure depth1 marker left")
                assertNear(30f, (disclosureMarker1.left + disclosureMarker1.right) / 2f, 0.5f, "Disclosure depth1 center")
                assertNear(40f, leafText1.bounds.left, 0.5f, "Leaf depth1 text left")
                assertNear(40f, collapsedText1.bounds.left, 0.5f, "Disclosure depth1 text left")
                assertNear(leafText1.bounds.left, collapsedText1.bounds.left, 0.1f, "Zero drift at depth 1")

                // Multiline Leaf: full multiline text, marker aligned to the first line.
                val leafMultiNode = scene.textExact(leafMultiline.message)
                leafMultiNode.assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)
                assertEquals(3, leafMultiNode.layout.lineCount)
                assertFalse(leafMultiNode.layout.hasVisualOverflow)
                val leafMultiMarker = markerAlignedWith(leafMultiNode, leafMarkers)
                assertNear(leafMultiNode.bounds.top, leafMultiMarker.top, 1f, "Multiline leaf marker aligns to first line")
                assertNear(19f, leafMultiMarker.height, 0.5f, "Multiline leaf marker stays firstLineHeight")
                assertTrue(
                    assertNotNull(rowHeights["leafMultiline"]) >= 57 + 2 * profile.verticalPadding.value.toInt(),
                    "Multiline leaf row grows naturally",
                )

                // Collapsed, Loading, Open(false): single-line ellipsized.
                for (singleLineText in listOf(longCollapsedText, loadingText, openCollapsedText)) {
                    val node = scene.textExact(singleLineText)
                    node.assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)
                    assertEquals(1, node.layout.lineCount, "Single-line state '$singleLineText'")
                    assertEquals(1, node.layout.layoutInput.maxLines)
                    assertEquals(TextOverflow.Ellipsis, node.layout.layoutInput.overflow)
                    assertTrue(
                        node.layout.isLineEllipsized(0) || node.layout.hasVisualOverflow || node.layout.getLineEnd(0, visibleEnd = true) < singleLineText.length,
                        "Expected ellipsis or truncation for '$singleLineText' (width=${node.layout.size.width})",
                    )
                }

                // Expanded & Open(true): full multiline text, disclosure icon & metadata pinned to first line.
                for (multilineText in listOf(expandedMultilineText, openLiveTailOnlyText, openMixedText)) {
                    val node = scene.textExact(multilineText)
                    node.assertRole(14.sp, 19.sp, 700, fontFamily = sans, notFontFamily = mono)
                    assertEquals(3, node.layout.lineCount, "Multiline state '$multilineText'")
                    assertEquals(Int.MAX_VALUE, node.layout.layoutInput.maxLines)
                    assertEquals(TextOverflow.Clip, node.layout.layoutInput.overflow)
                    assertFalse(node.layout.hasVisualOverflow)
                    val marker = markerAlignedWith(node, disclosureMarkers)
                    assertNear(node.bounds.top, marker.top, 1f, "Multiline disclosure aligns to first line")
                    assertNear(19f, marker.height, 0.5f, "Multiline disclosure stays firstLineHeight")
                }

                // Metadata rules: bodySmall + tnum, pending omits +0s, live-tail-only omits metadata, pinned to first line.
                scene.textExact("3 actions +4s").assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono, tnum = true)
                val pendingMeta = scene.textExact("2 actions")
                pendingMeta.assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono, tnum = true)
                assertTrue(scene.texts.none { "+0s" in it.text }, "Pending-only open commit must not print +0s")

                val mixedMeta = scene.textExact("3 actions +7s")
                mixedMeta.assertRole(12.sp, 16.sp, 400, fontFamily = sans, notFontFamily = mono, tnum = true)
                val mixedTextNode = scene.textExact(openMixedText)
                assertTrue(
                    mixedMeta.bounds.top >= mixedTextNode.bounds.top - 1f &&
                        mixedMeta.bounds.bottom <= mixedTextNode.bounds.top + 19f + 1f,
                    "Metadata stays centered within firstLineHeight: meta=${mixedMeta.bounds} text=${mixedTextNode.bounds}",
                )
            }
        }
    }
}
