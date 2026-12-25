@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.ui.compose.EditorDialog as ComposeDialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.stream29.kodex.app.web.renderer.ui.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.*
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
internal fun rememberComposeDirectoryPickerRenderer(): DirectoryPickerRenderer = remember { ComposeDirectoryPicker() }

private class PickerTarget {
    val requester = FocusRequester()
    var focused by mutableStateOf(false)
    var coordinates by mutableStateOf<LayoutCoordinates?>(null)
    val observer = Modifier
        .onFocusChanged { focused = it.hasFocus }
        .onGloballyPositioned { coordinates = it }
    val modifier = Modifier.focusRequester(requester).then(observer)

    fun focus(): Boolean = coordinates?.isAttached == true && (focused || requester.requestFocus())
}

// Keep the expected edit until the collected projection catches up, including a
// burst of edits which ends at the original value and emits no new projection.
private class PickerPosition(filter: String, enabled: Boolean) {
    var expected by mutableStateOf(filter)
    var pending by mutableStateOf(if (enabled) Any() else null)

    fun edit(value: String) {
        expected = value
        pending = Any()
    }

    fun cancel() {
        pending = null
    }
}

private val SceneFocusScope.admitsPicker
    get() = isTop && enabled && host.browser?.allowsRecovery != false

@Composable
private fun PositionPicker(
    scene: SceneFocusScope, position: PickerPosition, list: LazyListState,
    filter: String, index: Int, row: DirectoryPickerRow?,
    header: PickerTarget, select: PickerTarget, match: PickerTarget,
) {
    val intent = position.pending
    val top = scene.isTop && scene.enabled
    val current = scene.admitsPicker
    val latestTarget by rememberUpdatedState(match)
    LaunchedEffect(position, intent, current, top, filter, index, match) {
        if (intent == null) return@LaunchedEffect
        if (!scene.isTop || !scene.enabled) {
            position.cancel()
            return@LaunchedEffect
        }
        if (!current || position.expected != filter) return@LaunchedEffect
        val permit = scene.host.revocationGeneration
        fun valid() = scene.admitsPicker && scene.host.revocationGeneration == permit &&
            position.pending === intent && latestTarget === match && position.expected == filter

        var requestedFor: Pair<Int, Int>? = null
        snapshotFlow {
            val info = list.layoutInfo
            val visible = row != null && info.visibleItemsInfo.any {
                it.index == index && it.key == row.key && it.size > 0 &&
                    it.offset < info.viewportEndOffset && it.offset + it.size > info.viewportStartOffset
            }
            Triple(info, visible, (if (filter.isEmpty()) select else if (visible) match else header).coordinates)
        }.first { (info, visible, _) ->
            if (!valid()) return@first true
            if (info.viewportEndOffset <= info.viewportStartOffset) return@first false
            val geometry = info.totalItemsCount to (info.viewportEndOffset - info.viewportStartOffset)
            if (!visible && requestedFor != geometry && (row != null || list.canScrollBackward)) {
                list.requestScrollToItem(index.coerceAtLeast(0))
                requestedFor = geometry
            }
            if (filter.isNotEmpty() && !visible) header.focus()
            when {
                filter.isEmpty() -> select.focus() && !list.canScrollBackward
                row == null -> header.focused && !list.canScrollBackward
                else -> visible && match.focus()
            }
        }
        // While loading, keep ownership but park on the header. Only this
        // still-live intent may move on when a Ready target appears.
        if (valid() && (filter.isEmpty() || row != null)) position.cancel()
    }
}

private val Key.pickerActivation get() = this == Key.Enter || this == Key.NumPadEnter || this == Key.Spacebar

