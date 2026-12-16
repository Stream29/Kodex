@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.InternalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.stream29.kodex.app.webrenderersmoke

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.schedules.createSchedulesCatalogViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarCallbacks
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarContent
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabBarState
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabIdentity
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabMenuRequest
import io.github.stream29.kodex.app.sessiontabbar.contract.SessionTabPresentation
import io.github.stream29.kodex.app.ui.compose.CompactTextButton
import io.github.stream29.kodex.app.ui.compose.ComposeCatalogOrigin
import io.github.stream29.kodex.app.ui.compose.ComposeSchedulesCatalog
import io.github.stream29.kodex.app.ui.compose.ComposeSessionTabPlacement
import io.github.stream29.kodex.app.ui.compose.ComposeSidebarMenuPlacement
import io.github.stream29.kodex.app.ui.compose.ComposeTerminalOutputPlacement
import io.github.stream29.kodex.app.ui.compose.LocalRowMenuFallback
import io.github.stream29.kodex.app.ui.compose.LocalTouchContextMenuCoordinator
import io.github.stream29.kodex.app.ui.compose.TouchContextMenuCoordinator
import io.github.stream29.kodex.app.ui.compose.captureComposeShellOutputPlacement
import io.github.stream29.kodex.app.ui.compose.onTouchLongPress
import io.github.stream29.kodex.app.ui.compose.rememberComposeApplicationMenuRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeHistoryIndexRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionGroupsRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionSidebarRenderer
import io.github.stream29.kodex.app.ui.compose.rememberComposeSessionTabBarRenderer
import io.github.stream29.kodex.app.ui.compose.touchContextMenuRoot
import io.github.stream29.kodex.cli.app.ApplicationMenuEntry
import io.github.stream29.kodex.cli.app.ApplicationOverlayHover
import io.github.stream29.kodex.cli.app.ApplicationOverlayMenu
import io.github.stream29.kodex.cli.app.ApplicationOverlayState
import io.github.stream29.kodex.cli.app.ApplicationSidebarOverlaysContent
import io.github.stream29.kodex.cli.app.SessionSidebarContent
import io.github.stream29.kodex.cli.app.SessionSidebarSide
import io.github.stream29.kodex.cli.app.rememberApplicationOverlays
import io.github.stream29.kodex.cli.historyindex.HistoryIndexContent
import io.github.stream29.kodex.cli.historyindex.HistoryIndexMenuContent
import io.github.stream29.kodex.cli.historyindex.HistoryIndexMenuOpening
import io.github.stream29.kodex.cli.historyindex.HistoryIndexNavigation
import io.github.stream29.kodex.cli.historyindex.HistoryIndexSide
import io.github.stream29.kodex.cli.sessioncatalog.SessionCatalogMenuOrigin
import io.github.stream29.kodex.cli.sessioncatalog.SessionGroupRow
import io.github.stream29.kodex.cli.settings.SidebarContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.w3c.dom.pointerevents.PointerEvent as BrowserPointerEvent
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

private const val TestLongPressTimeoutMs = 120L
private const val TestCancelHoldMarginMs = 140L

