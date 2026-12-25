@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.tui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import com.jakewharton.mosaic.focus.FocusRequester
import com.jakewharton.mosaic.focus.FocusState
import com.jakewharton.mosaic.focus.focusTrap
import com.jakewharton.mosaic.focus.onFocusChanged
import com.jakewharton.mosaic.layout.ContentDrawScope
import com.jakewharton.mosaic.layout.DrawModifier
import com.jakewharton.mosaic.layout.KeyEvent
import com.jakewharton.mosaic.layout.MeasurePolicy
import com.jakewharton.mosaic.layout.clipToBounds
import com.jakewharton.mosaic.layout.fillMaxWidth
import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.onPointerEvent
import com.jakewharton.mosaic.layout.onPreviewKeyEvent
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.BoxScope
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Filler
import com.jakewharton.mosaic.ui.Layout
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Spacer
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import com.jakewharton.mosaic.ui.isSpecifiedColor
import com.jakewharton.mosaic.ui.takeOrElse
import com.jakewharton.mosaic.ui.unit.Constraints

/** Receiver used to declare keyed content inside [TuiPopupMenu]. */
@Stable
public actual sealed interface TuiPopupMenuScope

@Stable
public actual class TuiPopupMenuState actual constructor(
    private val initialFocusedKey: Any?,
) {
    public actual var focusedKey: Any? by mutableStateOf(initialFocusedKey)
        internal set

    /** `null` means this menu level has no open child menu. */
    internal var openSubmenuKey: Any? by mutableStateOf(null)
        private set
    internal var openSubmenuGeneration: Long by mutableStateOf(0L)
        private set
    internal var viewport: TuiPopupMenuViewport by mutableStateOf(TuiPopupMenuViewport.Uninitialized)
    /** `null` means no explicit viewport scroll is pending. */
    internal var requestedFirstVisibleKey: Any? by mutableStateOf(null)
    /** `null` means no offscreen item is waiting to receive focus. */
    internal var pendingFocusRequest: TuiPopupMenuFocusRequest? by mutableStateOf(null)

    private val submenuAnchors = mutableMapOf<Any, TuiPopupAnchor>()
    private val focusRequesters = mutableMapOf<Any, FocusRequester>()
    private var previousEnabledKeys: List<Any> = emptyList()
    private var focusRequestId: Long = 0

    internal fun openSubmenu(key: Any) {
        focusedKey = key
        pendingFocusRequest = null
        if (openSubmenuKey != key) {
            openSubmenuKey = key
            openSubmenuGeneration++
        }
    }

    internal fun closeSubmenu() {
        if (openSubmenuKey != null) openSubmenuKey = null
    }

    internal fun clearPendingFocus() {
        pendingFocusRequest = null
    }

    /** @return `null` when [entries] contains no enabled item. */
    internal fun resolveFocusedKey(entries: List<TuiPopupMenuEntry>): Any? {
        val enabledItems = entries.filterIsInstance<TuiPopupMenuEntry.Item>().filter { it.enabled }
        return focusedKey.takeIf { key -> enabledItems.any { it.key == key } }
            ?: previousEnabledKeys.indexOf(focusedKey).takeIf { it >= 0 }?.let { previousIndex ->
                enabledItems.getOrNull(previousIndex.coerceAtMost(enabledItems.lastIndex))?.key
            }
            ?: initialFocusedKey.takeIf { key -> enabledItems.any { it.key == key } }
            ?: enabledItems.firstOrNull(TuiPopupMenuEntry.Item::selected)?.key
            ?: enabledItems.firstOrNull()?.key
    }

    /** @param resolvedFocusedKey `null` means [entries] contains no enabled item. */
    internal fun reconcile(
        entries: List<TuiPopupMenuEntry>,
        resolvedFocusedKey: Any?,
        openSubmenuHasChildren: Boolean = true,
    ) {
        val keys = entries.mapTo(mutableSetOf(), TuiPopupMenuEntry::key)
        focusedKey = resolvedFocusedKey
        val activeOpenKey = openSubmenuKey
        val hasValidOpenSubmenu = activeOpenKey != null &&
            openSubmenuHasChildren &&
            entries.any { entry ->
                entry is TuiPopupMenuEntry.Item &&
                    entry.enabled &&
                    entry.submenu != null &&
                    entry.key == activeOpenKey
            }
        if (!hasValidOpenSubmenu) closeSubmenu()
        val pending = pendingFocusRequest
        if (pending != null) {
            when {
                openSubmenuKey != null || resolvedFocusedKey == null -> pendingFocusRequest = null
                pending.key != resolvedFocusedKey -> {
                    pendingFocusRequest = TuiPopupMenuFocusRequest(++focusRequestId, resolvedFocusedKey)
                }
            }
        }
        if (viewport.firstVisibleKey !in keys || viewport.lastVisibleKey !in keys) {
            viewport = TuiPopupMenuViewport.Uninitialized
        }
        if (requestedFirstVisibleKey !in keys) requestedFirstVisibleKey = null
        submenuAnchors.keys.retainAll(keys)
        focusRequesters.keys.retainAll(keys)
        previousEnabledKeys = entries
            .filterIsInstance<TuiPopupMenuEntry.Item>()
            .filter(TuiPopupMenuEntry.Item::enabled)
            .map(TuiPopupMenuEntry.Item::key)
    }

    internal fun moveFocus(entries: List<TuiPopupMenuEntry>, direction: TuiPopupMenuFocusDirection) {
        val enabledItems = entries.filterIsInstance<TuiPopupMenuEntry.Item>().filter { it.enabled }
        if (enabledItems.isEmpty()) return
        val currentIndex = enabledItems.indexOfFirst { it.key == focusedKey }
        val target = when (direction) {
            TuiPopupMenuFocusDirection.Previous -> enabledItems[
                if (currentIndex <= 0) enabledItems.lastIndex else currentIndex - 1
            ]

            TuiPopupMenuFocusDirection.Next -> enabledItems[
                if (currentIndex !in enabledItems.indices || currentIndex == enabledItems.lastIndex) {
                    0
                } else {
                    currentIndex + 1
                }
            ]

            TuiPopupMenuFocusDirection.First -> enabledItems.first()
            TuiPopupMenuFocusDirection.Last -> enabledItems.last()
        }
        focusedKey = target.key
        closeSubmenu()
        requestFocus(target.key)
    }

    internal fun scroll(entries: List<TuiPopupMenuEntry>, delta: Int) {
        if (entries.isEmpty() || delta == 0) return
        if (delta > 0 && !viewport.canScrollForward) return
        if (delta < 0 && !viewport.canScrollBackward) return
        val currentIndex = entries.indexOfFirst { it.key == viewport.firstVisibleKey }
            .takeIf { it >= 0 }
            ?: 0
        val targetIndex = (currentIndex + delta).coerceIn(0, entries.lastIndex)
        if (targetIndex == currentIndex) return
        requestedFirstVisibleKey = entries[targetIndex].key
        closeSubmenu()
        val targetItem = if (delta > 0) {
            entries.drop(targetIndex).filterIsInstance<TuiPopupMenuEntry.Item>().firstOrNull { it.enabled }
        } else {
            entries.take(targetIndex + 1).filterIsInstance<TuiPopupMenuEntry.Item>().lastOrNull { it.enabled }
        }
        if (targetItem != null) {
            focusedKey = targetItem.key
            requestFocus(targetItem.key)
        }
    }

    internal fun requestFocus(key: Any) {
        val request = TuiPopupMenuFocusRequest(++focusRequestId, key)
        pendingFocusRequest = request
        if (focusRequesters[key]?.requestFocus() == true) {
            focusSettled(request)
        }
    }

    internal fun focusSettled(request: TuiPopupMenuFocusRequest) {
        if (pendingFocusRequest == request) pendingFocusRequest = null
    }

    internal fun submenuAnchor(key: Any): TuiPopupAnchor =
        submenuAnchors.getOrPut(key) { TuiPopupAnchor() }

    internal fun focusRequester(key: Any): FocusRequester =
        focusRequesters.getOrPut(key) { FocusRequester() }
}

