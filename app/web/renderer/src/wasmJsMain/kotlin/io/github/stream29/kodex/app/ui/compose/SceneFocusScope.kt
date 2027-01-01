package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import io.github.stream29.kodex.app.web.renderer.ui.BrowserFocusHost
import io.github.stream29.kodex.app.web.renderer.ui.BrowserWorkspaceInteractionTracker

internal val LocalSceneFocusScope = staticCompositionLocalOf<SceneFocusScope?> { null }

internal class SceneFocusHost(val browser: BrowserFocusHost?) {
    private val layers = mutableStateListOf<SceneFocusScope>()
    val top get() = layers.lastOrNull()
    var generation = 0L
        private set

    fun advance() { generation++ }
    var revocationGeneration = 0L
        private set

    fun revoke() {
        revocationGeneration++
        advance()
    }

    fun enter(scope: SceneFocusScope) {
        layers.add(scope)
        BrowserWorkspaceInteractionTracker.syncModalScope(scope, attached = true)
        revoke()
    }

    fun exit(scope: SceneFocusScope) {
        BrowserWorkspaceInteractionTracker.syncModalScope(scope, attached = false)
        if (layers.remove(scope)) revoke()
    }
}

internal class SceneFocusScope(
    val host: SceneFocusHost,
    val root: Boolean = false,
    val deferEmptyArrowsToMenu: Boolean = false,
) {
    val generation get() = host.generation
    var autoRecoveryFromGeneration: Long? = null
        private set
    var autoRecoveryToGeneration: Long? = null
        private set
    val isTop get() = host.top === this
    var hasFocus by mutableStateOf(false)
        private set
    var enabled by mutableStateOf(true)
    var editorCount by mutableIntStateOf(0)
    var editorFocused = false
    private val anchors = mutableStateListOf<Anchor>()
    val hasSafeAnchor get() = enabled && anchors.any { it.ready }
    private val admitted get() = isTop && enabled && host.browser?.allowsRecovery != false
    private val mayRecover get() = admitted && !hasFocus

    fun onHasFocusChanged(value: Boolean) {
        if (hasFocus == value) return
        hasFocus = value
        // Removing a popup or its owning lazy row releases focus during teardown.
        // Only a new focus owner (or input) supersedes the pending return.
        if (value && isTop) host.advance()
    }

    private class Anchor(val requester: FocusRequester) {
        var coordinates: LayoutCoordinates? by mutableStateOf(null)
        var visible by mutableStateOf(false)
        val ready get() = visible && coordinates?.isAttached == true
    }

    fun focusSafeAnchor(allowOccupied: Boolean = false): Boolean {
        if (!admitted || hasFocus && !allowOccupied) return false
        for (anchor in anchors) {
            if (anchor.ready && anchor.requester.requestFocus()) return true
        }
        return false
    }

    @Composable
    fun anchor(modifier: Modifier, requester: FocusRequester, fallback: Boolean): Modifier {
        val anchor = remember(this, requester, fallback) { Anchor(requester) }
        DisposableEffect(anchor) {
            if (fallback) anchors.add(anchor) else anchors.add(0, anchor)
            onDispose { anchors.remove(anchor) }
        }
        return modifier.focusRequester(requester).onGloballyPositioned {
            anchor.coordinates = it
            anchor.visible = it.isAttached && !it.boundsInWindow().isEmpty
        }
    }

    @Composable
    fun Attach(
        manager: FocusManager,
        group: FocusRequester,
        restoreKey: Any,
        initialFocusManagedByContent: Boolean,
        expanded: Boolean = true,
    ) {
        DisposableEffect(this) {
            host.enter(this@SceneFocusScope)
            onDispose { host.exit(this@SceneFocusScope) }
        }
        SideEffect {
            enabled = expanded
            BrowserWorkspaceInteractionTracker.syncModalScope(this, attached = true)
        }
        // Leave explicit initial focus, disclosure and row restoration a two-frame head start.
        // The only renderer-less entry in the viewport is the theme's font failure page.
        // An isolated offscreen renderer (for example a history list) has no such page.
        val fallback = anchors.isEmpty() && editorCount == 0 &&
            (if (root) host.browser != null else !deferEmptyArrowsToMenu)
        if (expanded && mayRecover && (hasSafeAnchor || fallback) && !initialFocusManagedByContent) {
            LaunchedEffect(this, restoreKey, anchors.toList(), fallback) {
                repeat(2) { withFrameNanos { } }
                if (!mayRecover) return@LaunchedEffect
                val before = generation
                if (focusSafeAnchor()) {
                    autoRecoveryFromGeneration = before
                    autoRecoveryToGeneration = generation
                } else if (fallback && anchors.isEmpty() && editorCount == 0) {
                    if (root) manager.moveFocus(FocusDirection.Next)
                    else if (!deferEmptyArrowsToMenu) group.requestFocus(FocusDirection.Enter)
                }
            }
        }
    }
}

@Composable
internal fun Modifier.sceneFocusAnchor(
    enabled: Boolean = true,
    fallback: Boolean = false,
    requester: FocusRequester = remember { FocusRequester() },
): Modifier {
    val scope = LocalSceneFocusScope.current
    return if (scope != null && enabled) scope.anchor(this, requester, fallback) else this
}