val offscreenTouchContextMenuTest by testSuite {
    test("catalog row body and visible Options button support touch long-press, second-finger guard, and focus restore") {
        offscreenTest {
            val alpha = SessionGroupRow.Entry(null, catalogFixtureRow(AgentId(1), "Row Alpha"), selected = false)
            val beta = SessionGroupRow.Entry(null, catalogFixtureRow(AgentId(2), "Row Beta"), selected = false)
            val opened = mutableListOf<AgentId>()
            val renamed = mutableListOf<AgentId>()
            val openings = mutableListOf<SessionCatalogMenuOrigin>()
            var menu by mutableStateOf<Pair<SessionGroupRow.Entry, SessionCatalogMenuOrigin>?>(null)
            val scene = OffscreenScene.create(width = 480, height = 360) {
                TouchTestRoot {
                    val renderer = rememberComposeSessionGroupsRenderer()
                    Box(Modifier.width(260.dp).fillMaxSize()) {
                        renderer.Panel(
                            rows = listOf(alpha, beta),
                            title = "Sessions",
                            showArchived = false,
                            showArchivedLabel = "Show archived",
                            showScheduled = false,
                            onShowArchived = {},
                            onShowScheduled = {},
                            onNewSession = {},
                            onToggleGroup = {},
                            onNewInGroup = {},
                            onLimit = {},
                            onOpen = { opened += it.entry.rootAgentId },
                            onContextMenu = { row, origin ->
                                openings += origin
                                menu = row to origin
                            },
                            onToggleEnvironment = {},
                            onNewInEnvironment = {},
                            onToggleTaskEnvironment = {},
                            onIdleLimit = {},
                            onRetry = {},
                            onCollapse = null,
                        )
                    }
                    menu?.let { (row, origin) ->
                        renderer.ContextMenu(
                            row = row,
                            origin = origin,
                            onDismiss = { if (menu?.second === origin) menu = null },
                            onRename = {
                                if (menu?.second === origin) menu = null
                                renamed += row.entry.rootAgentId
                            },
                            onDelete = {},
                            deleteEnabled = true,
                            onCopyId = null,
                            copyIdLabel = "Copy session ID",
                            onSetArchived = { _, _ -> },
                            onSetCompletion = null,
                        )
                    }
                }
            }
            try {
                scene.settle { scene.hasDescription("Row Alpha") && scene.hasDescription("Row Beta") }
                val alphaCenter = scene.descriptionNode("Row Alpha").boundsInWindow.center
                val betaCenter = scene.descriptionNode("Row Beta").boundsInWindow.center

                // Short-tap opens row without opening menu.
                scene.touchTap(1L, alphaCenter)
                scene.advance()
                assertEquals(listOf(AgentId(1)), opened)
                assertEquals(0, openings.size)

                // Long-press body opens menu in a separate semantics owner.
                scene.touchPress(2L, alphaCenter)
                scene.settle("catalog body long-press opens popup") {
                    scene.hasTextInSeparateOwnerFromDescription("Rename", "Row Alpha")
                }
                assertEquals(1, openings.size)
                val firstOrigin = assertIs<ComposeCatalogOrigin>(openings.single())
                assertNotNull(firstOrigin.point, "Touch long-press must capture activation point")
                assertSame(firstOrigin, menu?.second)
                assertEquals(listOf(AgentId(1)), opened)

                // While popup is open and finger 1 is still pressed, finger 2 on a behind row is consumed by root.
                scene.sendPointers(
                    PointerEventType.Press,
                    touchPointer(2L, alphaCenter, pressed = true),
                    touchPointer(3L, betaCenter, pressed = true),
                )
                scene.sendPointers(
                    PointerEventType.Release,
                    touchPointer(2L, alphaCenter, pressed = true),
                    touchPointer(3L, betaCenter, pressed = false),
                )
                scene.advance()
                assertEquals(listOf(AgentId(1)), opened, "Second finger must not click behind row while menu is open")
                assertEquals(1, openings.size)
                assertSame(firstOrigin, menu?.second)

                // Releasing finger 1 must keep the exact same menu open and must not click the row.
                scene.touchRelease(2L, alphaCenter)
                scene.advanceSettledFrames()
                assertSame(firstOrigin, menu?.second)
                assertEquals(1, openings.size)
                assertEquals(listOf(AgentId(1)), opened)

                // New independent touch clicks a menu action and restores focus to the row.
                val renamePoint = scene.popupTextNode("Rename", "Row Alpha").boundsInWindow.center
                scene.touchTap(4L, renamePoint)
                scene.settle("menu action dismisses popup and restores row focus") {
                    menu == null && !scene.hasText("Rename") && scene.isDescriptionFocused("Row Alpha")
                }
                assertEquals(listOf(AgentId(1)), renamed)

                // Reveal the Options (...) button via hover/focus and distinguish short-tap (point == null) from long-press (point != null).
                scene.scene.sendPointerEvent(PointerEventType.Move, alphaCenter)
                scene.settle { scene.descriptionNode("Open menu for Row Alpha").boundsInWindow.width > 1f }
                val optionsCenter = scene.descriptionNode("Open menu for Row Alpha").boundsInWindow.center

                scene.touchTap(5L, optionsCenter)
                scene.settle("short-tap Options opens menu without point") {
                    scene.hasTextInSeparateOwnerFromDescription("Rename", "Row Alpha")
                }
                assertEquals(2, openings.size)
                val shortTapOrigin = assertIs<ComposeCatalogOrigin>(openings.last())
                assertNull(shortTapOrigin.point, "Short-tap on Options button must open menu with point == null")

                val outsideAfterShort = scene.outsidePopupPoint("Row Alpha", 480f, 360f)
                scene.touchTap(6L, outsideAfterShort)
                scene.settle("outside tap dismisses short-tap Options menu") {
                    menu == null && !scene.hasText("Rename") && scene.isDescriptionFocused("Row Alpha")
                }
                assertTrue(scene.descriptionNode("Open menu for Row Alpha").boundsInWindow.width > 1f)

                val optionsLongCenter = scene.descriptionNode("Open menu for Row Alpha").boundsInWindow.center
                scene.touchPress(7L, optionsLongCenter)
                scene.settle("long-press Options opens menu with point") {
                    scene.hasTextInSeparateOwnerFromDescription("Rename", "Row Alpha")
                }
                assertEquals(3, openings.size)
                val longOptionsOrigin = assertIs<ComposeCatalogOrigin>(openings.last())
                assertNotNull(longOptionsOrigin.point, "Long-press on Options button must capture point")
                scene.touchRelease(7L, optionsLongCenter)
                scene.advanceSettledFrames()
                assertEquals(3, openings.size, "Release after Options long-press must not trigger Options onClick")
                assertSame(longOptionsOrigin, menu?.second)
                assertEquals(listOf(AgentId(1)), opened)

                val outsideAfterLong = scene.outsidePopupPoint("Row Alpha", 480f, 360f)
                scene.touchTap(8L, outsideAfterLong)
                scene.settle("outside tap dismisses long-press Options menu and restores focus") {
                    menu == null && !scene.hasText("Rename") && scene.isDescriptionFocused("Row Alpha")
                }
            } finally {
                scene.close()
            }
        }
    }

    test("scheduled session row body, leading collapse arrow, and child row support touch long-press and short-tap") {
        offscreenTest {
            val schedule = touchSchedule(11L, "Daily build", sessionId = 8)
            val port = TouchSchedulesPort(listOf(schedule))
            val actions = UnifiedCatalogFixture(emptyList())
            val scope = CoroutineScope(currentCoroutineContext())
            val model = createSchedulesCatalogViewModel(scope, port, actions)
            val scene = OffscreenScene.create(width = 480, height = 420) {
                TouchTestRoot {
                    Box(Modifier.width(300.dp).fillMaxSize()) {
                        ComposeSchedulesCatalog(model, 0.dp, { throw it })
                    }
                }
            }
            try {
                scene.settle { scene.hasDescription("Build session") && scene.hasDescription("Daily build") }

                // Short-tap leading collapse arrow collapses and re-expands without opening menu.
                val collapseArrow = scene.descriptionNode("Collapse schedules for Build session").boundsInWindow.center
                scene.touchTap(1L, collapseArrow)
                scene.settle("short-tap arrow collapses schedules") { !scene.hasText("Daily build") }
                assertFalse(scene.hasText("Rename"))
                val expandArrow = scene.descriptionNode("Expand schedules for Build session").boundsInWindow.center
                scene.touchTap(2L, expandArrow)
                scene.settle("short-tap arrow expands schedules") { scene.hasText("Daily build") }
                assertFalse(scene.hasText("Rename"))

                // Long-press leading collapse arrow opens session menu once and release does not collapse.
                val arrowCenter = scene.descriptionNode("Collapse schedules for Build session").boundsInWindow.center
                scene.touchPress(3L, arrowCenter)
                scene.settle("long-press leading arrow opens session menu") {
                    scene.hasTextInSeparateOwnerFromDescription("Rename", "Build session")
                }
                scene.touchRelease(3L, arrowCenter)
                scene.advanceSettledFrames()
                assertTrue(scene.hasTextInSeparateOwnerFromDescription("Rename", "Build session"))
                assertTrue(scene.hasText("Daily build"), "Release after long-press on collapse arrow must not collapse")
                assertTrue(actions.opened.isEmpty())

                scene.touchTap(4L, scene.outsidePopupPoint("Build session", 480f, 420f))
                scene.settle("outside tap dismisses arrow menu and restores focus") {
                    !scene.hasText("Rename") && scene.isDescriptionFocused("Build session")
                }

                // Long-press session row body opens session menu; independent tap clicks Rename.
                val sessionCenter = scene.descriptionNode("Build session").boundsInWindow.center
                scene.touchPress(5L, sessionCenter)
                scene.settle("long-press schedule session body opens menu") {
                    scene.hasTextInSeparateOwnerFromDescription("Rename", "Build session")
                }
                scene.touchRelease(5L, sessionCenter)
                scene.advanceSettledFrames()
                assertTrue(scene.hasTextInSeparateOwnerFromDescription("Rename", "Build session"))
                assertTrue(actions.opened.isEmpty())

                scene.touchTap(6L, scene.popupTextNode("Rename", "Build session").boundsInWindow.center)
                scene.settle("Rename action invokes callback and restores session row focus") {
                    actions.renamed == listOf(AgentId(8)) && !scene.hasText("Rename") &&
                        scene.isDescriptionFocused("Build session")
                }

                // Long-press child schedule row opens child menu; release does not open session.
                val childCenter = scene.descriptionNode("Daily build").boundsInWindow.center
                scene.touchPress(7L, childCenter)
                scene.settle("long-press schedule child opens child menu") {
                    scene.hasTextInSeparateOwnerFromDescription("Edit…", "Daily build") &&
                        scene.hasTextInSeparateOwnerFromDescription("Delete…", "Daily build")
                }
                scene.touchRelease(7L, childCenter)
                scene.advanceSettledFrames()
                assertTrue(scene.hasTextInSeparateOwnerFromDescription("Edit…", "Daily build"))
                assertTrue(actions.opened.isEmpty())

                scene.touchTap(8L, scene.outsidePopupPoint("Daily build", 480f, 420f))
                scene.settle("outside tap dismisses child menu and restores child row focus") {
                    !scene.hasText("Edit…") && scene.isDescriptionFocused("Daily build")
                }
            } finally {
                scene.close()
                model.close()
            }
        }
    }

    test("terminal row long-press clears hover preview, isolates touch/mouse points, and restores fallback on invalidation") {
        offscreenTest {
            val shell = SidebarTestShell(32, "echo terminal-long-press-command", "Live terminal")
            shell.output.value = "terminal line 1\n".encodeToByteArray()
            val registry = MutableStateFlow(terminalMap(shell))
            val agent = SidebarTestAgent(registry)
            var overlays: ApplicationOverlayState? = null
            var menuOpens = 0
            var directOutputOpens = 0
            val scene = OffscreenScene.create(width = 680, height = 360) {
                TouchTestRoot {
                    val state = rememberApplicationOverlays(
                        agent, SidebarContent.TerminalSessions, SidebarContent.None, ApplicationPopupState.Closed,
                    )
                    overlays = state
                    val renderer = rememberComposeSessionSidebarRenderer(
                        onShellHoverChanged = { origin, entered ->
                            state.hoverChanged(ApplicationOverlayHover.Shell(SessionSidebarSide.Left, origin), entered)
                        },
                        onOpenShellOutput = { opening ->
                            directOutputOpens++
                            captureComposeShellOutputPlacement(opening)?.let { placement ->
                                state.openDirectShellOutput(
                                    ApplicationOverlayMenu.Shell(SessionSidebarSide.Left, opening), agent, placement,
                                )
                            }
                        },
                        onOpenShellMenu = {
                            menuOpens++
                            state.openMenu(ApplicationOverlayMenu.Shell(SessionSidebarSide.Left, it))
                        },
                    )
                    Box(Modifier.width(260.dp).height(180.dp)) {
                        SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
                    }
                    ApplicationSidebarOverlaysContent(state, agent, renderer, rememberComposeHistoryIndexRenderer())
                }
            }
            try {
                scene.settle { scene.hasDescription(shell.description) }
                val rowBounds = scene.descriptionNode(shell.description).boundsInWindow

                // Start from an existing hover preview.
                scene.scene.sendPointerEvent(PointerEventType.Move, rowBounds.center)
                scene.settle("terminal hover preview appears") {
                    overlays?.hover != null && scene.hasText(shell.command)
                }

                // Touch long-press clears hover preview and opens terminal menu without opening direct output.
                scene.touchPress(1L, rowBounds.center)
                scene.settle("terminal long-press opens menu and clears hover") {
                    overlays?.hover == null &&
                        scene.hasTextInSeparateOwnerFromDescription("Kill terminal", shell.description)
                }
                val firstMenu = assertIs<ApplicationOverlayMenu.Shell>(overlays?.menu)
                val firstPlacement = assertIs<ComposeSidebarMenuPlacement>(firstMenu.opening.interaction)
                assertNotNull(firstPlacement.point)
                assertEquals(1, menuOpens)
                assertEquals(0, directOutputOpens)

                scene.touchRelease(1L, rowBounds.center)
                scene.advanceSettledFrames()
                assertSame(firstMenu, overlays?.menu)
                assertEquals(1, menuOpens)
                assertEquals(0, directOutputOpens)

                // Dismiss via outside touch tap.
                scene.touchTap(2L, scene.outsidePopupPoint(shell.description, 680f, 360f))
                scene.settle("outside tap dismisses terminal menu") { overlays?.menu == null }

                // Subsequent keyboard menu must not reuse the prior touch point.
                scene.requestFocus(scene.descriptionNode(shell.description))
                scene.settle { scene.isDescriptionFocused(shell.description) }
                scene.key(Key.Menu)
                scene.settle("keyboard menu opens") { overlays?.menu is ApplicationOverlayMenu.Shell }
                val keyboardMenu = assertIs<ApplicationOverlayMenu.Shell>(overlays?.menu)
                val keyboardPlacement = assertIs<ComposeSidebarMenuPlacement>(keyboardMenu.opening.interaction)
                assertNull(keyboardPlacement.point, "Keyboard menu after touch long-press must not reuse touch point")
                scene.escape()
                scene.settle { overlays?.menu == null }

                // Mouse primary press dragged outside and cancelled must not pollute a subsequent touch short-tap.
                val staleMousePoint = Offset(rowBounds.left + rowBounds.width * 0.8f, rowBounds.center.y)
                val cancelOutside = Offset(440f, 260f)
                scene.scene.sendPointerEvent(
                    PointerEventType.Press,
                    staleMousePoint,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isPrimaryPressed = true),
                    button = PointerButton.Primary,
                )
                scene.scene.sendPointerEvent(
                    PointerEventType.Move,
                    cancelOutside,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isPrimaryPressed = true),
                )
                scene.scene.sendPointerEvent(
                    PointerEventType.Release,
                    cancelOutside,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(),
                    button = PointerButton.Primary,
                )
                scene.advance()
                assertEquals(0, directOutputOpens)
                assertNull(overlays?.menu)

                scene.touchTap(3L, rowBounds.center)
                scene.settle("touch short-tap opens direct output") {
                    overlays?.menu is ApplicationOverlayMenu.ShellOutput && scene.hasText("Dismiss")
                }
                assertEquals(1, directOutputOpens)
                val outputOpening = assertIs<ApplicationOverlayMenu.ShellOutput>(overlays?.menu)
                val outputPlacement = assertIs<ComposeTerminalOutputPlacement>(outputOpening.placement)
                assertNull(outputPlacement.point, "Touch short-tap must clear stale mouse openingPoint")

                scene.touchTap(4L, scene.popupTextNode("Dismiss", shell.description).boundsInWindow.center)
                scene.settle { overlays?.menu == null }

                // Verify fallback focus restoration when row is invalidated while touch menu is open.
                scene.touchPress(5L, rowBounds.center)
                scene.settle { scene.hasTextInSeparateOwnerFromDescription("Kill terminal", shell.description) }
                scene.touchRelease(5L, rowBounds.center)
                registry.value = emptyMap()
                scene.settle("invalidated terminal menu restores fallback focus") {
                    overlays?.menu == null && scene.isDescriptionFocused("Collapse left sidebar")
                }
            } finally {
                scene.close()
            }
        }
    }

    test("history index row long-press clears openingPoint, restores fallback, and spares sibling Enter button") {
        offscreenTest {
            val model = IndexRenderFixture(listOf(1, 2))
            model.window.value = model.window.value.copy(
                entries = model.window.value.entries.map {
                    if (it.index == 1) it.copy(createdChildAgentId = AgentId(91)) else it
                },
            )
            val entered = mutableListOf<AgentId>()
            val navigation = HistoryIndexNavigation(model, { _, child -> entered += child })
            var opening by mutableStateOf<HistoryIndexMenuOpening?>(null)
            var menuOpens = 0
            val scene = OffscreenScene.create(width = 480, height = 320) {
                TouchTestRoot {
                    val fallback = remember { FocusRequester() }
                    val renderer = rememberComposeHistoryIndexRenderer(
                        onOpenMenu = {
                            menuOpens++
                            opening = it
                        },
                    )
                    CompositionLocalProvider(LocalRowMenuFallback provides fallback) {
                        Column(Modifier.width(300.dp).fillMaxSize()) {
                            CompactTextButton(
                                {},
                                Modifier.focusRequester(fallback).semantics { contentDescription = "Index fallback" },
                            ) { Text("Fallback") }
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                HistoryIndexContent(model, HistoryIndexSide.Left, renderer, navigation)
                            }
                        }
                    }
                    val current = opening
                    HistoryIndexMenuContent(current, renderer) { if (opening === current) opening = null }
                }
            }
            try {
                scene.settle { scene.hasDescription("History index 1") && scene.hasDescription("Enter subagent") }
                val rowCenter = scene.descriptionNode("History index 1").boundsInWindow.center
                val enterCenter = scene.descriptionNode("Enter subagent").boundsInWindow.center

                // Short-tap row checks out index without opening menu.
                scene.touchTap(1L, rowCenter)
                scene.settle { model.scrolled == listOf(7L to 1) }
                assertEquals(0, menuOpens)

                // Long-press row opens index menu in separate owner; release does not check out again.
                scene.touchPress(2L, rowCenter)
                scene.settle("history index long-press opens popup") {
                    scene.hasTextInSeparateOwnerFromDescription("Go to", "History index 1")
                }
                val firstOpening = assertNotNull(opening)
                assertEquals(1, menuOpens)
                assertNotNull(assertIs<ComposeSidebarMenuPlacement>(firstOpening.interaction).point)
                assertEquals(listOf(7L to 1), model.scrolled)

                scene.touchRelease(2L, rowCenter)
                scene.advanceSettledFrames()
                assertSame(firstOpening, opening)
                assertEquals(1, menuOpens)
                assertEquals(listOf(7L to 1), model.scrolled)

                // Independent touch clicks Go to inside menu.
                scene.touchTap(3L, scene.popupTextNode("Go to", "History index 1").boundsInWindow.center)
                scene.settle { opening == null && model.scrolled == listOf(7L to 1, 7L to 1) }

                // Subsequent keyboard menu must observe openingPoint == null despite HistoryIndexRenderer reading without clearing.
                scene.requestFocus(scene.descriptionNode("History index 1"))
                scene.settle { scene.isDescriptionFocused("History index 1") }
                scene.key(Key.F10, shift = true)
                scene.settle { opening != null && scene.hasTextInSeparateOwnerFromDescription("Go to", "History index 1") }
                val keyboardPlacement = assertIs<ComposeSidebarMenuPlacement>(assertNotNull(opening).interaction)
                assertNull(keyboardPlacement.point, "openMenuAt try/finally must clear openingPoint for later keyboard menu")
                scene.escape()
                scene.settle { opening == null }

                // Sibling Enter button stays outside SidebarPopupRow: short-tap triggers Enter, long-press does not open index menu.
                scene.touchTap(4L, enterCenter)
                scene.advance()
                assertEquals(listOf(AgentId(91)), entered)
                assertNull(opening)

                scene.touchPress(5L, enterCenter)
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertNull(opening, "Long-press on sibling Enter button must not open history index menu")
                scene.touchRelease(5L, enterCenter)
                scene.advance()
                assertNull(opening)

                // Invalidating the row while touch menu is open restores focus to fallback.
                scene.touchPress(6L, rowCenter)
                scene.settle { scene.hasTextInSeparateOwnerFromDescription("Go to", "History index 1") }
                scene.touchRelease(6L, rowCenter)
                model.window.value = model.window.value.copy(generation = 8, entries = emptyList())
                scene.settle("invalidated history index menu restores fallback focus") {
                    opening == null && scene.isDescriptionFocused("Index fallback")
                }
            } finally {
                scene.close()
                model.close()
            }
        }
    }

    test("session tab body and close button support touch long-press, second-finger guard, and short-tap preservation") {
        offscreenTest {
            val tab1 = SessionTabPresentation(SessionTabIdentity("t1"), "Tab One")
            val tab2 = SessionTabPresentation(SessionTabIdentity("t2"), "Tab Two")
            val commands = mutableListOf<String>()
            val menuActions = mutableListOf<String>()
            val openings = mutableListOf<SessionTabMenuRequest>()
            var activeMenu by mutableStateOf<SessionTabMenuRequest?>(null)
            val scene = OffscreenScene.create(width = 520, height = 280) {
                TouchTestRoot {
                    val menuRenderer = rememberComposeApplicationMenuRenderer()
                    SessionTabBarContent(
                        state = SessionTabBarState(listOf(tab1, tab2), tab1.identity),
                        callbacks = TouchTabCallbacks(commands),
                        renderer = rememberComposeSessionTabBarRenderer(),
                        onOpenTabMenu = { request ->
                            openings += request
                            activeMenu = request
                        },
                    )
                    activeMenu?.let { request ->
                        menuRenderer.Tab(
                            placement = request.placement,
                            entries = listOf(
                                ApplicationMenuEntry.Information("info", listOf(request.label)),
                                ApplicationMenuEntry.Action("rename", "Rename tab") {
                                    if (activeMenu === request) activeMenu = null
                                    menuActions += "rename:${request.identity.value}"
                                },
                                ApplicationMenuEntry.Action("close", "Close tab", destructive = true) {
                                    if (activeMenu === request) activeMenu = null
                                    menuActions += "close:${request.identity.value}"
                                },
                            ),
                            onDismiss = { if (activeMenu === request) activeMenu = null },
                        )
                    }
                }
            }
            try {
                scene.settle {
                    scene.hasDescription("Session tab: t1") &&
                        scene.hasDescription("Close tab: Tab One") &&
                        scene.hasDescription("Close tab: Tab Two")
                }
                val tab1Center = scene.descriptionNode("Session tab: t1").boundsInWindow.center
                val close1Center = scene.descriptionNode("Close tab: Tab One").boundsInWindow.center
                val close2Center = scene.descriptionNode("Close tab: Tab Two").boundsInWindow.center

                // Short-tap tab body selects; short-tap x closes without opening menu.
                scene.touchTap(1L, tab1Center)
                scene.touchTap(2L, close2Center)
                scene.advance()
                assertEquals(listOf("select:t1", "close:t2"), commands)
                assertEquals(0, openings.size)

                // Long-press tab body opens menu in separate owner.
                scene.touchPress(3L, tab1Center)
                scene.settle("tab body long-press opens tab menu") {
                    scene.hasTextInSeparateOwnerFromDescription("Rename tab", "Session tab: t1")
                }
                val firstRequest = assertNotNull(activeMenu)
                assertEquals(1, openings.size)
                assertNotNull(assertIs<ComposeSessionTabPlacement>(firstRequest.placement).point)
                assertEquals(listOf("select:t1", "close:t2"), commands)

                // While popup is open and finger 1 is still pressed, finger 2 on behind tab's close button is consumed.
                scene.sendPointers(
                    PointerEventType.Press,
                    touchPointer(3L, tab1Center, pressed = true),
                    touchPointer(4L, close2Center, pressed = true),
                )
                scene.sendPointers(
                    PointerEventType.Release,
                    touchPointer(3L, tab1Center, pressed = true),
                    touchPointer(4L, close2Center, pressed = false),
                )
                scene.advance()
                assertEquals(listOf("select:t1", "close:t2"), commands, "Second finger must not click behind tab close button")
                assertSame(firstRequest, activeMenu)

                // Releasing finger 1 keeps same opening and does not trigger select/close.
                scene.touchRelease(3L, tab1Center)
                scene.advanceSettledFrames()
                assertSame(firstRequest, activeMenu)
                assertEquals(1, openings.size)
                assertEquals(listOf("select:t1", "close:t2"), commands)

                // Independent touch clicks menu action and restores focus to tab.
                scene.touchTap(5L, scene.popupTextNode("Rename tab", "Session tab: t1").boundsInWindow.center)
                scene.settle("tab menu action closes menu and restores tab focus") {
                    activeMenu == null && !scene.hasText("Rename tab") && scene.isDescriptionFocused("Session tab: t1")
                }
                assertEquals(listOf("rename:t1"), menuActions)

                // Long-press x close button opens tab menu once and release does not close tab.
                scene.touchPress(6L, close1Center)
                scene.settle("tab close button long-press opens tab menu") {
                    scene.hasTextInSeparateOwnerFromDescription("Rename tab", "Session tab: t1")
                }
                val closeRequest = assertNotNull(activeMenu)
                assertEquals(2, openings.size)
                assertNotNull(assertIs<ComposeSessionTabPlacement>(closeRequest.placement).point)
                scene.touchRelease(6L, close1Center)
                scene.advanceSettledFrames()
                assertSame(closeRequest, activeMenu)
                assertEquals(2, openings.size)
                assertEquals(listOf("select:t1", "close:t2"), commands, "Release after x long-press must not close tab")

                scene.touchTap(7L, scene.outsidePopupPoint("Session tab: t1", 520f, 280f))
                scene.settle("outside tap dismisses tab menu and restores tab focus") {
                    activeMenu == null && !scene.hasText("Rename tab") && scene.isDescriptionFocused("Session tab: t1")
                }
            } finally {
                scene.close()
            }
        }
    }

    test("hold cancellations keep finger 1 pressed across slop, Size.Zero bounds, multi-touch, and early second-finger lift") {
        offscreenTest {
            var menusA = 0
            var menusB = 0
            var clicksA = 0
            var clicksB = 0
            var touchSlop = 0f
            val scene = OffscreenScene.create(width = 360, height = 320) {
                TouchTestRoot {
                    touchSlop = LocalViewConfiguration.current.touchSlop
                    Column(Modifier.fillMaxSize()) {
                        Row(
                            Modifier.fillMaxWidth().height(32.dp)
                                .onTouchLongPress("row-a") { menusA++ },
                        ) {
                            CompactTextButton(
                                { clicksA++ },
                                Modifier.fillMaxSize().semantics { contentDescription = "Target Row A" },
                            ) { Text("Target Row A") }
                        }
                        Row(
                            Modifier.fillMaxWidth().height(32.dp)
                                .onTouchLongPress("row-b") { menusB++ },
                        ) {
                            CompactTextButton(
                                { clicksB++ },
                                Modifier.fillMaxSize().semantics { contentDescription = "Target Row B" },
                            ) { Text("Target Row B") }
                        }
                        Spacer(Modifier.weight(1f).fillMaxWidth())
                    }
                }
            }
            try {
                scene.settle { scene.hasDescription("Target Row A") && scene.hasDescription("Target Row B") && touchSlop > 0f }
                val boundsA = scene.descriptionNode("Target Row A").boundsInWindow
                val boundsB = scene.descriptionNode("Target Row B").boundsInWindow
                val blankPoint = Offset(boundsA.center.x, 220f)
                assertTrue(touchSlop >= 8f, "Expected touchSlop >= 8f for sub-slop physical bounds test, got $touchSlop")

                // 1. Drag exceeding touchSlop inside row while keeping finger 1 pressed.
                val slopStart = Offset(boundsA.left + 40f, boundsA.center.y)
                val slopEnd = Offset(slopStart.x + touchSlop + 4f, slopStart.y)
                scene.touchPress(1L, slopStart)
                scene.touchMove(1L, slopEnd)
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertEquals(0, menusA)
                assertEquals(0, menusB)
                scene.touchRelease(1L, slopEnd)
                scene.advance()

                // 2. Exit physical row bounds (Size.Zero) by >= 1px while total distance <= touchSlop (inside 8dp extended padding).
                val nearBottom = Offset(boundsA.center.x, boundsA.bottom - 2f)
                val pastBottom = Offset(boundsA.center.x, boundsA.bottom + 2f)
                assertTrue((pastBottom - nearBottom).getDistance() <= touchSlop)
                scene.touchPress(2L, nearBottom)
                scene.touchMove(2L, pastBottom)
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertEquals(0, menusA, "Crossing physical Size.Zero boundary must cancel even within touchSlop")
                assertEquals(0, menusB)
                scene.touchRelease(2L, pastBottom)
                scene.advance()

                // 3. Same-node two-finger touch while keeping finger 1 pressed.
                val sameA1 = Offset(boundsA.left + 40f, boundsA.center.y)
                val sameA2 = Offset(boundsA.left + 140f, boundsA.center.y)
                scene.touchPress(3L, sameA1)
                scene.sendPointers(
                    PointerEventType.Press,
                    touchPointer(3L, sameA1, pressed = true),
                    touchPointer(4L, sameA2, pressed = true),
                )
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertEquals(0, menusA)
                assertEquals(0, menusB)
                scene.sendPointers(
                    PointerEventType.Release,
                    touchPointer(3L, sameA1, pressed = true),
                    touchPointer(4L, sameA2, pressed = false),
                )
                scene.touchRelease(3L, sameA1)
                scene.advance()

                // 4. Cross-row two-finger touch while keeping finger 1 pressed.
                scene.touchPress(5L, boundsA.center)
                scene.sendPointers(
                    PointerEventType.Press,
                    touchPointer(5L, boundsA.center, pressed = true),
                    touchPointer(6L, boundsB.center, pressed = true),
                )
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertEquals(0, menusA)
                assertEquals(0, menusB)
                scene.sendPointers(
                    PointerEventType.Release,
                    touchPointer(5L, boundsA.center, pressed = true),
                    touchPointer(6L, boundsB.center, pressed = false),
                )
                scene.touchRelease(5L, boundsA.center)
                scene.advance()

                // 5. Second finger lands on blank area while keeping finger 1 pressed.
                scene.touchPress(7L, boundsA.center)
                scene.sendPointers(
                    PointerEventType.Press,
                    touchPointer(7L, boundsA.center, pressed = true),
                    touchPointer(8L, blankPoint, pressed = true),
                )
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertEquals(0, menusA)
                assertEquals(0, menusB)
                scene.sendPointers(
                    PointerEventType.Release,
                    touchPointer(7L, boundsA.center, pressed = true),
                    touchPointer(8L, blankPoint, pressed = false),
                )
                scene.touchRelease(7L, boundsA.center)
                scene.advance()

                // 6. Second finger lifts before timeout while finger 1 stays pressed (invalidation must remain irreversible).
                scene.touchPress(9L, boundsA.center)
                scene.sendPointers(
                    PointerEventType.Press,
                    touchPointer(9L, boundsA.center, pressed = true),
                    touchPointer(10L, boundsB.center, pressed = true),
                )
                scene.sendPointers(
                    PointerEventType.Release,
                    touchPointer(9L, boundsA.center, pressed = true),
                    touchPointer(10L, boundsB.center, pressed = false),
                )
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertEquals(0, menusA, "Lifting second finger early must not restore long-press for finger 1")
                assertEquals(0, menusB)
                scene.touchRelease(9L, boundsA.center)
                scene.advance()

                // 7. Same-config positive control with micro-jitter <= touchSlop staying inside physical bounds.
                val jitterStart = boundsA.center
                val jitterEnd = jitterStart + Offset(minOf(4f, touchSlop * 0.4f), 2f)
                val clicksBeforeControl = clicksA
                val clicksBBeforeControl = clicksB
                scene.touchPress(11L, jitterStart)
                scene.touchMove(11L, jitterEnd)
                scene.settle("in-bounds micro-jitter still triggers long-press") { menusA == 1 }
                scene.touchRelease(11L, jitterEnd)
                scene.advanceSettledFrames()
                assertEquals(1, menusA)
                assertEquals(0, menusB)
                assertEquals(clicksBeforeControl, clicksA, "Positive control release must not fire row click")
                assertEquals(clicksBBeforeControl, clicksB)
            } finally {
                scene.close()
            }
        }
    }

    test("real LazyColumn vertical scroll and SessionTabBar horizontal scroll cancel long-press while finger stays pressed") {
        offscreenTest {
            // Part A: real LazyColumn vertical scroll in SessionGroupsRenderer.
            val catalogRows = List(30) { index ->
                SessionGroupRow.Entry(null, catalogFixtureRow(AgentId(index + 1), "Scroll row $index"), selected = false)
            }
            var catalogMenus = 0
            var catalogOpens = 0
            val listScene = OffscreenScene.create(width = 360, height = 300) {
                TouchTestRoot {
                    rememberComposeSessionGroupsRenderer().Panel(
                        rows = catalogRows,
                        title = "Sessions",
                        showArchived = false,
                        showArchivedLabel = "Show archived",
                        showScheduled = false,
                        onShowArchived = {},
                        onShowScheduled = {},
                        onNewSession = {},
                        onToggleGroup = {},
                        onNewInGroup = {},
                        onLimit = {},
                        onOpen = { catalogOpens++ },
                        onContextMenu = { _, _ -> catalogMenus++ },
                        onToggleEnvironment = {},
                        onNewInEnvironment = {},
                        onToggleTaskEnvironment = {},
                        onIdleLimit = {},
                        onRetry = {},
                        onCollapse = null,
                    )
                }
            }
            try {
                listScene.settle { listScene.hasDescription("Scroll row 4") }
                val row4Before = listScene.descriptionNode("Scroll row 4").boundsInWindow
                val dragStart = row4Before.center
                listScene.touchPress(1L, dragStart)
                var currentPos = dragStart
                repeat(6) {
                    currentPos = currentPos.copy(y = currentPos.y - 22f)
                    listScene.touchMove(1L, currentPos)
                    listScene.advance()
                }
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                listScene.advance()
                val scrolledMoved = !listScene.hasDescription("Scroll row 4") ||
                    listScene.descriptionNode("Scroll row 4").boundsInWindow.top < row4Before.top - 40f
                assertTrue(scrolledMoved, "Vertical drag must actually scroll the LazyColumn")
                assertEquals(0, catalogMenus, "Vertical LazyColumn scroll must cancel long-press while finger stays pressed")
                assertEquals(0, catalogOpens)
                listScene.touchRelease(1L, currentPos)
                listScene.advance()
                assertEquals(0, catalogMenus)
                assertEquals(0, catalogOpens)

                // Same-config positive control on currently visible row.
                val visibleRow = listScene.nodes().first {
                    it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("session-catalog-row-") == true &&
                        it.boundsInWindow.height > 10f
                }
                val visibleCenter = visibleRow.boundsInWindow.center
                listScene.touchPress(2L, visibleCenter)
                listScene.settle("same-config LazyColumn row long-press fires without drag") { catalogMenus == 1 }
                listScene.touchRelease(2L, visibleCenter)
                listScene.advance()
                assertEquals(0, catalogOpens)
            } finally {
                listScene.close()
            }

            // Part B: real horizontal SessionTabBar LazyRow scroll.
            val tabs = List(25) { index ->
                SessionTabPresentation(SessionTabIdentity("htab-$index"), "Horizontal tab $index")
            }
            val tabCommands = mutableListOf<String>()
            var tabMenus = 0
            val tabScene = OffscreenScene.create(width = 360, height = 100) {
                TouchTestRoot {
                    SessionTabBarContent(
                        state = SessionTabBarState(tabs, tabs.first().identity),
                        callbacks = TouchTabCallbacks(tabCommands),
                        renderer = rememberComposeSessionTabBarRenderer(),
                        onOpenTabMenu = { tabMenus++ },
                    )
                }
            }
            fun horizontalScrollValue(): Float = tabScene.nodes()
                .mapNotNull { it.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange) }
                .single()
                .value()
            try {
                tabScene.settle { tabScene.hasDescription("Session tab: htab-0") && tabScene.hasDescription("Session tab: htab-1") }
                val beforeScroll = horizontalScrollValue()
                val htab0BeforeLeft = tabScene.descriptionNode("Session tab: htab-0").boundsInWindow.left
                val tab1Center = tabScene.descriptionNode("Session tab: htab-1").boundsInWindow.center
                tabScene.touchPress(3L, tab1Center)
                var currentX = tab1Center.x
                repeat(6) {
                    currentX -= 25f
                    tabScene.touchMove(3L, Offset(currentX, tab1Center.y))
                    tabScene.advance()
                }
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                tabScene.advance()
                val tabShifted = !tabScene.hasDescription("Session tab: htab-0") ||
                    tabScene.descriptionNode("Session tab: htab-0").boundsInWindow.left < htab0BeforeLeft - 40f
                assertTrue(
                    horizontalScrollValue() > beforeScroll && tabShifted,
                    "Horizontal drag must actually scroll SessionTabBar: before=$beforeScroll after=${horizontalScrollValue()} shifted=$tabShifted",
                )
                assertEquals(0, tabMenus, "Horizontal tab bar scroll must cancel long-press while finger stays pressed")
                assertTrue(tabCommands.isEmpty())
                tabScene.touchRelease(3L, Offset(currentX, tab1Center.y))
                tabScene.advance()
                assertEquals(0, tabMenus)
                assertTrue(tabCommands.isEmpty())

                // Same-config positive control on currently visible tab.
                val visibleTab = tabScene.nodes().first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)
                        ?.any { d -> d.startsWith("Session tab: htab-") } == true &&
                        it.boundsInWindow.width > 20f
                }
                val visibleTabCenter = visibleTab.boundsInWindow.center
                tabScene.touchPress(4L, visibleTabCenter)
                tabScene.settle("same-config tab bar long-press fires without drag") { tabMenus == 1 }
                tabScene.touchRelease(4L, visibleTabCenter)
                tabScene.advance()
                assertTrue(tabCommands.isEmpty())
            } finally {
                tabScene.close()
            }
        }
    }

    test("native pointercancel guards target rows and multi-touch close button, resets cleanly, and spares non-target controls") {
        offscreenTest {
            val tab = SessionTabPresentation(SessionTabIdentity("pc-tab"), "Cancel Target")
            val commands = mutableListOf<String>()
            var tabMenus = 0
            var nonTargetReleaseSeen = false
            var nonTargetReleaseConsumedByRoot = false
            val scene = OffscreenScene.create(width = 480, height = 240) {
                TouchTestRoot {
                    Column(Modifier.fillMaxSize()) {
                        SessionTabBarContent(
                            state = SessionTabBarState(listOf(tab), tab.identity),
                            callbacks = TouchTabCallbacks(commands),
                            renderer = rememberComposeSessionTabBarRenderer(),
                            onOpenTabMenu = { tabMenus++ },
                        )
                        Spacer(Modifier.height(24.dp))
                        Box(
                            Modifier.pointerInput(Unit) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val released = event.changes.firstOrNull { it.type == PointerType.Touch && !it.pressed }
                                        if (released != null) {
                                            nonTargetReleaseSeen = true
                                            nonTargetReleaseConsumedByRoot = released.isConsumed
                                        }
                                    }
                                }
                            },
                        ) {
                            CompactTextButton(
                                {},
                                Modifier.semantics { contentDescription = "Non-target button" },
                            ) { Text("Non-target button") }
                        }
                    }
                }
            }
            try {
                scene.settle {
                    scene.hasDescription("Session tab: pc-tab") &&
                        scene.hasDescription("Close tab: Cancel Target") &&
                        scene.hasDescription("Non-target button")
                }
                val bodyCenter = scene.descriptionNode("Session tab: pc-tab").boundsInWindow.center
                val closeCenter = scene.descriptionNode("Close tab: Cancel Target").boundsInWindow.center
                val plainCenter = scene.descriptionNode("Non-target button").boundsInWindow.center

                // 1. Single-finger native pointercancel on tab body prevents both menu and select, and resets cleanly.
                scene.touchPress(1L, bodyCenter)
                scene.touchRelease(1L, bodyCenter, nativeEvent = BrowserPointerEvent("pointercancel"))
                scene.advance()
                assertEquals(0, tabMenus)
                assertTrue(commands.isEmpty(), "Single-finger pointercancel on tab body must not trigger select")

                scene.touchPress(2L, bodyCenter)
                scene.settle("immediate next single-finger long-press works after single-finger pointercancel") {
                    tabMenus == 1
                }
                scene.touchRelease(2L, bodyCenter)
                scene.advance()
                assertTrue(commands.isEmpty())

                // 2. Single-finger native pointercancel on tab x button prevents close and menu, and resets cleanly.
                scene.touchPress(3L, closeCenter)
                scene.touchRelease(3L, closeCenter, nativeEvent = BrowserPointerEvent("pointercancel"))
                scene.advance()
                assertEquals(1, tabMenus)
                assertTrue(commands.isEmpty(), "pointercancel on tab close button must not close tab")

                scene.touchPress(4L, bodyCenter)
                scene.settle("immediate next long-press works after close-button pointercancel") {
                    tabMenus == 2
                }
                scene.touchRelease(4L, bodyCenter)
                scene.advance()

                // 3. Finger A holds tab body while finger B presses same tab's x button and receives native pointercancel.
                scene.touchPress(10L, bodyCenter)
                scene.sendPointers(
                    PointerEventType.Press,
                    touchPointer(10L, bodyCenter, pressed = true),
                    touchPointer(11L, closeCenter, pressed = true),
                )
                scene.sendPointers(
                    PointerEventType.Release,
                    touchPointer(10L, bodyCenter, pressed = true),
                    touchPointer(11L, closeCenter, pressed = false),
                    nativeEvent = BrowserPointerEvent("pointercancel"),
                )
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertTrue(commands.isEmpty(), "pointercancel on second finger B over x must not close tab")
                assertEquals(2, tabMenus, "Finger A must not open menu after multi-touch pointercancel")
                scene.touchRelease(10L, bodyCenter)
                scene.advance()
                assertTrue(
                    commands.none { it.startsWith("close:") },
                    "Lifting finger A normally must still never close tab after B's pointercancel: $commands",
                )
                commands.clear()

                // Next fresh single-finger long-press opens immediately on first try.
                scene.touchPress(12L, bodyCenter)
                scene.settle("fresh single-finger long-press recovers after multi-touch pointercancel") {
                    tabMenus == 3
                }
                scene.touchRelease(12L, bodyCenter)
                scene.advance()
                assertTrue(commands.isEmpty(), "Fresh long-press release must not trigger select/close: $commands")

                // 4. Non-target button's pointercancel is NOT consumed by root coordinator.
                scene.touchPress(20L, plainCenter)
                scene.touchRelease(20L, plainCenter, nativeEvent = BrowserPointerEvent("pointercancel"))
                scene.advance()
                assertTrue(nonTargetReleaseSeen, "Non-target observer must see pointercancel release")
                assertFalse(nonTargetReleaseConsumedByRoot, "Root coordinator must not consume pointercancel on non-target control")
            } finally {
                scene.close()
            }
        }
    }

    test("same-key callback swap preserves timer, layout shift or unmount cancels, and root drains release after rekey") {
        offscreenTest {
            val lifecycleTimeoutMs = 240L
            var callbackVersion by mutableIntStateOf(1)
            var insertedAbove by mutableIntStateOf(0)
            var showTarget by mutableStateOf(true)
            var gestureKey by mutableStateOf("stable-key")
            val calls = mutableListOf<String>()
            var clicks = 0
            val scene = OffscreenScene.create(width = 360, height = 320) {
                TouchTestRoot(longPressTimeoutMillis = lifecycleTimeoutMs) {
                    Column(Modifier.fillMaxSize()) {
                        repeat(insertedAbove) { index ->
                            Spacer(Modifier.fillMaxWidth().height(48.dp).semantics { contentDescription = "Inserted $index" })
                        }
                        if (showTarget) {
                            val currentCallback: (Offset) -> Unit = if (callbackVersion == 1) {
                                { _ -> calls += "v1:$gestureKey" }
                            } else {
                                { _ -> calls += "v2:$gestureKey" }
                            }
                            Row(
                                Modifier.fillMaxWidth().height(36.dp)
                                    .onTouchLongPress(gestureKey, currentCallback),
                            ) {
                                CompactTextButton(
                                    { clicks++ },
                                    Modifier.fillMaxSize().semantics { contentDescription = "Lifecycle target" },
                                ) { Text("Lifecycle target") }
                            }
                        }
                    }
                }
            }
            try {
                scene.settle { scene.hasDescription("Lifecycle target") }
                val initialCenter = scene.descriptionNode("Lifecycle target").boundsInWindow.center

                // 1. Recomposition with same key and new callback does not reset timer and invokes new callback.
                scene.touchPress(1L, initialCenter)
                delay(60L)
                callbackVersion = 2
                scene.advance()
                scene.settle("same-key callback update invokes v2 without resetting timer") { calls.isNotEmpty() }
                assertEquals(listOf("v2:stable-key"), calls)
                scene.touchRelease(1L, initialCenter)
                scene.advance()
                assertEquals(0, clicks)

                // 2. List insertion shifting row mid-timer cancels long-press with no pointer movement.
                scene.touchPress(2L, initialCenter)
                delay(40L)
                insertedAbove = 2
                scene.advance()
                delay(lifecycleTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertEquals(listOf("v2:stable-key"), calls, "Row shifted by list insertion must not fire long-press")
                scene.touchRelease(2L, initialCenter)
                scene.advance()

                // 3. Unmounting row mid-timer cancels long-press.
                val shiftedCenter = scene.descriptionNode("Lifecycle target").boundsInWindow.center
                scene.touchPress(3L, shiftedCenter)
                delay(40L)
                showTarget = false
                scene.advance()
                delay(lifecycleTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertEquals(listOf("v2:stable-key"), calls, "Unmounted row must not fire long-press")
                scene.touchRelease(3L, shiftedCenter)
                scene.advance()

                // 4. After menu opens, rekeying the row before finger release still lets root drain Release without clicking button.
                insertedAbove = 0
                showTarget = true
                scene.settle { scene.hasDescription("Lifecycle target") }
                val rekeyCenter = scene.descriptionNode("Lifecycle target").boundsInWindow.center
                val clicksBeforeRekey = clicks
                scene.touchPress(4L, rekeyCenter)
                scene.settle("long-press commits before rekey") { calls.size == 2 }
                assertEquals("v2:stable-key", calls.last())
                gestureKey = "rekeyed-key"
                scene.advance()
                scene.touchRelease(4L, rekeyCenter)
                scene.advanceSettledFrames()
                assertEquals(clicksBeforeRekey, clicks, "Root coordinator must consume Release after row rekey so button does not click")

                // Fresh tap after rekey clicks normally (coordinator reset cleanly).
                scene.touchTap(5L, rekeyCenter)
                scene.advance()
                assertEquals(clicksBeforeRekey + 1, clicks)
            } finally {
                scene.close()
            }
        }
    }

    test("mouse left long-press and Stylus do not open menus while right and middle click regressions pass") {
        offscreenTest {
            val rowEntry = SessionGroupRow.Entry(null, catalogFixtureRow(AgentId(7), "Mouse row"), selected = false)
            val tab = SessionTabPresentation(SessionTabIdentity("mouse-tab"), "Mouse tab")
            var rowOpens = 0
            val rowMenus = mutableListOf<ComposeCatalogOrigin>()
            val tabCommands = mutableListOf<String>()
            val tabMenus = mutableListOf<SessionTabMenuRequest>()
            val scene = OffscreenScene.create(width = 480, height = 280) {
                TouchTestRoot {
                    Column(Modifier.fillMaxSize()) {
                        SessionTabBarContent(
                            state = SessionTabBarState(listOf(tab), tab.identity),
                            callbacks = TouchTabCallbacks(tabCommands),
                            renderer = rememberComposeSessionTabBarRenderer(),
                            onOpenTabMenu = { tabMenus += it },
                        )
                        Box(Modifier.weight(1f).width(260.dp)) {
                            rememberComposeSessionGroupsRenderer().Panel(
                                rows = listOf(rowEntry),
                                title = "Sessions",
                                showArchived = false,
                                showArchivedLabel = "Show archived",
                                showScheduled = false,
                                onShowArchived = {},
                                onShowScheduled = {},
                                onNewSession = {},
                                onToggleGroup = {},
                                onNewInGroup = {},
                                onLimit = {},
                                onOpen = { rowOpens++ },
                                onContextMenu = { _, origin -> rowMenus += origin as ComposeCatalogOrigin },
                                onToggleEnvironment = {},
                                onNewInEnvironment = {},
                                onToggleTaskEnvironment = {},
                                onIdleLimit = {},
                                onRetry = {},
                                onCollapse = null,
                            )
                        }
                    }
                }
            }
            try {
                scene.settle { scene.hasDescription("Mouse row") && scene.hasDescription("Session tab: mouse-tab") }
                val rowCenter = scene.descriptionNode("Mouse row").boundsInWindow.center
                val tabCenter = scene.descriptionNode("Session tab: mouse-tab").boundsInWindow.center

                // Mouse left-button long-press does not open menu; release triggers normal click.
                scene.scene.sendPointerEvent(
                    PointerEventType.Press,
                    rowCenter,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isPrimaryPressed = true),
                    button = PointerButton.Primary,
                )
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertTrue(rowMenus.isEmpty(), "Mouse primary long-press must not open menu")
                scene.scene.sendPointerEvent(
                    PointerEventType.Release,
                    rowCenter,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(),
                    button = PointerButton.Primary,
                )
                scene.advance()
                assertEquals(1, rowOpens)
                assertTrue(rowMenus.isEmpty())

                // Explicit PointerType.Stylus long-press does not open menu.
                scene.sendPointers(
                    PointerEventType.Press,
                    touchPointer(1L, rowCenter, pressed = true, type = PointerType.Stylus),
                )
                delay(TestLongPressTimeoutMs + TestCancelHoldMarginMs)
                scene.advance()
                assertTrue(rowMenus.isEmpty(), "Stylus long-press must not open menu")
                scene.sendPointers(
                    PointerEventType.Release,
                    touchPointer(1L, rowCenter, pressed = false, type = PointerType.Stylus),
                )
                scene.advance()
                assertTrue(rowMenus.isEmpty())

                // Mouse right-click opens catalog row menu and tab menu with point != null.
                scene.contextDescription("Mouse row")
                scene.settle { rowMenus.size == 1 }
                assertNotNull(rowMenus.single().point)

                scene.contextDescription("Session tab: mouse-tab")
                scene.settle { tabMenus.size == 1 }
                assertNotNull(assertIs<ComposeSessionTabPlacement>(tabMenus.single().placement).point)

                // Mouse middle-click closes tab without selecting or opening menu.
                scene.scene.sendPointerEvent(
                    PointerEventType.Press,
                    tabCenter,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isTertiaryPressed = true),
                    button = PointerButton.Tertiary,
                )
                scene.scene.sendPointerEvent(
                    PointerEventType.Release,
                    tabCenter,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(),
                    button = PointerButton.Tertiary,
                )
                scene.advance()
                assertEquals(listOf("close:mouse-tab"), tabCommands)
                assertEquals(1, tabMenus.size)
            } finally {
                scene.close()
            }
        }
    }

    test("360x640 narrow viewport clamps long-text menus inside window and corrects top-clipped scrolled row anchors") {
        offscreenTest {
            // Part A: SidebarPopupRow (terminal list) top-clipped row + long metadata/command in 360x640.
            val longCommand = "echo narrow-viewport-terminal " + "long-argument-segment ".repeat(14)
            val longTitle = "Long narrow terminal title " + "wrapping-segment ".repeat(6)
            val shells = (1..20).map { idx ->
                if (idx == 20) SidebarTestShell(20, longCommand, longTitle)
                else SidebarTestShell(idx, "echo shell-$idx", "Shell $idx")
            }
            val topShell = shells.last() // newest first -> index 20 is the first terminal row
            val agent = SidebarTestAgent(MutableStateFlow(terminalMap(*shells.toTypedArray())))
            var overlays: ApplicationOverlayState? = null
            val terminalScene = OffscreenScene.create(width = 360, height = 640) {
                TouchTestRoot {
                    val state = rememberApplicationOverlays(
                        agent, SidebarContent.TerminalSessions, SidebarContent.None, ApplicationPopupState.Closed,
                    )
                    overlays = state
                    val renderer = rememberComposeSessionSidebarRenderer(
                        onOpenShellMenu = { state.openMenu(ApplicationOverlayMenu.Shell(SessionSidebarSide.Left, it)) },
                    )
                    Box(Modifier.fillMaxWidth().height(320.dp)) {
                        SessionSidebarContent(SessionSidebarSide.Left, SidebarContent.TerminalSessions, agent, renderer, {})
                    }
                    ApplicationSidebarOverlaysContent(state, agent, renderer, rememberComposeHistoryIndexRenderer())
                }
            }
            try {
                terminalScene.settle { terminalScene.hasDescription(topShell.description) }
                val unclipped = terminalScene.descriptionNode(topShell.description).boundsInWindow
                val listNode = terminalScene.nodes().first {
                    it.config.getOrNull(SemanticsActions.ScrollBy) != null &&
                        it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
                }
                val listTop = listNode.boundsInWindow.top
                val scrollBy = assertNotNull(listNode.config.getOrNull(SemanticsActions.ScrollBy)?.action)
                val headerAbove = (unclipped.top - listTop).coerceAtLeast(0f)
                val clipDelta = headerAbove + unclipped.height * 0.45f
                assertTrue(scrollBy(0f, clipDelta))
                terminalScene.settle("terminal row becomes top-clipped") {
                    terminalScene.hasDescription(topShell.description) &&
                        terminalScene.descriptionNode(topShell.description).boundsInWindow.height < unclipped.height - 6f
                }
                val clipped = terminalScene.descriptionNode(topShell.description).boundsInWindow
                assertTrue(clipped.height > 8f, "Clipped slice must stay visible: $clipped")
                val pressPoint = Offset(clipped.left + 90f, clipped.center.y)

                terminalScene.touchPress(1L, pressPoint)
                terminalScene.settle("clipped terminal row long-press opens menu") {
                    terminalScene.hasTextInSeparateOwnerFromDescription("Kill terminal", topShell.description)
                }
                terminalScene.touchRelease(1L, pressPoint)
                terminalScene.advanceSettledFrames()

                val placement = assertIs<ComposeSidebarMenuPlacement>(
                    assertIs<ApplicationOverlayMenu.Shell>(overlays?.menu).opening.interaction,
                )
                val capturedBounds = assertNotNull(placement.bounds)
                val capturedPoint = assertNotNull(placement.point)
                assertEquals(pressPoint.x, capturedBounds.left + capturedPoint.x, absoluteTolerance = 1.5f)
                assertEquals(pressPoint.y, capturedBounds.top + capturedPoint.y, absoluteTolerance = 1.5f)

                val menuRect = terminalScene.popupUnclippedContentBounds(topShell.description)
                assertTrue(menuRect.width > 0f && menuRect.height > 0f, "Menu must have positive unclipped size: $menuRect")
                assertTrue(
                    menuRect.left >= 0f && menuRect.top >= 0f && menuRect.right <= 360f && menuRect.bottom <= 640f,
                    "Terminal menu must stay inside 360x640 window: $menuRect",
                )
                val lastItem = terminalScene.popupTextNode("Kill terminal", topShell.description)
                val lastItemRect = lastItem.unclippedWindowRect()
                assertTrue(
                    lastItemRect.left >= 0f && lastItemRect.top >= 0f &&
                        lastItemRect.right <= 360f && lastItemRect.bottom <= 640f,
                    "Last terminal menu item must be reachable inside 360x640: $lastItemRect",
                )
                terminalScene.touchTap(2L, lastItem.boundsInWindow.center)
                terminalScene.settle("last terminal menu item is clickable") {
                    topShell.closeCount == 1 && overlays?.menu == null
                }
            } finally {
                terminalScene.close()
            }

            // Part B: SidebarMenuRow (catalog list) top-clipped row + long title in 360x640.
            val longSessionTitle = "Long narrow session " + "catalog-title-segment ".repeat(10)
            val catalogEntries = List(25) { index ->
                SessionGroupRow.Entry(
                    cwd = null,
                    entry = catalogFixtureRow(
                        AgentId(index + 1),
                        if (index == 0) longSessionTitle else "Catalog row $index",
                    ),
                    selected = false,
                )
            }
            var catalogMenu by mutableStateOf<Pair<SessionGroupRow.Entry, SessionCatalogMenuOrigin>?>(null)
            var deletedCount = 0
            val catalogScene = OffscreenScene.create(width = 360, height = 640) {
                TouchTestRoot {
                    val renderer = rememberComposeSessionGroupsRenderer()
                    Box(Modifier.fillMaxWidth().height(320.dp)) {
                        renderer.Panel(
                            rows = catalogEntries,
                            title = "Sessions",
                            showArchived = false,
                            showArchivedLabel = "Show archived",
                            showScheduled = false,
                            onShowArchived = {},
                            onShowScheduled = {},
                            onNewSession = {},
                            onToggleGroup = {},
                            onNewInGroup = {},
                            onLimit = {},
                            onOpen = {},
                            onContextMenu = { row, origin -> catalogMenu = row to origin },
                            onToggleEnvironment = {},
                            onNewInEnvironment = {},
                            onToggleTaskEnvironment = {},
                            onIdleLimit = {},
                            onRetry = {},
                            onCollapse = null,
                        )
                    }
                    catalogMenu?.let { (row, origin) ->
                        renderer.ContextMenu(
                            row = row,
                            origin = origin,
                            onDismiss = { if (catalogMenu?.second === origin) catalogMenu = null },
                            onRename = {},
                            onDelete = {
                                if (catalogMenu?.second === origin) catalogMenu = null
                                deletedCount++
                            },
                            deleteEnabled = true,
                            onCopyId = {},
                            copyIdLabel = "Copy session ID",
                            onSetArchived = { _, _ -> },
                            onSetCompletion = null,
                        )
                    }
                }
            }
            try {
                catalogScene.settle { catalogScene.hasDescription(longSessionTitle) }
                val unclipped = catalogScene.descriptionNode(longSessionTitle).boundsInWindow
                val listNode = catalogScene.nodes().first {
                    it.config.getOrNull(SemanticsActions.ScrollBy) != null &&
                        it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
                }
                val scrollBy = assertNotNull(listNode.config.getOrNull(SemanticsActions.ScrollBy)?.action)
                val listTop = listNode.boundsInWindow.top
                val clipDelta = (unclipped.top - listTop).coerceAtLeast(0f) + unclipped.height * 0.45f
                assertTrue(scrollBy(0f, clipDelta))
                catalogScene.settle("catalog row becomes top-clipped") {
                    catalogScene.hasDescription(longSessionTitle) &&
                        catalogScene.descriptionNode(longSessionTitle).boundsInWindow.height < unclipped.height - 6f
                }
                val clipped = catalogScene.descriptionNode(longSessionTitle).boundsInWindow
                assertTrue(clipped.height > 8f, "Clipped catalog row must stay visible: $clipped")
                val pressPoint = Offset(clipped.left + 90f, clipped.center.y)

                catalogScene.touchPress(3L, pressPoint)
                catalogScene.settle("clipped catalog row long-press opens menu") {
                    catalogScene.hasTextInSeparateOwnerFromDescription("Delete", longSessionTitle)
                }
                catalogScene.touchRelease(3L, pressPoint)
                catalogScene.advanceSettledFrames()

                val origin = assertIs<ComposeCatalogOrigin>(catalogMenu?.second)
                val capturedBounds = assertNotNull(origin.bounds)
                val capturedPoint = assertNotNull(origin.point)
                assertEquals(pressPoint.x, capturedBounds.left + capturedPoint.x, absoluteTolerance = 1.5f)
                assertEquals(pressPoint.y, capturedBounds.top + capturedPoint.y, absoluteTolerance = 1.5f)

                val menuRect = catalogScene.popupUnclippedContentBounds(longSessionTitle)
                assertTrue(menuRect.width > 0f && menuRect.height > 0f, "Catalog menu must have positive size: $menuRect")
                assertTrue(
                    menuRect.left >= 0f && menuRect.top >= 0f && menuRect.right <= 360f && menuRect.bottom <= 640f,
                    "Catalog menu must stay inside 360x640 window: $menuRect",
                )
                val lastItem = catalogScene.popupTextNode("Delete", longSessionTitle)
                val lastItemRect = lastItem.unclippedWindowRect()
                assertTrue(
                    lastItemRect.left >= 0f && lastItemRect.top >= 0f &&
                        lastItemRect.right <= 360f && lastItemRect.bottom <= 640f,
                    "Last catalog menu item must be reachable inside 360x640: $lastItemRect",
                )
                catalogScene.touchTap(4L, lastItem.boundsInWindow.center)
                catalogScene.settle("last catalog menu item is clickable") {
                    deletedCount == 1 && catalogMenu == null
                }
            } finally {
                catalogScene.close()
            }
        }
    }
}

