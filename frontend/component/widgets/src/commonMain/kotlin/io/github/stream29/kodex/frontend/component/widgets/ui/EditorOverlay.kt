package io.github.stream29.kodex.frontend.component.widgets.ui

import androidx.compose.runtime.*

internal sealed interface EditorOverlayLevel {
    data object Base : EditorOverlayLevel
    data class Pending(val stratum: UiEditorOverlayStratum) : EditorOverlayLevel
    data class Registered(val entry: EditorOverlayStack.Entry) : EditorOverlayLevel
}

internal class EditorOverlayStack {
    private val layers = mutableStateListOf<Entry>()
    private var nextOrder = 0L

    data class Entry(
        val stratum: UiEditorOverlayStratum,
        val order: Long,
    ) : Comparable<Entry> {
        override fun compareTo(other: Entry): Int {
            val stratumOrder = stratum.ordinal.compareTo(other.stratum.ordinal)
            return if (stratumOrder != 0) stratumOrder else order.compareTo(other.order)
        }
    }

    fun obscures(level: EditorOverlayLevel): Boolean = when (level) {
        EditorOverlayLevel.Base -> layers.isNotEmpty()
        is EditorOverlayLevel.Pending -> layers.any { it.stratum > level.stratum }
        is EditorOverlayLevel.Registered -> layers.any { it > level.entry }
    }

    fun enter(stratum: UiEditorOverlayStratum): Layer {
        val entry = Entry(stratum, ++nextOrder)
        layers.add(entry)
        return Layer(entry) { layers.remove(entry) }
    }

    class Layer(val entry: Entry, private var remove: (() -> Unit)?) : AutoCloseable {
        override fun close() {
            remove?.invoke()
            remove = null
        }
    }
}

private val LocalEditorOverlayStack = staticCompositionLocalOf<EditorOverlayStack?> { null }
private val LocalEditorOverlayLevel = compositionLocalOf<EditorOverlayLevel> { EditorOverlayLevel.Base }

@Composable
public actual fun WithUiEditorSurface(content: @Composable () -> Unit) {
    val stack = remember { EditorOverlayStack() }
    CompositionLocalProvider(
        LocalEditorOverlayStack provides stack,
        LocalEditorOverlayLevel provides EditorOverlayLevel.Base,
        content = content,
    )
}

@Composable
public actual fun UiEditorOverlay(
    stratum: UiEditorOverlayStratum,
    content: @Composable () -> Unit,
) {
    val stack = LocalEditorOverlayStack.current
    var entry by remember(stack, stratum) { mutableStateOf<EditorOverlayStack.Entry?>(null) }
    DisposableEffect(stack, stratum) {
        val registration = stack?.enter(stratum)
        entry = registration?.entry
        onDispose {
            registration?.close()
            entry = null
        }
    }
    val level = entry?.let(EditorOverlayLevel::Registered) ?: EditorOverlayLevel.Pending(stratum)
    CompositionLocalProvider(LocalEditorOverlayLevel provides level, content = content)
}

@Composable
public actual fun isUiEditorObscured(): Boolean {
    val stack = LocalEditorOverlayStack.current ?: return false
    return stack.obscures(LocalEditorOverlayLevel.current)
}
