@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.ScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.app.ui.BrowserUiRenderer
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.WithBrowserComponentRenderers
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.compose.AssistantMarkdownText
import io.github.stream29.kodex.app.ui.compose.LocalMermaidCache
import io.github.stream29.kodex.app.ui.compose.MermaidCache
import io.github.stream29.kodex.app.ui.compose.MermaidPng
import io.github.stream29.kodex.app.ui.compose.WorkspaceMarkdownPreview
import io.github.stream29.kodex.app.ui.compose.ComposeApplicationScreen
import io.github.stream29.kodex.app.ui.compose.WithWorkspaceConversationPreview
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.browser.document
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import kotlin.math.roundToInt
import kotlin.test.*

val offscreenSessionLayoutTest by testSuite {
    test("Markdown preview defers distant diagrams and preserves the visible text when a preceding image loads") {
        offscreenTest {
            val loaded = kotlinx.coroutines.CompletableDeferred<Unit>()
            val scroll = ScrollState(0)
            val requests = mutableListOf<String>()
            val document = "```mermaid\ngraph LR\n```\n\nSpacer\n\nAnchor\n\n" +
                "More text\n\n".repeat(65) + "```mermaid\ngraph TD\n```"
            OffscreenScene.create(width = 320, height = 260) {
                val scope = rememberCoroutineScope()
                val cache = remember {
                    MermaidCache(scope) { source, _, _ ->
                        requests += source
                        loaded.await()
                        MermaidPng(ImageBitmap(32, 20), 600f, 400f, false)
                    }
                }
                DisposableEffect(cache) { onDispose { cache.close() } }
                CompositionLocalProvider(LocalMermaidCache provides cache) { WorkspaceMarkdownPreview(document, scroll) }
            }.use { scene ->
                scene.settle { requests.isNotEmpty() && scene.hasText("Anchor") }
                fun anchor() = scene.text("Anchor").boundsInWindow.top
                scroll.dispatchRawDelta(anchor() - 12f)
                scene.settle { anchor() in 11f..13f }
                val original = scroll.value
                loaded.complete(Unit)
                scene.settle("anchor restored") { scroll.value > original && anchor() in 11f..13f }
                assertEquals(listOf("graph LR"), requests)
                scroll.dispatchRawDelta(scroll.maxValue.toFloat())
                scene.settle { requests.lastOrNull() == "graph TD" }
                assertEquals(listOf("graph LR", "graph TD"), requests)
                scroll.dispatchRawDelta(-scroll.maxValue.toFloat())
                scene.settle { scene.hasDescription("Mermaid diagram") && scroll.value == 0 }
                assertEquals(2, requests.size)
            }
        }
    }

    test("workspace draws Files and Preview independently of tabs and raises Preview on a narrow screen") { runtimeScene { _, runtime, owner ->
        val firstAgent = pageAgent("workspace-a", runtime, owner)
        val secondAgent = pageAgent("workspace-b", runtime, owner)
        val first = NavigationAgentTab(11, "First workspace session", firstAgent)
        val second = NavigationAgentTab(12, "Second workspace session", secondAgent)
        val root = "/project"
        val path = "$root/readme.md"
        val entry = WorkspaceEntry("readme.md", path, WorkspaceEntryKind.File, 22, false, true)
        val fileModel = object : WorkspaceFilesViewModel {
            override val state = MutableStateFlow(WorkspaceFilesState(
                WorkspaceFilesLocation("workstation", "Workstation", root),
                emptySet(),
                mapOf(root to WorkspaceDirectoryState.Loaded(WorkspaceDirectoryPage(root, "/", listOf(entry), false, 1))),
            ))
            override fun toggleDirectory(path: String) = error("Unexpected directory expansion")
            override fun refreshDirectory(path: String) = error("Unexpected directory refresh")
        }
        val preview = object : WorkspacePreviewFixture() {
            override val state = MutableStateFlow<WorkspacePreviewState>(WorkspacePreviewState.Empty)
            override val activationRequests = MutableStateFlow(0L)
            override fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String) {
                state.value = WorkspacePreviewState.File(
                    WorkspaceFileTarget(environmentId, environmentName, rootDirectory, path),
                    loadState = WorkspaceFileLoadState.Loaded(WorkspaceFilePayload(
                        path, "text/markdown", WorkspaceFileKind.Markdown, 22, textContent = "# Workspace heading \$w^2\$",
                    )),
                )
                activationRequests.value++
            }
            override fun openReview(sourceAgentId: AgentId, sourceTitle: String, environmentName: String?, turnLabel: String,
                patches: List<WorkspaceReviewPatch>) {
                state.value = WorkspacePreviewState.Review(sourceAgentId, sourceTitle, environmentName, turnLabel, patches, 0)
                activationRequests.value++
            }
            override fun selectReviewPatch(index: Int) {
                state.value = (state.value as WorkspacePreviewState.Review).copy(selectedIndex = index)
            }
            override fun setMode(mode: DocumentPreviewMode) {
                state.value = (state.value as WorkspacePreviewState.File).copy(documentMode = mode)
            }
            override fun toggleExpanded() = error("Unexpected HTML expansion")
            override fun openHtmlLocally() = error("Unexpected open-local")
            override fun retryFile() = error("Unexpected retry")
        }
        val draft = object : NewSessionViewModel, io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor by firstAgent {
            override val settings = MutableStateFlow(NewSessionDraftSettings(firstAgent.settings.value.cwd, DraftProviderSelection.Unselected))
            override val composer = firstAgent.composer
            override val runtimeConfiguration = runtime
            override val environments = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
            override val environmentId = MutableStateFlow("")
            override val submissionBlock = MutableStateFlow<String?>(null)
            override suspend fun submit(expectedRevision: Long): AgentTabViewModel? = error("Unexpected submission")
            override fun close() = Unit
        }
        val app = object : NavigationApplication(listOf(first, second)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            override val newSession = draft
            override val workspaceFiles = fileModel
            override val workspacePreview = preview
        }
        app.selectTab(first)
        val preferences = TestSidebarPreferences(SidebarSettings(activeLeft = ToolWindowId.Files, activeRight = null))
        val newLineKey = MutableStateFlow(NewLineKey.ShiftEnter)
        val failures = mutableListOf<Throwable>()
        try {
            OffscreenScene.create(width = 600, height = 650) {
                WithUiRenderer(LayoutRasterRenderer) {
                    ComposeApplicationScreen(app, newLineKey, preferences, failures::add, { false })
                }
            }.use { scene ->
                scene.settle("initial Files drawer") { scene.hasText("readme.md") && scene.hasDescription("Left sidebar") }
                scene.click("readme.md")
                scene.settle("file opens the right drawer") {
                    scene.mathPlaceholders("Workspace heading") == 1 &&
                        scene.hasDescription("Right sidebar") && !scene.hasDescription("Left sidebar")
                }
                scene.click("Raw")
                scene.settle("raw Markdown source") { scene.hasText("# Workspace heading \$w^2\$") }
                app.selectTab(second)
                scene.settle("tab switch preserves Markdown mode") {
                    scene.hasText("Second workspace session") && scene.hasText("# Workspace heading \$w^2\$")
                }
                scene.clickDescription("Files")
                scene.settle("Files drawer still has the same tree") { scene.hasText("readme.md") && scene.hasDescription("Left sidebar") }
                fun fileRow() = generateSequence(scene.text("readme.md")) { it.parent }.first {
                    it.config.contains(SemanticsProperties.Selected)
                }
                assertEquals(true, fileRow().config.getOrNull(SemanticsProperties.Selected))
                val activationCount = preview.activationRequests.value
                scene.requestFocus(fileRow())
                scene.settle { fileRow().config.getOrNull(SemanticsProperties.Focused) == true }
                assertEquals(true, fileRow().config.getOrNull(SemanticsProperties.Selected))
                assertEquals(activationCount, preview.activationRequests.value, "Focus alone does not reopen a selected file")
                val patch = io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch(
                    "recorded",
                    diff = io.github.stream29.kodex.utils.applypatch.Patch(
                        "", listOf(io.github.stream29.kodex.utils.applypatch.AddFileHunk("src.txt", "recorded line")),
                    ),
                    result = io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult.Failure("Recorded error"),
                )
                preview.openReview(first.agentId, "First workspace session", "Workstation", "Recorded turn",
                    listOf(WorkspaceReviewPatch("src.txt", listOf(patch))))
                scene.settle("Review replaces the file on the right") {
                    scene.hasText("Review") && scene.hasText("+ recorded line") && !scene.hasDescription("Left sidebar")
                }
                assertEquals(ToolWindowId.Files, preferences.state.value.activeLeft)
                assertEquals(ToolWindowId.Preview, preferences.state.value.activeRight)
                assertTrue(failures.isEmpty(), failures.toString())
            }
        } finally {
            firstAgent.closeFixture()
            secondAgent.closeFixture()
        }
    } }

    test("conversation Markdown opens local links outside cwd but still blocks remote file URIs") { runtimeScene { _, runtime, owner ->
        val root = "/Users/stream/ACodeSpace/push/BuildKodex"
        val planFile = "$root/kanban/planning/2026-12-13-unify-cli-clikt-math-model.md"
        val settingsFile = "$root/Kodex/settings.gradle.kts"
        val agent = pageAgent("buildkodex-2716", runtime, owner)
        agent.settings.value = agent.settings.value.copy(
            cwd = agent.settings.value.cwd.copy(environmentId = "macbook-env", path = root),
        )
        val env = EnvironmentDescriptor(
            EnvironmentId("macbook-env"), "MacBook", OsPlatform.Macos, "macbook-pro",
            EnvironmentStatus.Online,
        )
        val tab = NavigationAgentTab(2716, "CLI plan", agent)
        val openedFiles = mutableListOf<WorkspaceFileTarget>()
        val browserOpened = mutableListOf<String>()
        val preview = object : WorkspacePreviewFixture() {
            override val state = MutableStateFlow<WorkspacePreviewState>(WorkspacePreviewState.Empty)
            override val activationRequests = MutableStateFlow(0L)
            override fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String) {
                val target = WorkspaceFileTarget(environmentId, environmentName, rootDirectory, path)
                openedFiles += target
                state.value = WorkspacePreviewState.File(
                    target,
                    loadState = WorkspaceFileLoadState.Loaded(WorkspaceFilePayload(
                        path, "text/markdown", WorkspaceFileKind.Markdown, 12, textContent = "Loaded $path",
                    )),
                )
                activationRequests.value++
            }
            override fun openReview(sourceAgentId: AgentId, sourceTitle: String, environmentName: String?, turnLabel: String,
                patches: List<WorkspaceReviewPatch>) = error("Unexpected review")
            override fun selectReviewPatch(index: Int) = error("Unexpected review patch")
            override fun setMode(mode: DocumentPreviewMode) = error("Unexpected mode")
            override fun toggleExpanded() = error("Unexpected expand")
            override fun openHtmlLocally() = error("Unexpected open-local")
            override fun retryFile() = error("Unexpected retry")
        }
        val app = object : NavigationApplication(listOf(tab)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            override val workspacePreview = preview
        }
        val markdown = listOf(
            "[plan-doc](file://$planFile)",
            "[settings-lines](file://$settingsFile#L69-L71)",
            "[remote-file](file://remote-host$planFile)",
            "[outside-file](file:///tmp/agent-artifacts/plan.md)",
            "[external-http](https://example.test/docs)",
        ).joinToString("\n\n")
        try {
            OffscreenScene.create(width = 720, height = 420) {
                CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) { browserOpened += uri }
                }) {
                    WithWorkspaceConversationPreview(app, tab, agent, listOf(env)) {
                        AssistantMarkdownText(markdown)
                    }
                }
            }.use { scene ->
                fun clickTextGlyph(label: String) {
                    val node = scene.text(label)
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(assertNotNull(node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
                    val target = node.boundsInWindow.topLeft + layouts.single().getBoundingBox(1).center
                    scene.scene.sendPointerEvent(
                        PointerEventType.Press, target,
                        buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary,
                    )
                    scene.scene.sendPointerEvent(
                        PointerEventType.Release, target,
                        buttons = PointerButtons(), button = PointerButton.Primary,
                    )
                }
                scene.settle("markdown links rendered") {
                    scene.hasText("plan-doc") && scene.hasText("settings-lines") && scene.hasText("external-http")
                }
                clickTextGlyph("plan-doc")
                scene.settle("plan file opened") { openedFiles.size == 1 }
                clickTextGlyph("settings-lines")
                scene.settle("settings file with line anchor opened") { openedFiles.size == 2 }
                clickTextGlyph("remote-file")
                clickTextGlyph("outside-file")
                scene.settle("outside-cwd document open") { openedFiles.size == 3 }
                clickTextGlyph("external-http")
                scene.settle("external link delegated to browser") { browserOpened.size == 1 }
                assertEquals(
                    listOf(
                        WorkspaceFileTarget("macbook-env", "MacBook", root, planFile),
                        WorkspaceFileTarget("macbook-env", "MacBook", root, settingsFile),
                        WorkspaceFileTarget("macbook-env", "MacBook", root, "/tmp/agent-artifacts/plan.md"),
                    ),
                    openedFiles,
                )
                assertEquals(listOf("https://example.test/docs"), browserOpened)
                assertEquals(3L, preview.activationRequests.value)
            }
        } finally {
            agent.closeFixture()
        }
    } }

    test("600dp drawers, 900dp Composer rows and 1440dp docked splitters keep content readable") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("project", runtime, owner)
        agent.tokenCount.value = 123L
        val tab = NavigationAgentTab(1, "Layout test", agent)
        val catalog = createSessionGroupsViewModel(owner, LayoutCatalog, LayoutCatalog)
        val app = object : NavigationApplication(listOf(tab)) {
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
            override val sessionCatalog = catalog
        }
        app.selectTab(tab)
        val initial = SidebarSettings(
            activeLeft = ToolWindowId.Sessions, activeRight = ToolWindowId.HistoryIndex,
            leftWidth = MinimumSidebarWidthColumns, rightWidth = MinimumSidebarWidthColumns,
        )
        val preferences = TestSidebarPreferences(initial)
        val newLineKey = MutableStateFlow(NewLineKey.ShiftEnter)
        val failures = mutableListOf<Throwable>()
        var viewport by mutableStateOf(600.dp)
        var primary = Color.Unspecified
        val scene = OffscreenScene.create(width = 1440, height = 800) {
            primary = MaterialTheme.colorScheme.primary
            Box(Modifier.width(viewport)) {
                WithUiRenderer(LayoutRasterRenderer) {
                    ComposeApplicationScreen(app, newLineKey, preferences, failures::add, { false })
                }
            }
        }
        fun assertDocked() {
            val left = scene.layoutDescription("Left sidebar").boundsInWindow
            val body = scene.layoutDescription("Session surface").boundsInWindow
            val right = scene.layoutDescription("Right sidebar").boundsInWindow
            assertTrue(left.width >= 220f && body.width >= 320f && right.width >= 220f)
            assertTrue(left.right < body.left && body.right < right.left)
            assertFalse(scene.hasDescription("Dismiss sidebar"))
        }
        try {
            scene.settle { scene.hasText("Unknown:project") && scene.hasDescription("Dismiss sidebar") }
            val narrowBody = scene.layoutDescription("Session surface").boundsInWindow
            val leftDrawer = scene.layoutDescription("Left sidebar").boundsInWindow
            assertEquals(520f, narrowBody.width)
            assertEquals(narrowBody.left, leftDrawer.left)
            assertEquals(220f, leftDrawer.width)
            assertTrue(leftDrawer.right < narrowBody.right)
            assertFalse(scene.hasDescription("Resize left sidebar"))
            assertFalse(scene.hasDescription("Right sidebar"))
            scene.assertReadable("Sessions")
            scene.assertReadable("Unknown:project")
            val rail = scene.layoutDescription("Sessions")
            scene.requestFocus(rail)
            scene.settle {
                scene.layoutDescription("Sessions").config.getOrNull(SemanticsProperties.Focused) == true
            }
            val railBounds = rail.boundsInWindow
            assertTrue(primary in scene.pixels(
                railBounds.center.x.toInt(), railBounds.top.toInt()..(railBounds.top.toInt() + 1),
            ), "The rail remains visibly focused while the same-scene Drawer is open")

            scene.clickDescription("History Index")
            scene.settle { !scene.hasDescription("Left sidebar") && scene.hasDescription("Right sidebar") }
            val rightDrawer = scene.layoutDescription("Right sidebar").boundsInWindow
            assertEquals(narrowBody, scene.layoutDescription("Session surface").boundsInWindow)
            assertEquals(narrowBody.right, rightDrawer.right)
            assertEquals(220f, rightDrawer.width)
            assertTrue(rightDrawer.left > narrowBody.left)
            assertFalse(scene.hasDescription("Resize right sidebar"))
            scene.assertReadable("History Index")
            assertEquals(initial, preferences.state.value, "Switching drawers does not rewrite sidebar preferences")

            scene.clickDescription("Collapse right sidebar")
            scene.settle { !scene.hasDescription("Dismiss sidebar") }
            assertFalse(scene.hasDescription("Left sidebar"), "Closing the drawer must uncover the session")
            scene.clickDescription("History Index")
            scene.settle { scene.hasDescription("Right sidebar") }
            assertEquals(initial, preferences.state.value)

            viewport = 800.dp
            scene.settle("800dp single right splitter") { scene.hasDescription("Resize right sidebar") }
            assertFalse(scene.hasDescription("Left sidebar"))
            val singleBody = scene.layoutDescription("Session surface").boundsInWindow
            assertTrue(singleBody.width >= 320f && singleBody.right < scene.layoutDescription("Right sidebar").boundsInWindow.left)

            viewport = 900.dp
            val docked = initial.copy(leftWidth = 40, rightWidth = 40)
            preferences.resizeRequestedWidth(ToolWindowSide.Left, docked.leftWidth.toDouble())
            preferences.resizeRequestedWidth(ToolWindowSide.Right, docked.rightWidth.toDouble())
            preferences.resized.clear()
            scene.settle("900dp dual splitters") { scene.hasDescription("Resize left sidebar") && scene.hasDescription("Resize right sidebar") }
            assertDocked()
            val body = scene.layoutDescription("Session surface").boundsInWindow
            val tokens = scene.text("123t").boundsInWindow
            val headerModel = scene.text("test-model medium").boundsInWindow
            assertTrue(tokens.left >= body.left && tokens.right <= body.right)
            assertTrue(headerModel.left >= body.left && headerModel.right <= body.right)
            assertFalse(scene.hasDescription("Session settings"))
            assertFalse(scene.hasDescription("Runtime: test-model max fast"))

            scene.clickDescription("Session Config")
            scene.settle("Session Config right panel opens from the rail") {
                scene.hasDescription("Session config panel") &&
                    scene.hasDescription("Runtime: test-model max fast") &&
                    scene.hasDescription("Questions: ask user") &&
                    scene.hasDescription("Working directory: Unknown:/opaque/project") &&
                    scene.hasDescription("Session settings")
            }
            val rightPane = scene.layoutDescription("Right sidebar").boundsInWindow
            val model = scene.layoutDescription("Runtime: test-model max fast").boundsInWindow
            val questions = scene.layoutDescription("Questions: ask user").boundsInWindow
            val directory = scene.layoutDescription("Working directory: Unknown:/opaque/project").boundsInWindow
            val settings = scene.layoutDescription("Session settings").boundsInWindow
            assertTrue(listOf(model, questions, directory, settings).all {
                it.width > 0f && it.height > 0f && it.left >= rightPane.left && it.right <= rightPane.right
            })
            assertTrue(directory.bottom <= model.top && model.bottom <= questions.top)
            scene.clickDescription("History Index")
            scene.settle("Return right sidebar to History Index") { !scene.hasDescription("Session config panel") }

            viewport = 1440.dp
            scene.settle("1440dp viewport") { scene.layoutDescription("Session surface").boundsInWindow.width > body.width }
            assertDocked()
            val dockedWidth = scene.layoutDescription("Left sidebar").boundsInWindow.width
            val start = scene.layoutDescription("Resize left sidebar").boundsInWindow.center
            val end = start + Offset(48f, 0f)
            scene.scene.sendPointerEvent(PointerEventType.Press, start,
                buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            scene.advance()
            scene.scene.sendPointerEvent(PointerEventType.Move, end, buttons = PointerButtons(isPrimaryPressed = true))
            scene.settle("live left resize") { scene.layoutDescription("Left sidebar").boundsInWindow.width > dockedWidth }
            val previewWidth = scene.layoutDescription("Left sidebar").boundsInWindow.width
            val otherWidth = scene.layoutDescription("Right sidebar").boundsInWindow.width
            assertEquals(dockedWidth + 48, previewWidth)
            assertEquals(docked, preferences.state.value, "Drag preview must not commit")
            scene.scene.sendPointerEvent(PointerEventType.Release, end, buttons = PointerButtons(), button = PointerButton.Primary)
            scene.settle("exact release width") { preferences.state.value.leftWidth > docked.leftWidth }
            assertEquals(previewWidth, scene.layoutDescription("Left sidebar").boundsInWindow.width)
            assertEquals(otherWidth, scene.layoutDescription("Right sidebar").boundsInWindow.width)
            assertEquals(ToolWindowSide.Left, preferences.resized.single().first)
            assertEquals(docked.rightWidth, preferences.state.value.rightWidth)

            val committed = preferences.requestedWidths.value
            val rightHandle = scene.layoutDescription("Resize right sidebar").boundsInWindow
            assertEquals(20f, rightHandle.width)
            val rightStart = rightHandle.center + Offset(9f, 0f)
            val idleBody = scene.layoutDescription("Session surface").boundsInWindow.width
            fun move(dx: Float) = scene.scene.sendPointerEvent(
                PointerEventType.Move, rightStart + Offset(dx, 0f), buttons = PointerButtons(isPrimaryPressed = true),
            )
            scene.scene.sendPointerEvent(PointerEventType.Press, rightStart,
                buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            move(-(idleBody + 100f))
            scene.settle("right resize clamps to 320dp body") { scene.layoutDescription("Session surface").boundsInWindow.width == 320f }
            val atMax = scene.layoutDescription("Right sidebar").boundsInWindow.width
            move(-idleBody)
            scene.advance()
            assertEquals(atMax, scene.layoutDescription("Right sidebar").boundsInWindow.width, "Reversal outside the limit")
            move(-(idleBody - 330f))
            scene.settle("right resize re-enters bounds") { scene.layoutDescription("Right sidebar").boundsInWindow.width == atMax - 10 }
            val dragWidth = scene.layoutDescription("Right sidebar").boundsInWindow.width
            assertFalse(scene.key(Key.Escape, shift = true))
            assertFalse(scene.key(Key.Escape, ctrl = true))
            assertFalse(scene.key(Key.Escape, alt = true))
            assertFalse(scene.key(Key.Escape, meta = true))
            scene.advance()
            assertEquals(dragWidth, scene.layoutDescription("Right sidebar").boundsInWindow.width)
            assertTrue(scene.key(Key.Escape))
            scene.settle("Escape rolls back the right preview") { scene.layoutDescription("Right sidebar").boundsInWindow.width == otherWidth }
            scene.scene.sendPointerEvent(PointerEventType.Release, rightStart, buttons = PointerButtons(), button = PointerButton.Primary)
            scene.advance()
            assertEquals(committed, preferences.requestedWidths.value)
            assertEquals(1, preferences.resized.size)
            assertDocked()
            assertTrue(failures.isEmpty(), failures.toString())
        } finally {
            scene.close()
            catalog.close()
            agent.closeFixture()
        }
    } }

    test("browser draft grows and shrinks, and hides the editor while no daemon is online or selected") { runtimeScene { _, runtime, owner ->
        val agent = pageAgent("soft-wrap-draft", runtime, owner)
        val daemon = EnvironmentDescriptor(
            EnvironmentId("layout-daemon"), "Layout daemon", OsPlatform.Linux, "layout-box",
            EnvironmentStatus.Online,
        )
        val inventory = MutableStateFlow(listOf(daemon))
        val selection = MutableStateFlow(daemon.environmentId.value)
        val draft = object : NewSessionViewModel, io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor by agent {
            override val settings = MutableStateFlow(io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings(
                agent.settings.value.cwd, DraftProviderSelection.Selected(
                    when (val config = agent.settings.value.runner.providerConfig) {
                        is AgentProviderConfig.Acp -> config
                        is AgentProviderConfig.Responses -> config.toSelection()
                    },
                ),
            ))
            override val composer = agent.composer
            override val runtimeConfiguration = runtime
            override val environments = inventory
            override val environmentId = selection
            override val submissionBlock = MutableStateFlow<String?>(null)
            override suspend fun submit(expectedRevision: Long): AgentTabViewModel? = error("Unexpected submission")
            override fun close() = Unit
        }
        val app = object : NavigationApplication(emptyList()) {
            override val newSession = draft
            override val popup = MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
        }
        val preferences = TestSidebarPreferences(SidebarSettings())
        val host = document.createElement("div") as HTMLElement
        host.style.cssText = "position:fixed;left:0;top:0;width:640px;height:900px;opacity:0;pointer-events:none"
        document.body!!.appendChild(host)
        var mounted by mutableStateOf(true)
        val failures = mutableListOf<Throwable>()
        try {
            ComposeViewport(host) {
                WithBrowserComponentRenderers {
                    MaterialTheme {
                        if (mounted) ComposeApplicationScreen(app, MutableStateFlow(NewLineKey.ShiftEnter), preferences, failures::add, { false })
                    }
                }
            }
            suspend fun await(stage: String, condition: () -> Boolean) {
                val reached = withTimeoutOrNull(15_000) {
                    while (!condition()) { assertTrue(failures.isEmpty(), failures.toString()); delay(20) }
                    true
                }
                if (reached == null) fail("Waiting for $stage: " + (sessionLayoutInput(host)?.let {
                    "value=${it.value.length} characters/${it.value.count { c -> c == '\n' } + 1} lines, " +
                        "height=${it.getBoundingClientRect().height}, width=${it.clientWidth}, " +
                        "overflow-y=${it.style.getPropertyValue("overflow-y")}"
                } ?: "textarea not mounted"))
            }
            await("initial editor mount") { sessionLayoutInput(host) != null }
            val input = assertNotNull(sessionLayoutInput(host))
            for (lines in listOf(1, 2, 5, 6, 7, 10, 6, 3, 1)) {
                val text = List(lines) { "line" }.joinToString("\n")
                draft.composer.update(text, text.length)
                val height = minOf(lines, 6) * 24.0
                await("$lines lines at ${height}px") { input.value == text && kotlin.math.abs(input.getBoundingClientRect().height - height) < 1.0 &&
                    input.style.getPropertyValue("overflow-y") == if (lines > 6) "auto" else "hidden" }
                assertTrue(input.scrollWidth <= input.clientWidth)
                assertEquals("soft", input.wrap)
            }
            val token = "https://example.test/" + "x".repeat(300)
            draft.composer.update(token, token.length)
            await("long unbroken token wraps") { input.value == token && input.getBoundingClientRect().height > 24.0 }
            assertTrue(input.scrollWidth <= input.clientWidth)
            assertEquals(token, input.value)
            draft.composer.update("", 0)
            await("empty editor returns to 24px") { input.value.isEmpty() && input.getBoundingClientRect().height == 24.0 }
            assertEquals("hidden", input.style.getPropertyValue("overflow-y"))
            draft.composer.update("retained draft", 14)
            inventory.value = listOf(daemon.copy(status = EnvironmentStatus.Revoked))
            await("editor unmounts when daemon is revoked") { sessionLayoutInput(host) == null }
            assertEquals("retained draft", draft.composer.state.value.text)
            inventory.value = listOf(daemon.copy(status = EnvironmentStatus.Online))
            await("editor remounts with the retained draft") { sessionLayoutInput(host)?.value == "retained draft" }
            assertTrue(failures.isEmpty())
        } finally {
            mounted = false
            try { withTimeout(5_000) { while (sessionLayoutInput(host) != null) delay(20) } }
            finally { host.remove(); agent.closeFixture() }
        }
    } }
}

