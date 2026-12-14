@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.IntSize
import org.w3c.dom.pointerevents.PointerEvent as BrowserPointerEvent

internal val LocalTouchContextMenuCoordinator =
    staticCompositionLocalOf<TouchContextMenuCoordinator?> { null }

internal class TouchContextMenuCoordinator {
    private val activeTouchIds: MutableSet<PointerId> = mutableSetOf()
    private val targetTouchIds: MutableSet<PointerId> = mutableSetOf()
    var multiTouchInvalidated: Boolean = false
        private set
    private var consumeGestureUntilAllUp: Boolean = false

    fun registerTargetTouch(id: PointerId) {
        if (id in activeTouchIds) {
            targetTouchIds += id
        }
    }

    fun claimCurrentGesture() {
        if (activeTouchIds.isNotEmpty()) {
            consumeGestureUntilAllUp = true
        }
    }

    fun resetAll() {
        activeTouchIds.clear()
        targetTouchIds.clear()
        multiTouchInvalidated = false
        consumeGestureUntilAllUp = false
    }

    fun onRootInitialEvent(event: PointerEvent) {
        // 1. Update active touch pointer set.
        for (change in event.changes) {
            if (change.type != PointerType.Touch) continue
            if (change.pressed) {
                activeTouchIds += change.id
            } else {
                activeTouchIds -= change.id
            }
        }

        // 2. Consume scoped touch changes and retire released target touch ids.
        val isPointerCancel = (event.nativeEvent as? BrowserPointerEvent)?.type == "pointercancel"
        for (change in event.changes) {
            if (change.type != PointerType.Touch) continue
            if (consumeGestureUntilAllUp) {
                change.consume()
            } else if (isPointerCancel && !change.pressed && change.id in targetTouchIds) {
                change.consume()
            }
            if (!change.pressed) {
                targetTouchIds -= change.id
            }
        }

        // 3. Update gesture-level invalidation flags last so a single-finger cancel never poisons the next gesture.
        if (activeTouchIds.isEmpty()) {
            multiTouchInvalidated = false
            consumeGestureUntilAllUp = false
            targetTouchIds.clear()
        } else if (activeTouchIds.size > 1 || isPointerCancel) {
            multiTouchInvalidated = true
        }
    }
}

internal fun Modifier.touchContextMenuRoot(coordinator: TouchContextMenuCoordinator): Modifier =
    this.then(TouchContextMenuRootElement(coordinator))

internal fun Modifier.onTouchLongPress(
    key: Any?,
    onLongPress: (Offset) -> Unit,
): Modifier = this.then(TargetTouchRegisterElement).then(TouchLongPressElement(key, onLongPress))

private class TouchContextMenuRootElement(
    private val coordinator: TouchContextMenuCoordinator,
) : ModifierNodeElement<TouchContextMenuRootNode>() {
    override fun create(): TouchContextMenuRootNode = TouchContextMenuRootNode(coordinator)

    override fun update(node: TouchContextMenuRootNode) {
        if (node.coordinator !== coordinator) {
            node.coordinator.resetAll()
            node.coordinator = coordinator
        }
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "touchContextMenuRoot"
        properties["coordinator"] = coordinator
    }

    override fun equals(other: Any?): Boolean =
        other is TouchContextMenuRootElement && coordinator === other.coordinator

    override fun hashCode(): Int = coordinator.hashCode()
}

private class TouchContextMenuRootNode(
    var coordinator: TouchContextMenuCoordinator,
) : Modifier.Node(), PointerInputModifierNode {
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass == PointerEventPass.Initial) {
            coordinator.onRootInitialEvent(pointerEvent)
        }
    }

    override fun onCancelPointerInput() {
        coordinator.resetAll()
    }

    override fun onDetach() {
        coordinator.resetAll()
    }
}

private object TargetTouchRegisterElement : ModifierNodeElement<TargetTouchRegisterNode>() {
    override fun create(): TargetTouchRegisterNode = TargetTouchRegisterNode()

    override fun update(node: TargetTouchRegisterNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "targetTouchRegister"
    }

    override fun equals(other: Any?): Boolean = other === this

    override fun hashCode(): Int = 0x4B545452
}

private class TargetTouchRegisterNode :
    Modifier.Node(),
    PointerInputModifierNode,
    CompositionLocalConsumerModifierNode {
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Initial || !isAttached) return
        var coordinator: TouchContextMenuCoordinator? = null
        var resolved = false
        for (change in pointerEvent.changes) {
            if (change.type == PointerType.Touch && change.changedToDownIgnoreConsumed()) {
                if (!resolved) {
                    coordinator = currentValueOf(LocalTouchContextMenuCoordinator)
                    resolved = true
                }
                coordinator?.registerTargetTouch(change.id)
            }
        }
    }

    override fun onCancelPointerInput() = Unit
}