@Composable
public actual fun rememberTuiPopupMenuState(initialFocusedKey: Any?): TuiPopupMenuState =
    remember { TuiPopupMenuState(initialFocusedKey) }

@Suppress("FunctionName")
public actual fun TuiPopupMenuScope.TuiPopupMenuItem(
    key: Any,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    selected: Boolean,
    leadingContent: (@Composable () -> Unit)?,
    trailingContent: (@Composable () -> Unit)?,
    dismissOnClick: Boolean,
    content: @Composable () -> Unit,
) {
    entries += TuiPopupMenuEntry.Item(
        key = key,
        modifier = modifier,
        enabled = enabled,
        selected = selected,
        leadingContent = leadingContent,
        trailingContent = trailingContent,
        content = content,
        onClick = onClick,
        submenu = null,
        dismissOnClick = dismissOnClick,
    )
}

@Suppress("FunctionName")
public actual fun TuiPopupMenuScope.TuiPopupSubmenuItem(
    key: Any,
    submenuContent: TuiPopupMenuScope.() -> Unit,
    initialSubmenuFocusedKey: Any?,
    modifier: Modifier,
    enabled: Boolean,
    selected: Boolean,
    leadingContent: (@Composable () -> Unit)?,
    trailingContent: (@Composable () -> Unit)?,
    backgroundColor: Color,
    submenuModifier: Modifier,
    content: @Composable () -> Unit,
) {
    entries += TuiPopupMenuEntry.Item(
        key = key,
        modifier = modifier,
        enabled = enabled,
        selected = selected,
        leadingContent = leadingContent,
        trailingContent = trailingContent ?: { Text(">") },
        content = content,
        onClick = {},
        submenu = TuiPopupSubmenu(
            initialFocusedKey = initialSubmenuFocusedKey,
            positionProvider = EndTopPopupPositionProvider,
            backgroundColor = backgroundColor,
            modifier = submenuModifier,
            content = submenuContent,
        ),
    )
}

