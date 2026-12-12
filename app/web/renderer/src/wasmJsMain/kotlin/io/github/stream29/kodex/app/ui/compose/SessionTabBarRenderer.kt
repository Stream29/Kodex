@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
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
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.sessiontabbar.contract.*
import io.github.stream29.kodex.cli.app.ApplicationTabBarProjection
import io.github.stream29.kodex.cli.app.ApplicationTabMenuTarget
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun ComposeApplicationTabBar(
    viewModel: ApplicationViewModel,
    builtIn: ApplicationTabBarProjection,
    command: (suspend () -> Unit) -> Unit,
    onOpenTabMenu: (ApplicationTabMenuTarget) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val state = builtIn.state
    val projection by rememberUpdatedState(builtIn)
    fun resolve(identity: SessionTabIdentity): AgentTabViewModel? =
        projection.targetFor(identity)?.takeIf { target ->
            viewModel.navigation.value.builtInTabs.any { it === target }
        }

    WorkspaceTopBar(onOpenSettings) { tabMaximum ->
        SessionTabBarContent(
            state,
            object : SessionTabBarCallbacks {
                override val leadingAction: @Composable () -> Unit = {
                    ToolWindowIconButton("New session", ToolWindowIcon.New, { command { viewModel.openNewSession() } })
                }
                override fun select(identity: SessionTabIdentity) {
                    val target = resolve(identity) ?: return
                    command { viewModel.selectTab(target) }
                }
            },
            rememberComposeSessionTabBarRenderer(tabMaximum) { identity ->
                val target = resolve(identity) ?: return@rememberComposeSessionTabBarRenderer
                command { viewModel.closeTab(target) }
            },
            onOpenTabMenu = { request ->
                val target = resolve(request.identity) ?: return@SessionTabBarContent
                onOpenTabMenu(ApplicationTabMenuTarget(target, request.label, request.placement))
            },
        )
    }
}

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
                SettingsEntry(onOpenSettings, Modifier.semantics { contentDescription = "Global settings" })
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
    }
}

private val MaximumTabWidth = 260.dp

@Composable
internal fun rememberComposeSessionTabBarRenderer(
    tabMaximum: Dp = MaximumTabWidth,
    onClose: ((SessionTabIdentity) -> Unit)? = null,
): SessionTabBarRenderer {
    val close = rememberUpdatedState(onClose)
    return remember(tabMaximum) { ComposeSessionTabBarRenderer(tabMaximum, close) }
}

private class ComposeSessionTabBarRenderer(
    private val tabMaximum: Dp,
    private val close: State<((SessionTabIdentity) -> Unit)?>,
) : SessionTabBarRenderer {
    @Composable
    override fun Frame(
        state: SessionTabBarState, leadingAction: (@Composable () -> Unit)?,
        tab: @Composable (SessionTabPresentation, Int) -> Unit,
    ) {
        val scroll = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val identities = state.tabs.map { it.identity }
        val density = LocalDensity.current.density
        val layoutDirection = LocalLayoutDirection.current
        val wheelInput = remember(scroll) {
            Channel<Float>(capacity = 32)
        }
        val wheelPending = remember(wheelInput) { WheelPending() }
        fun clearWheelInput() { wheelPending.clear(wheelInput) }
        DisposableEffect(wheelInput) { onDispose { wheelInput.cancel() } }
        var previousSelection by remember { mutableStateOf<SessionTabIdentity?>(null) }
        val selectedIndex = identities.indexOf(state.selected)
        LaunchedEffect(scroll, state.selected, selectedIndex, density, layoutDirection) {
            if (previousSelection != state.selected) {
                previousSelection = state.selected
                // A new selection supersedes wheel ticks buffered before that selection.
                val interrupted = wheelPending.active
                wheelPending.interrupt(wheelInput)
                interrupted?.join()
            }
            if (selectedIndex < 0) return@LaunchedEffect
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
        onSelect: () -> Unit, onMenu: (SessionTabMenuPlacement) -> Unit,
    ) {
        val origin = remember(tab.identity) { ComposeMenuOrigin() }
        DisposableEffect(origin) { onDispose { origin.bounds = null } }
        val colors = MaterialTheme.colorScheme
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        val hasClose = close.value != null
        val closeWidth = 28.dp
        Row(
            Modifier.widthIn(max = tabMaximum).onGloballyPositioned { origin.bounds = it.boundsInWindow() }
                .onPointerEvent(PointerEventType.Press) {
                    if (it.buttons.isTertiaryPressed && close.value != null) {
                        it.changes.forEach { change -> change.consume() }
                        close.value?.invoke(tab.identity)
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
        CompactTextButton(
            onClick = onSelect,
            interactionSource = interaction,
            colors = ButtonDefaults.textButtonColors(
                containerColor = when {
                    selected -> colors.secondaryContainer
                    hovered -> colors.onSurface.copy(alpha = 0.08f)
                    else -> Color.Transparent
                },
                contentColor = when {
                    selected -> colors.onSecondaryContainer
                    hovered -> colors.onSurface
                    else -> colors.onSurfaceVariant
                },
            ),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            modifier = Modifier.widthIn(max = if (hasClose) (tabMaximum - closeWidth).coerceAtLeast(0.dp) else tabMaximum)
                .semantics {
                    this[SemanticsProperties.ContentDescription] = listOf(tab.label, "Session tab: ${tab.identity.value}")
                    role = Role.Tab
                    this.selected = selected
                    stateDescription = if (tab.running) "Running" else "Idle"
                }
                .onPointerEvent(PointerEventType.Press) {
                    if (it.buttons.isSecondaryPressed) origin.bounds?.let { rectangle ->
                        onMenu(ComposeSessionTabPlacement(origin, rectangle, it.changes.firstOrNull()?.position))
                    }
                }
                .onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && (it.key == Key.Menu || it.key == Key.F10 && it.isShiftPressed)) {
                        origin.bounds?.let { rectangle -> onMenu(ComposeSessionTabPlacement(origin, rectangle, null)) }
                        true
                    } else false
                },
        ) {
            if (tab.running) {
                RunningSpinner()
                Spacer(Modifier.width(5.dp))
            }
            Text(
                tab.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            )
        }
        if (hasClose) {
            CompactTextButton(
                onClick = { close.value?.invoke(tab.identity) },
                modifier = Modifier.width(closeWidth).semantics { contentDescription = "Close tab: ${tab.label}" },
                contentPadding = PaddingValues(0.dp),
            ) { Text("×") }
        }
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
