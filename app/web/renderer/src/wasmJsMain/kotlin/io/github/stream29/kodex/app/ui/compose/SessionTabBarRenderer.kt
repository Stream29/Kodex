@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import io.github.stream29.kodex.frontend.component.widgets.ui.readSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.displayTitleOrFallback
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import io.github.stream29.kodex.app.sessiontabbar.contract.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun WorkspaceTopBar(
    onOpenSettings: () -> Unit,
    tabs: @Composable (Dp) -> Unit,
) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)
        .semantics { contentDescription = "Workspace top bar" }) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
            val showTitle = maxWidth >= 372.dp
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (showTitle) {
                    Text(
                        "Kodex",
                        Modifier.padding(horizontal = 4.dp),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
                BoxWithConstraints(Modifier.weight(1f)) { tabs(minOf(maxWidth, MaximumTabWidth)) }
                SettingsEntry(
                    onOpenSettings,
                    Modifier.sceneFocusAnchor().semantics { contentDescription = "Global settings" },
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
    }
}

private val MaximumTabWidth = 260.dp
private fun tabRippleConfiguration(hoveredAlpha: Float): RippleConfiguration = RippleConfiguration(
    rippleAlpha = RippleAlpha(
        draggedAlpha = 0f,
        focusedAlpha = 0f,
        hoveredAlpha = hoveredAlpha,
        pressedAlpha = 0.04f,
    ),
)
private val TabTitleRippleConfiguration = tabRippleConfiguration(hoveredAlpha = 0f)
private val TabCloseRippleConfiguration = tabRippleConfiguration(hoveredAlpha = 0.04f)

@Composable
internal fun rememberComposeSessionTabBarRenderer(
    tabMaximum: Dp = MaximumTabWidth,
): SessionTabBarRenderer = remember(tabMaximum) { ComposeSessionTabBarRenderer(tabMaximum) }

private class ComposeSessionTabBarRenderer(
    private val tabMaximum: Dp,
) : SessionTabBarRenderer {
    @Composable
    override fun Frame(
        state: SessionTabBarState, leadingAction: (@Composable () -> Unit)?,
        tab: @Composable (SessionTabPresentation, Int) -> Unit,
    ) {
        val scroll = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val density = LocalDensity.current.density
        val layoutDirection = LocalLayoutDirection.current
        val wheelInput = remember(scroll) {
            Channel<Float>(capacity = 32)
        }
        val wheelPending = remember(wheelInput) { WheelPending() }
        fun clearWheelInput() { wheelPending.clear(wheelInput) }
        DisposableEffect(wheelInput) { onDispose { wheelInput.cancel() } }
        var previousSelection by remember { mutableStateOf<SessionTabIdentity?>(null) }
        val selectedIndex = state.selectedIndex
        LaunchedEffect(scroll, state.selected, selectedIndex, density, layoutDirection) {
            if (previousSelection != state.selected) {
                previousSelection = state.selected
                // A new selection supersedes wheel ticks buffered before that selection.
                val interrupted = wheelPending.active
                wheelPending.interrupt(wheelInput)
                interrupted?.join()
            }
            if (selectedIndex == null) return@LaunchedEffect
            snapshotFlow { scroll.layoutInfo.viewportSize.width }.collectLatest { viewportWidth ->
                if (viewportWidth == 0) return@collectLatest
                // A resize can land mid-gesture. Reveal once after it finishes, not on every scroll.
                snapshotFlow { !scroll.isScrollInProgress && wheelPending.forward + wheelPending.backward == 0 }.first { it }
                val layout = scroll.layoutInfo
                val item = layout.visibleItemsInfo.firstOrNull { it.key == state.selected }
                val offset = when {
                    item == null || item.offset < layout.viewportStartOffset -> 0
                    item.offset + item.size > layout.viewportEndOffset -> minOf(0, item.size - viewportWidth)
                    else -> return@collectLatest
                }
                // Schedule a new measure rather than forcing it from the current layout's notification.
                scroll.requestScrollToItem(selectedIndex, offset)
            }
        }
        LaunchedEffect(wheelInput) {
            for (delta in wheelInput) {
                // A gesture or selection can cancel an individual scroll without killing
                // the receiver; queued input from that interrupted gesture is discarded.
                val operation = launch(start = CoroutineStart.LAZY) {
                    withFrameNanos { }
                    scroll.scroll(MutatePriority.UserInput) { scrollBy(delta) }
                }
                wheelPending.active = operation
                try {
                    operation.start()
                    operation.join()
                } finally {
                    if (wheelPending.active === operation) wheelPending.active = null
                    wheelPending.finish(delta)
                }
                if (operation.isCancelled) {
                    clearWheelInput()
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val sessionsMaximum = (maxWidth * 0.4f).coerceAtMost(96.dp)
            Row(Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown || event.isShiftPressed || event.isCtrlPressed ||
                    event.isAltPressed || event.isMetaPressed) return@onPreviewKeyEvent false
                val direction = when (event.key) {
                    Key.PageUp -> -1
                    Key.PageDown -> 1
                    else -> return@onPreviewKeyEvent false
                }
                if (if (direction > 0) !scroll.canScrollForward else !scroll.canScrollBackward)
                    return@onPreviewKeyEvent false
                wheelPending.interrupt(wheelInput)
                scope.launch {
                    scroll.scroll(MutatePriority.UserInput) {
                        scrollBy(direction * (scroll.layoutInfo.viewportEndOffset - scroll.layoutInfo.viewportStartOffset).toFloat())
                    }
                }
                true
            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (leadingAction != null) Box(Modifier.widthIn(max = sessionsMaximum)) { leadingAction() }
                LazyRow(
                    Modifier.weight(1f, fill = false).pointerInput(scroll, wheelInput, density, layoutDirection) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.changes.any { it.isConsumed }) continue
                                if (event.type == PointerEventType.Press) {
                                    wheelPending.interrupt(wheelInput)
                                    continue
                                }
                                if (event.type != PointerEventType.Scroll) continue
                                val x = event.changes.sumOf { it.scrollDelta.x.toDouble() }.toFloat()
                                val y = event.changes.sumOf { it.scrollDelta.y.toDouble() }.toFloat()
                                if (x != 0f) {
                                    wheelPending.interrupt(wheelInput)
                                    continue
                                }
                                if (y == 0f || !y.isFinite()) continue
                                val direction = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
                                val delta = y * density * direction
                                if (!delta.isFinite()) continue
                                val canScroll = if (delta > 0f) {
                                    scroll.canScrollForward || wheelPending.backward > 0
                                } else {
                                    scroll.canScrollBackward || wheelPending.forward > 0
                                }
                                if (canScroll && wheelInput.trySend(delta).isSuccess) {
                                    wheelPending.add(delta)
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        }
                    }, state = scroll,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    itemsIndexed(state.tabs, key = { _, presentation -> presentation.identity }) { index, presentation ->
                        tab(presentation, index)
                    }
                }
            }
        }
    }

    @Composable
    override fun Tab(
        tab: SessionTabPresentation, selected: Boolean, first: Boolean,
        onSelect: () -> Unit, onClose: () -> Unit, onMenu: (SessionTabMenuPlacement) -> Unit,
    ) {
        val summary = readSummary(tab.agentId)
        val label = summary.displayTitleOrFallback(tab.agentId)
        val running = summary?.displayRunning == true
        val origin = remember(tab.identity) { ComposeMenuOrigin() }
        val focus = remember(origin) { FocusRequester() }
        val coordinatesRef = remember(origin) { object { var value: LayoutCoordinates? = null } }
        DisposableEffect(origin) {
            onDispose {
                coordinatesRef.value = null
                origin.bounds = null
            }
        }
        val colors = MaterialTheme.colorScheme
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        val closeWidth = 28.dp
        val baseColor = if (selected) colors.secondaryContainer else colors.surfaceContainer
        val inkColor = if (selected) colors.onSecondaryContainer else colors.onSurface
        val cardColor = if (hovered) inkColor.copy(alpha = 0.08f).compositeOver(baseColor) else baseColor
        val buttonColors = ButtonDefaults.textButtonColors(
            containerColor = Color.Transparent,
            contentColor = if (selected || hovered) inkColor else colors.onSurfaceVariant,
        )
        fun showMenu(point: Offset? = null): Boolean {
            coordinatesRef.value?.takeIf { it.isAttached }?.let { coords ->
                origin.windowOrigin = coords.localToWindow(Offset.Zero)
                origin.bounds = coords.boundsInWindow()
            }
            val bounds = origin.bounds?.takeIf { origin.isPlaced } ?: return false
            focus.requestMenuFocus()
            onMenu(ComposeSessionTabPlacement(origin, bounds, point?.let { origin.windowOrigin + it - bounds.topLeft }, focus))
            return true
        }
        Row(
            Modifier.widthIn(max = tabMaximum)
                .background(cardColor, RoundedCornerShape(8.dp))
                .hoverable(interaction)
                .onGloballyPositioned {
                    coordinatesRef.value = it
                    origin.windowOrigin = it.localToWindow(Offset.Zero)
                    origin.bounds = it.boundsInWindow()
                }
                .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
                    when {
                        event.buttons.isSecondaryPressed -> {
                            val point = event.changes.firstOrNull()?.position
                            if (showMenu(point)) event.changes.forEach { it.consume() }
                        }
                        event.buttons.isTertiaryPressed -> {
                            event.changes.forEach { it.consume() }
                            onClose()
                        }
                        else -> Unit
                    }
                }
                .onTouchLongPress(origin) { point -> showMenu(point) }
                .onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && (it.key == Key.Menu || it.key == Key.F10 && it.isShiftPressed)) {
                        showMenu()
                    } else {
                        false
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.widthIn(max = (tabMaximum - closeWidth).coerceAtLeast(0.dp))) {
                CompositionLocalProvider(LocalRippleConfiguration provides TabTitleRippleConfiguration) {
                    CompactTextButton(
                        onClick = onSelect,
                        colors = buttonColors,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.focusRequester(focus)
                            .semantics {
                                this[SemanticsProperties.ContentDescription] = listOf(label, "Session tab: ${tab.identity.value}")
                                role = Role.Tab
                                this.selected = selected
                                stateDescription = when (summary?.displayRunning) { true -> "Running"; false -> "Idle"; null -> "Unknown" }
                            },
                    ) {
                        if (running) {
                            RunningSpinner()
                            Spacer(Modifier.width(5.dp))
                        }
                        Text(
                            label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                        )
                    }
                }
                if (selected) {
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .width(20.dp)
                            .height(3.dp)
                            .background(colors.primary, RoundedCornerShape(2.dp)),
                    )
                }
            }
            CompositionLocalProvider(LocalRippleConfiguration provides TabCloseRippleConfiguration) {
                CompactTextButton(
                    onClick = onClose,
                    colors = buttonColors,
                    // The tab is the keyboard stop; its menu exposes the same close command.
                    modifier = Modifier.width(closeWidth).focusProperties { canFocus = false }
                        .semantics { contentDescription = "Close tab: ${label}" },
                    contentPadding = PaddingValues(0.dp),
                ) { Text("×") }
            }
            SemanticRowMenuAction("Open menu for ${label}") { showMenu() }
        }
    }
}

private class WheelPending {
    var active: Job? = null
    var forward by mutableIntStateOf(0)
        private set
    var backward by mutableIntStateOf(0)
        private set

    fun add(delta: Float) {
        if (delta > 0f) forward++ else backward++
    }

    fun finish(delta: Float) {
        if (delta > 0f) forward-- else backward--
    }

    fun clear(input: Channel<Float>) {
        while (true) {
            val delta = input.tryReceive().getOrNull() ?: break
            finish(delta)
        }
    }

    fun interrupt(input: Channel<Float>) {
        active?.cancel()
        clear(input)
    }
}