@Composable
public actual fun BoxScope.TuiPopupMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    anchor: TuiPopupAnchor,
    state: TuiPopupMenuState,
    positionProvider: TuiPopupPositionProvider,
    backgroundColor: Color,
    modifier: Modifier,
    content: TuiPopupMenuScope.() -> Unit,
) {
    if (!expanded) return
    val entries = TuiPopupMenuScopeImpl().apply(content).entries.toList()
    requireUniqueKeys(entries)
    if (entries.isEmpty()) return
    TrackInteractiveOverlay()

    TuiPopupMenuLevel(
        anchor = anchor,
        state = state,
        entries = entries,
        positionProvider = positionProvider,
        backgroundColor = backgroundColor,
        modifier = modifier,
        dismissGroup = onDismissRequest,
        navigateBack = null,
    )
}

/** @param navigateBack `null` identifies the root menu level, which dismisses the whole group. */
@Composable
private fun BoxScope.TuiPopupMenuLevel(
    anchor: TuiPopupAnchor,
    state: TuiPopupMenuState,
    entries: List<TuiPopupMenuEntry>,
    positionProvider: TuiPopupPositionProvider,
    backgroundColor: Color,
    modifier: Modifier,
    dismissGroup: () -> Unit,
    navigateBack: (() -> Unit)?,
) {
    val resolvedBackgroundColor = backgroundColor.takeOrElse {
        TuiTheme.colorScheme.surfaceContainer
    }
    DisposableEffect(state) {
        onDispose {
            state.closeSubmenu()
            state.clearPendingFocus()
        }
    }
    val focusedKey = state.resolveFocusedKey(entries)
    val openItem = entries
        .filterIsInstance<TuiPopupMenuEntry.Item>()
        .firstOrNull { item ->
            item.enabled && item.key == state.openSubmenuKey && item.submenu != null
        }
    val submenu = openItem?.submenu
    val childEntries = if (submenu != null) {
        TuiPopupMenuScopeImpl().apply(submenu.content).entries.toList().also(::requireUniqueKeys)
    } else {
        emptyList()
    }
    state.reconcile(
        entries = entries,
        resolvedFocusedKey = focusedKey,
        openSubmenuHasChildren = childEntries.isNotEmpty(),
    )
    val latestDismissGroup = rememberUpdatedState(dismissGroup)
    val latestNavigateBack = rememberUpdatedState(navigateBack)

    TuiPopup(
        anchor = anchor,
        onDismissRequest = if (navigateBack == null) {
            { latestDismissGroup.value() }
        } else {
            null
        },
        positionProvider = positionProvider,
    ) {
        TuiPopupMenuSurface(
            entries = entries,
            focusedKey = focusedKey,
            state = state,
            backgroundColor = resolvedBackgroundColor,
            modifier = modifier,
            dismiss = {
                latestNavigateBack.value?.invoke() ?: latestDismissGroup.value()
            },
            dismissGroup = { latestDismissGroup.value() },
            navigateBack = latestNavigateBack.value,
        )
    }

    if (openItem != null && submenu != null && childEntries.isNotEmpty()) {
        val parentKey = openItem.key
        key(parentKey, state.openSubmenuGeneration) {
            val childState = remember { TuiPopupMenuState(submenu.initialFocusedKey) }
            TuiPopupMenuLevel(
                anchor = state.submenuAnchor(parentKey),
                state = childState,
                entries = childEntries,
                positionProvider = submenu.positionProvider,
                backgroundColor = submenu.backgroundColor,
                modifier = submenu.modifier,
                dismissGroup = { latestDismissGroup.value() },
                navigateBack = {
                    state.closeSubmenu()
                    state.focusedKey = parentKey
                    state.requestFocus(parentKey)
                },
            )
        }
    }
}

