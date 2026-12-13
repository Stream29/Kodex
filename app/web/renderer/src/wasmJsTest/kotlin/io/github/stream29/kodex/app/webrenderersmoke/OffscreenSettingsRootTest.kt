package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.applicationpreferences.createApplicationPreferencesViewModel
import io.github.stream29.kodex.app.contextsourcesettings.*
import io.github.stream29.kodex.app.environmentsettings.*
import io.github.stream29.kodex.app.hooksettings.*
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.providerssettings.ProvidersDialog
import io.github.stream29.kodex.app.providerssettings.ProvidersRoute
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsDataSource
import io.github.stream29.kodex.app.providerssettings.createProvidersSettingsViewModel
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.sessiontitlesettings.createSessionTitleSettingsViewModel
import io.github.stream29.kodex.app.settings.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiRenderer
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.WithUiRenderer
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeSettingsRootRenderer
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.test.*
import kotlin.time.Instant

private val settingsFailure = io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure(
    "Update Settings", "Backend rejected the update", route = "Settings", httpStatus = 409,
    errorCode = "CONFLICT", requestId = "settings-test-id", details = "The Settings version changed.",
)

val offscreenSettingsRootTest by testSuite {
    for ((width, height) in listOf(1200 to 1000, 320 to 240)) {
        test("Settings surface and tab positions stay stable across page and status changes ${width}x$height") { offscreenTest {
            var page by mutableStateOf(SettingsPage.General)
            var failed by mutableStateOf(false)
            var refreshing by mutableStateOf(false)
            val navigation = SettingsPage.entries.map { SettingsNavigationEntry(it, it.settingsLabel()) }
            val scene = OffscreenScene.create(width = width, height = height) {
                val renderer = rememberComposeSettingsRootRenderer()
                renderer.Frame(
                    page, navigation,
                    onSelect = { page = it }, onDismiss = {},
                    banner = { if (failed) renderer.FailureBanner(settingsFailure) { failed = false } },
                ) {
                    UiText("Page body")
                    if (page == SettingsPage.Providers && refreshing) UiText("Refreshing usage…")
                    if (page == SettingsPage.Mcp) Spacer(Modifier.height(1200.dp))
                }
            }
            fun surfaceBounds() = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.PaneTitle) == "Settings"
            }.boundsInWindow
            fun tabTops() = scene.nodes().filter {
                it.config.getOrNull(SemanticsProperties.Role) == Role.Tab
            }.associate {
                // The narrow tab strip can scroll horizontally and clip unselected tabs.
                it.config[SemanticsProperties.ContentDescription].single() to it.positionInWindow.y
            }
            fun contentScrolls(target: SettingsPage): Boolean = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Settings content ${target.name}") == true
            }.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f
            try {
                scene.settle { scene.hasText("Page body") }
                val surface = surfaceBounds()
                val tabs = tabTops()
                assertTrue(surface.left > 0f && surface.right < width)
                assertTrue(surface.top > 0f && surface.bottom < height && surface.height in 1f..780f)
                assertEquals(SettingsPage.entries.size, tabs.size)

                fun assertStable(state: String) {
                    assertEquals(surface, surfaceBounds(), "Settings surface after $state")
                    assertEquals(tabs, tabTops(), "Settings tab top positions after $state")
                }

                for (visible in listOf(true, false)) {
                    failed = visible
                    scene.settle { scene.hasText(settingsFailure.displayText()) == visible }
                    assertStable("failure banner visible=$visible")
                }
                assertFalse(contentScrolls(SettingsPage.General))
                for (next in SettingsPage.entries.drop(1) + SettingsPage.General) {
                    scene.selectSettingsPage(next)
                    scene.settle { scene.hasDescription("Settings content ${next.name}") }
                    assertStable("selecting $next")
                    if (next == SettingsPage.Mcp) assertTrue(contentScrolls(next))
                    if (next == SettingsPage.Providers) {
                        for (loading in listOf(true, false)) {
                            refreshing = loading
                            scene.settle { scene.hasText("Refreshing usage…") == loading }
                            assertStable("usage refreshing=$loading")
                        }
                    }
                }
            } finally { scene.close() }
        } }
    }

    test("nested Settings modal pages its body and Escape restores only its trigger") { offscreenTest {
        var modal by mutableStateOf(false)
        var dismissals = 0
        val scene = OffscreenScene.create(width = 900, height = 600) {
            val root = rememberComposeSettingsRootRenderer()
            root.Frame(SettingsPage.General, listOf(SettingsNavigationEntry(SettingsPage.General, "General")),
                {}, { dismissals++ }, {}, {
                    UiAction("Open nested modal", { modal = true })
                })
            if (modal) root.Modal(SettingsModalFrame.ContextSource, "Nested modal", { modal = false }) {
                UiAction("Safe close", { modal = false }, autoFocus = true)
                repeat(50) { UiText("Long modal line $it") }
            }
        }
        fun scroll() = scene.nodes().single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Settings modal content") == true
        }.config[SemanticsProperties.VerticalScrollAxisRange]
        try {
            scene.settle { scene.hasText("Open nested modal") }
            scene.click("Open nested modal")
            scene.settle { scene.overlayTextFocused("Safe close") }
            assertEquals(0f, scroll().value())
            scene.key(Key.PageDown)
            scene.settle("modal PageDown") { scroll().value() > 0f }
            scene.key(Key.PageUp)
            scene.settle("modal PageUp") { scroll().value() == 0f }
            scene.escape()
            scene.settle { !scene.hasText("Safe close") && scene.overlayTextFocused("Open nested modal") }
            assertEquals(0, dismissals)
            scene.escape()
            scene.settle { dismissals == 1 }
        } finally { scene.close() }
    } }

    test("choice removal disable and field replacement reject retained option callbacks") { offscreenTest {
        val options = mutableStateOf(listOf(UiChoiceOption("one", "One"), UiChoiceOption("two", "Two")))
        val enabled = mutableStateOf(true)
        val field = mutableStateOf("original")
        val commands = mutableListOf<String>()
        val scene = OffscreenScene.create {
            rememberComposeSettingsRootRenderer().fields.preferences.Choice(
                field.value, "Choice", options.value, "one", commands::add, enabled.value, null)
        }
        fun retainedTwo() = assertNotNull(scene.nodes().first {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Choice: Two") == true
        }.config.getOrNull(SemanticsActions.OnClick)?.action)
        try {
            scene.settle { scene.hasDescription("Choice: One") }
            scene.clickDescription("Choice: One")
            scene.settle { scene.hasDescription("Choice: Two") }
            val removed = retainedTwo()
            options.value = options.value.take(1)
            scene.settle { !scene.hasDescription("Choice: Two") }
            removed()
            assertTrue(commands.isEmpty())
            scene.escape()
            scene.settle { scene.nodes().none { it.config.getOrNull(SemanticsProperties.Selected) != null } }
            options.value = listOf(UiChoiceOption("one", "One"), UiChoiceOption("two", "Two"))
            scene.settle { true }
            scene.clickDescription("Choice: One")
            scene.settle { scene.hasDescription("Choice: Two") }
            val disabled = retainedTwo()
            enabled.value = false
            scene.settle { !scene.hasDescription("Choice: Two") }
            disabled()
            assertTrue(commands.isEmpty())
            enabled.value = true
            scene.settle { true }
            scene.clickDescription("Choice: One")
            scene.settle { scene.hasDescription("Choice: Two") }
            val replaced = retainedTwo()
            field.value = "replacement"
            scene.settle { !scene.hasDescription("Choice: Two") }
            replaced()
            assertTrue(commands.isEmpty())
            scene.key(Key.Tab)
            scene.key(Key.Enter)
            scene.settle { scene.hasDescription("Choice: Two") }
        } finally { scene.close() }
    } }

    test("Settings navigation uses Tab and spatial traversal across settings pages") { settingsRootScene { fixture ->
        val scene = OffscreenScene.create(width = 1024, height = 768) {
            SettingsContent(fixture.root, rememberComposeSettingsRootRenderer(), { fixture.dismissals++ }, {})
        }
        fun navigationFocused(page: SettingsPage) = scene.nodes().any {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Settings page ${page.name}") == true &&
                it.config.getOrNull(SemanticsProperties.Focused) == true
        }
        try {
            scene.settle { navigationFocused(SettingsPage.General) }
            for (page in SettingsPage.entries.drop(1)) {
                scene.key(Key.DirectionDown)
                scene.settle { navigationFocused(page) }
                scene.key(Key.Enter)
                scene.settle { scene.hasDescription("Settings content ${page.name}") }
                scene.key(Key.DirectionRight)
                scene.settle { !navigationFocused(page) }
                var steps = 0
                while (SettingsPage.entries.none(::navigationFocused) && steps++ < 12) {
                    val editorFocused = scene.nodes().any {
                        it.config.getOrNull(SemanticsProperties.Focused) == true &&
                            it.config.getOrNull(SemanticsProperties.IsEditable) == true
                    }
                    // Arrow keys edit text inside a field; Tab is the way out of it.
                    if (editorFocused) scene.key(Key.Tab, shift = true) else scene.key(Key.DirectionLeft)
                    scene.settle { true }
                }
                assertTrue(SettingsPage.entries.any(::navigationFocused),
                    "Focus returns to Settings navigation from $page; focused=" + scene.nodes().filter {
                        it.config.getOrNull(SemanticsProperties.Focused) == true
                    }.map { it.config.toString() })
                var tabs = 0
                while (!navigationFocused(page) && tabs++ < SettingsPage.entries.size) {
                    val current = SettingsPage.entries.indexOfFirst(::navigationFocused)
                    scene.key(Key.Tab, shift = current > SettingsPage.entries.indexOf(page))
                    scene.settle { true }
                }
                assertTrue(navigationFocused(page), "Tab returns to the selected $page navigation entry")
            }
            scene.key(Key.DirectionUp)
            scene.settle { navigationFocused(SettingsPage.CurrentSession) }
            scene.key(Key.Tab, shift = true)
            scene.settle { navigationFocused(SettingsPage.Hooks) }
            assertEquals(0, fixture.dismissals)
        } finally { scene.close() }
    } }

    test("nested choice initially focuses selected or first and restores trigger across known and missing keys") { offscreenTest {
        var selectedKey by mutableStateOf("two")
        var dismissals = 0
        val commands = mutableListOf<String>()
        val scene = OffscreenScene.create(width = 900, height = 600) {
            val root = rememberComposeSettingsRootRenderer()
            root.Frame(SettingsPage.General,
                listOf(SettingsNavigationEntry(SettingsPage.General, "General")), {}, { dismissals++ }, {}, {
                    root.fields.preferences.Choice("choice", "Choice",
                        listOf(UiChoiceOption("one", "One"), UiChoiceOption("two", "Two")),
                        selectedKey, commands::add, true, null)
                })
        }
        fun optionFocused(label: String) = scene.nodes().any {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Choice: $label") == true &&
                it.config.getOrNull(SemanticsProperties.Selected) != null &&
                it.config.getOrNull(SemanticsProperties.Focused) == true
        }
        fun triggerFocused(triggerLabel: String) = scene.nodes().any {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Choice: $triggerLabel") == true &&
                it.config.getOrNull(SemanticsProperties.Selected) == null &&
                it.config.getOrNull(SemanticsProperties.Focused) == true
        }
        try {
            scene.settle { scene.hasText("Settings") }
            for ((key, triggerLabel, initialOption, otherOption) in listOf(
                listOf("two", "Two", "Two", "One"),
                listOf("missing", "missing", "One", "Two"),
            )) {
                selectedKey = key
                commands.clear()
                scene.settle { scene.hasDescription("Choice: $triggerLabel") }
                scene.clickDescription("Choice: $triggerLabel")
                scene.settle("initial choice focus $key") { optionFocused(initialOption) }
                scene.key(Key.Tab, shift = key == "two")
                scene.settle { optionFocused(otherOption) }
                scene.escape()
                scene.settle("dropdown dismissal restores trigger $key") { !scene.hasText("One") && triggerFocused(triggerLabel) }
                assertEquals(0, dismissals)
                assertTrue(commands.isEmpty())
                scene.key(Key.Enter)
                scene.settle { optionFocused(initialOption) }
                scene.key(Key.DirectionDown)
                scene.key(Key.DirectionUp)
                scene.settle { optionFocused(initialOption) }
                scene.key(Key.Spacebar)
                scene.settle("selection restores trigger $key") { commands.size == 1 && triggerFocused(triggerLabel) }
                assertEquals(listOf(if (key == "two") "two" else "one"), commands)
                assertEquals(0, dismissals)
            }
            scene.escape()
            scene.settle { dismissals == 1 }
        } finally { scene.close() }
    } }

    test("compact choice menu rows show visible focus raster delta and commit once") { offscreenTest {
        val selected = mutableStateOf("one")
        val commands = mutableListOf<String>()
        val scene = OffscreenScene.create(width = 480, height = 240) {
            rememberComposeSettingsRootRenderer().fields.preferences.Choice(
                "density", "Density", listOf(UiChoiceOption("one", "One"), UiChoiceOption("two", "Two")),
                selected.value, { commands += it }, true, null,
            )
        }
        try {
            scene.settle { scene.hasDescription("Density: One") }
            scene.clickDescription("Density: One")
            scene.settle { scene.hasDescription("Density: Two") }
            fun option(name: String) = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Density: $name") == true &&
                    it.config.getOrNull(SemanticsProperties.Selected) != null
            }
            assertTrue(option("Two").boundsInWindow.height in 32f..40f, "Choice option must use compact row geometry.")
            assertTrue(assertNotNull(option("One").config.getOrNull(SemanticsActions.RequestFocus)?.action)())
            scene.settle { option("One").config.getOrNull(SemanticsProperties.Focused) == true }
            repeat(30) { scene.advance() }
            val first = scene.frame()
            assertTrue(first.contentEquals(scene.frame()), "The first focused raster must be stable.")
            scene.key(Key.DirectionDown)
            scene.settle { option("Two").config.getOrNull(SemanticsProperties.Focused) == true }
            assertEquals(true, option("One").config.getOrNull(SemanticsProperties.Selected))
            assertEquals(false, option("Two").config.getOrNull(SemanticsProperties.Selected))
            repeat(30) { scene.advance() }
            val second = scene.frame()
            assertTrue(second.contentEquals(scene.frame()), "The focused raster must be stable.")
            assertFalse(first.contentEquals(second), "Moving focus must change the visible menu raster.")
            assertTrue(commands.isEmpty())
            scene.key(Key.Enter)
            scene.settle { commands.size == 1 && !scene.hasDescription("Density: Two") }
            assertEquals(listOf("two"), commands)
            assertEquals("one", selected.value)
        } finally { scene.close() }
    } }

    test("settings sections use compact insets and retain controlled Toggle disabled admission") { offscreenTest {
        val enabled = mutableStateOf(true)
        val changes = mutableListOf<Boolean>()
        val scene = OffscreenScene.create(width = 600) {
            val fields = rememberComposeSettingsRootRenderer().fields.preferences
            Box(Modifier.semantics { contentDescription = "Compact section frame" }) {
                fields.Section("Compact section") { UiText("Field"); UiText("Value") }
            }
            Surface(
                Modifier.fillMaxWidth().semantics { contentDescription = "Original section frame" },
                shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLowest,
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    UiText("Section", UiTextRole.Title)
                    UiText("Field"); UiText("Value")
                }
            }
            fields.Toggle("Controlled target", false, changes::add, enabled.value, "Complete supporting text")
        }
        fun toggle() = scene.nodes().single {
            it.config.getOrNull(SemanticsProperties.Role) == Role.Checkbox &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }
        try {
            scene.settle { scene.hasText("Controlled target") }
            fun frame(name: String) = scene.nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(name) == true
            }.boundsInRoot
            assertTrue(frame("Compact section frame").height < frame("Original section frame").height)
            val inset = scene.text("Compact section").boundsInRoot.left - frame("Compact section frame").left
            assertTrue(inset in 7f..9f, "Section should use the compact 8dp horizontal inset.")
            assertTrue(toggle().boundsInRoot.height in 32f..40f, "Toggle should retain a compact reachable target.")
            val retained = assertNotNull(toggle().config.getOrNull(SemanticsActions.OnClick)?.action)
            scene.requestFocus(toggle())
            scene.settle { toggle().config.getOrNull(SemanticsProperties.Focused) == true }
            assertEquals(1, scene.nodes().count { it.config.getOrNull(SemanticsProperties.Focused) == true })
            assertTrue(changes.isEmpty(), "Moving focus onto the toggle does not check it")
            scene.click("Controlled target")
            scene.click("Controlled target")
            assertEquals(listOf(true, true), changes, "The renderer never invents an optimistic checked value.")
            assertTrue(scene.hasText("Complete supporting text"))
            enabled.value = false
            scene.settle { SemanticsProperties.Disabled in toggle().config }
            retained()
            assertEquals(listOf(true, true), changes)
            scene.frame()
        } finally { scene.close() }
    } }

    for ((width, height, fontScale) in listOf(Triple(1024, 768, 1f), Triple(320, 240, 1.5f))) {
        test("all Settings pages keep selected navigation errors and Close reachable ${width}x$height font=$fontScale") { settingsRootScene { fixture ->
            fixture.global.operationFailure.value = settingsFailure
            val scene = OffscreenScene.create(width = width, height = height) {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                    SettingsContent(
                        fixture.root, rememberComposeSettingsRootRenderer(), { fixture.dismissals++ }, {},
                        SettingsHostCapabilities(
                            directoryBrowsing = false, contextPathEditing = false,
                            providerLogin = false, frontendErrorHooks = false,
                        ),
                    )
                }
            }
            try {
                scene.settle { scene.hasText("Input") }
                for (page in SettingsPage.entries) {
                    fixture.root.selectPage(page)
                    fixture.global.operationFailure.value = settingsFailure
                    scene.settle {
                        scene.hasDescription("Settings content ${page.name}") &&
                            scene.nodes().any {
                                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Settings page ${page.name}") == true &&
                                    it.config.getOrNull(SemanticsProperties.Selected) == true && it.boundsInWindow.width > 0
                            }
                    }
                    val selected = scene.nodes().single {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Settings page ${page.name}") == true
                    }
                    assertEquals(Role.Tab, selected.config.getOrNull(SemanticsProperties.Role))
                    assertTrue(selected.boundsInWindow.left >= 0 && selected.boundsInWindow.right <= width)
                    val close = scene.nodes().single {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Dismiss settings") == true
                    }.boundsInWindow
                    assertTrue(close.top >= 0 && close.bottom <= height, "$page Close at $close")
                    assertEquals(1, scene.textCount(settingsFailure.displayText()))
                    val body = scene.nodes().single {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Settings content ${page.name}") == true
                    }
                    assertTrue(body.boundsInWindow.height > 0, "$page has a finite content viewport")
                    val scroll = assertNotNull(body.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
                    assertTrue(assertNotNull(selected.config.getOrNull(SemanticsActions.RequestFocus)?.action).invoke())
                    if (scroll.maxValue() > 0) {
                        scene.key(Key.PageDown)
                        scene.settle { scroll.value() > 0 }
                        scene.key(Key.PageUp)
                        scene.settle { scroll.value() == 0f }
                    }
                }
                scene.clickDescription("Dismiss settings")
                assertEquals(1, fixture.dismissals)
                assertEquals(0, fixture.global.closes + fixture.source.closes)
                scene.frame()
            } finally { scene.close() }
        } }
    }

    test("explicit unavailable readiness disables capabilities without replacing shared Settings") { settingsRootScene { fixture ->
        var logins = 0
        val scene = OffscreenScene.create {
            val graphical = rememberComposeSettingsRootRenderer()
            val renderer = object : SettingsRootRenderer by graphical {
                @Composable override fun Rename(viewModel: SessionRenameViewModel, onDismiss: () -> Unit) {
                    UiText("Available exact Rename slot")
                }
            }
            SettingsContent(
                fixture.root, renderer, {}, { logins++ },
                SettingsHostCapabilities(
                    directoryBrowsing = false, contextPathEditing = false,
                    providerLogin = false, frontendErrorHooks = false,
                ),
            )
        }
        try {
            scene.settle { scene.hasText("Input") }
            scene.selectSettingsPage(SettingsPage.ContextSources)
            scene.settle { scene.hasText("Context source path editing is unavailable in this host.") }
            assertFalse(scene.hasText("Add source"))
            scene.selectSettingsPage(SettingsPage.Providers)
            scene.settle { scene.hasText("+ Add ChatGPT OAuth") }
            scene.click("+ Add ChatGPT OAuth")
            scene.frame()
            assertTrue(fixture.global.loginTargets.isEmpty())
            assertEquals(0, logins)
            assertTrue(scene.hasText("ChatGPT OAuth sign-in is unavailable in this host."))
            scene.selectSettingsPage(SettingsPage.Hooks)
            scene.settle { scene.hasText("Backend notifications") }
            assertFalse(scene.hasText("Frontend shell hooks are unavailable in this host."))
            scene.selectSettingsPage(SettingsPage.CurrentSession)
            scene.settle { scene.hasText("Rename") }
            assertFalse(scene.hasText("Browse"))
            scene.click("Rename")
            scene.settle { fixture.root.session.rename.value != null && scene.hasText("Available exact Rename slot") }
            assertNotNull(fixture.root.session.rename.value)
            assertEquals(0, fixture.source.closes)
        } finally { scene.close() }
    } }
    test("Settings navigation clears the single host failure without closing its owner") { settingsRootScene { fixture ->
        fixture.global.operationFailure.value = settingsFailure
        var capturedNavigation = emptyList<SettingsNavigationEntry>()
        val scene = OffscreenScene.create {
            val graphical = rememberComposeSettingsRootRenderer()
            val renderer = object : SettingsRootRenderer by graphical {
                @Composable
                override fun Frame(
                    selectedPage: SettingsPage, routeKey: Any, navigation: List<SettingsNavigationEntry>,
                    onSelect: (SettingsPage) -> Unit, onDismiss: () -> Unit, onEscape: () -> Unit,
                    banner: @Composable () -> Unit, content: @Composable () -> Unit,
                ) {
                    capturedNavigation = navigation
                    graphical.Frame(selectedPage, routeKey, navigation, onSelect, onDismiss, onEscape, banner, content)
                }
            }
            SettingsContent(fixture.root, renderer, { fixture.dismissals++ }, {})
        }
        try {
            scene.settle { scene.hasText("Input") }
            assertEquals(1, scene.textCount(settingsFailure.displayText()))
            assertEquals(SettingsPage.entries, capturedNavigation.map { it.page })
            val markers = linkedMapOf(
                SettingsPage.General to "Input", SettingsPage.Environments to "Execution environments",
                SettingsPage.ContextSources to "Built-in sources",
                SettingsPage.Providers to "Providers", SettingsPage.Mcp to "MCP servers",
                SettingsPage.Hooks to "Backend notifications", SettingsPage.CurrentSession to "Identity",
                SettingsPage.NewSession to "Title generation",
            )
            for ((page, marker) in markers) {
                scene.selectSettingsPage(page)
                scene.settle { scene.hasText(marker) }
                assertEquals(page, fixture.root.selectedPage.value)
                if (page != SettingsPage.General) assertEquals(0, scene.textCount(settingsFailure.displayText()))
                assertFalse(scene.hasText("A settings operation failed."))
                scene.frame()
            }
            fixture.global.operationFailure.value = settingsFailure
            scene.settle { scene.hasText("Dismiss") }
            scene.click("Dismiss")
            scene.settle { !scene.hasText(settingsFailure.displayText()) }
            assertNull(fixture.global.operationFailure.value)
            scene.clickDescription("Dismiss settings")
            assertEquals(1, fixture.dismissals)
        } finally { scene.close() }
        assertEquals(0, fixture.global.closes)
        assertEquals(0, fixture.source.closes)
        assertFalse(fixture.global.applicationPreferences.state.value.closed)
    } }

    test("leaving pages clears exact child slots and Ready exposes independent frontend error Hooks") { settingsRootScene { fixture ->
        var renameClicks = 0
        var renameSlot: SessionRenameViewModel? = null
        var dismissRename: (() -> Unit)? = null
        val scene = OffscreenScene.create {
            val graphical = rememberComposeSettingsRootRenderer()
            val sessionFields = object : SettingsRenderer by graphical.fields.session {
                @Composable override fun Action(
                    label: String, onClick: () -> Unit, enabled: Boolean, autoFocus: Boolean, role: UiActionRole,
                ) {
                    graphical.fields.session.Action(
                        label, { if (label == "Rename") renameClicks++; onClick() }, enabled, autoFocus, role,
                    )
                }
            }
            val renderer = object : SettingsRootRenderer by graphical {
                override val fields = graphical.fields.copy(session = sessionFields)
                @Composable
                override fun Rename(viewModel: SessionRenameViewModel, onDismiss: () -> Unit) {
                    renameSlot = viewModel
                    dismissRename = onDismiss
                    UiText("Captured rename slot")
                }
            }
            SettingsContent(fixture.root, renderer, {}, {})
        }
        try {
            scene.settle { scene.hasText("Input") }
            scene.selectSettingsPage(SettingsPage.ContextSources)
            scene.settle { scene.hasText("Add source") }
            scene.click("Add source")
            scene.settle { scene.hasText("Add context source") }
            fixture.root.selectPage(SettingsPage.General)
            scene.settle { scene.hasText("Input") && !scene.hasText("Add context source") }
            assertEquals(ContextSourceSettingsDialog.Hidden, fixture.global.contextSourceSettings.state.value.dialog)
            scene.selectSettingsPage(SettingsPage.CurrentSession)
            scene.settle("Current Session page") { scene.hasText("Rename") }
            scene.click("Rename")
            assertEquals(1, renameClicks, "Rename pointer activation at ${scene.text("Rename").boundsInWindow}")
            scene.settle("Rename command opens its exact child") { fixture.root.session.rename.value != null }
            val rename = assertNotNull(fixture.root.session.rename.value)
            scene.settle { scene.hasText("Captured rename slot") && renameSlot === rename.viewModel }
            val oldDismiss = assertNotNull(dismissRename)
            fixture.root.selectPage(SettingsPage.General)
            scene.settle("Leaving Rename clears its child") { scene.hasText("Input") && fixture.root.session.rename.value == null }
            assertFalse(rename.viewModel.isActive)
            scene.selectSettingsPage(SettingsPage.CurrentSession)
            scene.settle("Returned Current Session page") { scene.hasText("Rename") }
            scene.click("Rename")
            scene.settle { scene.hasText("Captured rename slot") && fixture.root.session.rename.value != null }
            val next = assertNotNull(fixture.root.session.rename.value)
            oldDismiss()
            assertSame(next, fixture.root.session.rename.value)
            assertNotNull(dismissRename)()
            scene.settle { fixture.root.session.rename.value == null && !scene.hasText("Captured rename slot") }
            assertFalse(scene.hasText("Browse"))
            scene.selectSettingsPage(SettingsPage.Hooks)
            scene.settle { scene.hasText("Frontend errors") && scene.nodes().any {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text ->
                    text.text.startsWith("frontend-error ")
                } == true
            } }
            assertFalse(scene.hasText("Frontend shell hooks are unavailable in this host."))
            assertEquals(1, scene.nodes().count {
                it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text.startsWith("notify ") } == true
            })
            assertTrue(fixture.global.frontendHookPorts.saved.isEmpty())
            assertEquals(0, fixture.source.closes)
        } finally { scene.close() }
    } }

    test("component dialog hosts remain outside the page branch and carry their exact tokens") { settingsRootScene { fixture ->
        val scene = OffscreenScene.create { SettingsContent(fixture.root, rememberComposeSettingsRootRenderer(), {}, {}) }
        try {
            scene.settle { scene.hasText("Input") }
            fixture.global.hookSettings.add()
            scene.settle { scene.hasText("Add Hook") }
            val hook = assertIs<HookSettingsDialog.Editing>(fixture.global.hookSettings.state.value.dialog)
            scene.click("Cancel")
            scene.settle { !scene.hasText("Add Hook") && scene.hasText("Input") }
            assertEquals(HookSettingsDialog.Hidden, fixture.global.hookSettings.state.value.dialog)
            fixture.global.mcpSettings.add()
            scene.settle { scene.hasText("Add MCP server") }
            assertIs<McpSettingsDialog.Editing>(fixture.global.mcpSettings.state.value.dialog)
            fixture.global.hookSettings.dismiss(hook.token)
            assertIs<McpSettingsDialog.Editing>(fixture.global.mcpSettings.state.value.dialog)
            scene.click("Cancel")
            scene.settle { !scene.hasText("Add MCP server") && scene.hasText("Input") }
            assertEquals(1, fixture.global.hookPorts.releases)
            assertEquals(1, fixture.global.mcpPorts.editReleases)
        } finally { scene.close() }
    } }

    test("Login intent uses the latest callback and the separately retained MCP consumer survives popup removal") { settingsRootScene { fixture ->
        val visible = mutableStateOf(true)
        val latest = mutableStateOf(false)
        var oldCalls = 0
        var currentCalls = 0
        var opens = 0
        var cancelled = 0
        val gate = CompletableDeferred<Unit>()
        val scene = OffscreenScene.create {
            McpSettingsEffects(fixture.global.mcpSettings) {
                opens++
                try { gate.await(); true } catch (failure: CancellationException) { cancelled++; throw failure }
            }
            if (visible.value) SettingsContent(
                fixture.root, rememberComposeSettingsRootRenderer(), {},
                if (latest.value) ({ currentCalls++; visible.value = false }) else ({ oldCalls++ }),
            ) else UiText("Login host")
        }
        try {
            scene.settle { scene.hasText("Input") }
            fixture.global.mcpSettings.details("server")
            scene.settle { fixture.global.mcpSettings.state.value.dialog is McpSettingsDialog.Details }
            val token = (fixture.global.mcpSettings.state.value.dialog as McpSettingsDialog.Details).token
            fixture.global.mcpSettings.login(token)
            scene.settle { opens == 1 }
            latest.value = true
            scene.settle { scene.hasText("Input") }
            fixture.global.intents.send(GlobalSettingsEffect.OpenLogin())
            scene.settle { scene.hasText("Login host") }
            assertEquals(0, oldCalls)
            assertEquals(1, currentCalls)
            assertEquals(0, cancelled)
            assertEquals(0, fixture.global.closes)
            gate.complete(Unit)
            scene.settle { true }
            visible.value = true
            scene.settle { scene.hasText("Input") }
            assertEquals(1, opens)
            assertEquals(0, cancelled)
            assertEquals(0, fixture.global.usageRefreshes)
            assertEquals(0, fixture.global.mcpPorts.logins.single().cancellations)
        } finally { scene.close() }
    } }

    test("SettingsPage.Environments hides revoked daemons and allows renaming and removing local daemon") { settingsRootScene { fixture ->
        val scene = OffscreenScene.create(width = 960, height = 640) {
            SettingsContent(fixture.root, rememberComposeSettingsRootRenderer(), { fixture.dismissals++ }, {})
        }
        try {
            scene.settle { scene.hasText("Input") }
            scene.selectSettingsPage(SettingsPage.Environments)
            scene.settle {
                scene.hasText("Execution environments") &&
                    scene.hasText("Workshop (offline)")
            }
            assertFalse(scene.hasText("Remote Mac"))
            assertFalse(scene.hasText("local"))
            assertFalse(scene.hasText("remote-mac"))

            scene.click("Workshop (offline)")
            scene.settle {
                scene.hasText("Platform: Linux") &&
                    scene.hasText("Hostname: workshop-box") &&
                    scene.hasText("Edit") &&
                    scene.hasText("Remove")
            }

            scene.click("Edit")
            scene.settle { scene.hasText("Edit environment") && scene.hasText("Save") }
            val editAction = assertNotNull(
                scene.nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }.singleOrNull(),
            )
            assertTrue(editAction(androidx.compose.ui.text.AnnotatedString("Workshop renamed")))
            scene.click("Save")
            scene.settle { scene.hasText("Workshop renamed (offline)") && !scene.hasText("Edit environment") }

            scene.click("Workshop renamed (offline)")
            scene.settle { scene.hasText("Platform: Linux") && scene.hasText("Remove") }
            scene.click("Remove")
            scene.settle { scene.hasText("Remove environment") && scene.hasText("Remove 'Workshop renamed'?") }
            scene.click("Remove")
            scene.settle {
                fixture.global.revokedEnvironmentIds == listOf(EnvironmentId("local")) &&
                    scene.hasText("No execution environments available") &&
                    !scene.hasText("Workshop renamed (offline)")
            }

            scene.click("Connect")
            scene.settle {
                scene.hasText("Connect remote environment") && scene.hasText("Generate command")
            }
            scene.click("Generate command")
            scene.settle {
                scene.hasText("curl -fsSL https://kodex.example/connect.sh | sh -s -- --token web_tok") &&
                    scene.hasText("Copy Unix command") &&
                    scene.hasText("Copy PowerShell command") &&
                    scene.hasText("Regenerate command")
            }
        } finally { scene.close() }
    } }

    test("ACP overview entries open an independently navigable client detail") { settingsRootScene { fixture ->
        fixture.global.acpClients = listOf(AcpClientConfig(
            "agy-1", "Local agy", "host", command = "agy", online = true, updatedAt = Instant.fromEpochMilliseconds(0),
        ))
        val scene = OffscreenScene.create(width = 960, height = 720) {
            SettingsContent(fixture.root, rememberComposeSettingsRootRenderer(), { fixture.dismissals++ }, {})
        }
        try {
            scene.settle { scene.hasText("Input") }
            scene.selectSettingsPage(SettingsPage.Providers)
            scene.settle { scene.hasText("Local agy") }
            scene.click("Local agy")
            scene.settle { scene.hasText("Account usage") && scene.hasText("Connection") }
            assertEquals(ProvidersRoute.AcpClientDetail("agy-1"), fixture.global.providersSettings.state.value.route)
            scene.click("Edit…")
            scene.settle { fixture.global.providersSettings.state.value.dialog is ProvidersDialog.EditAcpClient }
            scene.key(Key.Escape)
            scene.settle { fixture.global.providersSettings.state.value.dialog == ProvidersDialog.Hidden }
            assertEquals(ProvidersRoute.AcpClientDetail("agy-1"), fixture.global.providersSettings.state.value.route)
            scene.key(Key.Escape)
            scene.settle { fixture.global.providersSettings.state.value.route == ProvidersRoute.Overview }
            assertEquals("agy-1", fixture.global.providersSettings.state.value.returnFocusAcpClientId)
            assertEquals(0, fixture.dismissals)
        } finally { scene.close() }
    } }

    test("EditAcpClient disables Environment Choice on edit, enables it on add, edits launch fields, and shows save feedback") { settingsRootScene { fixture ->
        val cachedOption = AcpConfigOption(
            id = "model",
            name = "Model",
            currentValue = "m1",
            options = listOf(AcpConfigChoice("m1", "M1")),
        )
        fixture.global.environmentsState.value = listOf(
            EnvironmentDescriptor(
                EnvironmentId("env-a"), "Workstation A", OsPlatform.Linux, "box-a",
                EnvironmentCapabilities(), EnvironmentStatus.Online,
            ),
            EnvironmentDescriptor(
                EnvironmentId("env-b"), "Workstation B", OsPlatform.Macos, "box-b",
                EnvironmentCapabilities(), EnvironmentStatus.Online,
            ),
        )
        fixture.global.acpClients = listOf(
            AcpClientConfig(
                id = "agy-1",
                name = "Local agy",
                environmentId = "env-a",
                environmentName = "Workstation A",
                command = "agy",
                args = listOf("acp"),
                defaults = mapOf("model" to "m1"),
                cachedConfigOptions = listOf(cachedOption),
                online = true,
                updatedAt = Instant.fromEpochMilliseconds(0),
            ),
        )
        val scene = OffscreenScene.create(width = 960, height = 820) {
            SettingsContent(fixture.root, rememberComposeSettingsRootRenderer(), { fixture.dismissals++ }, {})
        }
        fun assertNoMiddleDot() {
            val allText = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString("\n") { it.text }
            assertFalse(0x00B7.toChar() in allText, allText)
        }
        try {
            scene.settle { scene.hasText("Input") }
            scene.selectSettingsPage(SettingsPage.Providers)
            scene.settle { scene.hasText("Local agy") && scene.hasText("+ Add ACP client") }
            assertNoMiddleDot()

            // 1) Add mode enables real Environment Choice and allows selecting Workstation B.
            scene.click("+ Add ACP client")
            scene.settle {
                scene.hasText("Add ACP client") && scene.hasDescription("Environment: Workstation A")
            }
            val addEnvChoice = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Environment: Workstation A") == true
            }
            assertFalse(SemanticsProperties.Disabled in addEnvChoice.config, "Environment Choice must be enabled in add mode")
            assertFalse(scene.hasText("To change the environment, add a new ACP client."))
            scene.clickDescription("Environment: Workstation A")
            scene.settle { scene.hasDescription("Environment: Workstation B") }
            scene.clickDescription("Environment: Workstation B")
            scene.settle {
                (fixture.global.providersSettings.state.value.dialog as? ProvidersDialog.EditAcpClient)
                    ?.draft?.environmentId == "env-b"
            }
            scene.click("Cancel")
            scene.settle { fixture.global.providersSettings.state.value.dialog == ProvidersDialog.Hidden }

            // 2) Edit mode disables real Environment Choice, renders clear notes, allows editing Name/Command/Args/Defaults & saving.
            scene.click("Local agy")
            scene.settle { scene.hasText("Edit…") && scene.hasText("Connection") }
            scene.click("Edit…")
            scene.settle {
                scene.hasText("ACP client: Local agy") &&
                    scene.hasDescription("Environment: Workstation A") &&
                    scene.hasText("To change the environment, add a new ACP client.") &&
                    scene.hasText("Command and argument changes apply on the next connection.")
            }
            val editEnvChoice = scene.nodes().first {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Environment: Workstation A") == true
            }
            assertTrue(SemanticsProperties.Disabled in editEnvChoice.config, "Environment Choice must be disabled in edit mode")
            assertNoMiddleDot()

            // Keyboard Tab traverses cleanly without trapping on disabled Environment Choice.
            scene.key(Key.Tab)
            scene.settle { true }
            val editDlg = assertIs<ProvidersDialog.EditAcpClient>(fixture.global.providersSettings.state.value.dialog)
            assertEquals("env-a", editDlg.draft.environmentId)

            fixture.global.providersSettings.updateAcpClientDraft(editDlg.token) {
                it.copy(
                    name = "Local agy v2",
                    command = "/opt/agy/agy",
                    argsText = "acp --v2",
                    defaults = mapOf("model" to "m2"),
                )
            }
            scene.settle {
                scene.hasText("Save command and argument changes before probing options.")
            }
            val disabledProbe = scene.nodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Probe options" } == true &&
                    generateSequence(node) { it.parent }.any { SemanticsProperties.Disabled in it.config }
            }
            assertTrue(disabledProbe, "Probe options action must be disabled while launch changes are unsaved")

            scene.scrollToVisibleText("Save")
            scene.click("Save")
            scene.settle {
                fixture.global.providersSettings.state.value.dialog == ProvidersDialog.Hidden &&
                    scene.hasText("Local agy v2") &&
                    scene.hasText("Command: /opt/agy/agy") &&
                    scene.hasText("Arguments: acp --v2")
            }
            assertEquals(listOf("acp", "--v2"), fixture.global.acpClients.single().args)
            assertEquals(mapOf("model" to "m2"), fixture.global.acpClients.single().defaults)
            assertNoMiddleDot()
        } finally { scene.close() }
    } }

    test("SettingsPage.Providers U2 supports L1 overview, L2 detail drilldown, live rule preview, and layered Escape") { settingsRootScene { fixture ->
        val relay = ProviderSummary(
            id = "relay-1",
            label = "Code4AI Relay",
            protocol = ProviderProtocol.CodexApi,
            capabilities = setOf(ProviderCapability.Llm, ProviderCapability.Image),
            compactionStrategy = ProviderCompactionStrategy.LocalSummary(),
            baseUrl = "https://code4ai.top/v1",
            apiKeyMasked = "sk-...1234",
            imageModel = "gpt-image-1.5",
            generation = 1L,
            updatedAt = Instant.fromEpochMilliseconds(0),
        )
        fixture.global.providerCatalogs.value = listOf(
            ProviderCatalogEntry(
                provider = relay,
                baseModels = listOf(
                    ModelInfo(OpenAiModelId("gpt-5.4"), "GPT 5.4", contextWindow = 272_000L),
                    ModelInfo(OpenAiModelId("gpt-5.4-mini"), "GPT 5.4 Mini", contextWindow = 272_000L),
                ),
                catalogStatus = ModelCatalogStatus(ModelCatalogSource.Remote, 2),
            ),
        )
        val scene = OffscreenScene.create(width = 960, height = 720) {
            SettingsContent(fixture.root, rememberComposeSettingsRootRenderer(), { fixture.dismissals++ }, {})
        }
        try {
            scene.settle { scene.hasText("Input") }
            scene.selectSettingsPage(SettingsPage.Providers)
            scene.settle {
                scene.hasText("Code4AI Relay") &&
                    scene.hasText("code4ai.top") &&
                    scene.hasText("ACP clients") &&
                    scene.hasText("Tool routing")
            }

            // Drill from L1 Overview into L2 ProviderDetail
            scene.click("Code4AI Relay")
            scene.settle {
                fixture.global.providersSettings.state.value.route == ProvidersRoute.ProviderDetail("relay-1") &&
                    scene.hasText("← Providers") &&
                    scene.hasText("Connection") &&
                    scene.hasText("Capabilities") &&
                    scene.hasText("Compaction") &&
                    scene.hasText("Models") &&
                    scene.hasText("Danger zone")
            }

            // Open Add override rule modal and verify live KMP preview + RaisedAboveCatalog warning
            fixture.global.providersSettings.openAddRule("relay-1")
            scene.settle { scene.hasText("Add override rule") }
            val ruleDlg = assertIs<ProvidersDialog.EditRule>(fixture.global.providersSettings.state.value.dialog)
            fixture.global.providersSettings.updateRuleDraft(ruleDlg.token) {
                it.copy(pattern = "gpt-5*", contextWindowText = "1m")
            }
            scene.settle {
                scene.hasText("Parsed context window: 1,000,000 tokens") &&
                    scene.hasText("Live preview (2/2 matched)") &&
                    scene.hasText("Warning: Raises above catalog context window.")
            }

            // Layer 1: clicking Cancel closes the Rule modal while staying on L2 ProviderDetail
            scene.click("Cancel")
            scene.settle {
                fixture.global.providersSettings.state.value.dialog == ProvidersDialog.Hidden &&
                    scene.hasText("← Providers")
            }
            assertEquals(0, fixture.dismissals)

            // Layer 2 Key.Escape returns from L2 ProviderDetail to L1 Overview without closing Settings
            scene.key(Key.Escape)
            scene.settle {
                fixture.global.providersSettings.state.value.route == ProvidersRoute.Overview &&
                    scene.hasText("Tool routing")
            }
            assertEquals(0, fixture.dismissals)

            // Layer 3 Key.Escape on L1 Overview dismisses Settings
            scene.key(Key.Escape)
            scene.settle { fixture.dismissals == 1 }
            assertEquals(1, fixture.dismissals)
        } finally { scene.close() }
    } }

    test("SettingsPage.Environments Details manages shells with Refresh, default override, Direct and minimal Derived forms, and Remove") { settingsRootScene { fixture ->
        val devEnvId = EnvironmentId("dev-box")
        fixture.global.environmentsState.value = listOf(
            EnvironmentDescriptor(
                environmentId = devEnvId,
                displayName = "Dev Box",
                osPlatform = OsPlatform.Linux,
                hostname = "dev.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Online,
            ),
        )
        fixture.global.shellCatalogs[devEnvId] = EnvironmentShellCatalog(
            environmentId = devEnvId,
            osPlatform = OsPlatform.Linux,
            defaultShell = "bash",
            hostDefaultShell = "bash",
            shells = listOf(
                EnvironmentShellDescriptor(
                    name = "bash",
                    kind = ShellKind.Bash,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct("/bin/bash"),
                    version = "5.2",
                    isDefault = true,
                ),
                EnvironmentShellDescriptor(
                    name = "python",
                    kind = ShellKind.Python,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct("/usr/bin/python3"),
                    version = "3.12",
                ),
                EnvironmentShellDescriptor(
                    name = "ml-py",
                    kind = ShellKind.Python,
                    source = EnvironmentShellSource.Registered,
                    spec = ShellLaunchSpec.Derived("python", "import math"),
                    description = "ML python",
                ),
            ),
        )
        fixture.global.refreshShellsBody = { envId ->
            val cur = fixture.global.shellCatalogs.getValue(envId)
            val updated = cur.copy(
                shells = cur.shells + EnvironmentShellDescriptor(
                    name = "zsh",
                    kind = ShellKind.Zsh,
                    source = EnvironmentShellSource.AutoDetected,
                    spec = ShellLaunchSpec.Direct("/bin/zsh"),
                    version = "5.9",
                ),
            )
            fixture.global.shellCatalogs[envId] = updated
            updated
        }
        val rasterWithMultiline = object : UiRenderer by RasterUiRenderer {
            @Composable
            override fun UiEditor(
                text: String, cursorOffset: Int, onChange: (String, Int) -> Long?,
                onSubmit: (text: String, cursorOffset: Int) -> Unit, label: String, enabled: Boolean,
                readOnly: Boolean, autoFocus: Boolean, multiline: Boolean, maximumLines: Int,
                submitKey: SubmitKey, revision: Long?,
            ) {
                if (!multiline) {
                    RasterUiRenderer.UiEditor(
                        text, cursorOffset, onChange, onSubmit, label, enabled,
                        readOnly, autoFocus, false, maximumLines, submitKey, revision,
                    )
                } else {
                    androidx.compose.material3.OutlinedTextField(
                        value = text,
                        onValueChange = { next -> if (enabled && !readOnly) onChange(next, next.length) },
                        label = if (label.isEmpty()) null else ({ androidx.compose.material3.Text(label) }),
                        enabled = enabled,
                        readOnly = readOnly,
                        maxLines = maximumLines,
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
                    )
                }
            }
        }
        val scene = OffscreenScene.create(width = 960, height = 760) {
            WithUiRenderer(rasterWithMultiline) {
                SettingsContent(fixture.root, rememberComposeSettingsRootRenderer(), { fixture.dismissals++ }, {})
            }
        }
        fun assertNoMiddleDot() {
            val allText = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString("\n") { it.text }
            assertFalse(0x00B7.toChar() in allText, allText)
        }
        try {
            scene.settle { scene.hasText("Input") }
            scene.selectSettingsPage(SettingsPage.Environments)
            scene.settle { scene.hasText("Dev Box") }
            scene.click("Dev Box")
            scene.settle {
                scene.hasText("Shells") &&
                    scene.hasText("Default shell: bash (host default)") &&
                    scene.hasText("bash (bash, Auto-detected, default)") &&
                    scene.hasText("python (python, Auto-detected)") &&
                    scene.hasText("ml-py (python, Registered)")
            }
            assertNoMiddleDot()

            // Refresh discovers zsh
            scene.click("Refresh")
            scene.settle { scene.hasText("zsh (zsh, Auto-detected)") }
            assertNoMiddleDot()

            // Set default -> Reset to host default
            scene.click("Set default")
            scene.settle { scene.hasText("Reset to host default") }
            scene.click("Reset to host default")
            scene.settle { scene.hasText("Default shell: bash (host default)") && !scene.hasText("Reset to host default") }

            // Add shell -> Direct fields visible -> Derived with python base locks Kind to python & hides env/login
            scene.click("Add shell")
            scene.settle {
                scene.hasText("Add shell") &&
                    scene.hasText("Executable") &&
                    scene.hasText("Environment variables (KEY=VALUE, one per line)") &&
                    scene.hasText("Login mode")
            }
            val addDlg = assertIs<EnvironmentSettingsDialog.EditingShell>(fixture.global.environmentSettings.state.value.dialog)
            fixture.global.environmentSettings.updateShellDraft(addDlg.token) {
                it.copy(name = "py-extra", mode = EnvironmentShellFormMode.Derived, base = "python", script = "import os")
            }
            scene.settle {
                scene.hasText("Init script") &&
                    scene.hasText("Locked to Python because base shell 'python' is Python.") &&
                    !scene.hasText("Environment variables (KEY=VALUE, one per line)") &&
                    !scene.hasText("Login mode")
            }
            assertNoMiddleDot()
            scene.click("Save")
            scene.settle {
                scene.hasText("py-extra (python, Registered)") &&
                    !scene.hasText("Init script")
            }

            // Remove registered shell 'ml-py'
            val detailsAfterAdd = assertIs<EnvironmentSettingsDialog.Details>(fixture.global.environmentSettings.state.value.dialog)
            fixture.global.environmentSettings.requestDeleteShell(detailsAfterAdd.token, "ml-py")
            scene.settle { scene.hasText("Remove shell") && scene.hasText("Remove shell 'ml-py' from 'Dev Box'?") }
            scene.click("Remove")
            scene.settle { !scene.hasText("ml-py (python, Registered)") && scene.hasText("py-extra (python, Registered)") }
            assertNoMiddleDot()
        } finally { scene.close() }
    } }
}

