@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputItem
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.TerminalOutputState
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.cli.app.SidebarShellOutputPlacement
import io.github.stream29.kodex.cli.app.terminalOutputDiagnostic
import io.github.stream29.kodex.cli.app.terminalOutputItemLabel
import io.github.stream29.kodex.cli.app.terminalOutputStatus
import kotlinx.coroutines.flow.StateFlow

internal class ComposeTerminalOutputPlacement(
    val bounds: Rect, val point: Offset?, val preferAfter: Boolean, val fallback: FocusRequester?,
) : SidebarShellOutputPlacement

@Composable
internal fun ComposeTerminalOutput(
    placement: ComposeTerminalOutputPlacement, title: String, command: String,
    output: StateFlow<TerminalOutputState>, dismissLabel: String = "Back", onBack: () -> Unit,
) {
    val position = remember(placement) { PointerPopupPosition(placement.bounds, placement.preferAfter, placement.point) }
    EditorPopup(
        popupPositionProvider = position,
        onDismissRequest = onBack,
        properties = PopupProperties(focusable = true, dismissOnBackPress = false),
    ) {
        val state by output.collectAsState()
        val list = rememberLazyListState()
        val back = remember { FocusRequester() }
        val separator = rememberComposeAgentHistorySeparatorRenderer()
        var follows by remember { mutableStateOf(true) }
        var viewport by remember { mutableStateOf(1) }
        val gestures = remember(list) {
            object : NestedScrollConnection {
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (source == NestedScrollSource.UserInput && consumed.y != 0f) {
                        // Positive consumed Y moved away from the newest edge in this reversed list;
                        // negative consumed Y moved back toward the newest edge.
                        if (consumed.y > 0f) follows = false
                        else if (!list.canScrollBackward) follows = true
                    }
                    return Offset.Zero
                }
            }
        }
        LaunchedEffect(state, follows) {
            if (follows && state.items.isNotEmpty()) list.requestScrollToItem(0)
        }
        NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None), onBackCompleted = onBack)
        BoxWithConstraints {
            val mono = browserMonospaceFontFamily()
            val width = (maxWidth - 12.dp).coerceIn(1.dp, 560.dp)
            val height = (maxHeight - 12.dp).coerceIn(1.dp, 420.dp)
            Surface(
                modifier = Modifier.width(width).height(height).semantics { paneTitle = title },
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                shadowElevation = 6.dp,
            ) {
                Column(
                    Modifier.fillMaxSize().padding(10.dp).onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Escape -> { onBack(); true }
                            Key.PageUp, Key.PageDown -> {
                                val older = event.key == Key.PageUp
                                val consumed = list.dispatchRawDelta((if (older) viewport else -viewport).toFloat())
                                if (older && consumed != 0f) follows = false
                                else if (!older && !list.canScrollBackward) follows = true
                                true
                            }
                            else -> false
                        }
                    },
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    KodexSelectionContainer {
                        Text(command, maxLines = 2, overflow = TextOverflow.Ellipsis, fontFamily = mono,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        terminalOutputStatus(state.phase, state.items.isNotEmpty()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ComposeTerminalReadDiagnostic(state)
                    KodexSelectionContainer(Modifier.weight(1f).fillMaxWidth()) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize().onSizeChanged { viewport = it.height.coerceAtLeast(1) }.nestedScroll(gestures),
                            state = list,
                            reverseLayout = true,
                        ) {
                            items(state.items.size, key = { state.items[state.items.lastIndex - it].id }) { index ->
                                val item = state.items[state.items.lastIndex - index]
                                ComposeTerminalOutputRow(item, mono)
                            }
                        }
                    }
                    if (!follows) separator.Separator(null, true) {
                        list.requestScrollToItem(0)
                        // The scroll affordance is going away; keep a keyboard target in this panel.
                        try { back.requestFocus() } catch (_: IllegalStateException) { }
                        follows = true
                    }
                    CompactTextButton(onBack, Modifier.focusRequester(back).sceneFocusAnchor()) { Text(dismissLabel) }
                }
            }
        }
        LaunchedEffect(back) {
            repeat(3) {
                withFrameNanos { }
                if (try { back.requestFocus() } catch (_: IllegalStateException) { false }) return@LaunchedEffect
            }
        }
    }
}

@Composable
internal fun ComposeTerminalReadDiagnostic(state: TerminalOutputState) {
    val detail = remember(state.failure) { terminalOutputDiagnostic(state) } ?: return
    KodexSelectionContainer(Modifier.fillMaxWidth().heightIn(max = 84.dp)) {
        Text(detail, Modifier.verticalScroll(rememberScrollState()),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
}

@Composable
internal fun ComposeTerminalOutputRow(item: TerminalOutputItem, mono: FontFamily) {
    val colors = MaterialTheme.colorScheme
    when (item) {
        is TerminalOutputItem.Text -> Text(
            terminalOutputItemLabel(item).ifEmpty { " " },
            fontFamily = mono,
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurface,
        )
        is TerminalOutputItem.BackendOmission -> Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp)
                .testTag("terminal-output-omission"),
            shape = RoundedCornerShape(4.dp),
            color = colors.surfaceContainerHigh,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.65f)),
        ) {
            Text(
                terminalOutputItemLabel(item),
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                fontFamily = mono,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
        is TerminalOutputItem.WindowEviction -> Text(
            terminalOutputItemLabel(item),
            modifier = Modifier.padding(vertical = 2.dp).testTag("terminal-output-eviction"),
            fontFamily = mono,
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
        )
    }
}