/**
 * @param focusedKey `null` means this level has no enabled item.
 * @param navigateBack `null` identifies the root menu level.
 */
@Composable
private fun TuiPopupMenuSurface(
    entries: List<TuiPopupMenuEntry>,
    focusedKey: Any?,
    state: TuiPopupMenuState,
    backgroundColor: Color,
    modifier: Modifier,
    dismiss: () -> Unit,
    dismissGroup: () -> Unit,
    navigateBack: (() -> Unit)?,
) {
    val latestDismiss = rememberUpdatedState(dismiss)
    val dismissOnEscapeModifier = Modifier.onPreviewKeyEvent { event ->
        if (event != Escape) return@onPreviewKeyEvent false
        latestDismiss.value()
        true
    }
    val wheelModifier = Modifier.onPointerEvent { event ->
        if (event.type != MouseEvent.Type.Press) return@onPointerEvent false
        when (event.button) {
            MouseEvent.Button.WheelUp -> state.scroll(entries, delta = -1)
            MouseEvent.Button.WheelDown -> state.scroll(entries, delta = 1)
            MouseEvent.Button.Left -> return@onPointerEvent true
            else -> return@onPointerEvent false
        }
        true
    }

    Box(
        modifier = dismissOnEscapeModifier
            .then(modifier)
            .focusTrap()
            .then(wheelModifier),
    ) {
        if (backgroundColor.isSpecifiedColor) {
            Filler(
                char = ' ',
                modifier = Modifier.matchParentSize(),
                background = backgroundColor,
                textStyle = TextStyle.Empty,
            )
        }
        TuiPopupMenuLayout(
            entries = entries,
            focusedKey = focusedKey,
            state = state,
            dismissGroup = dismissGroup,
            navigateBack = navigateBack,
        )
    }
}

/**
 * @param focusedKey `null` means this level has no enabled item.
 * @param navigateBack `null` identifies the root menu level.
 */