private class ShortLongPressViewConfiguration(
    private val delegate: ViewConfiguration,
    override val longPressTimeoutMillis: Long,
) : ViewConfiguration by delegate

@Composable
private fun TouchTestRoot(
    coordinator: TouchContextMenuCoordinator = remember { TouchContextMenuCoordinator() },
    longPressTimeoutMillis: Long = TestLongPressTimeoutMs,
    content: @Composable BoxScope.() -> Unit,
) {
    val base = LocalViewConfiguration.current
    val config = remember(base, longPressTimeoutMillis) {
        ShortLongPressViewConfiguration(base, longPressTimeoutMillis)
    }
    CompositionLocalProvider(
        LocalViewConfiguration provides config,
        LocalTouchContextMenuCoordinator provides coordinator,
    ) {
        Box(
            Modifier.fillMaxSize().touchContextMenuRoot(coordinator),
            content = content,
        )
    }
}

private fun touchPointer(
    id: Long,
    position: Offset,
    pressed: Boolean,
    type: PointerType = PointerType.Touch,
): ComposeScenePointer = ComposeScenePointer(
    id = PointerId(id),
    position = position,
    pressed = pressed,
    type = type,
)

private fun OffscreenScene.sendPointers(
    eventType: PointerEventType,
    vararg pointers: ComposeScenePointer,
    buttons: PointerButtons = PointerButtons(),
    button: PointerButton? = null,
    nativeEvent: Any? = null,
) {
    scene.sendPointerEvent(
        eventType = eventType,
        pointers = pointers.toList(),
        buttons = buttons,
        nativeEvent = nativeEvent,
        button = button,
    )
}

