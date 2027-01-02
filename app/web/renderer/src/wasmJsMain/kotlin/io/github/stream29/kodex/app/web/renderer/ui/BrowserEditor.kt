@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web.renderer.ui

import io.github.stream29.kodex.frontend.component.widgets.ui.BindUiEditorFocus
import io.github.stream29.kodex.frontend.component.widgets.ui.EnterMatch
import io.github.stream29.kodex.frontend.component.widgets.ui.collapseSingleLineBreaks
import io.github.stream29.kodex.frontend.component.widgets.ui.isUiEditorObscured
import io.github.stream29.kodex.frontend.component.widgets.ui.matchEnter

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.ColorScheme
import androidx.compose.foundation.focusable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.viewinterop.HtmlElementView
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import io.github.stream29.kodex.app.ui.browser.BrowserInputFontFamily
import io.github.stream29.kodex.app.ui.compose.LocalSceneFocusScope
import io.github.stream29.kodex.app.ui.compose.SceneFocusScope
import io.github.stream29.kodex.app.ui.compose.allowsFocusProjection
import io.github.stream29.kodex.cli.settings.SubmitKey
import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.Node
import org.w3c.dom.ParentNode
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import kotlin.js.JsBoolean
import kotlin.js.toBoolean
import kotlin.js.unsafeCast
import kotlin.math.roundToInt

internal val LocalBrowserEditorSendHint = compositionLocalOf { false }
internal const val BrowserDomFontsUpdatedEvent: String = "kodex-dom-fonts-updated"

@Composable
internal fun BrowserUiEditor(
    text: String,
    cursorOffset: Int,
    onChange: (String, Int) -> Long?,
    onSubmit: (text: String, cursorOffset: Int) -> Unit,
    label: String,
    enabled: Boolean,
    readOnly: Boolean,
    autoFocus: Boolean,
    multiline: Boolean,
    maximumLines: Int,
    submitKey: SubmitKey,
    revision: Long?,
    isReadOnly: () -> Boolean,
) = BrowserFormEditor(
    text, cursorOffset, onChange, onSubmit, label, enabled, readOnly, autoFocus,
    multiline, maximumLines, submitKey, revision, isReadOnly, password = false,
    accessibleLabel = label.ifEmpty { "Message" },
)