@Composable
private fun TuiPopupMenuLayout(
    entries: List<TuiPopupMenuEntry>,
    focusedKey: Any?,
    state: TuiPopupMenuState,
    dismissGroup: () -> Unit,
    navigateBack: (() -> Unit)?,
) {
    val measurePolicy = remember(entries.map(TuiPopupMenuEntry::key), focusedKey, state) {
        MeasurePolicy { measurables, constraints ->
            check(constraints.hasBoundedWidth && constraints.hasBoundedHeight) {
                "TuiPopupMenu must be measured with bounded constraints."
            }
            if (constraints.maxWidth == 0 || constraints.maxHeight == 0) {
                state.viewport = TuiPopupMenuViewport.Empty
                return@MeasurePolicy layout(0, 0) {}
            }

            val width = measurables
                .maxOfOrNull { measurable -> measurable.maxIntrinsicWidth(constraints.maxHeight) }
                ?.coerceIn(1, constraints.maxWidth)
                ?: 0
            val itemConstraints = Constraints(
                minWidth = width,
                maxWidth = width,
                minHeight = 0,
                maxHeight = constraints.maxHeight,
            )
            val placeables = measurables.map { measurable -> measurable.measure(itemConstraints) }
            val topIndicator = placeables[0]
            val bottomIndicator = placeables[1]
            val itemPlaceables = placeables.drop(2)
            val itemHeights = itemPlaceables.map { it.height }
            val indicatorHeight = maxOf(topIndicator.height, bottomIndicator.height)
            val requestedFirstIndex = entries.indexOfFirst {
                it.key == state.requestedFirstVisibleKey
            }.takeIf { it >= 0 }
            val previousFirstIndex = entries.indexOfFirst {
                it.key == state.viewport.firstVisibleKey
            }.takeIf { it >= 0 }
            val focusedIndex = entries.indexOfFirst { it.key == focusedKey }
            val honorRequestedViewport = requestedFirstIndex != null
            var firstIndex = requestedFirstIndex ?: previousFirstIndex ?: 0
            var viewport = calculatePopupMenuViewport(
                firstIndex = firstIndex,
                itemHeights = itemHeights,
                maximumHeight = constraints.maxHeight,
                indicatorHeight = indicatorHeight,
            )
            firstIndex = viewport.firstIndex
            if (!honorRequestedViewport && focusedIndex >= 0) {
                if (focusedIndex < viewport.firstIndex) {
                    firstIndex = focusedIndex
                    viewport = calculatePopupMenuViewport(
                        firstIndex = firstIndex,
                        itemHeights = itemHeights,
                        maximumHeight = constraints.maxHeight,
                        indicatorHeight = indicatorHeight,
                    )
                } else {
                    while (focusedIndex > viewport.lastIndex && firstIndex < focusedIndex) {
                        firstIndex++
                        viewport = calculatePopupMenuViewport(
                            firstIndex = firstIndex,
                            itemHeights = itemHeights,
                            maximumHeight = constraints.maxHeight,
                            indicatorHeight = indicatorHeight,
                        )
                    }
                }
            }

            state.requestedFirstVisibleKey = null
            state.viewport = viewport.toState(entries)
            layout(width, viewport.height) {
                var y = 0
                if (viewport.showTopIndicator) {
                    topIndicator.place(0, y)
                    y += topIndicator.height
                }
                if (!viewport.isEmpty) {
                    for (index in viewport.firstIndex..viewport.lastIndex) {
                        itemPlaceables[index].place(0, y)
                        y += itemPlaceables[index].height
                    }
                }
                if (viewport.showBottomIndicator) {
                    bottomIndicator.place(0, y)
                }
            }
        }
    }

    Layout(
        content = {
            TuiPopupMenuOverflowIndicator("^")
            TuiPopupMenuOverflowIndicator("v")
            entries.forEachIndexed { index, entry ->
                key(entry.key) {
                    when (entry) {
                        is TuiPopupMenuEntry.Item -> TuiPopupMenuItemContent(
                            entry = entry,
                            entries = entries,
                            visible = index in state.viewport.visibleIndices,
                            focused = entry.key == focusedKey,
                            state = state,
                            dismissGroup = dismissGroup,
                            navigateBack = navigateBack,
                        )
                    }
                }
            }
        },
        debugInfo = { "TuiPopupMenuLayout(entries=${entries.size})" },
        measurePolicy = measurePolicy,
    )
}