private fun OffscreenScene.selectSettingsPage(page: SettingsPage) {
    val node = nodes().first { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Settings page ${page.name}") == true }
    assertTrue(assertNotNull(node.config.getOrNull(SemanticsActions.OnClick)?.action)())
}

private fun OffscreenScene.textCount(value: String): Int = nodes().count {
    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true
}

internal suspend fun settingsRootScene(block: suspend (RootSettingsFixture) -> Unit) = offscreenTest {
    val owner = CoroutineScope(currentCoroutineContext() + Job(currentCoroutineContext()[Job]))
    val fixture = RootSettingsFixture(owner)
    try { block(fixture) } finally { fixture.root.close(); owner.coroutineContext.job.cancelAndJoin() }
}

internal class RootSettingsFixture(owner: CoroutineScope) {
    val global = RootGlobalFixture(owner)
    val source = SessionSettingsSource()
    val root = createSettingsViewModel(
        SettingsPage.General, global,
        createSessionSettingsViewModel(SessionSettingsDependencies(
            source = source,
            providerCatalogs = DefaultsPorts().providerCatalogs,
            reportUnhandledError = { failure, _ -> throw AssertionError("Unexpected Session failure", failure) },
        ), owner),
        createNewSessionDefaultsViewModel(DefaultsPorts(), owner),
    )
    var dismissals = 0
}

internal class RootGlobalFixture(owner: CoroutineScope) : GlobalSettingsViewModel {
    val preferencesPorts = PreferencePorts(20 to 30)
    val titlePorts = TitlePorts()
    val contextPorts = ContextPorts()
    val hookPorts = HookPorts(NotificationHookType.entries.toSet())
    val frontendHookPorts = HookPorts(setOf(NotificationHookType.StopUnhandledError)).apply {
        hooks.value = listOf(NotificationHook(
            "frontend-error", setOf(NotificationHookType.StopUnhandledError), "frontend-error-command", "local",
        ))
    }
    val mcpPorts = McpPorts()
    val environmentsState = MutableStateFlow(
        listOf(
            EnvironmentDescriptor(
                EnvironmentId("local"), "Workshop", OsPlatform.Linux, "workshop-box",
                EnvironmentCapabilities(), EnvironmentStatus.Offline,
            ),
            EnvironmentDescriptor(
                environmentId = EnvironmentId("remote-mac"),
                displayName = "Remote Mac",
                osPlatform = OsPlatform.Macos,
                hostname = "mac.local",
                capabilities = EnvironmentCapabilities(),
                status = EnvironmentStatus.Revoked,
                lastHeartbeatEpochMillis = 5_000L,
            ),
        ),
    )
    val revokedEnvironmentIds = mutableListOf<EnvironmentId>()
    val shellCatalogs = mutableMapOf<EnvironmentId, EnvironmentShellCatalog>()
    var refreshShellsBody: (suspend (EnvironmentId) -> EnvironmentShellCatalog)? = null
    val loginTargets = mutableListOf<OpenAiOAuthTarget>()
    val providerCatalogs = MutableStateFlow(DefaultsPorts().providerCatalogs.value)
    val toolRouting = MutableStateFlow(ToolRoutingSettings())
    override val applicationPreferences = createApplicationPreferencesViewModel(preferencesPorts, owner)
    override val sessionTitleSettings = createSessionTitleSettingsViewModel(titlePorts, owner)
    override val contextSourceSettings = createContextSourceSettingsViewModel(contextPorts, owner)
    override val hookSettings = createHookSettingsViewModel(hookPorts, owner)
    override val frontendErrorHooks = createHookSettingsViewModel(frontendHookPorts, owner)
    override val mcpSettings = createMcpSettingsViewModel(mcpPorts, owner)
    override val operationFailure = MutableStateFlow<io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure?>(null)
    override val environmentSettings = createEnvironmentSettingsViewModel(object : EnvironmentSettingsDependencies {
        override val environments = environmentsState
        override suspend fun revoke(environmentId: EnvironmentId): Boolean {
            revokedEnvironmentIds += environmentId
            environmentsState.value = environmentsState.value.map {
                if (it.environmentId == environmentId) it.copy(status = EnvironmentStatus.Revoked) else it
            }
            return true
        }
        override suspend fun rename(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor {
            lateinit var updated: EnvironmentDescriptor
            environmentsState.value = environmentsState.value.map {
                if (it.environmentId == environmentId) it.copy(displayName = displayName).also { d -> updated = d } else it
            }
            return updated
        }
        override suspend fun createConnectCommand(
            displayName: String?,
            foreground: Boolean,
        ): io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand =
            io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand(
                unixCommand = "curl -fsSL https://kodex.example/connect.sh | sh -s -- --token web_tok",
                windowsCommand = "& ([scriptblock]::Create((irm 'https://kodex.example/connect.ps1'))) -Token 'web_tok'",
                expiresAt = Instant.fromEpochSeconds(1_800_000_000),
                displayName = displayName,
                foreground = foreground,
            )
        override suspend fun listShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
            shellCatalogs[environmentId] ?: EnvironmentShellCatalog(
                environmentId = environmentId,
                osPlatform = environmentsState.value.firstOrNull { it.environmentId == environmentId }?.osPlatform ?: OsPlatform.Linux,
            )
        override suspend fun upsertShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog {
            val current = listShells(request.environmentId)
            val desc = EnvironmentShellDescriptor(
                name = request.name,
                kind = request.kind,
                source = EnvironmentShellSource.Registered,
                spec = request.spec,
                description = request.description,
                isDefault = current.defaultShell == request.name,
            )
            return current.copy(shells = current.shells.filterNot { it.name == request.name } + desc).also {
                shellCatalogs[request.environmentId] = it
            }
        }
        override suspend fun deleteShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog {
            val current = listShells(request.environmentId)
            val nextOverride = current.defaultShellOverride?.takeUnless { it == request.name }
            val nextDefault = nextOverride ?: current.hostDefaultShell
            return current.copy(
                defaultShellOverride = nextOverride,
                defaultShell = nextDefault,
                shells = current.shells.filterNot { it.name == request.name }.map { it.copy(isDefault = it.name == nextDefault) },
            ).also { shellCatalogs[request.environmentId] = it }
        }
        override suspend fun setDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog {
            val current = listShells(request.environmentId)
            val nextDefault = request.name ?: current.hostDefaultShell
            return current.copy(
                defaultShellOverride = request.name,
                defaultShell = nextDefault,
                shells = current.shells.map { it.copy(isDefault = it.name == nextDefault) },
            ).also { shellCatalogs[request.environmentId] = it }
        }
        override suspend fun refreshShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
            refreshShellsBody?.invoke(environmentId) ?: listShells(environmentId)
    }, owner)
    private val usage = MutableStateFlow<SettingsAccountUsageState>(SettingsAccountUsageState.Unavailable)
    var usageRefreshes = 0
    var acpClients = emptyList<AcpClientConfig>()
    val intents = Channel<GlobalSettingsEffect>(Channel.BUFFERED)
    override val effects = intents.receiveAsFlow()
    override val providersSettings = createProvidersSettingsViewModel(object : ProvidersSettingsDataSource {
        override val providerCatalogs = this@RootGlobalFixture.providerCatalogs
        override val toolRouting = this@RootGlobalFixture.toolRouting
        override val environments = this@RootGlobalFixture.environmentsState
        override fun openChatGptOAuthLogin(target: OpenAiOAuthTarget) {
            loginTargets += target
            intents.trySend(GlobalSettingsEffect.OpenLogin(target))
        }
        override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary =
            error("Not used in root fixture")
        override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary =
            error("Not used in root fixture")
        override suspend fun deleteProvider(providerId: String): Boolean = true
        override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
            TestProviderConnectionResult(ok = true, modelCount = 2, latencyMs = 10)
        override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
            ModelCatalogRefreshResult(
                outcome = ModelCatalogRefreshOutcome.Succeeded,
                status = ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = 2),
            )
        override fun observeProviderAccountUsage(providerId: String): Flow<SettingsAccountUsageState> = usage
        override suspend fun refreshProviderAccountUsage(providerId: String) { usageRefreshes++ }
        override suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome =
            error("No credit in fixture")
        override suspend fun listAcpClientConfigs(): List<AcpClientConfig> = acpClients
        override fun observeAcpClientAccountUsage(clientId: String): Flow<AcpAccountUsageState> =
            MutableStateFlow(AcpAccountUsageState.Idle)
        override suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?) = Unit
        override suspend fun upsertAcpClientConfig(
            id: String?, name: String, environmentId: String, command: String,
            args: List<String>, defaults: Map<String, String>,
        ): AcpClientConfig {
            val existing = id?.let { target -> acpClients.firstOrNull { it.id == target } }
            val sameLaunch = existing != null &&
                existing.environmentId == environmentId &&
                existing.command == command &&
                existing.args == args
            val envName = environmentsState.value.firstOrNull { it.environmentId.value == environmentId }
                ?.displayName ?: environmentId
            val saved = AcpClientConfig(
                id = id ?: "acp-new-${acpClients.size + 1}",
                name = name,
                environmentId = environmentId,
                environmentName = envName,
                command = command,
                args = args,
                defaults = defaults,
                cachedConfigOptions = if (sameLaunch) existing.cachedConfigOptions else emptyList(),
                online = environmentsState.value.firstOrNull { it.environmentId.value == environmentId }?.status == EnvironmentStatus.Online,
                updatedAt = Instant.fromEpochMilliseconds(1),
            )
            acpClients = acpClients.filterNot { it.id == saved.id } + saved
            return saved
        }
        override suspend fun deleteAcpClientConfig(id: String): Boolean = true
        override suspend fun probeAcpClientConfigOptions(id: String): AcpClientConfig =
            error("Not used in root fixture")
        override fun admitToolRouting(expected: ToolRoutingSettings, requested: ToolRoutingSettings) {
            toolRouting.value = requested
        }
        override fun reportFailure(failure: Throwable) { reportChildFailure(failure) }
    }, owner)
    var closes = 0
    private fun reportChildFailure(failure: Throwable) {
        operationFailure.value = settingsFailure.copy(message = failure.toString())
    }

    override fun dismissOperationFailure() {
        operationFailure.value = null
    }
    override fun close() {
        if (closes != 0) return
        closes++
        environmentSettings.close(); contextSourceSettings.close(); sessionTitleSettings.close(); applicationPreferences.close()
        providersSettings.close(); mcpSettings.close(); hookSettings.close(); frontendErrorHooks.close(); intents.close()
    }
}
