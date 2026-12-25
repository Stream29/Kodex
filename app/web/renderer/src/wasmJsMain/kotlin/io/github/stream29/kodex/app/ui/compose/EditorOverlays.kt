package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditorOverlay
import io.github.stream29.kodex.app.web.renderer.ui.LocalBrowserFocusHost

@Composable
internal fun isCoveredByModalSceneOverlay(): Boolean =
    LocalSceneFocusScope.current?.isTop == false

@Composable
private fun rememberScene(root: Boolean = false, menu: Boolean = false): SceneFocusScope {
    val browser = LocalBrowserFocusHost.current
    val host = LocalSceneFocusScope.current?.host ?: browser?.scenes ?: remember { SceneFocusHost(null) }
    return remember(host) { SceneFocusScope(host, root, menu) }
}

@Composable
internal fun DirectionalFocusBoundary(content: @Composable () -> Unit) {
    val scope = rememberScene(root = true)
    CompositionLocalProvider(LocalSceneFocusScope provides scope) {
        Box(Modifier.sceneBoundary(scope)) { content() }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.sceneBoundary(
    scope: SceneFocusScope,
    restoreKey: Any = Unit,
    initialFocusManagedByContent: Boolean = false,
    expanded: Boolean = true,
): Modifier = composed {
    val focus = LocalFocusManager.current
    val group = remember(scope) { FocusRequester() }
    scope.Attach(focus, group, restoreKey, initialFocusManagedByContent, expanded)
    onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { scope.host.advance() }
        .onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyDown) scope.host.advance()
            false
        }.onKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown ||
            event.isShiftPressed || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed ||
            (!scope.hasFocus && scope.deferEmptyArrowsToMenu)
        ) false else {
            val direction = when (event.key) {
                Key.DirectionLeft -> FocusDirection.Left
                Key.DirectionRight -> FocusDirection.Right
                Key.DirectionUp -> FocusDirection.Up
                Key.DirectionDown -> FocusDirection.Down
                else -> null
            }
            direction?.let(focus::moveFocus) ?: false
        }
    }.focusRequester(group).onFocusChanged { scope.onHasFocusChanged(it.hasFocus) }.focusGroup()
}

@Composable
private fun ModalSceneOverlay(scope: SceneFocusScope, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSceneFocusScope provides scope) { UiEditorOverlay(content = content) }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun EditorDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    focusRestoreKey: Any = Unit,
    content: @Composable () -> Unit,
) {
    // DOM leaves cannot take part in Dialog's captured-bitmap exit animation.
    // Dispose the layer with its content, before underlying editors can reappear.
    val interopProperties = remember(properties) {
        DialogProperties(
            dismissOnBackPress = properties.dismissOnBackPress,
            dismissOnClickOutside = properties.dismissOnClickOutside,
            usePlatformDefaultWidth = properties.usePlatformDefaultWidth,
            usePlatformInsets = properties.usePlatformInsets,
            useSoftwareKeyboardInset = properties.useSoftwareKeyboardInset,
            scrimColor = properties.scrimColor,
            animateTransition = false,
        )
    }
    androidx.compose.ui.window.Dialog(onDismissRequest, interopProperties) {
        val scope = rememberScene()
        ModalSceneOverlay(scope) {
            Box(Modifier.sceneBoundary(scope, focusRestoreKey)) { content() }
        }
    }
}

@Composable
internal fun EditorPopup(
    popupPositionProvider: PopupPositionProvider,
    onDismissRequest: (() -> Unit)? = null,
    properties: PopupProperties = PopupProperties(),
    initialFocusManagedByContent: Boolean = false,
    content: @Composable () -> Unit,
) {
    androidx.compose.ui.window.Popup(popupPositionProvider, onDismissRequest, properties) {
        if (properties.focusable) {
            val scope = rememberScene()
            ModalSceneOverlay(scope) {
                Box(Modifier.sceneBoundary(scope, initialFocusManagedByContent = initialFocusManagedByContent)) { content() }
            }
        } else content()
    }
}

@Composable
internal fun EditorDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Material keeps the physical popup mounted while its exit animation runs.
    val scope = rememberScene(menu = true)
    androidx.compose.material3.DropdownMenu(expanded, onDismissRequest, modifier.sceneBoundary(scope, expanded = expanded)) {
        val column = this
        ModalSceneOverlay(scope) { column.content() }
    }
}