/** @param navigateBack `null` identifies an item in the root menu level. */
@Composable
private fun TuiPopupMenuItemContent(
    entry: TuiPopupMenuEntry.Item,
    entries: List<TuiPopupMenuEntry>,
    visible: Boolean,
    focused: Boolean,
    state: TuiPopupMenuState,
    dismissGroup: () -> Unit,
    navigateBack: (() -> Unit)?,
) {
    val focusRequester = state.focusRequester(entry.key)
    val enabled = visible && entry.enabled
    val focusRequest = state.pendingFocusRequest
    if (enabled && focusRequest?.key == entry.key) {
        LaunchedEffect(focusRequest.id, entry.key) {
            withFrameNanos { }
            focusRequester.requestFocus()
            state.focusSettled(focusRequest)
        }
    }
    val submenuAnchor = entry.submenu?.let { state.submenuAnchor(entry.key) }
    val anchorModifier = if (submenuAnchor == null) {
        Modifier
    } else {
        Modifier.tuiPopupAnchor(submenuAnchor)
    }

    TuiPressable(
        onClick = {
            if (entry.submenu == null) {
                if (entry.dismissOnClick) dismissGroup()
                entry.onClick()
            } else {
                state.openSubmenu(entry.key)
            }
        },
        enabled = enabled,
        focusRequester = focusRequester,
        autoFocus = visible && focused,
        modifier = entry.modifier
            .then(anchorModifier)
            .onFocusChanged { focusState ->
                val pending = state.pendingFocusRequest
                if (
                    focusState == FocusState.Active &&
                    (pending == null || pending.key == entry.key)
                ) {
                    state.focusedKey = entry.key
                    if (pending != null) state.focusSettled(pending)
                }
            },
        onKeyEvent = { event ->
            when {
                (event == Enter || event == Space) && entry.key != state.focusedKey -> true

                event == Tab -> {
                    state.moveFocus(entries, TuiPopupMenuFocusDirection.Next)
                    true
                }

                event == ShiftTab -> {
                    state.moveFocus(entries, TuiPopupMenuFocusDirection.Previous)
                    true
                }

                event.hasNoModifiers() && event.key == "ArrowUp" -> {
                    state.moveFocus(entries, TuiPopupMenuFocusDirection.Previous)
                    true
                }

                event.hasNoModifiers() && event.key == "ArrowDown" -> {
                    state.moveFocus(entries, TuiPopupMenuFocusDirection.Next)
                    true
                }

                event.hasNoModifiers() && event.key == "Home" -> {
                    state.moveFocus(entries, TuiPopupMenuFocusDirection.First)
                    true
                }

                event.hasNoModifiers() && event.key == "End" -> {
                    state.moveFocus(entries, TuiPopupMenuFocusDirection.Last)
                    true
                }

                event.hasNoModifiers() && event.key == "ArrowRight" && entry.submenu != null -> {
                    state.openSubmenu(entry.key)
                    true
                }

                event.hasNoModifiers() && event.key == "ArrowLeft" && navigateBack != null -> {
                    navigateBack()
                    true
                }

                else -> false
            }
        },
    ) { isFocused, hovered, pressed ->
        val itemFocused = entry.enabled && (isFocused || focused)
        val baseTextStyle = tuiInteractionTextStyle(
            enabled = entry.enabled,
            hovered = hovered,
            pressed = pressed,
            selected = entry.selected,
            idleTextStyle = TuiTheme.typography.label,
            focused = itemFocused,
        )
        val textStyle = if (itemFocused) baseTextStyle + TextStyle.Bold else baseTextStyle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(TuiPopupMenuItemStyleModifier(textStyle)),
        ) {
            Text("[")
            entry.leadingContent?.let { leading ->
                leading()
                Text(" ")
            }
            Box(modifier = Modifier.weight(1f).clipToBounds()) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    entry.content()
                    Filler(
                        char = ' ',
                        modifier = Modifier
                            .height(1)
                            .weight(1f),
                        textStyle = TextStyle.Empty,
                    )
                }
            }
            if (entry.trailingContent != null) {
                Text(" ")
                entry.trailingContent.invoke()
            }
            Text("]")
        }
    }
}