private fun OffscreenScene.touchPress(id: Long, position: Offset) {
    sendPointers(PointerEventType.Press, touchPointer(id, position, pressed = true))
}

private fun OffscreenScene.touchMove(id: Long, position: Offset) {
    sendPointers(PointerEventType.Move, touchPointer(id, position, pressed = true))
}

private fun OffscreenScene.touchRelease(id: Long, position: Offset, nativeEvent: Any? = null) {
    sendPointers(
        PointerEventType.Release,
        touchPointer(id, position, pressed = false),
        nativeEvent = nativeEvent,
    )
}

private fun OffscreenScene.touchTap(id: Long, position: Offset) {
    touchPress(id, position)
    touchRelease(id, position)
}

private suspend fun OffscreenScene.advanceSettledFrames() {
    repeat(3) {
        advance()
        delay(1)
    }
}

private fun OffscreenScene.isDescriptionFocused(description: String): Boolean = nodes().any {
    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true &&
        it.config.getOrNull(SemanticsProperties.Focused) == true
}

private fun OffscreenScene.popupContentNodes(anchorDescription: String): List<SemanticsNode> {
    fun SemanticsNode.containsDesc(desc: String): Boolean =
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(desc) == true ||
            children.any { it.containsDesc(desc) }
    val anchorOwner = scene.semanticsOwners.firstOrNull {
        it.unmergedRootSemanticsNode.containsDesc(anchorDescription)
    } ?: return emptyList()
    return buildList {
        fun visit(node: SemanticsNode, rootId: Int) {
            if (node.id != rootId && node.config.getOrNull(SemanticsProperties.IsPopup) == null) {
                add(node)
            }
            node.children.forEach { visit(it, rootId) }
        }
        scene.semanticsOwners.filter { it !== anchorOwner }.forEach { owner ->
            visit(owner.unmergedRootSemanticsNode, owner.unmergedRootSemanticsNode.id)
        }
    }
}