private class ComposeDirectoryPicker : DirectoryPickerRenderer {
    @Composable
    override fun Dialog(
        presentation: DirectoryPickerPresentation, onDismiss: () -> Unit, onEscape: () -> Unit, onConfirm: () -> Unit,
        onNavigateUp: () -> Unit, onFilter: (String) -> Unit, onFilterLetter: (String) -> Unit, onBackspace: () -> Boolean,
    ) {
        ComposeDialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(dismissOnBackPress = false, usePlatformDefaultWidth = false),
        ) {
            val list = rememberLazyListState()
            val scene = checkNotNull(LocalSceneFocusScope.current)
            val manager = LocalFocusManager.current
            val scope = rememberCoroutineScope()
            val unavailable = presentation.currentEnvironmentUnavailable
            val enabled = presentation.selectionEnabled && !unavailable
            val request = presentation.requestKey
            val filter = presentation.filter
            val filtering = filter.isNotEmpty()
            val index = presentation.rows.indexOfFirst { it.focusForFilter }
            val target = presentation.rows.getOrNull(index)
            val noMatch = target?.role == DirectoryPickerRowRole.Text
            val parent = presentation.rows.firstOrNull { it.role == DirectoryPickerRowRole.Parent }?.onActivate
            val position = remember(request, enabled) { PickerPosition(filter, enabled) }
            val header = remember { PickerTarget() }
            val select = remember(request, filter) { PickerTarget() }
            val match = remember(request, filter, target?.key) { PickerTarget() }
            val held = remember { mutableSetOf<Key>() }
            var explicitSelect by remember(select) { mutableStateOf(false) }
            val latestPosition by rememberUpdatedState(position)
            LaunchedEffect(select, select.focused) {
                if (!select.focused) explicitSelect = false
            }
            DisposableEffect(scene, scene.admitsPicker) {
                onDispose { held.clear() }
            }
            DisposableEffect(position) {
                onDispose { position.cancel() }
            }
            PositionPicker(scene, position, list, filter, index, target, header, select, match)

            fun consume(event: KeyEvent): Boolean {
                held.add(event.key)
                return true
            }

            Surface(
                shape = RoundedCornerShape(6.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp))
                    .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { position.cancel() }
                    .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { position.cancel() }
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyUp) return@onPreviewKeyEvent held.remove(event.key)
                        if (event.type != KeyEventType.KeyDown || !scene.admitsPicker) return@onPreviewKeyEvent false
                        if (event.key in held) return@onPreviewKeyEvent true
                        if (event.isCtrlPressed || event.isMetaPressed) {
                            return@onPreviewKeyEvent false
                        }
                        when {
                            event.isAltPressed && event.key == Key.DirectionUp && enabled && parent != null -> {
                                parent()
                                true
                            }
                            event.isAltPressed -> false
                            event.key == Key.Tab || !event.isShiftPressed && event.key in listOf(
                                Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight,
                            ) -> {
                                val direction = when (event.key) {
                                    Key.DirectionUp -> FocusDirection.Up
                                    Key.DirectionDown -> FocusDirection.Down
                                    Key.DirectionLeft -> FocusDirection.Left
                                    Key.DirectionRight -> FocusDirection.Right
                                    else -> if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next
                                }
                                if (manager.moveFocus(direction)) {
                                    position.cancel()
                                    explicitSelect = select.focused
                                    true
                                } else false
                            }
                            !enabled -> false
                            event.key.pickerActivation -> when {
                                position.pending != null || position.expected != filter ||
                                    header.focused || noMatch && match.focused ||
                                    filtering && select.focused && !explicitSelect -> consume(event)
                                else -> false
                            }
                            event.key == Key.Backspace -> onBackspace().also {
                                if (it) position.edit(position.expected.dropLast(1))
                            }
                            else -> {
                                val character = event.filterCharacterOrNull()
                                if (character != null) {
                                    position.edit(position.expected + character)
                                    onFilterLetter(character)
                                    true
                                } else {
                                    false
                                }
                            }
                        }
                    }
                    .onKeyEvent { event ->
                        if (!scene.admitsPicker || !enabled || event.type != KeyEventType.KeyDown ||
                            event.isShiftPressed || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed
                        ) return@onKeyEvent false
                        val height = with(list.layoutInfo) { viewportEndOffset - viewportStartOffset }
                        if (height <= 0) return@onKeyEvent false
                        val distance = when {
                            event.key == Key.PageDown && list.canScrollForward -> height
                            event.key == Key.PageUp && list.canScrollBackward -> -height
                            else -> return@onKeyEvent false
                        }
                        position.cancel()
                        scope.launch {
                            if (scene.admitsPicker && latestPosition === position && position.pending == null)
                                list.scrollBy(distance.toFloat())
                        }
                        true
                    },
            ) {
                Column(
                    Modifier.widthIn(min = 360.dp, max = 400.dp).heightIn(max = 640.dp).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    UiText(presentation.title, UiTextRole.Title)
                    if (presentation.environmentChoices.isNotEmpty() || unavailable) {
                        DirectoryEnvironmentField(presentation)
                    }
                    Text("Directory", style = MaterialTheme.typography.labelMedium)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.weight(1f)
                                .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(4.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp))
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                        ) {
                            KodexSelectionContainer {
                                UiText(presentation.directory, maximumLines = 1)
                            }
                        }
                        key(request, filter) {
                            Box(select.modifier.sceneFocusAnchor(enabled && !filtering)) {
                                UiAction(
                                    presentation.selectLabel,
                                    onClick = onConfirm,
                                    enabled = enabled,
                                    autoFocus = false,
                                    role = UiActionRole.Primary,
                                )
                            }
                        }
                    }

                    val onlineChoices = if (unavailable) presentation.onlineEnvironmentChoices else emptyList()
                    val paneBorderColor = when {
                        noMatch -> MaterialTheme.colorScheme.error
                        presentation.filter.isNotEmpty() -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.outlineVariant
                    }
                    val filterHeaderBg = when {
                        noMatch -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                        presentation.filter.isNotEmpty() -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                        else -> MaterialTheme.colorScheme.surfaceContainer
                    }
                    val matchCount = presentation.rows.count { it.role == DirectoryPickerRowRole.Directory }

                    Column(
                        Modifier.fillMaxWidth()
                            .weight(1f, fill = false)
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(4.dp))
                            .border(1.dp, paneBorderColor, RoundedCornerShape(4.dp)),
                    ) {
                        if (unavailable) {
                            Box(
                                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                            ) {
                                UiText(
                                    if (onlineChoices.isEmpty()) "No online environments" else "Online environments",
                                    UiTextRole.Supporting,
                                )
                            }
                        } else Row(
                            Modifier.fillMaxWidth()
                                .background(filterHeaderBg)
                                .sceneFocusAnchor(enabled && filtering, requester = header.requester)
                                .then(header.observer)
                                .kodexFocusRing(RoundedCornerShape(4.dp), enabled && filtering)
                                .focusable(enabled && filtering)
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                                .semantics {
                                    contentDescription = "Directory filter"
                                    editableText = AnnotatedString(presentation.filter)
                                    setText {
                                        if (!enabled || latestPosition !== position || !scene.admitsPicker) return@setText false
                                        position.edit(it.text)
                                        onFilter(it.text)
                                        true
                                    }
                                },
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SearchVectorIcon(
                                color = when {
                                    noMatch -> MaterialTheme.colorScheme.error
                                    presentation.filter.isNotEmpty() -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            Text(
                                text = "Filter: ${presentation.filter.ifEmpty { "type letters" }}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (presentation.filter.isEmpty()) FontWeight.Normal else FontWeight.SemiBold,
                                color = when {
                                    noMatch -> MaterialTheme.colorScheme.error
                                    presentation.filter.isNotEmpty() -> MaterialTheme.colorScheme.onSurface
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (filtering && target != null) {
                                Text(
                                    text = "$matchCount ${if (matchCount == 1) "match" else "matches"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (noMatch) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                        LazyColumn(
                            state = list,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 260.dp).padding(4.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (unavailable) items(onlineChoices, key = DirectoryPickerEnvironmentOption::id) { option ->
                                OnlineEnvironmentRow(option, presentation.onChooseEnvironment)
                            } else items(presentation.rows, key = DirectoryPickerRow::key) { row ->
                                when (row.role) {
                                    DirectoryPickerRowRole.Parent, DirectoryPickerRowRole.Directory -> key(
                                        request, filter, row.key, if (row.role == DirectoryPickerRowRole.Parent) parent else null,
                                    ) {
                                        DirectoryListRow(
                                            row, if (row.focusForFilter) match.modifier else Modifier,
                                            onPressed = ::consume,
                                        )
                                    }
                                    DirectoryPickerRowRole.Text -> {
                                        if (row.focusForFilter) {
                                            NoMatchDirectoryRow(row.label, match.modifier)
                                        } else {
                                            Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
                                                UiText(row.label, UiTextRole.Supporting)
                                            }
                                        }
                                    }
                                    DirectoryPickerRowRole.Error -> {
                                        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
                                            UiText(row.label, UiTextRole.Error)
                                        }
                                    }
                                    DirectoryPickerRowRole.Action -> key(request, filter, row.key, row.onActivate) {
                                        UiAction(row.label, onClick = { row.onActivate?.invoke() }, enabled = row.onActivate != null)
                                    }
                                }
                            }
                            if (unavailable) items(presentation.rows, key = DirectoryPickerRow::key) { row ->
                                UiText(row.label, UiTextRole.Error)
                            }
                        }
                    }

                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                        UiAction(presentation.cancelLabel, onClick = onDismiss)
                    }
                }
            }
            NavigationBackHandler(
                state = rememberNavigationEventState(NavigationEventInfo.None), onBackCompleted = {
                    if (enabled && position.expected.isNotEmpty()) position.edit("") else position.cancel()
                    onEscape()
                },
            )
        }
    }
}