@Composable
private fun TuiPopupMenuOverflowIndicator(value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text("[")
        Spacer(Modifier.weight(1f))
        Text(value, textStyle = TuiTheme.typography.supporting)
        Spacer(Modifier.weight(1f))
        Text("]")
    }
}

private fun calculatePopupMenuViewport(
    firstIndex: Int,
    itemHeights: List<Int>,
    maximumHeight: Int,
    indicatorHeight: Int,
): TuiPopupMenuMeasuredViewport {
    if (itemHeights.isEmpty() || maximumHeight <= 0) return TuiPopupMenuMeasuredViewport.Empty
    val totalHeight = itemHeights.sum()
    if (totalHeight <= maximumHeight) {
        return TuiPopupMenuMeasuredViewport(
            firstIndex = 0,
            lastIndex = itemHeights.lastIndex,
            showTopIndicator = false,
            showBottomIndicator = false,
            height = totalHeight,
        )
    }
    var resolvedFirst = firstIndex.coerceIn(0, itemHeights.lastIndex)
    var showTop = resolvedFirst > 0 && indicatorHeight < maximumHeight
    var usedHeight = if (showTop) indicatorHeight else 0
    var lastIndex = resolvedFirst - 1
    while (lastIndex < itemHeights.lastIndex) {
        val nextIndex = lastIndex + 1
        val nextHeight = itemHeights[nextIndex]
        if (lastIndex >= resolvedFirst && usedHeight + nextHeight > maximumHeight) break
        if (lastIndex < resolvedFirst && usedHeight + nextHeight > maximumHeight) {
            showTop = false
            usedHeight = 0
        }
        if (usedHeight + nextHeight > maximumHeight) break
        usedHeight += nextHeight
        lastIndex = nextIndex
    }
    if (lastIndex < resolvedFirst) {
        return TuiPopupMenuMeasuredViewport.Empty
    }
    if (
        lastIndex == itemHeights.lastIndex &&
        resolvedFirst > 0 &&
        (showTop || indicatorHeight >= maximumHeight)
    ) {
        while (resolvedFirst > 1 && usedHeight + itemHeights[resolvedFirst - 1] <= maximumHeight) {
            resolvedFirst--
            usedHeight += itemHeights[resolvedFirst]
        }
    }

    var showBottom = lastIndex < itemHeights.lastIndex && indicatorHeight < maximumHeight
    while (
        showBottom &&
        usedHeight + indicatorHeight > maximumHeight &&
        lastIndex > resolvedFirst
    ) {
        usedHeight -= itemHeights[lastIndex]
        lastIndex--
    }
    if (showBottom && usedHeight + indicatorHeight > maximumHeight) showBottom = false
    val height = usedHeight + if (showBottom) indicatorHeight else 0
    return TuiPopupMenuMeasuredViewport(
        firstIndex = resolvedFirst,
        lastIndex = lastIndex,
        showTopIndicator = showTop,
        showBottomIndicator = showBottom,
        height = height,
    )
}

private fun TuiPopupMenuMeasuredViewport.toState(
    entries: List<TuiPopupMenuEntry>,
): TuiPopupMenuViewport = if (isEmpty) {
    TuiPopupMenuViewport.Empty
} else {
    TuiPopupMenuViewport(
        firstVisibleKey = entries[firstIndex].key,
        lastVisibleKey = entries[lastIndex].key,
        visibleIndices = firstIndex..lastIndex,
        canScrollBackward = firstIndex > 0,
        canScrollForward = lastIndex < entries.lastIndex,
    )
}

private fun requireUniqueKeys(entries: List<TuiPopupMenuEntry>) {
    val duplicate = entries.groupingBy(TuiPopupMenuEntry::key).eachCount()
        .entries
        .firstOrNull { it.value > 1 }
    require(duplicate == null) { "Popup menu contains duplicate key ${duplicate?.key}." }
}