private fun OffscreenScene.popupTextNode(text: String, anchorDescription: String): SemanticsNode =
    popupContentNodes(anchorDescription).first { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
    }

private fun SemanticsNode.unclippedWindowRect(): Rect = Rect(
    left = positionInWindow.x,
    top = positionInWindow.y,
    right = positionInWindow.x + size.width,
    bottom = positionInWindow.y + size.height,
)

private fun OffscreenScene.popupUnclippedContentBounds(anchorDescription: String): Rect {
    val visible = popupContentNodes(anchorDescription)
        .map { it.unclippedWindowRect() }
        .filter { it.width > 0f && it.height > 0f }
    assertTrue(visible.isNotEmpty(), "Popup owner must contain visible content nodes")
    return Rect(
        left = visible.minOf { it.left },
        top = visible.minOf { it.top },
        right = visible.maxOf { it.right },
        bottom = visible.maxOf { it.bottom },
    )
}

private fun OffscreenScene.outsidePopupPoint(anchorDescription: String, width: Float, height: Float): Offset {
    val rect = popupUnclippedContentBounds(anchorDescription)
    val padded = Rect(rect.left - 16f, rect.top - 16f, rect.right + 16f, rect.bottom + 16f)
    val candidates = listOf(
        Offset(width - 4f, height - 4f),
        Offset(4f, height - 4f),
        Offset(width - 4f, 4f),
        Offset(4f, 4f),
    )
    return candidates.firstOrNull { !padded.contains(it) } ?: candidates.first { !rect.contains(it) }
}