private class TouchLongPressElement(
    private val key: Any?,
    private val onLongPress: (Offset) -> Unit,
) : ModifierNodeElement<TouchLongPressNode>() {
    override fun create(): TouchLongPressNode = TouchLongPressNode(key, onLongPress)

    override fun update(node: TouchLongPressNode) {
        node.update(key, onLongPress)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "onTouchLongPress"
        properties["key"] = key
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TouchLongPressElement) return false
        return key == other.key && onLongPress === other.onLongPress
    }

    override fun hashCode(): Int {
        var result = key?.hashCode() ?: 0
        result = 31 * result + onLongPress.hashCode()
        return result
    }
}

private class TouchLongPressNode(
    var key: Any?,
    var onLongPress: (Offset) -> Unit,
) : DelegatingNode(), LayoutAwareModifierNode, CompositionLocalConsumerModifierNode {
    private var coordinates: LayoutCoordinates? = null

    private fun currentCoordinator(): TouchContextMenuCoordinator? =
        if (isAttached) currentValueOf(LocalTouchContextMenuCoordinator) else null

    private val pointerInputNode = delegate(
        SuspendingPointerInputModifierNode {
            awaitEachGesture {
                // 1. Initial gate on PointerEventPass.Initial without consuming down.
                // Tolerate coexisting non-pressed hover pointers (e.g. a hovering mouse cursor)
                // by matching an unconsumed touch down instead of requiring every pointer in the event to go down.
                val down = awaitFirstTouchDown()
                val initialCoordinator = currentCoordinator()
                if (currentEvent.buttons.isSecondaryPressed ||
                    currentEvent.buttons.isTertiaryPressed ||
                    currentEvent.changes.count { it.pressed } != 1 ||
                    down.isOutOfBounds(size, Size.Zero) ||
                    initialCoordinator?.multiTouchInvalidated == true
                ) {
                    return@awaitEachGesture
                }
                val startCoords = coordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
                val downWindowPoint = startCoords.localToWindow(down.position)

                // 2. Step past the initial Press event's own Final pass.
                val pressFinal = awaitPointerEvent(PointerEventPass.Final)
                val pressChange = pressFinal.changes.firstOrNull { it.id == down.id }
                if (pressChange == null ||
                    !pressChange.pressed ||
                    pressFinal.changes.count { it.pressed } != 1 ||
                    currentCoordinator()?.multiTouchInvalidated == true
                ) {
                    return@awaitEachGesture
                }

                // 3. Wait across the long-press timeout on PointerEventPass.Final.
                val abandoned = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        if (currentCoordinator()?.multiTouchInvalidated == true) break
                        val current = event.changes.firstOrNull { it.id == down.id }
                        if (current == null || !current.pressed) break
                        if (event.changes.count { it.pressed } != 1) break
                        if (current.isConsumed) break
                        if (current.isOutOfBounds(size, Size.Zero)) break
                        if ((current.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                    }
                }
                if (abandoned != null) return@awaitEachGesture

                // 4. Re-validate before committing, trigger menu, then drain down.id on Initial.
                if (!isAttached) return@awaitEachGesture
                val coordinator = currentCoordinator()
                if (coordinator?.multiTouchInvalidated == true) return@awaitEachGesture
                val coords = coordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
                val bounds = coords.boundsInWindow()
                if (bounds.width <= 0f || bounds.height <= 0f) return@awaitEachGesture
                if ((coords.localToWindow(down.position) - downWindowPoint).getDistance() > viewConfiguration.touchSlop ||
                    !bounds.contains(downWindowPoint)
                ) {
                    return@awaitEachGesture
                }

                val currentLocalPoint = coords.windowToLocal(downWindowPoint)
                coordinator?.claimCurrentGesture()
                this@TouchLongPressNode.onLongPress(currentLocalPoint)

                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val current = event.changes.firstOrNull { it.id == down.id } ?: break
                    current.consume()
                    if (!current.pressed) break
                }
            }
        },
    )

    fun update(newKey: Any?, newOnLongPress: (Offset) -> Unit) {
        onLongPress = newOnLongPress
        if (key != newKey) {
            key = newKey
            pointerInputNode.resetPointerInputHandler()
        }
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
    }

    override fun onDetach() {
        coordinates = null
    }
}

private suspend fun AwaitPointerEventScope.awaitFirstTouchDown(): PointerInputChange {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val candidate = event.changes.firstOrNull {
            it.type == PointerType.Touch && it.changedToDown()
        }
        if (candidate != null) return candidate
    }
}