private val TuiPopupMenuScope.entries: MutableList<TuiPopupMenuEntry>
    get() = (this as TuiPopupMenuScopeImpl).entries

private class TuiPopupMenuScopeImpl : TuiPopupMenuScope {
    val entries: MutableList<TuiPopupMenuEntry> = mutableListOf()
}

internal sealed interface TuiPopupMenuEntry {
    val key: Any
    val modifier: Modifier

    /**
     * @property leadingContent `null` means the item has no leading content.
     * @property trailingContent `null` means the item has no trailing content.
     * @property submenu `null` identifies an actionable leaf item.
     */
    class Item(
        override val key: Any,
        override val modifier: Modifier,
        val enabled: Boolean,
        val selected: Boolean,
        val leadingContent: (@Composable () -> Unit)?,
        val trailingContent: (@Composable () -> Unit)?,
        val content: @Composable () -> Unit,
        val onClick: () -> Unit,
        val submenu: TuiPopupSubmenu?,
        val dismissOnClick: Boolean = true,
    ) : TuiPopupMenuEntry
}

/** @property initialFocusedKey `null` lets the child derive focus from its declared items. */
internal class TuiPopupSubmenu(
    val initialFocusedKey: Any?,
    val positionProvider: TuiPopupPositionProvider,
    val backgroundColor: Color,
    val modifier: Modifier,
    val content: TuiPopupMenuScope.() -> Unit,
)

internal data class TuiPopupMenuFocusRequest(
    val id: Long,
    val key: Any,
)

/**
 * @property firstVisibleKey `null` means the viewport has not been measured or is empty.
 * @property lastVisibleKey `null` means the viewport has not been measured or is empty.
 */
internal data class TuiPopupMenuViewport(
    val firstVisibleKey: Any?,
    val lastVisibleKey: Any?,
    val visibleIndices: IntRange,
    val canScrollBackward: Boolean,
    val canScrollForward: Boolean,
) {
    companion object {
        val Uninitialized = TuiPopupMenuViewport(
            firstVisibleKey = null,
            lastVisibleKey = null,
            visibleIndices = 0..Int.MAX_VALUE,
            canScrollBackward = false,
            canScrollForward = false,
        )
        val Empty = TuiPopupMenuViewport(
            firstVisibleKey = null,
            lastVisibleKey = null,
            visibleIndices = IntRange.EMPTY,
            canScrollBackward = false,
            canScrollForward = false,
        )
    }
}

private data class TuiPopupMenuMeasuredViewport(
    val firstIndex: Int,
    val lastIndex: Int,
    val showTopIndicator: Boolean,
    val showBottomIndicator: Boolean,
    val height: Int,
) {
    val isEmpty: Boolean get() = firstIndex > lastIndex

    companion object {
        val Empty = TuiPopupMenuMeasuredViewport(
            firstIndex = 0,
            lastIndex = -1,
            showTopIndicator = false,
            showBottomIndicator = false,
            height = 0,
        )
    }
}

internal enum class TuiPopupMenuFocusDirection {
    Previous,
    Next,
    First,
    Last,
}

private class TuiPopupMenuItemStyleModifier(
    private val textStyle: TextStyle,
) : DrawModifier {
    override fun ContentDrawScope.draw() {
        drawContent()
        if (textStyle != TextStyle.Unspecified) drawRect(textStyle = textStyle)
    }

    override fun toString(): String = "TuiPopupMenuItemStyle($textStyle)"
}

private fun KeyEvent.hasNoModifiers(): Boolean = !alt && !ctrl && !shift

private val Tab: KeyEvent = KeyEvent("Tab")
private val ShiftTab: KeyEvent = KeyEvent("Tab", shift = true)
private val Enter: KeyEvent = KeyEvent("Enter")
private val Space: KeyEvent = KeyEvent(" ")
private val Escape: KeyEvent = KeyEvent("Escape")