private class TouchTabCallbacks(private val commands: MutableList<String>) : SessionTabBarCallbacks {
    override fun select(identity: SessionTabIdentity) {
        commands += "select:${identity.value}"
    }

    override fun close(identity: SessionTabIdentity) {
        commands += "close:${identity.value}"
    }

    override val leadingAction: @Composable () -> Unit = {
        CompactTextButton(
            { commands += "sessions" },
            Modifier.semantics { contentDescription = "Sessions" },
        ) {
            Text("Sessions", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun touchSchedule(id: Long, description: String, sessionId: Int = 8): ManagedScheduleEntry =
    ManagedScheduleEntry(
        record = ScheduleRecord(
            scheduleId = id,
            agentId = AgentId(sessionId),
            triggerAt = Instant.parse("2030-01-01T09:00:00Z"),
            cron = "0 9 * * *",
            description = description,
            createdAt = Instant.fromEpochSeconds(0),
        ),
        sessionName = "Build session",
        cwd = "/work/project",
        environmentId = "mac",
        environmentOnline = true,
    )

private class TouchSchedulesPort(initial: List<ManagedScheduleEntry>) : SchedulesCatalogPort {
    private val entries = MutableStateFlow(initial)
    override suspend fun listAllSchedules(): List<ManagedScheduleEntry> = entries.value
    override fun getSchedulesFlow(onLoadError: (Throwable) -> Unit): MutableStateFlow<List<ManagedScheduleEntry>> = entries
    override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) = Unit
    override suspend fun deleteSchedule(scheduleId: Long) = Unit
}