private fun OffscreenScene.layoutDescription(value: String) = nodes().first {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true
}

private fun OffscreenScene.assertReadable(value: String) {
    val node = text(value)
    assertTrue(node.boundsInWindow.width > 0f)
    val layouts = mutableListOf<TextLayoutResult>()
    assertTrue(assertNotNull(node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action)(layouts))
    val layout = layouts.single()
    assertFalse(
        layout.hasVisualOverflow || layout.isLineEllipsized(0),
        "$value must fit without truncation (bounds=${node.boundsInWindow}, size=${layout.size}, " +
            "overflowW=${layout.didOverflowWidth}, overflowH=${layout.didOverflowHeight}, ellipsized=${layout.isLineEllipsized(0)})",
    )
}

// Only the DOM editor leaf is replaced; the shell, groups and status bar use their production renderers.
private object LayoutRasterRenderer : UiRenderer by BrowserUiRenderer {
    @Composable
    override fun UiEditor(
        text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
        onSubmit: (String, Int) -> Unit, label: String, enabled: Boolean, readOnly: Boolean,
        autoFocus: Boolean, multiline: Boolean, maximumLines: Int, submitKey: SubmitKey, revision: Long?,
    ) { Text(label) }
}

private val LayoutCatalog = UnifiedCatalogFixture(listOf(unifiedFixtureEntry(
    AgentId(1),
    "Saved session", cwd = "/opaque/project", environmentId = "",
)))

