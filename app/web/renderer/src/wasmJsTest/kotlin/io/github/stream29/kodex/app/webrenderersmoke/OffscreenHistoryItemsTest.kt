@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.LocalActiveClipEventsTarget
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.HistoryReadFailure
import io.github.stream29.kodex.app.history.contract.item.*
import io.github.stream29.kodex.app.ui.UiTheme
import io.github.stream29.kodex.app.ui.compose.ComposeHistoryViewState
import io.github.stream29.kodex.app.ui.compose.CompactTextButton
import io.github.stream29.kodex.app.ui.compose.LocalHistoryNestingDepth
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryItemRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryListRenderer
import io.github.stream29.kodex.cli.history.*
import io.github.stream29.kodex.cli.historyindex.HistoryIndexNavigation
import io.github.stream29.kodex.cli.historyindex.HistoryIndexTarget
import io.github.stream29.kodex.cli.historyindex.LocalHistoryIndexNavigation
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.utils.applypatch.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.browser.document
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration
import kotlin.time.Instant
import org.w3c.dom.HTMLElement

val offscreenHistoryItemsTest by testSuite {
    test("history focus is local to its target and does not steal native drag selection or copy") { offscreenTest {
        val text = "Copy exactly this history text"
        val clipboardTarget = document.createElement("div") as HTMLElement
        var primary = Color.Unspecified
        var clicks = 0
        val scene = OffscreenScene.create {
            primary = MaterialTheme.colorScheme.primary
            CompositionLocalProvider(LocalActiveClipEventsTarget provides { clipboardTarget }) {
                val renderer = rememberComposeHistoryItemRenderer()
                val item = remember { ReasoningHistoryItemViewModel(0, Duration.ZERO, "") }
                renderer.Entry(item, 0) {
                    Column {
                        SelectionContainer { Text(text) }
                        CompactTextButton({ clicks++ }) { Text("Child action") }
                    }
                }
            }
        }
        fun row() = scene.nodes().single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History entry 0") == true
        }
        fun rowFocused() = row().config.getOrNull(SemanticsProperties.Focused) == true
        fun rowRing(): Boolean {
            val bounds = row().boundsInWindow
            return primary in scene.pixels(bounds.center.x.toInt(), bounds.top.toInt()..(bounds.top.toInt() + 1))
        }
        try {
            scene.settle { scene.hasText(text) }
            scene.requestFocus(row())
            scene.settle { rowFocused() }
            assertTrue(rowRing())
            scene.click("Child action")
            scene.settle { clicks == 1 && scene.overlayTextFocused("Child action") }
            assertFalse(rowFocused())
            assertFalse(rowRing(), "A focused descendant must not light the history row")

            val bounds = scene.text(text).boundsInWindow
            val start = Offset(bounds.left + 0.5f, bounds.center.y)
            val end = Offset(bounds.right - 0.5f, bounds.center.y)
            val pressed = PointerButtons(isPrimaryPressed = true)
            scene.scene.sendPointerEvent(PointerEventType.Press, start, buttons = pressed, button = PointerButton.Primary)
            scene.scene.sendPointerEvent(PointerEventType.Move, bounds.center, buttons = pressed)
            scene.scene.sendPointerEvent(PointerEventType.Move, end, buttons = pressed)
            scene.scene.sendPointerEvent(PointerEventType.Release, end, buttons = PointerButtons(), button = PointerButton.Primary)
            scene.settle { !scene.overlayTextFocused("Child action") }
            assertFalse(rowFocused(), "SelectionContainer, not the history row, owns drag focus")
            scene.key(Key.C, ctrl = true)
            assertEquals(text, dispatchHistoryCopy(clipboardTarget))
            assertEquals(1, clicks)
        } finally { scene.close() }
    } }

    test("built-in Reasoning keeps a plain Think row for blanks and toggles a nonblank summary") { offscreenTest {
        val withSummary = ReasoningHistoryItemViewModel(0, Duration.ZERO, "Recorded reasoning summary")
        val blank = ReasoningHistoryItemViewModel(1, Duration.ZERO, " ")
        val scene = OffscreenScene.create {
            val renderer = rememberComposeHistoryItemRenderer()
            HistoryItemContent(withSummary, renderer)
            HistoryItemContent(blank, renderer)
        }
        try {
            scene.settle { scene.hasText("Think") }
            fun disclosures() = scene.nodes().filter {
                it.config.getOrNull(SemanticsProperties.StateDescription) == "Collapsed" ||
                    it.config.getOrNull(SemanticsProperties.StateDescription) == "Expanded"
            }
            assertEquals("Collapsed", disclosures().single().config.getOrNull(SemanticsProperties.StateDescription))
            assertTrue(scene.hasText("Think: ${withSummary.summary}"))
            scene.assertNoHistoryMiddleDot()
            assertFalse(scene.hasText(withSummary.summary))
            scene.click("Think")
            scene.settle { !blank.expanded.value && !scene.hasText(withSummary.summary) }
            assertTrue(assertNotNull(disclosures().single().config.getOrNull(SemanticsActions.RequestFocus)?.action)())
            scene.key(Key.Enter)
            scene.settle { withSummary.expanded.value && scene.hasText(withSummary.summary) }
            assertEquals("Expanded", disclosures().single().config.getOrNull(SemanticsProperties.StateDescription))
            scene.key(Key.Enter)
            scene.settle { !withSummary.expanded.value && !scene.hasText(withSummary.summary) }
        } finally { scene.close() }
    } }

    for (dark in listOf(false, true)) for (withNavigation in listOf(false, true)) {
        val width = if (withNavigation) 180 else 520
        test("parent History keeps one subagent title and independent actions dark=$dark width=$width") { offscreenTest {
            val child = AgentId(37)
            val legacyChild = AgentId(38)
            val spawn = StableSubagentCreatedEvent(child, "Workspace Integration Reviewer", "**Read the report**")
            val completion = StableSubagentCompletedEvent(child)
            val legacy = StableSubagentCreatedEvent(legacyChild)
            val owner = IndexRenderFixture(listOf(4, 6))
            owner.window.value = owner.window.value.copy(
                revision = 2L,
                entries = owner.window.value.entries.map {
                    it.copy(createdChildAgentId = if (it.index == 4) child else legacyChild)
                },
            )
            val entered = mutableListOf<Pair<HistoryIndexTarget, AgentId>>()
            val navigation = if (withNavigation) HistoryIndexNavigation(owner, { target, id -> entered += target to id }) else null
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            val scene = OffscreenScene.create(width = width) {
                UiTheme {
                    MaterialTheme(colorScheme = scheme) {
                        CompositionLocalProvider(LocalHistoryIndexNavigation provides navigation) {
                            Column {
                                val renderer = rememberComposeHistoryItemRenderer()
                                renderer.Heading("Plain heading", HistoryTextStyle.Normal)
                                renderer.Collapsed("Tool reference", "completed", Duration.ZERO) {}
                                listOf(spawn, completion, legacy).forEachIndexed { i, event ->
                                    val item = remember(event) { object : MessageHistoryItemViewModel {
                                        override val index = i + 4
                                        override val state = MutableStateFlow(MessageHistoryItemState.Ready(event, (i + 2).seconds))
                                        override suspend fun readSubagentCreation(): IndexedAgentCommit? =
                                            if (event == completion) IndexedAgentCommit(4, spawn) else null
                                        override suspend fun readTimestamp(): Instant? = null
                                    } }
                                    HistoryItemContent(item, renderer)
                                }
                            }
                        }
                    }
                }
            }
            try {
                val title = "Subagent Workspace Integration Reviewer (#37) created"
                val completed = "Subagent Workspace Integration Reviewer (#37) completed"
                val unnamed = "Subagent #38 created"
                val disclosure = "Show prompt for $title"
                scene.settle { scene.hasDescription(disclosure) && scene.hasText(completed) && scene.hasText(unnamed) }
                fun texts() = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                fun layout(value: String): TextLayoutResult {
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(assertNotNull(scene.text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
                    return layouts.single()
                }
                val collapsed = layout(title)
                assertEquals(1, collapsed.lineCount)
                assertEquals(androidx.compose.ui.text.style.TextOverflow.Ellipsis, collapsed.layoutInput.overflow)
                val clipped = collapsed.isLineEllipsized(0) || collapsed.hasVisualOverflow ||
                    collapsed.getLineEnd(0, visibleEnd = true) < title.length
                assertEquals(withNavigation, clipped, "Collapsed title fits only without the narrow navigation controls")
                assertEquals(14.sp, collapsed.layoutInput.style.fontSize)
                assertEquals(21.sp, collapsed.layoutInput.style.lineHeight)
                assertEquals(FontWeight.SemiBold, collapsed.layoutInput.style.fontWeight)
                assertEquals(scheme.onSurface, collapsed.layoutInput.style.color)
                for ((plain, color) in listOf(completed to scheme.onSurfaceVariant, unnamed to scheme.onSurface)) {
                    val bounds = scene.text(plain).boundsInRoot
                    assertEquals(scene.text("Plain heading").boundsInRoot.left, bounds.left, absoluteTolerance = 1f)
                    val plainLayout = layout(plain)
                    assertEquals(1, plainLayout.lineCount)
                    assertEquals(14.sp, plainLayout.layoutInput.style.fontSize)
                    assertEquals(21.sp, plainLayout.layoutInput.style.lineHeight)
                    assertEquals(color, plainLayout.layoutInput.style.color)
                    assertFalse(scene.hasDescription("Show prompt for $plain"))
                }
                val titleBounds = scene.text(title).boundsInRoot
                assertEquals(scene.text("Tool reference").boundsInRoot.left, titleBounds.left, absoluteTolerance = 1f)
                assertEquals(1, texts().count { it == title })
                assertFalse(texts().any { "Spawn prompt" in it || "Read the report" in it })
                scene.assertNoHistoryMiddleDot()
                for ((label, elapsed) in listOf(title to " +2s", completed to " +3s", unnamed to " +4s")) {
                    val bounds = scene.text(label).boundsInRoot
                    val metadata = scene.text(elapsed).boundsInRoot
                    assertTrue(metadata.left >= bounds.right && metadata.top < bounds.bottom && metadata.bottom > bounds.top)
                    val elapsedStyle = layout(elapsed).layoutInput.style
                    assertEquals(12.sp, elapsedStyle.fontSize)
                    assertEquals("tnum", elapsedStyle.fontFeatureSettings)
                    assertEquals(scheme.onSurfaceVariant, elapsedStyle.color)
                }
                assertEquals(if (withNavigation) 3 else 0, texts().count { it == "Enter" })
                if (withNavigation) {
                    val button = scene.text("Enter").boundsInRoot
                    assertTrue(button.top < titleBounds.bottom && button.bottom > titleBounds.top)
                    assertTrue(button.left >= titleBounds.right && button.right <= scene.text(" +2s").boundsInRoot.left)
                    scene.click("Enter")
                    scene.settle { entered.size == 1 }
                    val (target, id) = entered.single()
                    assertSame(owner, target.viewModel)
                    assertEquals(4, target.index)
                    assertEquals(7L, target.generation)
                    assertEquals(2L, target.revision)
                    assertEquals(child, id)
                    assertTrue(owner.scrolled.isEmpty())
                    assertFalse(scene.hasText("Read the report"))
                }
                scene.clickDescription(disclosure)
                scene.settle { scene.hasText("Read the report") }
                assertEquals(1, texts().count { it == title })
                val expanded = layout(title)
                assertEquals(collapsed.layoutInput.style, expanded.layoutInput.style)
                if (withNavigation) assertTrue(expanded.lineCount > 1)
                assertTrue(scene.text("Read the report").boundsInRoot.top >= scene.text(title).boundsInRoot.bottom)
                val promptLayout = layout("Read the report").layoutInput
                assertTrue(promptLayout.style.fontWeight == FontWeight.Bold ||
                    promptLayout.text.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
                assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == "history-tool-detail-guide" })
                assertTrue(scene.hasText(completed))
                scene.assertNoHistoryMiddleDot()
                scene.clickDescription(disclosure)
                scene.settle { !scene.hasText("Read the report") }
                assertEquals(if (withNavigation) 1 else 0, entered.size)
            } finally { scene.close(); owner.close() }
        } }
    }

    for (outcome in listOf("legacy", "exited", "disconnected")) {
        test("terminal exit stays a single row and reveals the full command, outcome=$outcome") { offscreenTest {
            val grouped = outcome != "legacy"
            val command = "first\n" + "x".repeat(120) + "\nlast"
            val name = if (grouped) "检查作业 🧪 " + "long name".repeat(20) else "Inspect job"
            val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
            val (event, id, result) = when (outcome) {
                "legacy" -> Triple(StableTerminalExitedEvent(37, name, command, 0), "#37", "exit 0")
                "exited" -> Triple(
                    StableTerminalExitedEvent(terminalId = terminal, name = name, command = command, exitCode = 23),
                    terminal.value, "exit 23",
                )
                else -> Triple(
                    StableTerminalExitedEvent(
                        terminalId = terminal, name = name, command = command, status = StableTerminalExitedEvent.Status.Disconnected,
                    ),
                    terminal.value, "disconnected (exit code unknown)",
                )
            }
            val summary = "$name (terminal $id: $result)"
            val child = object : MessageHistoryItemViewModel {
                override val index = 4
                override val state = MutableStateFlow(
                    MessageHistoryItemState.Ready(event, Duration.ZERO),
                )
                override suspend fun readTimestamp(): Instant? = null
            }
            val group = object : WorkGroupHistoryItemViewModel {
                override val indexRange = child.index..child.index
                override val itemCount = 1
                override val state = MutableStateFlow<WorkGroupHistoryItemState>(WorkGroupHistoryItemState.Collapsed(Duration.ZERO))
                override fun expand() { state.value = WorkGroupHistoryItemState.Expanded(listOf(child), Duration.ZERO) }
                override fun collapse() { state.value = WorkGroupHistoryItemState.Collapsed(Duration.ZERO) }
            }
            val scene = OffscreenScene.create(width = 200) {
                HistoryItemContent(if (grouped) group else child, rememberComposeHistoryItemRenderer())
            }
            try {
                if (grouped) {
                    scene.settle { scene.hasDescription("History group: Take 1 action") }
                    assertFalse(scene.hasDescription(summary))
                    scene.clickDescription("History group: Take 1 action")
                }
                scene.settle { scene.hasDescription(summary) }
                val toggle = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(summary) == true
                }
                val status = if (outcome == "legacy") "completed" else "failed"
                assertEquals("$status; Collapsed", toggle.config.getOrNull(SemanticsProperties.StateDescription))
                val layouts = mutableListOf<TextLayoutResult>()
                assertTrue(assertNotNull(scene.text(summary).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
                assertEquals(1, layouts.single().lineCount)
                assertFalse(scene.hasText(name))
                assertFalse(scene.hasText(command))
                scene.clickDescription(summary)
                scene.settle { scene.hasText(command) && scene.hasText(name) }
                assertTrue(scene.hasText("Terminal: $id"))
                assertTrue(scene.hasText("Status: $result"))
                assertFalse(scene.hasDescription("History tool: $summary"))
                scene.clickDescription(summary)
                scene.settle { !scene.hasText(command) && !scene.hasText(name) }
            } finally { scene.close() }
        } }
    }

    test("message commit keeps an actionable disclosure while loading or retrying, but a leaf has none") { offscreenTest {
        val failed = MessageCommitHistoryItemState.Failed(HistoryReadFailure(IllegalStateException("fixture failure")))
        val loading = Job()
        val item = object : MessageCommitHistoryItemViewModel {
            override val commitIndex = 4
            override val message = "Progress note\nSecond line"
            override val workItemCount = 1
            override val elapsed = 2.seconds
            override val state = MutableStateFlow<MessageCommitHistoryItemState>(failed)
            override fun toggle() {
                state.value = when (state.value) {
                    failed -> MessageCommitHistoryItemState.Expanding(loading)
                    is MessageCommitHistoryItemState.Expanding -> {
                        loading.cancel()
                        MessageCommitHistoryItemState.Collapsed
                    }
                    else -> error("Unexpected fixture toggle")
                }
            }
        }
        val leaf = object : MessageCommitHistoryItemViewModel by item {
            override val commitIndex = 5
            override val message = "No actions were recorded\nFull leaf note"
            override val workItemCount = 0
            override val elapsed = Duration.ZERO
            override val state = MutableStateFlow<MessageCommitHistoryItemState>(MessageCommitHistoryItemState.Leaf)
            override fun toggle() = error("A leaf has no toggle")
        }
        val scene = OffscreenScene.create {
            val renderer = rememberComposeHistoryItemRenderer()
            HistoryItemContent(item, renderer)
            HistoryItemContent(leaf, renderer)
        }
        try {
            val description = "History commit: ${item.message}"
            val error = "Could not load commit actions: fixture failure"
            scene.settle { scene.hasText(error) }
            val failedHeading = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
            }
            val collapsedMessage = "Progress note Second line"
            assertTrue(failedHeading.boundsInRoot.bottom <= scene.text(error).boundsInRoot.top)
            assertTrue(scene.hasText(collapsedMessage))
            assertTrue(scene.hasText(leaf.message))
            assertTrue(scene.hasText("1 action +2s"))
            assertFalse(scene.hasDescription("History commit: ${leaf.message}"))
            assertFalse(scene.hasText("(0 actions)"))
            assertFalse(scene.hasText("+0s"))
            assertTrue(scene.hasText("Retry"))
            assertEquals(2, scene.nodes().count { it.config.getOrNull(SemanticsActions.OnClick) != null })
            scene.clickDescription(description)
            scene.awaitAnimatedState(description, "Loading")
            val loadingFrame = scene.frame()
            repeat(10) { scene.advance() }
            assertFalse(loadingFrame.contentEquals(scene.frame()), "The loading disclosure must animate.")
            assertTrue(scene.nodes().none { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { "Loading…" in it.text }
            })
            assertTrue(scene.hasText("1 action +2s"))
            assertTrue(scene.hasText(collapsedMessage))
            scene.assertNoHistoryMiddleDot()
            scene.clickDescription(description)
            scene.settle { loading.isCancelled && scene.hasText("1 action +2s") }
            assertIs<MessageCommitHistoryItemState.Collapsed>(item.state.value)
        } finally {
            scene.close()
            loading.cancel()
        }
    } }

    for (dark in listOf(false, true)) for (fontScale in listOf(1f, 1.5f)) {
        test("commit transitions keep row geometry and show only applicable metadata dark=$dark font=$fontScale") { offscreenTest {
            val item = object : MessageCommitHistoryItemViewModel {
                override val commitIndex = 1
                override val message = "Step"
                override val workItemCount = 2
                override val elapsed = 2.seconds
                override val state = MutableStateFlow<MessageCommitHistoryItemState>(MessageCommitHistoryItemState.Leaf)
                override fun toggle() = Unit
            }
            var depth by mutableStateOf(0)
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            val scene = OffscreenScene.create(width = 550, height = 220) {
                UiTheme {
                    MaterialTheme(colorScheme = scheme) {
                        CompositionLocalProvider(LocalDensity provides Density(1f, fontScale), LocalHistoryNestingDepth provides depth) {
                            Column(Modifier.fillMaxWidth()) {
                                Box(Modifier.fillMaxWidth().testTag("commit-geometry-row")) {
                                    HistoryItemContent(item, rememberComposeHistoryItemRenderer())
                                }
                            }
                        }
                    }
                }
            }
            val phases = listOf(
                Triple(MessageCommitHistoryItemState.Leaf, null, null),
                Triple(MessageCommitHistoryItemState.Open(hasLiveTail = true), "Expanded", null),
                Triple(MessageCommitHistoryItemState.Open(pendingWorkCount = 1, hasLiveTail = true), "Expanded", "1 action"),
                Triple(MessageCommitHistoryItemState.Open(committedWorkCount = 1, pendingWorkCount = 1, elapsed = 2.seconds), "Expanded", "2 actions +2s"),
                Triple(MessageCommitHistoryItemState.Open(expanded = false, committedWorkCount = 2, elapsed = 2.seconds), "Collapsed", "2 actions +2s"),
                Triple(MessageCommitHistoryItemState.Collapsed, "Collapsed", "2 actions +2s"),
                Triple(MessageCommitHistoryItemState.Expanded(listOf(
                    ReasoningHistoryItemViewModel(3, Duration.ZERO), ReasoningHistoryItemViewModel(2, Duration.ZERO),
                )), "Expanded", "2 actions +2s"),
            )
            try {
                fun tag(value: String) = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.TestTag) == value
                }
                fun heading() = scene.nodes().singleOrNull {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History commit: Step") == true
                }
                for (nestedDepth in 0..1) {
                    depth = nestedDepth
                    var leafHeight = 0f
                    for ((state, disclosure, metadata) in phases) {
                        item.state.value = state
                        val marker = if (disclosure == null) "history-message-commit-leaf-marker" else "history-message-commit-disclosure"
                        scene.settle {
                            scene.hasText(item.message) && heading()?.config?.getOrNull(SemanticsProperties.StateDescription) == disclosure &&
                                (metadata == null || scene.hasText(metadata)) &&
                                scene.nodes().any { it.config.getOrNull(SemanticsProperties.TestTag) == marker &&
                                    it.boundsInRoot.center.x >= 14f + 16f * nestedDepth - 1f }
                        }
                        val root = tag("commit-geometry-row").boundsInRoot
                        val indicator = tag(marker).boundsInRoot
                        val text = scene.text(item.message)
                        assertEquals(14f + 16f * nestedDepth, indicator.center.x - root.left, 1f)
                        assertEquals(24f + 16f * nestedDepth, text.boundsInRoot.left - root.left, 1f)
                        val height = heading()?.boundsInRoot?.height ?: root.height
                        if (disclosure == null) leafHeight = height
                        assertEquals(leafHeight, height, 1f)
                        if (fontScale == 1f) assertEquals(32f, height, 1f) else assertTrue(height >= 32f)
                        val labels = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                            .map { it.text }.filter { "action" in it }
                        assertEquals(listOfNotNull(metadata), labels)
                        val layout = mutableListOf<TextLayoutResult>()
                        assertTrue(assertNotNull(text.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layout))
                        assertEquals(FontWeight.Bold, layout.single().layoutInput.style.fontWeight)
                        assertEquals(fontScale, layout.single().layoutInput.density.fontScale)
                        scene.assertNoHistoryMiddleDot()
                    }
                }
            } finally { scene.close() }
        } }

        test("commit title keeps bold body typography and keyboard focus at 560dp dark=$dark font=$fontScale") { offscreenTest {
            val message = "Short\nSecond line"
            val foldedMessage = "Short Second line"
            val description = "History commit: $message"
            val item = object : MessageCommitHistoryItemViewModel {
                override val commitIndex = 1
                override val message = message
                override val workItemCount = 1
                override val elapsed = 2.seconds
                override val state = MutableStateFlow<MessageCommitHistoryItemState>(MessageCommitHistoryItemState.Collapsed)
                override fun toggle() = error("The heading receives its own toggle callback")
            }
            var disclosure by mutableStateOf<HistoryDisclosureState?>(null)
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            var bodySize = 0.sp
            var metadataSize = 0.sp
            val scene = OffscreenScene.create(width = 560) {
                UiTheme {
                    MaterialTheme(colorScheme = scheme) {
                        CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                            bodySize = MaterialTheme.typography.bodyLarge.fontSize
                            metadataSize = MaterialTheme.typography.bodySmall.fontSize
                            rememberComposeHistoryItemRenderer().MessageCommitHeading(item, disclosure) {
                                disclosure = if (disclosure == HistoryDisclosureState.Expanded) {
                                    HistoryDisclosureState.Collapsed
                                } else {
                                    HistoryDisclosureState.Expanded
                                }
                            }
                        }
                    }
                }
            }
            try {
                fun heading() = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
                }
                fun layout(value: String): TextLayoutResult = mutableListOf<TextLayoutResult>().also { result ->
                    assertTrue(assertNotNull(scene.text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(result))
                }.single()
                fun checkTitle(expectedText: String): TextLayoutResult = layout(expectedText).also {
                    assertEquals(bodySize, it.layoutInput.style.fontSize)
                    assertEquals(FontWeight.Bold, it.layoutInput.style.fontWeight)
                    assertEquals(scheme.onSurface, it.layoutInput.style.color)
                    assertEquals(fontScale, it.layoutInput.density.fontScale)
                }
                scene.settle { scene.hasText(message) }
                assertEquals(2, checkTitle(message).lineCount)
                assertFalse(scene.hasDescription(description))
                assertFalse(scene.hasText("1 action +2s"))

                disclosure = HistoryDisclosureState.Collapsed
                scene.settle { scene.hasDescription(description) && scene.hasText(foldedMessage) }
                val collapsed = checkTitle(foldedMessage)
                assertEquals(1, collapsed.lineCount)
                assertEquals(1, collapsed.layoutInput.maxLines)
                assertEquals(TextOverflow.Ellipsis, collapsed.layoutInput.overflow)
                assertFalse(collapsed.hasVisualOverflow)
                assertFalse(collapsed.isLineEllipsized(0))
                val metadata = layout("1 action +2s")
                assertEquals(metadataSize, metadata.layoutInput.style.fontSize)
                assertEquals("tnum", metadata.layoutInput.style.fontFeatureSettings)
                assertEquals(scheme.onSurfaceVariant, metadata.layoutInput.style.color)

                scene.key(Key.Tab)
                scene.settle { heading().config.getOrNull(SemanticsProperties.Focused) == true }
                scene.key(Key.Spacebar)
                scene.settle { heading().config.getOrNull(SemanticsProperties.StateDescription) == "Expanded" }
                assertEquals(true, heading().config.getOrNull(SemanticsProperties.Focused))
                val expanded = checkTitle(message)
                assertEquals(2, expanded.lineCount)
                assertEquals(message, expanded.layoutInput.text.text)
                assertFalse(expanded.hasVisualOverflow)
                scene.key(Key.Enter)
                scene.settle { heading().config.getOrNull(SemanticsProperties.StateDescription) == "Collapsed" }
                assertEquals(true, heading().config.getOrNull(SemanticsProperties.Focused))
                assertEquals(1, checkTitle(foldedMessage).lineCount)
                scene.assertNoHistoryMiddleDot()
            } finally { scene.close() }
        } }
    }

    test("Think and message commit share single-line collapsed preview layout across wide and narrow viewports") { offscreenTest {
        val multilineSummary = "Short first\r\nSecond part\nThird part\rFourth part"
        val foldedMultilineSummary = "Short first Second part Third part Fourth part"
        val longUnwrappedSummary = "Verify single line preview without premature 120-char truncation " +
            "so a wide viewport keeps the full summary visible all the way to the trailing marker END_MARKER"
        assertTrue(longUnwrappedSummary.length > 140)
        val thinkMultiline = object : ReasoningHistoryItemViewModel {
            override val index = 10
            override val summary = multilineSummary
            override val elapsed = 3.seconds
            override val expanded = MutableStateFlow(false)
            override fun toggleExpanded() { expanded.value = !expanded.value }
        }
        val thinkLong = object : ReasoningHistoryItemViewModel {
            override val index = 11
            override val summary = longUnwrappedSummary
            override val elapsed = 4.seconds
            override val expanded = MutableStateFlow(false)
            override fun toggleExpanded() { expanded.value = !expanded.value }
        }
        val commitChild = object : ReasoningHistoryItemViewModel {
            override val index = 99
            override val summary = "Child reasoning step"
            override val elapsed = 1.seconds
            override val expanded = MutableStateFlow(false)
            override fun toggleExpanded() = Unit
        }
        val commitMultiline = object : MessageCommitHistoryItemViewModel {
            override val commitIndex = 12
            override val message = "Step one\r\nStep two\nStep three\rStep four"
            override val workItemCount = 2
            override val elapsed = 5.seconds
            override val state = MutableStateFlow<MessageCommitHistoryItemState>(MessageCommitHistoryItemState.Collapsed)
            override fun toggle() {
                state.value = if (state.value is MessageCommitHistoryItemState.Expanded) {
                    MessageCommitHistoryItemState.Collapsed
                } else {
                    MessageCommitHistoryItemState.Expanded(listOf(commitChild))
                }
            }
        }
        val commitLong = object : MessageCommitHistoryItemViewModel {
            override val commitIndex = 13
            override val message = "Long single line commit message without any line breaks " +
                "that must fit without ellipsis when wide and ellipsize when narrow TAIL_TAG"
            override val workItemCount = 1
            override val elapsed = 6.seconds
            override val state = MutableStateFlow<MessageCommitHistoryItemState>(MessageCommitHistoryItemState.Collapsed)
            override fun toggle() = Unit
        }
        fun OffscreenScene.textLayout(value: String): TextLayoutResult = mutableListOf<TextLayoutResult>().also { result ->
            assertTrue(assertNotNull(text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(result))
        }.single()

        // Wide viewport: explicit newlines fold into spaces without ellipsis; >120 chars are not truncated
        val wide = OffscreenScene.create(width = 1600) {
            UiTheme {
                val renderer = rememberComposeHistoryItemRenderer()
                HistoryItemContent(thinkMultiline, renderer)
                HistoryItemContent(thinkLong, renderer)
                HistoryItemContent(commitMultiline, renderer)
                HistoryItemContent(commitLong, renderer)
            }
        }
        try {
            val expectedThinkMultiline = "Think: $foldedMultilineSummary"
            val expectedThinkLong = "Think: $longUnwrappedSummary"
            val expectedCommitMultiline = "Step one Step two Step three Step four"
            wide.settle { wide.hasText(expectedThinkMultiline) && wide.hasText(expectedThinkLong) && wide.hasText(expectedCommitMultiline) }

            for (preview in listOf(expectedThinkMultiline, expectedThinkLong, expectedCommitMultiline, commitLong.message)) {
                val tl = wide.textLayout(preview)
                assertEquals(1, tl.lineCount, preview)
                assertEquals(1, tl.layoutInput.maxLines, preview)
                assertEquals(TextOverflow.Ellipsis, tl.layoutInput.overflow, preview)
                assertFalse(tl.isLineEllipsized(0), "Wide viewport should fit without ellipsis: $preview")
                assertFalse(tl.hasVisualOverflow, "Wide viewport should not overflow: $preview")
            }
            assertTrue(wide.hasText(" +3s"))
            assertTrue(wide.hasText("2 actions +5s"))

            // Expand Think -> heading becomes "Think" and full summary renders below; re-collapse restores single-line preview
            thinkMultiline.toggleExpanded()
            wide.settle("think expanded") {
                wide.hasText("Think") && !wide.hasText(expectedThinkMultiline) && wide.nodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
                        "Short first" in it.text && "Fourth part" in it.text && !it.text.startsWith("Think:")
                    }
                }
            }
            thinkMultiline.toggleExpanded()
            wide.settle("think re-collapsed") { wide.hasText(expectedThinkMultiline) && !wide.hasText("Think") }

            // Expand commit -> full multiline text renders; re-collapse restores single-line preview
            commitMultiline.toggle()
            wide.settle { wide.hasText(commitMultiline.message) }
            val expandedCommit = wide.textLayout(commitMultiline.message)
            assertEquals(Int.MAX_VALUE, expandedCommit.layoutInput.maxLines)
            assertTrue(expandedCommit.lineCount >= 3, "Expanded commit must render multiline: ${expandedCommit.lineCount}")
            commitMultiline.toggle()
            wide.settle { wide.hasText(expectedCommitMultiline) }
            assertEquals(1, wide.textLayout(expectedCommitMultiline).lineCount)
        } finally {
            wide.close()
        }

        // Narrow viewport: both multiline and long unwrapped stay 1 line and ellipsize
        val narrow = OffscreenScene.create(width = 240) {
            UiTheme {
                val renderer = rememberComposeHistoryItemRenderer()
                HistoryItemContent(thinkMultiline, renderer)
                HistoryItemContent(thinkLong, renderer)
                HistoryItemContent(commitMultiline, renderer)
                HistoryItemContent(commitLong, renderer)
            }
        }
        try {
            val expectedThinkMultiline = "Think: $foldedMultilineSummary"
            val expectedThinkLong = "Think: $longUnwrappedSummary"
            val expectedCommitMultiline = "Step one Step two Step three Step four"
            narrow.settle { narrow.hasText(expectedThinkMultiline) && narrow.hasText(expectedCommitMultiline) }
            for (preview in listOf(expectedThinkMultiline, expectedThinkLong, expectedCommitMultiline, commitLong.message)) {
                val tl = narrow.textLayout(preview)
                assertEquals(1, tl.lineCount, preview)
                assertTrue(tl.isLineEllipsized(0) || tl.hasVisualOverflow, "Narrow viewport should ellipsize: $preview")
            }
        } finally {
            narrow.close()
        }
    } }

    for (dark in listOf(false, true)) {
        for (status in listOf("failed", "running", "streaming", "starting", "in_progress", "inprogress", "completed")) {
            test("lazy collapsed tool uses status color for title and elapsed dark=$dark status=$status") { offscreenTest {
                val scheme = if (dark) darkColorScheme() else lightColorScheme()
                val scene = OffscreenScene.create(width = 360) {
                    MaterialTheme(colorScheme = scheme) {
                        rememberComposeHistoryItemRenderer().Collapsed(
                            "Lazy tool", status, 123.milliseconds,
                        ) {}
                    }
                }
                try {
                    scene.settle { scene.hasText("Lazy tool") }
                    val expectedTitle = when (status) {
                        "failed" -> scheme.error
                        "completed" -> scheme.onSurface
                        else -> scheme.tertiary
                    }
                    val expectedElapsed = when (status) {
                        "failed" -> scheme.error
                        "completed" -> scheme.onSurfaceVariant
                        else -> scheme.tertiary
                    }
                    for ((text, expected) in listOf(
                        "Lazy tool" to expectedTitle,
                        123.milliseconds.historyElapsedSuffix() to expectedElapsed,
                    )) {
                        val layouts = mutableListOf<TextLayoutResult>()
                        assertTrue(assertNotNull(scene.text(text).config.getOrNull(
                            SemanticsActions.GetTextLayoutResult,
                        )?.action)(layouts))
                        assertEquals(expected, layouts.single().layoutInput.style.color, text)
                    }
                    assertEquals(1, scene.nodes().count {
                        it.config.getOrNull(SemanticsProperties.TestTag) == "history-tool-disclosure-Collapsed"
                    })
                } finally { scene.close() }
            } }
        }
    }
    for (width in listOf(180, 360)) for (dark in listOf(false, true)) {
        test("running patch title keeps status and typography on expansion width=$width dark=$dark") { offscreenTest {
            val diff = Patch("", listOf(AddFileHunk("folder/进行中.txt", "line")))
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            val scene = OffscreenScene.create(width = width) {
                MaterialTheme(colorScheme = scheme) {
                    val renderer = rememberComposeHistoryItemRenderer()
                    renderer.Text("Patch body reference", HistoryTextStyle.Normal)
                    HistoryEventContent(PendingPatch("pending-patch", diff = diff), renderer)
                }
            }
            try {
                val title = "Editing 进行中.txt"
                scene.settle { scene.hasDescription("History tool: $title") }
                fun layout(value: String): TextLayoutResult {
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(assertNotNull(scene.text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
                    return layouts.single()
                }
                val before = layout(title).layoutInput.style
                assertTrue(before.fontSize.value >= layout("Patch body reference").layoutInput.style.fontSize.value)
                assertTrue((before.fontWeight?.weight ?: 0) >= FontWeight.SemiBold.weight)
                assertEquals(scheme.tertiary, before.color)
                scene.clickDescription("History tool: $title")
                scene.settle { scene.hasText("+ line") }
                val after = layout(title).layoutInput.style
                assertEquals(before.fontSize, after.fontSize)
                assertEquals(before.fontWeight, after.fontWeight)
                assertEquals(before.color, after.color)
            } finally { scene.close() }
        } }
    }
    for (width in listOf(180, 360)) for (scale in listOf(1f, 1.5f))
        for (dark in listOf(false, true)) for (failed in listOf(false, true)) {
            test("patch title stays prominent through actual item expansion width=$width scale=$scale dark=$dark failed=$failed") { offscreenTest {
                val filename = "long-漢字-name.txt"
                val path = "folder/$filename"
                val diff = Patch("", listOf(AddFileHunk(path, "  内容 α")))
                val result = if (failed) StablePatchToolExecutionResult.Failure("fixture failure")
                    else StablePatchToolExecutionResult.Success(PatchApplyResult(PatchAffectedPaths(listOf(path), emptyList(), emptyList())))
                val event = StablePatch("patch-style", diff = diff, result = result)
                val header = PatchHistoryItemHeader(PatchHistoryItemTarget.SingleFile(filename),
                    if (failed) PatchHistoryItemStatus.Failed else PatchHistoryItemStatus.Completed, 0.milliseconds)
                val states = MutableStateFlow<PatchHistoryItemState>(PatchHistoryItemState.Collapsed(header))
                val item = object : PatchHistoryItemViewModel {
                    override val index = 1
                    override val state = states
                    override fun expand() { states.value = PatchHistoryItemState.Expanded(header, event) }
                    override fun collapse() { states.value = PatchHistoryItemState.Collapsed(header) }
                }
                val title = "${if (failed) "Failed to edit" else "Edit"} $filename"
                val scheme = if (dark) darkColorScheme() else lightColorScheme()
                val scene = OffscreenScene.create(width = width, height = 1800) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                        MaterialTheme(colorScheme = scheme) {
                            val renderer = rememberComposeHistoryItemRenderer()
                            renderer.Text("Patch body reference", HistoryTextStyle.Normal)
                            HistoryItemContent(item, renderer)
                        }
                    }
                }
                try {
                    scene.settle { scene.hasDescription("Expand History item: $title") }
                    fun layout(value: String): TextLayoutResult {
                        val layouts = mutableListOf<TextLayoutResult>()
                        assertTrue(assertNotNull(scene.text(value).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
                        return layouts.single()
                    }
                    val reference = layout("Patch body reference").layoutInput.style
                    val collapsed = layout(title).layoutInput.style
                    assertTrue(collapsed.fontSize.value >= reference.fontSize.value, "Collapsed title must not be smaller than body")
                    assertTrue((collapsed.fontWeight?.weight ?: 0) >= FontWeight.SemiBold.weight, "Collapsed title must be prominent")
                    assertEquals(if (failed) scheme.error else scheme.onSurface, collapsed.color)
                    val node = scene.nodes().first {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Expand History item: $title") == true
                    }
                    assertTrue(assertNotNull(node.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
                    scene.key(Key.Enter)
                    scene.settle { scene.hasText("A $path") && scene.hasText("+   内容 α") }
                    val expanded = layout(title).layoutInput.style
                    val body = layout("+   内容 α").layoutInput.style
                    assertEquals(collapsed.fontSize, expanded.fontSize)
                    assertEquals(collapsed.fontWeight, expanded.fontWeight)
                    assertEquals(collapsed.color, expanded.color)
                    assertTrue(expanded.fontSize.value >= body.fontSize.value)
                    assertEquals(scheme.tertiary, body.color)
                    if (failed) assertTrue(scene.hasText("Error: fixture failure"))
                    scene.key(Key.Enter)
                    scene.settle { scene.hasDescription("Expand History item: $title") }
                } finally { scene.close() }
            } }
        }
    for (width in listOf(120, 360)) for (scale in listOf(1f, 1.5f)) {
        test("turn marker preserves duration and compact secondary text size width=$width scale=$scale") { offscreenTest {
            val scene = OffscreenScene.create(width = width) {
                CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                    val renderer = rememberComposeHistoryItemRenderer()
                    renderer.Text("Body reference", HistoryTextStyle.Normal)
                    renderer.TurnMarker(1500.microseconds)
                    renderer.TurnMarker(Duration.INFINITE)
                }
            }
            try {
                scene.settle { scene.hasText("Body reference") }
                assertTrue(scene.hasText("Worked for 2ms"))
                assertTrue(scene.hasText("Worked for Infinity"))
                assertFalse(scene.hasText("---Worked for 2ms---"), "Terminal decoration must not be present")
                val dividers = scene.nodes().filter {
                    it.config.getOrNull(SemanticsProperties.TestTag) == "history-turn-divider"
                }
                assertEquals(2, dividers.size)
                assertTrue(dividers.all { it.boundsInRoot.width > 0f && it.boundsInRoot.height > 0f })
                fun layout(value: String): TextLayoutResult {
                    val results = mutableListOf<TextLayoutResult>()
                    assertTrue(assertNotNull(scene.text(value).config.getOrNull(
                        SemanticsActions.GetTextLayoutResult,
                    )?.action)(results))
                    return results.single()
                }
                val body = layout("Body reference")
                val marker = layout("Worked for 2ms")
                assertEquals(12.sp, marker.layoutInput.style.fontSize)
                assertTrue(marker.layoutInput.style.fontSize < body.layoutInput.style.fontSize)
                assertFalse(marker.hasVisualOverflow, "Marker overflow: ${marker.size}, lines=${marker.lineCount}")
            } finally { scene.close() }
        } }
    }
    test("stored assistant marker remains after its message and before the next entry") { offscreenTest {
        fun message(index: Int, text: String, turn: Duration?) = object : MessageHistoryItemViewModel {
            override val index = index
            override val state = MutableStateFlow<MessageHistoryItemState>(
                MessageHistoryItemState.Ready(
                    StableAssistantMessage(listOf(ContentItem.OutputText(text))),
                    elapsed = 1.milliseconds,
                    turnDuration = turn,
                ),
            )
            override suspend fun readTimestamp(): Instant? = null
        }
        val first = message(1, "FIRST_MARKER_BODY", 1500.microseconds)
        val second = message(2, "SECOND_MARKER_BODY", null)
        val scene = OffscreenScene.create(width = 360) {
            val renderer = rememberComposeHistoryItemRenderer()
            HistoryItemContent(first, renderer)
            HistoryItemContent(second, renderer)
        }
        try {
            scene.settle { scene.hasText("SECOND_MARKER_BODY") }
            val firstBounds = scene.text("FIRST_MARKER_BODY").boundsInRoot
            val markerBounds = scene.text("Worked for 2ms").boundsInRoot
            val secondBounds = scene.text("SECOND_MARKER_BODY").boundsInRoot
            assertTrue(firstBounds.bottom <= markerBounds.top)
            assertTrue(markerBounds.bottom <= secondBounds.top)
            assertEquals(1, scene.nodes().count {
                it.config.getOrNull(SemanticsProperties.TestTag) == "history-turn-divider"
            })
        } finally { scene.close() }
    } }
    test("group loading keeps its title separate from the disclosure and remains actionable") { offscreenTest {
        val group = object : WorkGroupHistoryItemViewModel {
            override val indexRange = 1..1
            override val itemCount = 1
            override val state = MutableStateFlow<WorkGroupHistoryItemState>(WorkGroupHistoryItemState.Collapsed(1.milliseconds))
            override fun expand() {}
            override fun collapse() {}
        }
        var clicks = 0
        val scene = OffscreenScene.create {
            rememberComposeHistoryItemRenderer().GroupHeading(
                group, "> literal title", 1.milliseconds, HistoryDisclosureState.Loading,
            ) { clicks++ }
        }
        try {
            scene.awaitAnimatedState("History group: > literal title", "Loading")
            val node = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History group: > literal title") == true
            }
            assertEquals("Loading", node.config.getOrNull(SemanticsProperties.StateDescription))
            assertTrue(scene.hasText("> literal title"))
            scene.clickDescription("History group: > literal title")
            assertEquals(1, clicks)
        } finally { scene.close() }
    } }

    test("history headings wrap without losing Unicode and group actions are more compact") { offscreenTest {
        val title = "完整标题与 Unicode café " .repeat(8)
        val group = object : WorkGroupHistoryItemViewModel {
            override val indexRange = 1..2
            override val itemCount = 2
            override val state = MutableStateFlow<WorkGroupHistoryItemState>(WorkGroupHistoryItemState.Collapsed(1.milliseconds))
            override fun expand() {}
            override fun collapse() {}
        }
        val scene = OffscreenScene.create(width = 280) {
            val renderer = rememberComposeHistoryItemRenderer()
            renderer.ItemHeading(title, 1.milliseconds, HistoryTextStyle.Normal)
            renderer.GroupHeading(group, "Take 2 actions", 1.milliseconds, HistoryDisclosureState.Collapsed) {}
            TextButton({}, Modifier.fillMaxWidth()) { Text("Baseline") }
        }
        try {
            scene.settle { scene.hasText(title) && scene.hasText("Baseline") }
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(assertNotNull(scene.text(title).config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
            assertTrue(layouts.single().lineCount > 1)
            assertFalse(layouts.single().hasVisualOverflow)
            val compact = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History group: Take 2 actions") == true
            }
            assertEquals("Collapsed", compact.config.getOrNull(SemanticsProperties.StateDescription))
            assertFalse(scene.hasText("> Take 2 actions"))
            assertFalse(scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("history-tool-disclosure-") == true
            }, "Work Group must retain its own indicator")
            val baseline = scene.nodes().first {
                it.config.getOrNull(SemanticsActions.OnClick) != null &&
                    it.children.any { child -> child.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Baseline" } == true }
            }
            assertTrue(compact.boundsInRoot.height < baseline.boundsInRoot.height)
        } finally { scene.close() }
    } }

    test("real folded WorkGroup mounts exact children and controlled tool/Patch expansion") { offscreenTest {
        val stored = InMemoryKodexAgentStorage.empty()
        stored.commit(
            StableUserMessage(listOf(ContentItem.InputText("First message"))),
            timestamp = Instant.fromEpochMilliseconds(1_000L),
        )
        stored.commit(
            StableFallbackJsonTool("demo", name = "demo", arguments = JsonObject(emptyMap()), result = JsonPrimitive("Full tool output")),
            timestamp = Instant.fromEpochMilliseconds(2_000L),
        )
        stored.commit(
            StablePatch(
                "patch", diff = Patch("", listOf(AddFileHunk("new.txt", "line"))),
                result = StablePatchToolExecutionResult.Failure("cannot apply"),
            ),
            timestamp = Instant.fromEpochMilliseconds(3_000L),
        )
        stored.commit(
            StableUserMessage(listOf(ContentItem.InputText("Latest message"))),
            timestamp = Instant.fromEpochMilliseconds(4_000L),
        )
        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val model = createAgentHistoryViewModel(
            AgentHistorySource(stored, MutableStateFlow(4)),
            owner, MutableStateFlow(false),
        )
        var scene: OffscreenScene? = null
        try {
            withTimeout(5_000) { model.loadState.first { it == AgentHistoryLoadState.Ready } }
            val window = model.historyItems.value
            val items = List(window.size) { window[it] }
            val group = items.filterIsInstance<WorkGroupHistoryItemViewModel>().single()
            val seen = mutableMapOf<Int, HistoryItemViewModel>()
            val rendered = OffscreenScene.create {
                val graphical = rememberComposeHistoryItemRenderer()
                val renderer = object : HistoryItemRenderer by graphical {
                    @Composable override fun Entry(item: HistoryItemViewModel, storageIndex: Int, content: @Composable () -> Unit) {
                        seen[storageIndex] = item
                        graphical.Entry(item, storageIndex, content)
                    }
                }
                renderer.Frame { items.forEach { HistoryItemContent(it, renderer) } }
            }.also { scene = it }
            rendered.settle { rendered.hasDescription("History group: Take 2 actions") }
            assertFalse(rendered.hasDescription("Expand History item: demo"))
            rendered.clickDescription("History group: Take 2 actions")
            rendered.settle { rendered.hasDescription("Expand History item: demo") &&
                rendered.hasDescription("Expand History item: Failed to edit new.txt") }
            assertEquals(2, rendered.nodes().count {
                it.config.getOrNull(SemanticsProperties.TestTag) == "history-tool-disclosure-Collapsed"
            })
            val children = assertIs<WorkGroupHistoryItemState.Expanded>(group.state.value).children
            assertTrue(rendered.nodes().any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History group: Take 2 actions") == true &&
                    it.config.getOrNull(SemanticsProperties.StateDescription) == "Expanded"
            })
            val headingBottom = rendered.text("Take 2 actions").boundsInRoot.bottom
            val demoTop = rendered.text("demo").boundsInRoot.top
            val patchTop = rendered.text("Failed to edit new.txt").boundsInRoot.top
            assertTrue(headingBottom <= demoTop + 1f && demoTop < patchTop,
                "Expected group heading ($headingBottom) <= older demo ($demoTop) < newer patch ($patchTop)")
            children.forEach { assertSame(it, seen[it.index]) }
            val tool = children.filterIsInstance<ToolHistoryItemViewModel>().single()
            val patch = children.filterIsInstance<PatchHistoryItemViewModel>().single()
            val collapsedTool = rendered.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Expand History item: demo") == true
            }
            assertTrue(assertNotNull(collapsedTool.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            rendered.key(Key.Spacebar)
            rendered.settle { rendered.hasDescription("History tool: demo") && rendered.hasText("Result") }
            rendered.key(Key.Spacebar)
            rendered.settle { rendered.hasDescription("Expand History item: demo") }
            assertIs<ToolHistoryItemState.Collapsed>(tool.state.value)
            rendered.clickDescription("Expand History item: demo")
            rendered.settle { rendered.hasDescription("History tool: demo") && rendered.hasText("Result") }
            assertIs<ToolHistoryItemState.Expanded>(tool.state.value)
            rendered.click("Result")
            rendered.settle { rendered.hasText("Full tool output") }
            assertFalse(rendered.hasText("Result: Full tool output"))
            rendered.clickDescription("History tool: demo")
            rendered.settle { rendered.hasDescription("Expand History item: demo") }
            assertIs<ToolHistoryItemState.Collapsed>(tool.state.value)
            assertFalse(rendered.hasText("Full tool output"))
            rendered.clickDescription("Expand History item: Failed to edit new.txt")
            rendered.settle { rendered.hasText("Error: cannot apply") }
            assertIs<PatchHistoryItemState.Expanded>(patch.state.value)
            rendered.clickDescription("History tool: Failed to edit new.txt")
            rendered.settle { rendered.hasDescription("Expand History item: Failed to edit new.txt") }
            assertIs<PatchHistoryItemState.Collapsed>(patch.state.value)
            val collapsedPatch = rendered.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)
                    ?.contains("Expand History item: Failed to edit new.txt") == true
            }
            assertTrue(assertNotNull(collapsedPatch.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            rendered.key(Key.Enter)
            rendered.settle { rendered.hasText("Error: cannot apply") }
            rendered.key(Key.Enter)
            rendered.settle { rendered.hasDescription("Expand History item: Failed to edit new.txt") }
            assertIs<PatchHistoryItemState.Collapsed>(patch.state.value)
            rendered.clickDescription("History group: Take 2 actions")
            rendered.settle { rendered.hasDescription("History group: Take 2 actions") &&
                rendered.nodes().any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History group: Take 2 actions") == true &&
                    it.config.getOrNull(SemanticsProperties.StateDescription) == "Collapsed" } }
            assertIs<WorkGroupHistoryItemState.Collapsed>(group.state.value)
            assertFalse(rendered.hasDescription("Expand History item: demo"))
            rendered.frame()
            rendered.close()
            scene = null
            assertEquals(AgentHistoryLoadState.Ready, model.loadState.value)
            assertSame(group, model.historyItems.value.peek(items.indexOf(group)))
        } finally {
            scene?.close()
            model.close()
            owner.coroutineContext.job.cancelAndJoin()
        }
    } }

    test("shared item state branches retain Error and exact expand and collapse callbacks") { offscreenTest {
        val unavailable = "Could not load tool entry: tool record unavailable"
        val states = MutableStateFlow<ToolHistoryItemState>(
            ToolHistoryItemState.Failed(
                io.github.stream29.kodex.app.history.contract.HistoryReadFailure(IllegalStateException("tool record unavailable")),
            ),
        )
        var expands = 0
        var collapses = 0
        val item = object : ToolHistoryItemViewModel {
            override val index = 42
            override val state = states
            override fun expand() { expands++ }
            override fun collapse() { collapses++ }
        }
        val scene = OffscreenScene.create { HistoryItemContent(item, rememberComposeHistoryItemRenderer()) }
        try {
            scene.settle { scene.hasDescription("History entry 42") && scene.hasText(unavailable) }
            val header = ToolHistoryItemHeader.SpawnTerminal(
                "Check cwd", SpawnTerminalHistoryResult.Failure, 1.milliseconds,
            )
            states.value = ToolHistoryItemState.Collapsed(header)
            scene.settle { scene.hasDescription("Expand History item: Check cwd") }
            assertFalse(scene.hasText(unavailable))
            scene.clickDescription("Expand History item: Check cwd")
            assertEquals(1, expands)
            assertEquals(0, collapses)
            states.value = ToolHistoryItemState.Expanded(
                header,
                StableSpawnTerminal(
                    callId = "pwd",
                    arguments = SpawnTerminalArguments(
                        cmd = "pwd",
                        name = "Check cwd",
                        timeout = 10,
                    ),
                    result = StableSpawnTerminalResult.Failure("permission denied"),
                ),
            )
            scene.settle { scene.hasDescription("History tool: Check cwd") && scene.hasText("error: permission denied") }
            scene.clickDescription("History tool: Check cwd")
            assertEquals(1, expands)
            assertEquals(1, collapses)
            scene.frame()
        } finally {
            scene.close()
        }
    } }

    test("a rejected disclosure action does not trap keyboard focus") { offscreenTest {
        val header = ToolHistoryItemHeader.Summary("demo", "completed", 1.milliseconds)
        var attempts = 0
        val item = object : ToolHistoryItemViewModel {
            override val index = 42
            override val state = MutableStateFlow<ToolHistoryItemState>(ToolHistoryItemState.Collapsed(header))
            override fun expand() { attempts++ }
            override fun collapse() {}
        }
        val scene = OffscreenScene.create { HistoryItemContent(item, rememberComposeHistoryItemRenderer()) }
        try {
            scene.settle { scene.hasDescription("Expand History item: demo") }
            val collapsed = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Expand History item: demo") == true
            }
            assertTrue(assertNotNull(collapsed.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.Spacebar)
            scene.settle { attempts == 1 }
            scene.key(Key.Spacebar)
            scene.settle { attempts == 2 }
        } finally { scene.close() }
    } }

    test("tool disclosure retains focus across Collapsed and Expanded header transitions") { offscreenTest {
        val header = ToolHistoryItemHeader.Summary("demo", "completed", 1.milliseconds)
        val states = MutableStateFlow<ToolHistoryItemState>(ToolHistoryItemState.Collapsed(header))
        val item = object : ToolHistoryItemViewModel {
            override val index = 42
            override val state = states
            override fun expand() {
                states.value = ToolHistoryItemState.Expanded(
                    header, StableFallbackJsonTool("demo", name = "demo", arguments = JsonObject(emptyMap()), result = JsonPrimitive("Done")),
                )
            }
            override fun collapse() { states.value = ToolHistoryItemState.Collapsed(header) }
        }
        val scene = OffscreenScene.create { HistoryItemContent(item, rememberComposeHistoryItemRenderer()) }
        try {
            scene.settle { scene.hasDescription("Expand History item: demo") }
            val collapsed = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Expand History item: demo") == true
            }
            assertTrue(assertNotNull(collapsed.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
            scene.key(Key.Spacebar)
            scene.settle { scene.hasDescription("History tool: demo") }
            val expanded = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("History tool: demo") == true
            }
            assertEquals(true, expanded.config.getOrNull(SemanticsProperties.Focused))
            scene.key(Key.Spacebar)
            scene.settle { scene.hasDescription("Expand History item: demo") }
            val recollapsed = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Expand History item: demo") == true
            }
            assertEquals(true, recollapsed.config.getOrNull(SemanticsProperties.Focused))
        } finally { scene.close() }
    } }

    test("AgentHistoryContent renders expanded work group children in ascending storage order with adjacent messages and exact targets") { offscreenTest {
        val stored = InMemoryKodexAgentStorage.empty()
        suspend fun commitOne(commit: AgentCommit, seconds: Long) {
            stored.commit(commit, timestamp = Instant.fromEpochSeconds(seconds))
        }
        commitOne(StableUserMessage(listOf(ContentItem.InputText("Before group message"))), 1)
        val steps = listOf(
            "Open page" to "opened-page",
            "Take snapshot" to "snapshot-data",
            "Click button" to "clicked-btn",
            "Fill input" to "filled-input",
        )
        steps.forEachIndexed { idx, (name, output) ->
            commitOne(
                StableFallbackJsonTool(
                    callId = "step-$idx",
                    name = name,
                    arguments = JsonObject(emptyMap()),
                    result = JsonPrimitive(output),
                ),
                2L + idx,
            )
        }
        commitOne(StableAssistantMessage(content = listOf(ContentItem.OutputText("After group message"))), 10)
        commitOne(
            StableFallbackJsonTool(
                callId = "single",
                name = "Single follow-up",
                arguments = JsonObject(emptyMap()),
                result = JsonPrimitive("single-ok"),
            ),
            11,
        )
        commitOne(StableAssistantMessage(content = listOf(ContentItem.OutputText("Final answer"))), 12)

        val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
        val model = createAgentHistoryViewModel(
            AgentHistorySource(stored, MutableStateFlow(stored.latestIndex())),
            owner, MutableStateFlow(false),
        )
        val menuTargets = mutableListOf<Pair<Int, HistoryItemViewModel>>()
        var scene: OffscreenScene? = null
        try {
            withTimeout(5_000) { model.loadState.first { it == AgentHistoryLoadState.Ready } }
            val rendered = OffscreenScene.create(width = 560, height = 1400) {
                AgentHistoryContent(
                    model,
                    rememberComposeHistoryListRenderer(
                        remember { ComposeHistoryViewState() },
                        onOpenContextMenu = { _, storageIndex, item, _ -> menuTargets += storageIndex to item },
                    ),
                )
            }.also { scene = it }

            rendered.settle {
                rendered.hasText("Before group message") &&
                    rendered.hasDescription("History group: Take 4 actions") &&
                    rendered.hasText("After group message") &&
                    rendered.hasDescription("History group: Take 1 action") &&
                    rendered.hasText("Final answer")
            }

            rendered.clickDescription("History group: Take 4 actions")
            rendered.clickDescription("History group: Take 1 action")
            rendered.settle {
                steps.all { (name, _) -> rendered.hasDescription("Expand History item: $name") } &&
                    rendered.hasDescription("Expand History item: Single follow-up")
            }

            fun assertAscendingVisualOrder() {
                val orderedLabels = listOf(
                    "Before group message",
                    "Take 4 actions",
                    "Open page",
                    "Take snapshot",
                    "Click button",
                    "Fill input",
                    "After group message",
                    "Take 1 action",
                    "Single follow-up",
                    "Final answer",
                )
                val tops = orderedLabels.map { label -> label to rendered.text(label).boundsInRoot.top }
                for ((first, second) in tops.zipWithNext()) {
                    assertTrue(
                        first.second < second.second,
                        "Expected '${first.first}' (top=${first.second}) above '${second.first}' (top=${second.second})",
                    )
                }
            }
            assertAscendingVisualOrder()

            // Collapse and re-expand preserves identical ascending order.
            rendered.clickDescription("History group: Take 4 actions")
            rendered.settle { !rendered.hasDescription("Expand History item: Open page") }
            rendered.clickDescription("History group: Take 4 actions")
            rendered.settle { steps.all { (name, _) -> rendered.hasDescription("Expand History item: $name") } }
            assertAscendingVisualOrder()

            // Context menus and details bind to each child's original commit index.
            rendered.contextText("Open page")
            rendered.contextText("Fill input")
            rendered.settle { menuTargets.size == 2 }
            assertEquals(listOf(1, 4), menuTargets.map { it.first })

            rendered.clickDescription("Expand History item: Open page")
            rendered.settle { rendered.hasDescription("History tool: Open page") && rendered.hasText("Result") }
            rendered.click("Result")
            rendered.settle { rendered.hasText("opened-page") }
            assertTrue(rendered.text("opened-page").boundsInRoot.top < rendered.text("Take snapshot").boundsInRoot.top)
        } finally {
            scene?.close()
            model.close()
            owner.cancel()
        }
    } }
}

// The browser, rather than the Compose key dispatcher, sends this event for its copy shortcut.
private fun dispatchHistoryCopy(target: HTMLElement): String = js("""{
    const clipboardData = new DataTransfer();
    target.dispatchEvent(new ClipboardEvent("copy", { clipboardData, cancelable: true }));
    return clipboardData.getData("text/plain");
}""")

private suspend fun OffscreenScene.awaitAnimatedState(description: String, state: String) {
    settle("$description reaches $state", waitForIdle = false) {
        nodes().any {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true &&
                it.config.getOrNull(SemanticsProperties.StateDescription) == state &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }
    }
}