@Composable
internal fun BrowserUiPasswordEditor(
    text: String,
    cursorOffset: Int,
    onChange: (String, Int) -> Long?,
    onSubmit: (text: String, cursorOffset: Int) -> Unit,
    label: String,
    enabled: Boolean,
    readOnly: Boolean,
    autoFocus: Boolean,
    isReadOnly: () -> Boolean,
) = BrowserFormEditor(
    text, cursorOffset, onChange, onSubmit, label, enabled, readOnly, autoFocus,
    multiline = false, maximumLines = 1, submitKey = SubmitKey.Enter, revision = null,
    isReadOnly = isReadOnly, password = true,
    accessibleLabel = label.ifEmpty { "Password" },
)

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserFormEditor(
    text: String,
    cursorOffset: Int,
    onChange: (String, Int) -> Long?,
    onSubmit: (String, Int) -> Unit,
    label: String,
    enabled: Boolean,
    readOnly: Boolean,
    autoFocus: Boolean,
    multiline: Boolean,
    maximumLines: Int,
    submitKey: SubmitKey,
    revision: Long?,
    isReadOnly: () -> Boolean,
    password: Boolean,
    accessibleLabel: String,
    placeholder: String? = null,
) {
    require(maximumLines > 0)
    require(cursorOffset in 0..text.length)
    val change by rememberUpdatedState(onChange)
    val submit by rememberUpdatedState(onSubmit)
    val obscured = isUiEditorObscured()
    val interactive = enabled && !obscured
    val sendHint = !password && LocalBrowserEditorSendHint.current
    val policy by rememberUpdatedState(EditorPolicy(interactive, readOnly, multiline, submitKey, sendHint, isReadOnly))
    val borderless = !password && LocalBorderlessEditor.current && label.isEmpty()
    val fieldError = if (password || borderless) null else LocalBrowserEditorError.current?.takeIf(String::isNotBlank)
    val bridge = rememberBrowserEditorBridge(borderless)
    val focus = bridge.requester
    BindUiEditorFocus {
        if (!policy.enabled) false else try { focus.requestFocus() } catch (_: IllegalStateException) { false }
    }
    val backAction by rememberUpdatedState(rememberBrowserEditorBackAction())
    val colors = MaterialTheme.colorScheme
    val rows = if (multiline) maximumLines else 1
    val adaptive = multiline && LocalAdaptiveEditor.current
    val minimumAdaptiveLines = if (adaptive) LocalMinimumAdaptiveLines.current.coerceIn(1, rows) else 1
    val minimumAdaptiveHeight = 24f * minimumAdaptiveLines
    val density = LocalDensity.current.density
    var editorHeight by remember(minimumAdaptiveHeight) { mutableFloatStateOf(minimumAdaptiveHeight) }
    var editorWidth by remember { mutableIntStateOf(0) }
    val measurement = remember(bridge) { EditorMeasurementFrame() }
    val currentAdaptive by rememberUpdatedState(adaptive)
    val currentMeasure by rememberUpdatedState {
        val input = bridge.control?.element as? HTMLTextAreaElement
        val width = editorWidth
        if (adaptive && input != null && input.isConnected && width > 0) {
            val cssWidth = editorCssWidth(input)
            if (cssWidth > 0.0) {
                val cssHeight = measureAdaptiveEditorHeight(input, rows, cssWidth)
                val heightDp = (cssHeight * width / cssWidth / density).toFloat().coerceAtLeast(minimumAdaptiveHeight)
                if (kotlin.math.abs(editorHeight - heightDp) > 0.1f) editorHeight = heightDp
                measurement.lastConfig = AdaptiveMeasureConfig(rows, minimumAdaptiveLines, density, width)
            }
        }
    }
    fun scheduleMeasure() {
        if (currentAdaptive && measurement.id == null) {
            measurement.id = window.requestAnimationFrame {
                measurement.id = null
                currentMeasure()
            }
        }
    }
    DisposableEffect(adaptive, measurement) {
        if (!adaptive) {
            measurement.cancelAndReset()
            return@DisposableEffect onDispose {}
        }
        val remeasure: (Event) -> Unit = { scheduleMeasure() }
        val fonts = browserEditorFontEvents()
        window.addEventListener("resize", remeasure)
        window.addEventListener(BrowserDomFontsUpdatedEvent, remeasure)
        fonts?.addEventListener("loadingdone", remeasure)
        fonts?.addEventListener("loadingerror", remeasure)
        onDispose {
            window.removeEventListener("resize", remeasure)
            window.removeEventListener(BrowserDomFontsUpdatedEvent, remeasure)
            fonts?.removeEventListener("loadingdone", remeasure)
            fonts?.removeEventListener("loadingerror", remeasure)
            measurement.cancelAndReset()
        }
    }
    SideEffect {
        bridge.control?.let { bridge.syncErrorDescription(it, fieldError) }
    }
    val interactions = remember { MutableInteractionSource() }
    Box(
        Modifier.fillMaxWidth().padding(top = if (label.isEmpty()) 0.dp else 8.dp)
            .browserEditorFocus(bridge, interactive, interactions, if (password) null else LocalEditorFocusChanged.current)
            .onPointerEvent(PointerEventType.Press) { if (interactive) focus.requestFocus() },
    ) {
        val innerField: @Composable () -> Unit = {
            val size = Modifier.fillMaxWidth().height(if (adaptive) editorHeight.dp else (24f * rows).dp)
            bridge.NativeView(
                modifier = if (!adaptive) size else size.onSizeChanged {
                    if (editorWidth != it.width) { editorWidth = it.width; scheduleMeasure() }
                },
                factory = {
                    val control = createFormControl(password)
                    fun publish() = bridge.publish(control, change, policy.multiline, policy.liveReadOnly())
                    bridge.mount(
                        control,
                        interactive = { policy.enabled },
                        onCompositionStart = { bridge.startComposition() },
                        onCompositionEnd = {
                            bridge.endComposition(control, change, policy.multiline, policy.liveReadOnly())
                            scheduleMeasure()
                        },
                        onSelectionChange = { publish() },
                    )
                    control.element.apply {
                        oninput = { event ->
                            bridge.onNativeInput(
                                input = control,
                                change = change,
                                multiline = policy.multiline,
                                readOnly = policy.liveReadOnly(),
                                isComposing = isComposingInputEvent(event),
                            )
                            scheduleMeasure()
                        }
                        onkeyup = { event ->
                            if (event.key == "Enter") bridge.releaseEnter()
                            publish()
                        }
                        onselect = { publish() }
                        onkeydown = { event ->
                            val current = policy
                            val locked = current.liveReadOnly()
                            if (locked) bridge.lockReadOnly(control)
                            when (event.key) {
                                "ArrowUp", "ArrowDown" -> bridge.routeVerticalFocus(event, control, current.multiline)
                                "Enter" -> bridge.routeEnter(event, control, current, locked, change, submit)
                                "Tab", "Escape" -> bridge.routeNavigation(event, control, current.enabled, bridge.composing) { backAction }
                            }
                        }
                    }
                },
                update = { control ->
                    if (!interactive) bridge.deactivate()
                    val hidden = obscured || bridge.settingsClipped
                    bridge.observeReadOnlyReprojection()
                    val liveLocked = readOnly || isReadOnly()
                    val unlocking = control.readOnly && !liveLocked
                    control.configureInteraction(
                        label = accessibleLabel,
                        colors = colors,
                        enabled = enabled,
                        obscured = hidden,
                        sendHint = sendHint,
                        onBeforeDisable = bridge::beforeDisable,
                        onAfterDisable = bridge::afterDisable,
                    )
                    control.readOnly = liveLocked
                    bridge.reconcileReadOnlyReprojection(declarativeReadOnly = readOnly, liveReadOnly = liveLocked)
                    val reenabledFromBusinessDisable = if (enabled) bridge.consumeBusinessDisabled() else false
                    if (enabled && !hidden && !liveLocked && bridge.reconcileObscuredComposition(
                            input = control,
                            text = text,
                            cursor = cursorOffset,
                            revision = revision,
                            change = change,
                            multiline = multiline,
                            readOnly = liveLocked,
                        )
                    ) {
                        scheduleMeasure()
                    }
                    if (control is TextAreaControl) {
                        if (placeholder != null) control.element.placeholder = placeholder
                        else control.element.removeAttribute("placeholder")
                        control.element.rows = rows
                        control.element.wrap = if (multiline) "soft" else "off"
                        syncOverlayElement(
                            control.element,
                            singleLine = !multiline,
                            adaptive = adaptive,
                            hasMeasuredAdaptive = measurement.lastConfig != null,
                        )
                    }
                    val textChanged = bridge.project(
                        control,
                        text,
                        cursorOffset,
                        revision,
                        disabled = !enabled,
                        alignSelection = unlocking,
                        alignText = liveLocked || reenabledFromBusinessDisable,
                    )
                    if (adaptive && (textChanged || measurement.lastConfig != AdaptiveMeasureConfig(rows, minimumAdaptiveLines, density, editorWidth))) {
                        scheduleMeasure()
                    }
                    bridge.focus(control, requested = autoFocus && enabled)
                    bridge.syncErrorDescription(control, fieldError)
                },
                onRelease = { measurement.cancelAndReset() },
            )
        }
        if (borderless) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp)) {
                innerField()
            }
        } else {
            OutlinedTextFieldDefaults.DecorationBox(
                value = text, enabled = enabled, singleLine = !multiline,
                visualTransformation = VisualTransformation.None, interactionSource = interactions,
                isError = fieldError != null,
                supportingText = if (fieldError != null) {
                    {
                        Text(
                            fieldError,
                            modifier = Modifier.clearAndSetSemantics {},
                            color = colors.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                } else null,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = if (allowsFocusProjection()) colors.primary else colors.outline,
                    errorBorderColor = colors.error,
                    errorLabelColor = colors.error,
                    errorSupportingTextColor = colors.error,
                ),
                contentPadding = browserEditorContentPadding(adaptive = adaptive, multiline = multiline),
                label = if (label.isEmpty()) null else { { Text(label) } },
                innerTextField = innerField,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
internal fun browserEditorContentPadding(adaptive: Boolean, multiline: Boolean): PaddingValues =
    when {
        adaptive -> PaddingValues(horizontal = 8.dp, vertical = 0.dp)
        !multiline -> PaddingValues(horizontal = 8.dp, vertical = 4.dp)
        else -> OutlinedTextFieldDefaults.contentPadding()
    }

@Composable
private fun rememberBrowserEditorBackAction(): (() -> Unit)? {
    val owner = LocalNavigationEventDispatcherOwner.current
    val input = remember(owner) { owner?.let { DirectNavigationEventInput() } }
    DisposableEffect(owner, input) {
        if (input != null) owner!!.navigationEventDispatcher.addInput(input)
        onDispose { if (input != null) owner!!.navigationEventDispatcher.removeInput(input) }
    }
    return remember(input) { input?.let { { it.backCompleted() } } }
}

private fun createFormControl(password: Boolean): BrowserEditableControl {
    val control = if (password) {
        InputControl((document.createElement("input") as HTMLInputElement).apply {
            type = "password"
            setAttribute("autocomplete", "new-password")
            setAttribute("autocorrect", "off")
            setAttribute("data-1p-ignore", "true")
            setAttribute("data-lpignore", "true")
            setAttribute("data-bwignore", "true")
        })
    } else {
        TextAreaControl(document.createElement("textarea") as HTMLTextAreaElement)
    }
    control.element.style.apply {
        cssText = "box-sizing:border-box;width:100%;height:100%;" +
            "font-size:16px;line-height:24px;font-weight:400;padding:0;" +
            "border:0;outline:none;background:transparent;"
        fontFamily = BrowserInputFontFamily
        if (!password) {
            setProperty("resize", "none")
            setProperty("overflow", "auto")
        }
    }
    return control
}

@Composable
internal fun rememberBrowserEditorBridge(mountKey: Any): BrowserEditorBridge {
    val scene = LocalSceneFocusScope.current
    val manager = LocalFocusManager.current
    return remember(mountKey, scene, manager) { BrowserEditorBridge(scene, manager) }
}

// Dialog layers inherit the viewport's HTML container, but its ordering traversal
// only visits the main layout. Keep the focus targets in their original dialogs
// and place just the native leaves under that traversal, in stable mount order.
private class SettingsEditorSlot(val content: @Composable () -> Unit) {
    var position by mutableStateOf(IntOffset.Zero)
    var size by mutableStateOf(IntSize.Zero)
    var clip by mutableStateOf(IntRect.Zero)
}

private val LocalSettingsEditors = staticCompositionLocalOf<MutableList<SettingsEditorSlot>?> { null }

@Composable
internal fun WithSettingsEditorHost(content: @Composable () -> Unit) {
    val slots = remember { mutableStateListOf<SettingsEditorSlot>() }
    CompositionLocalProvider(LocalSettingsEditors provides slots, content = content)
    var origin by remember { mutableStateOf(IntOffset.Zero) }
    Box(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInWindow().round() }) {
        for (slot in slots) key(slot) {
            Layout(
                content = slot.content,
                modifier = Modifier.absoluteOffset { slot.clip.topLeft - origin }.clipToBounds(),
            ) { children, _ ->
                // Clip the host, never shrink or detach the editable leaf on scroll.
                val leaf = children.single().measure(Constraints.fixed(slot.size.width, slot.size.height))
                val clip = slot.clip
                layout(clip.width, clip.height) { leaf.place(slot.position - clip.topLeft) }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun BrowserEditorBridge.NativeView(
    modifier: Modifier,
    factory: () -> HTMLElement,
    update: (BrowserEditableControl) -> Unit,
    onRelease: (HTMLElement) -> Unit,
) {
    key(this) {
        val updateView: (HTMLElement) -> Unit = { element ->
            control?.takeIf { it.element === element }?.let(update)
        }
        val releaseView: (HTMLElement) -> Unit = { element ->
            if (control?.element === element) {
                release()
                onRelease(element)
            }
        }
        val slots = LocalSettingsEditors.current
        if (slots == null) {
            HtmlElementView(factory = factory, modifier = modifier, update = updateView, onRelease = releaseView)
        } else {
            val currentUpdate by rememberUpdatedState(updateView)
            val currentRelease by rememberUpdatedState(releaseView)
            val slot = remember(slots) {
                SettingsEditorSlot {
                    HtmlElementView(factory = factory, modifier = Modifier, update = currentUpdate, onRelease = currentRelease)
                }
            }
            DisposableEffect(slot) {
                slots.add(slot)
                onDispose {
                    slots.remove(slot)
                    // Dialog disposal can precede the host's next composition.
                    // Clear secrets and listeners now; the holder's later release is guarded.
                    control?.let {
                        currentRelease(it.element)
                        it.disabled = true
                    }
                }
            }
            Spacer(modifier.onGloballyPositioned {
                slot.position = it.positionInWindow().round()
                slot.size = it.size
                val clip = it.boundsInWindow().roundToIntRect()
                settingsClipChanged(clip.isEmpty)
                slot.clip = clip
            })
        }
    }
}

@Composable
internal fun Modifier.browserEditorFocus(
    bridge: BrowserEditorBridge,
    interactive: Boolean,
    interactions: MutableInteractionSource? = null,
    onFocusChanged: ((Boolean) -> Unit)? = null,
): Modifier {
    val observer by rememberUpdatedState(onFocusChanged)
    DisposableEffect(bridge) {
        val scene = bridge.scene
        if (scene != null) scene.editorCount++
        onDispose {
            if (scene != null) {
                scene.editorCount--
                if (bridge.composeFocused) scene.editorFocused = false
            }
            observer?.invoke(false)
        }
    }
    return focusRequester(bridge.requester).onFocusChanged {
        bridge.composeFocus(it.isFocused)
        observer?.invoke(it.isFocused)
    }.focusable(interactive, interactions)
}

internal enum class InterruptedComposition {
    None,
    AwaitingEnd,
    Ended,
}

internal fun BrowserEditableControl.configureInteraction(
    label: String,
    colors: ColorScheme,
    enabled: Boolean,
    obscured: Boolean,
    sendHint: Boolean = false,
    onBeforeDisable: (temporaryObscure: Boolean) -> Unit,
    onAfterDisable: () -> Unit,
) {
    val interactive = enabled && !obscured
    if (!interactive && (!disabled || !enabled)) {
        onBeforeDisable(enabled && obscured)
    }
    if (!interactive && element.nativeFocused()) {
        element.focusCanvas()
        if (element.nativeFocused()) element.blur()
    }
    // The interop placement wrapper is above the canvas as well as its input.
    // Let only the visible control hit-test; an empty wrapper must not block dialogs.
    (element.parentElement as? HTMLElement)?.style?.setProperty("pointer-events", "none")
    element.style.setProperty("pointer-events", if (interactive) "auto" else "none")
    disabled = !interactive
    if (!interactive && disabled) onAfterDisable()
    element.style.visibility = if (obscured) "hidden" else ""
    element.setAttribute("aria-hidden", obscured.toString())
    if (sendHint) element.setAttribute("enterkeyhint", "send") else element.removeAttribute("enterkeyhint")
    element.setAttribute("aria-label", label)
    element.style.color = (if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f)).css()
    element.style.setProperty("caret-color", colors.primary.css())
    element.style.setProperty("color-scheme", if (colors.isDarkSurface) "dark" else "light")
    if (this is TextAreaControl) element.style.setProperty("scrollbar-color", "${colors.outlineVariant.css()} transparent")
    element.style.setProperty("--kodex-sel-bg", colors.primaryContainer.css())
    element.style.setProperty("--kodex-sel-fg", colors.onPrimaryContainer.css())
    element.style.setProperty("--kodex-placeholder-fg", colors.onSurfaceVariant.css())
}

internal data class EditorPolicy(
    val enabled: Boolean,
    val readOnly: Boolean,
    val multiline: Boolean,
    val submitKey: SubmitKey,
    val sendHint: Boolean,
    val isReadOnly: () -> Boolean = { readOnly },
) {
    fun liveReadOnly(): Boolean = readOnly || isReadOnly()
}

internal enum class EditorEnterAction { Native, Suppress, Submit }

internal fun editorEnterAction(
    event: KeyboardEvent, policy: EditorPolicy, locked: Boolean, composing: Boolean, enterSubmitted: Boolean,
): EditorEnterAction {
    if (!policy.enabled || composing || event.isComposing || event.keyCode == 229) return EditorEnterAction.Native
    if (locked) return EditorEnterAction.Suppress
    if (policy.sendHint && event.defaultPrevented) return EditorEnterAction.Native
    if (event.altKey || event.metaKey) return EditorEnterAction.Suppress

    // On Android Chrome + Fcitx5 with enterkeyhint="send", soft Send arrives as an unmodified
    // keydown(key="Enter", code="", keyCode=13, isComposing=false), whereas scanned physical Enter
    // carries a non-empty code and Rime candidate confirmation arrives as key="Unidentified", keyCode=229.
    val softSend = policy.sendHint && event.code.isEmpty() && event.keyCode == 13 &&
        !event.shiftKey && !event.ctrlKey
    val match = if (softSend) EnterMatch.Submit else policy.submitKey.matchEnter(event.ctrlKey, event.shiftKey)
    return when (match) {
        EnterMatch.Submit -> if (policy.sendHint && (enterSubmitted || event.repeat)) EditorEnterAction.Suppress
            else EditorEnterAction.Submit
        EnterMatch.NewLine -> if (policy.multiline) EditorEnterAction.Native else EditorEnterAction.Suppress
        EnterMatch.Unmatched -> EditorEnterAction.Suppress
    }
}

private data class AdaptiveMeasureConfig(
    val rows: Int,
    val minimumAdaptiveLines: Int,
    val density: Float,
    val editorWidth: Int,
)

private class EditorMeasurementFrame {
    // Scheduling is not UI state: observing this token would schedule another measure on every echo.
    var id: Int? = null
    var lastConfig: AdaptiveMeasureConfig? = null

    fun cancelAndReset() {
        id?.let(window::cancelAnimationFrame)
        id = null
        lastConfig = null
    }
}

internal class ReadOnlyReprojection {
    private var version by mutableLongStateOf(0L)
    private var frameId: Int? = null
    private var alive = true
    private var declarativeReadOnly = false

    fun observe() {
        version
    }

    fun onImperativeLock() {
        if (!alive || declarativeReadOnly || frameId != null) return
        schedule()
    }

    fun sync(declarativeReadOnly: Boolean, liveReadOnly: Boolean) {
        this.declarativeReadOnly = declarativeReadOnly
        if (!declarativeReadOnly && liveReadOnly) {
            if (alive && frameId == null) schedule()
        } else {
            cancel()
        }
    }

    private fun schedule() {
        frameId = window.requestAnimationFrame {
            frameId = null
            if (alive) version++
        }
    }

    fun cancel() {
        frameId?.let(window::cancelAnimationFrame)
        frameId = null
    }

    fun reset() {
        cancel()
        alive = true
        declarativeReadOnly = false
    }

    fun release() {
        alive = false
        declarativeReadOnly = false
        cancel()
    }
}

private data class EditorProjection(val text: String, val cursor: Int, val revision: Long?)

internal interface BrowserEditableControl {
    val element: HTMLElement
    var value: String
    var disabled: Boolean
    var readOnly: Boolean
    val selectionStart: Int?
    val selectionEnd: Int?
    val selectionDirection: String?
    fun setSelectionRange(start: Int, end: Int)
}

internal class TextAreaControl(override val element: HTMLTextAreaElement) : BrowserEditableControl {
    override var value: String
        get() = element.value
        set(next) { element.value = next }
    override var disabled: Boolean
        get() = element.disabled
        set(next) { element.disabled = next }
    override var readOnly: Boolean
        get() = element.readOnly
        set(next) { element.readOnly = next }
    override val selectionStart: Int? get() = element.selectionStart
    override val selectionEnd: Int? get() = element.selectionEnd
    override val selectionDirection: String? get() = element.selectionDirection
    override fun setSelectionRange(start: Int, end: Int) = element.setSelectionRange(start, end)
}

private class InputControl(override val element: HTMLInputElement) : BrowserEditableControl {
    override var value: String
        get() = element.value
        set(next) { element.value = next }
    override var disabled: Boolean
        get() = element.disabled
        set(next) { element.disabled = next }
    override var readOnly: Boolean
        get() = element.readOnly
        set(next) { element.readOnly = next }
    override val selectionStart: Int? get() = element.selectionStart
    override val selectionEnd: Int? get() = element.selectionEnd
    override val selectionDirection: String? get() = element.selectionDirection
    override fun setSelectionRange(start: Int, end: Int) = element.setSelectionRange(start, end)
}

private fun BrowserEditableControl.activeCursor(): Int =
    (if (selectionDirection == "backward") selectionStart else selectionEnd) ?: value.length

/** The DOM owns editing; this bridge only tracks projection/acknowledgment and mount lifetime. */
internal class BrowserEditorBridge(val scene: SceneFocusScope?, private val focusManager: FocusManager) {
    val requester = FocusRequester()
    var control: BrowserEditableControl? = null
        private set
    private var removeListeners: (() -> Unit)? = null
    var composing = false
    private var interruptedComposition = InterruptedComposition.None
    private var businessDisabled = false
    private var alive = true
    private val readOnlyReprojection = ReadOnlyReprojection()
    private var enterReleaseTask: Int? = null
    private var external: EditorProjection? = null
    private var acceptedRevision: Long? = null
    private var published: Pair<String, Int>? = null
    private var autoFocused = false
    private var focusEpoch = 0L
    private var awaitingNativeMount = false
    private var pendingMountFocus: (() -> Unit)? = null
    private var focusFrame: Int? = null
    private var automaticFrame = false
    private var focusBinding: ((Boolean) -> Unit)? = null
    private var canvasFocusTask: Int? = null
    private var releaseCanvasFocus: (() -> Unit)? = null
    private var errorDescriptionElement: HTMLElement? = null
    var composeFocused: Boolean = false
        private set
    var settingsClipped by mutableStateOf(false)
        private set
    private var clippedGeneration: Long? = null

    fun settingsClipChanged(clipped: Boolean) {
        if (settingsClipped == clipped) return
        settingsClipped = clipped
        if (!clipped) return
        // Empty interop bounds hide the wrapper and otherwise strand keyboard input on BODY.
        val scope = scene ?: return
        val browser = scope.host.browser ?: return
        val input = control ?: return
        if (!composeFocused || input.disabled || !input.element.nativeFocused() ||
            !scope.isTop || !scope.enabled || !browser.viewportReady
        ) return
        val owner = scope.generation
        input.element.focusCanvas()
        if (browser.allowsRecovery) clippedGeneration = owner
    }

    fun mount(
        input: BrowserEditableControl,
        interactive: () -> Boolean,
        onCompositionStart: (Event) -> Unit,
        onCompositionEnd: (Event) -> Unit,
        onSelectionChange: ((Event) -> Unit)? = null,
    ) {
        check(alive && control == null)
        control = input
        ensureBrowserEditorSelectionStyle()
        val element = input.element
        element.className = "kodex-browser-editor"
        if (input is TextAreaControl) element.setAttribute("autocomplete", "off")
        element.setAttribute("autocapitalize", "off")
        element.spellcheck = false
        focusBinding = { focused ->
            if (focused && interactive()) focusNative(input)
            else if (!focused) restoreCanvasAfterFocusChange(element)
        }
        element.onfocus = {
            rememberCanvasForRelease(element)
            if (!composeFocused && interactive() && !input.disabled) requester.requestFocus()
        }
        element.onblur = { nativeBlur(element) { focusManager.clearFocus() } }
        element.addEventListener("compositionstart", onCompositionStart)
        element.addEventListener("compositionend", onCompositionEnd)
        if (onSelectionChange != null) element.addEventListener("selectionchange", onSelectionChange)
        removeListeners = {
            element.removeEventListener("compositionstart", onCompositionStart)
            element.removeEventListener("compositionend", onCompositionEnd)
            if (onSelectionChange != null) element.removeEventListener("selectionchange", onSelectionChange)
        }
    }

    fun lockReadOnly(input: BrowserEditableControl) {
        if (!alive) return
        input.readOnly = true
        readOnlyReprojection.onImperativeLock()
    }

    fun observeReadOnlyReprojection() = readOnlyReprojection.observe()

    fun reconcileReadOnlyReprojection(declarativeReadOnly: Boolean, liveReadOnly: Boolean) =
        readOnlyReprojection.sync(declarativeReadOnly, liveReadOnly)

    fun deactivate() {
        focusEpoch++
        awaitingNativeMount = false
        pendingMountFocus = null
        focusFrame?.let(window::cancelAnimationFrame)
        focusFrame = null
        automaticFrame = false
        canvasFocusTask?.let(window::clearTimeout)
        canvasFocusTask = null
    }

    private fun whileCurrent(action: () -> Unit): () -> Unit {
        val epoch = focusEpoch
        val generation = scene?.generation
        val revocation = scene?.host?.revocationGeneration
        return {
            if (alive && epoch == focusEpoch && generation == scene?.generation &&
                revocation == scene?.host?.revocationGeneration
            ) action()
        }
    }

    fun rememberCanvasForRelease(input: HTMLElement) {
        deactivate()
        val canvas = editorCanvas(input) ?: return
        val revocation = scene?.host?.revocationGeneration
        releaseCanvasFocus = {
            if (input.isConnected) editorMicrotask { restoreReleasedEditorCanvas(canvas, input, scene, revocation) }
            else restoreReleasedEditorCanvas(canvas, input, scene, revocation)
        }
    }

    fun nativeBlur(input: HTMLElement, windowFocused: Boolean = document.hasFocus(), clearFocus: () -> Unit) {
        releaseEnter()
        deactivate()
        // An inactive window can still own the editor and its IME selection.
        if (!windowFocused && input.nativeFocused()) return
        if (escapedToPage(deepActiveElement())) {
            editorMicrotask {
                if (alive && input.isConnected && !input.nativeFocused()) releaseCanvasFocus = null
            }
        } else if (input.isConnected && !input.nativeFocused()) releaseCanvasFocus = null
        if (!composeFocused) return
        // A page-local focus transfer finishes after blur. Never clear its new owner.
        editorMicrotask(whileCurrent {
            if (composeFocused && !input.nativeFocused()) clearFocus()
        })
    }

    fun composeFocus(focused: Boolean) {
        if (!alive || composeFocused == focused) return
        if (scene != null) {
            scene.editorFocused = focused
            if (focused) scene.host.advance()
        }
        deactivate()
        composeFocused = focused
        awaitingNativeMount = focused
        focusBinding?.invoke(focused)
    }

    private fun restoreConnectedCanvas(input: HTMLElement, revocation: Long?) {
        if (alive && !composeFocused && input.isConnected && deepActiveElement() === input &&
            scene.canReleaseEditor(revocation)
        ) editorCanvas(input)?.let(::focusWithoutScroll)
    }

    fun transferFocus(input: HTMLElement, move: () -> Boolean): Boolean {
        val revocation = scene?.host?.revocationGeneration
        val wasFocused = composeFocused
        return move().also { if (it && wasFocused) restoreConnectedCanvas(input, revocation) }
    }

    fun restoreCanvasAfterFocusChange(input: HTMLElement) {
        if (!alive || !input.nativeFocused() || !document.hasFocus()) return
        canvasFocusTask?.let(window::clearTimeout)
        val epoch = focusEpoch
        val revocation = scene?.host?.revocationGeneration
        canvasFocusTask = window.setTimeout({
            canvasFocusTask = null
            if (epoch == focusEpoch) restoreConnectedCanvas(input, revocation)
            null
        }, 0)
    }

    fun startComposition() {
        if (!alive) return
        composing = true
        interruptedComposition = InterruptedComposition.None
        BrowserWorkspaceInteractionTracker.setComposing(this, true)
    }

    fun beforeDisable(temporaryObscure: Boolean) {
        if (!alive) return
        if (!temporaryObscure) {
            clippedGeneration = null
            businessDisabled = true
            interruptedComposition = InterruptedComposition.None
        } else {
            businessDisabled = false
            if (composing) {
                interruptedComposition = InterruptedComposition.AwaitingEnd
            }
        }
    }

    fun afterDisable() {
        if (alive) {
            composing = false
            BrowserWorkspaceInteractionTracker.setComposing(this, false)
        }
    }

    fun consumeBusinessDisabled(): Boolean {
        if (!alive || !businessDisabled) return false
        businessDisabled = false
        return true
    }

    fun endComposition(
        input: BrowserEditableControl,
        change: (String, Int) -> Long?,
        multiline: Boolean,
        readOnly: Boolean = false,
    ) {
        if (!alive) return
        composing = false
        BrowserWorkspaceInteractionTracker.setComposing(this, false)
        BrowserWorkspaceInteractionTracker.markEditActivity()
        if (interruptedComposition == InterruptedComposition.AwaitingEnd) {
            interruptedComposition = InterruptedComposition.Ended
        }
        if (!businessDisabled) {
            publish(
                input = input,
                change = change,
                multiline = multiline,
                readOnly = readOnly,
                allowObscuredSync = interruptedComposition == InterruptedComposition.Ended,
            )
        }
    }

    fun onNativeInput(
        input: BrowserEditableControl,
        change: (String, Int) -> Long?,
        multiline: Boolean,
        readOnly: Boolean = false,
        isComposing: Boolean = false,
    ) {
        if (!alive) return
        BrowserWorkspaceInteractionTracker.markEditActivity()
        releaseEnter()
        publish(
            input = input,
            change = change,
            multiline = multiline,
            readOnly = readOnly,
            allowObscuredSync = !businessDisabled && !isComposing && interruptedComposition == InterruptedComposition.Ended,
        )
    }

    private fun isNewAuthoritativeProjection(text: String, cursor: Int, revision: Long?): Boolean {
        val projection = EditorProjection(text, cursor, revision)
        val accepted = acceptedRevision
        if (revision != null && accepted != null && revision < accepted) return false
        if (projection == external) return false
        if (published == (text to cursor) && (revision == null || revision == accepted)) return false
        return true
    }

    fun reconcileObscuredComposition(
        input: BrowserEditableControl,
        text: String,
        cursor: Int,
        revision: Long?,
        change: (String, Int) -> Long?,
        multiline: Boolean,
        readOnly: Boolean = false,
    ): Boolean {
        if (!alive || interruptedComposition == InterruptedComposition.None) return false
        if (isNewAuthoritativeProjection(text, cursor, revision)) {
            interruptedComposition = InterruptedComposition.None
            return false
        }
        publish(input, change, multiline, readOnly, allowObscuredSync = false)
        interruptedComposition = InterruptedComposition.None
        return true
    }

    fun publish(
        input: BrowserEditableControl,
        change: (String, Int) -> Long?,
        multiline: Boolean,
        readOnly: Boolean = false,
        allowObscuredSync: Boolean = false,
    ) {
        if (!alive || businessDisabled || (input.disabled && !allowObscuredSync)) return
        if (readOnly) {
            lockReadOnly(input)
            return
        }
        if (input.readOnly) return
        val value = input.value
        // Leave multiline preedit in the DOM until composition ends, without echoing it through the owner.
        if (!multiline && composing && ('\n' in value || '\r' in value)) return
        val cursor = input.activeCursor()
        val current = if (multiline || composing) value to cursor else collapseSingleLineBreaks(value, cursor)
        if (current.first != value) {
            input.value = current.first
            input.setSelectionRange(current.second, current.second)
        }
        if (current == published) return
        published = current
        BrowserWorkspaceInteractionTracker.markEditActivity()
        change(current.first, current.second)?.let { acceptedRevision = it }
    }

    fun routeEnter(
        event: KeyboardEvent, input: BrowserEditableControl, policy: EditorPolicy, locked: Boolean,
        change: (String, Int) -> Long?, submit: (String, Int) -> Unit,
    ) {
        if (!alive) return
        when (editorEnterAction(event, policy, locked, composing, enterSubmitted = enterReleaseTask != null)) {
            EditorEnterAction.Native -> BrowserWorkspaceInteractionTracker.markEditActivity()
            EditorEnterAction.Suppress -> event.preventDefault()
            EditorEnterAction.Submit -> {
                BrowserWorkspaceInteractionTracker.markEditActivity()
                event.preventDefault()
                if (policy.sendHint) {
                    // Some IMEs omit keyup. Suppress duplicates in this turn and allow the next tap.
                    enterReleaseTask = window.setTimeout({
                        enterReleaseTask = null
                        null
                    }, 0)
                }
                if (input.readOnly && !policy.liveReadOnly()) {
                    input.readOnly = false
                    published?.let { (expectedText, expectedCursor) ->
                        if (input.value != expectedText) input.value = expectedText
                        if (input.selectionStart != expectedCursor || input.selectionEnd != expectedCursor) {
                            input.setSelectionRange(expectedCursor, expectedCursor)
                        }
                    }
                }
                publish(input, change, policy.multiline, policy.liveReadOnly())
                if (policy.liveReadOnly()) {
                    lockReadOnly(input)
                    return
                }
                transferFocus(input.element) {
                    submit(input.value, input.activeCursor())
                    !composeFocused
                }
                if (policy.liveReadOnly()) {
                    lockReadOnly(input)
                }
            }
        }
    }

    fun releaseEnter() {
        enterReleaseTask?.let(window::clearTimeout)
        enterReleaseTask = null
    }

    fun routeVerticalFocus(
        event: KeyboardEvent, input: BrowserEditableControl, multiline: Boolean,
    ) {
        if (!alive || input.disabled || event.defaultPrevented ||
            (event.key != "ArrowUp" && event.key != "ArrowDown") ||
            event.shiftKey || event.ctrlKey || event.altKey || event.metaKey ||
            composing || event.isComposing || event.keyCode == 229 ||
            !shouldBridgeVerticalFocus(
                event.key, multiline, input.value, input.selectionStart, input.selectionEnd,
            ) {
                val clientHeight = input.element.clientHeight
                clientHeight > 0 && input.element.scrollHeight > clientHeight + 2
            }
        ) return
        val moved = transferFocus(input.element) {
            focusManager.moveFocus(if (event.key == "ArrowUp") FocusDirection.Up else FocusDirection.Down)
        }
        if (moved) {
            event.preventDefault()
        }
    }

    fun routeNavigation(
        event: KeyboardEvent, input: BrowserEditableControl, interactive: Boolean, composing: Boolean,
        back: () -> (() -> Unit)?,
    ) {
        if (!alive || control !== input) return
        // Window Back loses modifiers, repeat and IME information, even for a rejected Escape.
        if (event.key == "Escape") event.stopPropagation()
        if (!interactive || input.disabled || event.defaultPrevented ||
            event.ctrlKey || event.altKey || event.metaKey ||
            composing || event.isComposing || event.keyCode == 229
        ) return
        when (event.key) {
            "Tab" -> {
                val direction = if (event.shiftKey) FocusDirection.Previous else FocusDirection.Next
                if (transferFocus(input.element) { focusManager.moveFocus(direction) }) event.preventDefault()
            }
            "Escape" -> {
                if (event.repeat || event.shiftKey) return
                val action = back() ?: return
                event.preventDefault()
                action()
            }
        }
    }

    fun project(
        input: BrowserEditableControl,
        text: String,
        cursor: Int,
        revision: Long?,
        disabled: Boolean = false,
        alignSelection: Boolean = false,
        alignText: Boolean = false,
    ): Boolean {
        val projection = EditorProjection(text, cursor, revision)
        val accepted = acceptedRevision
        if (revision != null && accepted != null && revision < accepted) {
            external = projection
            return false
        }
        val needsTextFix = (disabled || alignText) && input.value != text
        val needsSelectionFix = alignSelection &&
            (input.value != text || input.selectionStart != cursor || input.selectionEnd != cursor)
        // A model-disabled field acknowledges authority; temporary overlay hiding does not.
        if (projection == external && !needsTextFix && !needsSelectionFix) return false
        external = projection
        // Native selection can advance between keydown and its select/keyup callback.
        // An exact acknowledgment must not replay the earlier cursor over that movement.
        if (!needsTextFix && !needsSelectionFix &&
            published == (text to cursor) && (revision == null || revision == accepted)
        ) return false
        if (revision != null) acceptedRevision = revision
        interruptedComposition = InterruptedComposition.None
        val textChanged = input.value != text
        if (textChanged) input.value = text
        if (alignSelection) {
            if (input.selectionStart != cursor || input.selectionEnd != cursor) {
                input.setSelectionRange(cursor, cursor)
            }
        } else if (input.activeCursor() != cursor) {
            input.setSelectionRange(cursor, cursor)
        }
        published = text to cursor
        return textChanged
    }

    fun focus(input: BrowserEditableControl, requested: Boolean) {
        if (!alive) return
        val owner = clippedGeneration
        if (!settingsClipped && owner != null) {
            clippedGeneration = null
            // Only the canvas handoff (possibly followed by automatic safe-anchor recovery)
            // can continue the old request. Pointer, key, overlay and host changes supersede it.
            if (!input.disabled && scene != null && scene.isTop && scene.enabled && focusFrame == null &&
                scene.host.browser?.allowsRecovery == true &&
                (scene.generation == owner && !scene.hasFocus ||
                    scene.autoRecoveryFromGeneration == owner && scene.autoRecoveryToGeneration == scene.generation)
            ) {
                scheduleNativeFocus(input, resumingClip = true)
                return
            }
        }
        if (!requested && automaticFrame) {
            focusFrame?.let(window::cancelAnimationFrame)
            focusFrame = null
            automaticFrame = false
        }
        if (awaitingNativeMount && !input.disabled) {
            // HtmlElementView may finish placement after the frame requested by the
            // Compose focus callback. Retry the same request, never mint a newer intent.
            pendingMountFocus?.invoke() ?: focusNative(input)
        }
        if (!requested || autoFocused) return
        autoFocused = true
        if (input.disabled || input.element.nativeFocused() || composeFocused) return
        // Consume the initial request on this mount. Revealing an editor is not a focus action.
        scheduleNativeFocus(input)
    }

    private fun focusNative(input: BrowserEditableControl) {
        if (!alive || !composeFocused) return
        // The first explicit focus request can itself give an embedded document focus.
        if (!input.element.nativeFocused() && input.element.isConnected && !input.disabled) focusWithoutScroll(input.element)
        if (input.element.nativeFocused()) {
            awaitingNativeMount = false
        } else if (composeFocused && focusFrame == null) {
            scheduleNativeFocus(input)
        }
    }

    private fun scheduleNativeFocus(input: BrowserEditableControl, resumingClip: Boolean = false) {
        val previous = deepActiveElement()
        val previousInApp = previous == null || escapedToPage(previous) || scene?.host?.browser?.inApp(previous) == true
        val windowFocused = document.hasFocus()
        val explicit = composeFocused
        val request = whileCurrent {
            val active = deepActiveElement()
            // ComposeViewport can acquire its own canvas between the initial SideEffect
            // and attachment of the HTML leaf. A different input always wins.
            val sameOwner = active === previous || explicit && active != null &&
                previousInApp && active === editorCanvas(input.element)
            if (input.element.isConnected && !input.disabled && !settingsClipped && (!windowFocused || document.hasFocus()) &&
                (!resumingClip || scene?.host?.browser?.allowsRecovery == true) &&
                scene?.isTop != false && scene?.enabled != false && scene?.host?.browser?.hostAllowsProjection != false &&
                sameOwner
            ) {
                focusWithoutScroll(input.element)
                if (input.element.nativeFocused()) deactivate()
            } else if (!sameOwner) {
                deactivate()
            }
        }
        if (explicit) pendingMountFocus = request
        automaticFrame = !explicit && !resumingClip
        focusFrame = window.requestAnimationFrame {
            focusFrame = null
            automaticFrame = false
            request()
        }
    }

    fun syncErrorDescription(input: BrowserEditableControl, message: String?) {
        val element = input.element
        if (!alive || message.isNullOrBlank()) {
            clearErrorDescription(element)
            return
        }
        val container = errorDescriptionContainer(element) ?: run {
            clearErrorDescription(element)
            return
        }
        val node = errorDescriptionElement ?: (document.createElement("span") as HTMLElement).apply {
            id = "kodex-editor-error-${++nextBrowserEditorErrorId}"
            style.cssText = "position:fixed;width:1px;height:1px;padding:0;margin:-1px;" +
                "overflow:hidden;clip:rect(0,0,0,0);clip-path:inset(50%);white-space:nowrap;" +
                "border:0;pointer-events:none;"
        }.also { errorDescriptionElement = it }
        if (node.parentNode !== container) {
            container.appendChild(node)
        }
        if (node.textContent != message) {
            node.textContent = message
        }
        if (element.getAttribute("aria-invalid") != "true") {
            element.setAttribute("aria-invalid", "true")
        }
        if (element.getAttribute("aria-describedby") != node.id) {
            element.setAttribute("aria-describedby", node.id)
        }
    }

    private fun clearErrorDescription(element: HTMLElement?) {
        errorDescriptionElement?.let { node ->
            if (element != null && element.getAttribute("aria-describedby") == node.id) {
                element.removeAttribute("aria-describedby")
            }
            node.remove()
        }
        errorDescriptionElement = null
        element?.removeAttribute("aria-invalid")
    }

    fun release() {
        alive = false
        clearErrorDescription(control?.element)
        removeListeners?.invoke()
        removeListeners = null
        control?.let { input ->
            input.element.apply {
                onfocus = null
                onblur = null
                oninput = null
                onkeyup = null
                onselect = null
                onkeydown = null
            }
            if (input is InputControl) input.value = ""
        }
        control = null
        published = null
        external = null
        composing = false
        BrowserWorkspaceInteractionTracker.setComposing(this, false)
        interruptedComposition = InterruptedComposition.None
        businessDisabled = false
        readOnlyReprojection.release()
        deactivate()
        releaseEnter()
        releaseCanvasFocus?.invoke()
        releaseCanvasFocus = null
        focusBinding = null
    }
}

internal fun shouldBridgeVerticalFocus(
    key: String,
    multiline: Boolean,
    value: String,
    selectionStart: Int?,
    selectionEnd: Int?,
    hasVerticalOverflow: () -> Boolean,
): Boolean {
    if (key != "ArrowUp" && key != "ArrowDown") return false
    if (selectionStart == null || selectionStart != selectionEnd) return false
    if (!multiline || value.isEmpty()) return true
    if (value.contains('\n') || value.contains('\r')) return false
    val atBoundary = (key == "ArrowUp" && selectionStart == 0) ||
        (key == "ArrowDown" && selectionStart == value.length)
    if (!atBoundary) return false
    return !hasVerticalOverflow()
}

internal fun editorCssWidth(input: HTMLTextAreaElement): Double =
    input.getBoundingClientRect().width

internal fun adaptiveOverflowY(scrollHeight: Int, maxHeight: Int): String =
    if (scrollHeight > maxHeight) "auto" else "hidden"

internal fun syncOverlayElement(
    input: HTMLTextAreaElement, singleLine: Boolean, adaptive: Boolean, hasMeasuredAdaptive: Boolean,
) {
    input.style.apply {
        whiteSpace = if (singleLine) "pre" else "pre-wrap"
        setProperty("overflow-wrap", if (singleLine) "normal" else "anywhere")
        setProperty("word-break", if (singleLine) "normal" else "break-word")
        setProperty("overflow-x", if (singleLine) "auto" else "hidden")
        setProperty("scrollbar-width", if (singleLine) "none" else "thin")
        when {
            singleLine -> setProperty("overflow-y", "hidden")
            !adaptive -> setProperty("overflow-y", "auto")
            !hasMeasuredAdaptive -> setProperty("overflow-y", "hidden")
        }
    }
}

internal fun measureAdaptiveEditorHeight(
    input: HTMLTextAreaElement, maximumLines: Int, cssWidth: Double,
): Double {
    val height = measureEditorHeight(input, cssWidth)
    input.style.setProperty("overflow-y", adaptiveOverflowY(height.roundToInt(), 24 * maximumLines))
    return height.coerceIn(24.0, 24.0 * maximumLines)
}

internal fun browserEditorFontEvents(): org.w3c.dom.events.EventTarget? {
    if (BrowserGlobal.document == null) return null
    val fonts = document.unsafeCast<BrowserDocumentExt>().fonts ?: return null
    return if (fonts.unsafeCast<EventTargetAddExt>().addEventListenerRef is JsFunctionClass) fonts else null
}

internal fun ensureBrowserEditorSelectionStyle() {
    if (document.getElementById("kodex-browser-editor-style") != null) return
    val style = document.createElement("style")
    style.id = "kodex-browser-editor-style"
    style.textContent = ".kodex-browser-editor::selection { background: var(--kodex-sel-bg); color: var(--kodex-sel-fg); }" +
        ".kodex-browser-editor::placeholder { color: var(--kodex-placeholder-fg); opacity: 1; }"
    (document.head ?: document.documentElement)?.appendChild(style)
}

internal fun measureEditorHeight(input: HTMLTextAreaElement, cssWidth: Double): Double {
    // Textarea scrollHeight can include glyph ink beyond the last line box (e.g. 145px for six
    // 24px lines with the browser font fallback). Size and cap the editor by line boxes instead.
    val ownerDoc = input.ownerDocument ?: document
    val mirror = ownerDoc.createElement("div") as HTMLElement
    mirror.style.cssText = input.style.cssText
    mirror.style.setProperty("position", "fixed")
    mirror.style.setProperty("visibility", "hidden")
    mirror.style.setProperty("pointer-events", "none")
    mirror.style.setProperty("width", "${cssWidth}px")
    mirror.style.setProperty("height", "auto")
    mirror.style.setProperty("overflow", "hidden")
    mirror.setAttribute("aria-hidden", "true")
    val text = input.value
    // Keep a final empty line without adding a break opportunity to a nonempty final line.
    mirror.textContent = if (text.isEmpty() || text.endsWith("\n")) "$text\u200b" else text
    val host = input.parentElement ?: ownerDoc.body ?: return 0.0
    host.appendChild(mirror)
    val height = mirror.getBoundingClientRect().height
    mirror.remove()
    return height
}

internal fun isComposingInputEvent(event: Event): Boolean =
    (event.unsafeCast<ComposingEventExt>().isComposing as? JsBoolean)?.toBoolean() == true

internal fun HTMLElement.nativeFocused(): Boolean = nativeInputFocused(this)

private fun editorMicrotask(action: () -> Unit) {
    browserQueueMicrotask(action)
}

private fun nativeInputFocused(input: HTMLElement): Boolean =
    input.getRootNode().unsafeCast<ActiveElementRoot>().activeElement === input

internal fun HTMLElement.focusCanvas() {
    if (document.hasFocus()) editorCanvas(this)?.let(::focusWithoutScroll)
}

private fun findCanvasUnder(root: ParentNode): HTMLElement? {
    (root.querySelector("canvas") as? HTMLElement)?.let { return it }
    if (root is Element) {
        root.shadowRoot?.let { findCanvasUnder(it)?.let { canvas -> return canvas } }
    }
    val descendants = root.querySelectorAll("*")
    for (i in 0 until descendants.length) {
        val shadow = (descendants.item(i) as? Element)?.shadowRoot ?: continue
        findCanvasUnder(shadow)?.let { return it }
    }
    return null
}

private fun editorCanvas(input: HTMLElement): HTMLElement? {
    var root: Element? = input.parentElement
    while (root != null) {
        findCanvasUnder(root)?.let { return it }
        root = root.parentElement
    }
    return null
}

private fun SceneFocusScope?.canReleaseEditor(revocation: Long?): Boolean =
    this != null && isTop && enabled && host.revocationGeneration == revocation && host.browser?.viewportReady == true

private fun restoreReleasedEditorCanvas(
    canvas: HTMLElement, input: HTMLElement, scene: SceneFocusScope?, revocation: Long?,
) {
    if (scene.canReleaseEditor(revocation) && canvas.isConnected && !input.isConnected &&
        escapedToPage(deepActiveElement())
    ) {
        focusWithoutScroll(canvas)
    }
}

internal fun Color.css(): String =
    "rgba(${(red * 255).roundToInt()},${(green * 255).roundToInt()},${(blue * 255).roundToInt()},$alpha)"

private var nextBrowserEditorErrorId: Int = 0

private fun errorDescriptionContainer(input: HTMLElement): Node? {
    val root = input.getRootNode()
    if (root.nodeType.toInt() == 11) return root
    input.ownerDocument?.body?.let { return it }
    return input.parentElement?.parentElement
}
