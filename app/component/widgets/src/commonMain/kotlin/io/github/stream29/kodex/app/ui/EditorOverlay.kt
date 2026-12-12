package io.github.stream29.kodex.app.ui

import androidx.compose.runtime.*

internal class EditorOverlayStack {
    private val layers = mutableStateListOf<Long>()
    private var nextOrder = 0L

    fun obscures(order: Long): Boolean = (layers.lastOrNull() ?: 0L) > order

    fun enter(): Layer {
        val order = ++nextOrder
        layers.add(order)
        return Layer(order) { layers.remove(order) }
    }

    class Layer(val order: Long, private var remove: (() -> Unit)?) : AutoCloseable {
        override fun close() {
            remove?.invoke()
            remove = null
        }
    }
}

private val LocalEditorOverlayStack = staticCompositionLocalOf<EditorOverlayStack?> { null }
private val LocalEditorOverlayOrder = compositionLocalOf<Long?> { 0L }

@Composable
public actual fun WithUiEditorSurface(content: @Composable () -> Unit) {
    val stack = remember { EditorOverlayStack() }
    CompositionLocalProvider(LocalEditorOverlayStack provides stack, LocalEditorOverlayOrder provides 0L, content = content)
}

@Composable
public actual fun UiEditorOverlay(content: @Composable () -> Unit) {
    val stack = LocalEditorOverlayStack.current
    var order by remember(stack) { mutableStateOf<Long?>(null) }
    DisposableEffect(stack) {
        val registration = stack?.enter()
        order = registration?.order
        onDispose { registration?.close() }
    }
    CompositionLocalProvider(LocalEditorOverlayOrder provides order, content = content)
}

@Composable
public actual fun isUiEditorObscured(): Boolean {
    val order = LocalEditorOverlayOrder.current ?: return false
    return LocalEditorOverlayStack.current?.obscures(order) == true
}