@Composable
private fun DirectoryEnvironmentField(presentation: DirectoryPickerPresentation) {
    val choices = presentation.environmentChoices
    val chooseEnvironment = presentation.onChooseEnvironment?.takeIf { choices.isNotEmpty() }
    val selected = choices.firstOrNull { it.selected }
    val unavailable = presentation.currentEnvironmentUnavailable
    val label = presentation.environmentLabel ?: selected?.label ?: UnknownEnvironmentLabel
    val detail = presentation.currentEnvironmentStatusLabel ?: selected?.detailLabel
    val colors = MaterialTheme.colorScheme
    var expanded by remember(chooseEnvironment != null) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Environment", style = MaterialTheme.typography.labelMedium)
        Box(Modifier.fillMaxWidth()) {
            val shape = RoundedCornerShape(4.dp)
            val tone = if (unavailable) FocusRingTone.Error else FocusRingTone.Primary
            Row(
                Modifier.fillMaxWidth().defaultMinSize(minHeight = 32.dp)
                    .clip(shape)
                    .background(if (unavailable) colors.errorContainer.copy(alpha = 0.25f) else colors.surfaceContainerLowest)
                    .kodexFocusRing(
                        shape, enabled = chooseEnvironment != null, tone = tone,
                        idleBorder = BorderStroke(1.dp, if (unavailable) colors.error else colors.outlineVariant),
                    )
                    .then(if (chooseEnvironment != null) Modifier.clickable(role = Role.Button) { expanded = true } else Modifier)
                    .semantics { contentDescription = "Target environment: $label" }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                EnvironmentStatusDot(if (unavailable) colors.error else environmentStatusDotColor(selected?.status, colors))
                Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (detail != null) Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (unavailable) colors.error else colors.onSurfaceVariant,
                )
                if (chooseEnvironment != null) Text("▾", color = colors.onSurfaceVariant)
            }
            if (chooseEnvironment != null) {
                val initialFocus = choices.firstOrNull { it.selected && it.enabled } ?: choices.firstOrNull { it.enabled }
                EditorDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    for (option in choices) key(option.id) {
                        CompactChoiceMenuItem(
                            label = option.detailLabel?.let { "${option.label} ($it)" } ?: option.label,
                            selected = option.selected,
                            enabled = expanded && option.enabled,
                            autoFocus = option.id == initialFocus?.id,
                            onClick = {
                                if (expanded) {
                                    expanded = false
                                    chooseEnvironment(option.id)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OnlineEnvironmentRow(option: DirectoryPickerEnvironmentOption, onChoose: ((String) -> Unit)?) {
    val enabled = option.enabled && onChoose != null
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(4.dp)
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 28.dp).clip(shape)
            .kodexFocusRing(shape, enabled)
            .clickable(enabled = enabled, role = Role.Button) { if (enabled) onChoose(option.id) }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EnvironmentStatusDot(environmentStatusDotColor(EnvironmentStatus.Online, colors))
        Text(option.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        option.supportingLabel?.let { Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun DirectoryListRow(
    row: DirectoryPickerRow,
    target: Modifier,
    onPressed: (KeyEvent) -> Boolean,
) {
    val activate = row.onActivate
    var isHovered by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(4.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 28.dp)
            .clip(shape)
            .background(if (activate != null && isHovered) colors.surfaceContainerHighest else Color.Transparent)
            .kodexFocusRing(shape, enabled = activate != null)
            .then(target)
            .onPointerEvent(PointerEventType.Enter) { isHovered = activate != null }
            .onPointerEvent(PointerEventType.Exit) { isHovered = false }
            .onPreviewKeyEvent { event ->
                if (activate != null && event.type == KeyEventType.KeyDown && event.key.pickerActivation) {
                    onPressed(event)
                    activate()
                    true
                } else {
                    false
                }
            }
            .clickable(enabled = row.onActivate != null, role = Role.Button) { activate?.invoke() }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.role == DirectoryPickerRowRole.Parent) {
            ParentDirectoryVectorIcon(color = colors.onSurface)
        } else {
            FolderVectorIcon(color = colors.primary)
        }
        Text(
            text = row.label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun NoMatchDirectoryRow(
    label: String,
    target: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(4.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 28.dp)
            .clip(shape)
            .background(colors.errorContainer.copy(alpha = 0.35f))
            .kodexFocusRing(
                shape = shape,
                tone = FocusRingTone.Error,
                idleBorder = BorderStroke(1.dp, colors.error.copy(alpha = 0.6f)),
            )
            .then(target)
            .focusable()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.error,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SearchVectorIcon(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val stroke = 1.5.dp.toPx()
        val r = size.minDimension * 0.34f
        val center = Offset(size.width * 0.42f, size.height * 0.42f)
        drawCircle(color = color, radius = r, center = center, style = Stroke(width = stroke))
        drawLine(
            color = color,
            start = Offset(center.x + r * 0.72f, center.y + r * 0.72f),
            end = Offset(size.width * 0.88f, size.height * 0.88f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun ParentDirectoryVectorIcon(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val stroke = 1.5.dp.toPx()
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.75f, h * 0.72f)
            lineTo(w * 0.35f, h * 0.72f)
            lineTo(w * 0.35f, h * 0.22f)
        }
        drawPath(path, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        val arrow = Path().apply {
            moveTo(w * 0.16f, h * 0.42f)
            lineTo(w * 0.35f, h * 0.22f)
            lineTo(w * 0.54f, h * 0.42f)
        }
        drawPath(arrow, color = color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
internal fun FolderVectorIcon(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val stroke = 1.4.dp.toPx()
        val w = size.width
        val h = size.height
        val folder = Path().apply {
            moveTo(w * 0.10f, h * 0.26f)
            lineTo(w * 0.40f, h * 0.26f)
            lineTo(w * 0.50f, h * 0.38f)
            lineTo(w * 0.90f, h * 0.38f)
            lineTo(w * 0.90f, h * 0.80f)
            lineTo(w * 0.10f, h * 0.80f)
            close()
        }
        drawPath(folder, color = color.copy(alpha = 0.20f))
        drawPath(folder, color = color, style = Stroke(width = stroke, join = StrokeJoin.Round))
    }
}

private fun KeyEvent.filterCharacterOrNull(): String? {
    val codePoint = utf16CodePoint
    if (codePoint > 0) {
        val ch = Char(codePoint)
        return if (ch.isLetterOrDigit() || ch == '.' || ch == '-') ch.toString() else null
    }
    val base = when (key) {
        Key.A -> 'a'
        Key.B -> 'b'
        Key.C -> 'c'
        Key.D -> 'd'
        Key.E -> 'e'
        Key.F -> 'f'
        Key.G -> 'g'
        Key.H -> 'h'
        Key.I -> 'i'
        Key.J -> 'j'
        Key.K -> 'k'
        Key.L -> 'l'
        Key.M -> 'm'
        Key.N -> 'n'
        Key.O -> 'o'
        Key.P -> 'p'
        Key.Q -> 'q'
        Key.R -> 'r'
        Key.S -> 's'
        Key.T -> 't'
        Key.U -> 'u'
        Key.V -> 'v'
        Key.W -> 'w'
        Key.X -> 'x'
        Key.Y -> 'y'
        Key.Z -> 'z'
        Key.Zero -> '0'
        Key.One -> '1'
        Key.Two -> '2'
        Key.Three -> '3'
        Key.Four -> '4'
        Key.Five -> '5'
        Key.Six -> '6'
        Key.Seven -> '7'
        Key.Eight -> '8'
        Key.Nine -> '9'
        Key.Period -> '.'
        Key.Minus -> '-'
        else -> return null
    }
    return (if (isShiftPressed) base.uppercaseChar() else base).toString()
}