internal class TestSidebarPreferences(initial: SidebarSettings) : SidebarSettingsViewModel {
    override val state = MutableStateFlow(initial)
    override val requestedWidths = MutableStateFlow(SidebarWidthRequests(initial.leftWidth.toDouble(), initial.rightWidth.toDouble()))
    val resized = mutableListOf<Pair<ToolWindowSide, Double>>()
    var initialViewport: Int? = null
    override fun initializeViewport(columns: Int) { if (initialViewport == null) initialViewport = columns }
    override suspend fun toggle(id: ToolWindowId) {
        val current = state.value
        state.value = when (id.side) {
            ToolWindowSide.Left -> current.copy(activeLeft = id.takeUnless { it == current.activeLeft })
            ToolWindowSide.Right -> current.copy(activeRight = id.takeUnless { it == current.activeRight })
        }
    }
    override suspend fun collapse(side: ToolWindowSide) {
        state.value = when (side) {
            ToolWindowSide.Left -> state.value.copy(activeLeft = null)
            ToolWindowSide.Right -> state.value.copy(activeRight = null)
        }
    }
    override fun resizeRequestedWidth(side: ToolWindowSide, columns: Double) {
        resized += side to columns
        when (side) {
            ToolWindowSide.Left -> {
                requestedWidths.value = requestedWidths.value.copy(left = columns)
                state.value = state.value.copy(leftWidth = columns.roundToInt())
            }
            ToolWindowSide.Right -> {
                requestedWidths.value = requestedWidths.value.copy(right = columns)
                state.value = state.value.copy(rightWidth = columns.roundToInt())
            }
        }
    }
    override suspend fun resizeLeft(columns: Int) = resizeRequestedWidth(ToolWindowSide.Left, columns.toDouble())
    override suspend fun resizeRight(columns: Int) = resizeRequestedWidth(ToolWindowSide.Right, columns.toDouble())
}

private fun sessionLayoutInput(host: HTMLElement): HTMLTextAreaElement? = js("""{
    const find = root => {
        const input = root.querySelector('textarea');
        if (input) return input;
        for (const node of root.querySelectorAll('*')) {
            if (node.shadowRoot) { const found = find(node.shadowRoot); if (found) return found; }
        }
        return null;
    };
    return find(host);
}""")
