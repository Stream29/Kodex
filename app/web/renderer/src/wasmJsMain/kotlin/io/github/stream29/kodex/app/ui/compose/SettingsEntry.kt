package io.github.stream29.kodex.app.ui.compose

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.ApplicationPopupState

internal val LocalSettingsEntryFocus = staticCompositionLocalOf<SettingsEntryFocus?> { null }

@Composable
internal fun SettingsEntry(
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "Settings",
    iconOnly: Boolean = false,
) {
    val restore = LocalSettingsEntryFocus.current
    val entry = remember { SettingsEntryFocus.Entry() }
    DisposableEffect(entry) { onDispose { entry.placed = false } }
    val open = { if (restore != null) restore.invokeFrom(entry, onOpen) else onOpen() }
    val trigger = modifier.focusRequester(entry.requester).onGloballyPositioned {
        entry.placed = it.isAttached && it.size.width > 0 && it.size.height > 0
    }
    if (iconOnly) {
        ToolWindowIconButton(label, ToolWindowIcon.Settings, open, trigger, size = 32.dp)
    } else {
        CompactTextButton(open, trigger) { Text(label, maxLines = 1) }
    }
}

/** A return target belongs to the exact Settings popup opened by the button, not to its pages. */
internal class SettingsEntryFocus {
    class Entry {
        val requester = FocusRequester()
        var placed = false
    }

    private class Opening(val popup: ApplicationPopupState.Settings, val entry: Entry)

    var invokingEntry: Entry? = null
        private set
    private var opening by mutableStateOf<Opening?>(null)

    fun invokeFrom(entry: Entry, open: () -> Unit) {
        val previous = invokingEntry
        invokingEntry = entry
        try { open() } finally { invokingEntry = previous }
    }

    fun opened(popup: ApplicationPopupState.Settings, entry: Entry?) {
        opening = entry?.let { Opening(popup, it) }
    }

    @Composable
    fun RestoreOnClose(popup: ApplicationPopupState) {
        val current = opening
        val scene = LocalSceneFocusScope.current
        LaunchedEffect(popup, current, scene) {
            if (current == null || popup === current.popup ||
                popup is ApplicationPopupState.Login && popup.returnTo === current.popup
            ) return@LaunchedEffect
            if (popup == ApplicationPopupState.Closed) {
                val generation = scene?.generation
                withFrameNanos { } // Wait for the dialog layer to relinquish focus.
                if (opening === current && current.entry.placed &&
                    (scene == null || scene.isTop && scene.generation == generation)
                ) current.entry.requester.requestFocus()
            }
            if (opening === current) opening = null
        }
    }
}
