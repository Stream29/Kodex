@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.focusable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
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
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import kotlin.math.roundToInt
import kotlin.js.js

internal val LocalBrowserEditorSendHint = compositionLocalOf { false }
internal const val BrowserDomFontsUpdatedEvent: String = "kodex-dom-fonts-updated"

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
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
) {
    require(maximumLines > 0)
    require(cursorOffset in 0..text.length)
    val change by rememberUpdatedState(onChange)
    val submit by rememberUpdatedState(onSubmit)
    val obscured = isUiEditorObscured()
    val interactive = enabled && !obscured
    val sendHint = LocalBrowserEditorSendHint.current
    val policy by rememberUpdatedState(EditorPolicy(interactive, readOnly, multiline, submitKey, sendHint, isReadOnly))
    val scene = LocalSceneFocusScope.current
    val bridge = remember { BrowserEditorBridge(scene) }
    val focus = remember { FocusRequester() }
    BindUiEditorFocus {
        if (!policy.enabled) false else try { focus.requestFocus() } catch (_: IllegalStateException) { false }
    }
    val focusManager = LocalFocusManager.current
    val backAction by rememberUpdatedState(rememberBrowserEditorBackAction())
    val colors = MaterialTheme.colorScheme
    val rows = if (multiline) maximumLines else 1
    val adaptive = LocalAdaptiveEditor.current && multiline
    val minimumAdaptiveLines = if (adaptive) LocalMinimumAdaptiveLines.current.coerceIn(1, rows) else 1
    val minimumAdaptiveHeight = 24f * minimumAdaptiveLines
    val density = LocalDensity.current.density
    var editorHeight by remember(minimumAdaptiveHeight) { mutableFloatStateOf(minimumAdaptiveHeight) }
    var editorWidth by remember { mutableIntStateOf(0) }
    var nativeInput by remember { mutableStateOf<HTMLTextAreaElement?>(null) }
    val measurement = remember { EditorMeasurementFrame() }
    val currentAdaptive by rememberUpdatedState(adaptive)
    val currentMeasure by rememberUpdatedState {
        val input = nativeInput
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
    DisposableEffect(adaptive) {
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
    val interactions = remember { MutableInteractionSource() }
    var focusInteraction by remember { mutableStateOf<FocusInteraction.Focus?>(null) }
    val focusObserver by rememberUpdatedState(LocalEditorFocusChanged.current)
    DisposableEffect(scene) {
        if (scene != null) scene.editorCount++
        onDispose {
            if (scene != null) {
                scene.editorCount--
                if (bridge.composeFocused) scene.editorFocused = false
            }
            focusObserver?.invoke(false)
        }
    }
    Box(
        Modifier.fillMaxWidth().padding(top = if (label.isEmpty()) 0.dp else 8.dp)
            .focusRequester(focus).onFocusChanged {
                if (scene != null && bridge.composeFocused != it.isFocused) {
                    scene.editorFocused = it.isFocused
                    if (it.isFocused) scene.host.advance()
                }
                bridge.composeFocus(it.isFocused)
                focusObserver?.invoke(it.isFocused)
                if (it.isFocused && focusInteraction == null) {
                    FocusInteraction.Focus().also { event -> focusInteraction = event; interactions.tryEmit(event) }
                } else if (!it.isFocused) {
                    focusInteraction?.let { event -> interactions.tryEmit(FocusInteraction.Unfocus(event)) }
                    focusInteraction = null
                }
            }.focusable(interactive)
            .onPointerEvent(PointerEventType.Press) { if (interactive) focus.requestFocus() },
    ) {
        val innerField: @Composable () -> Unit = {
            HtmlElementView(
                modifier = Modifier.fillMaxWidth().height(if (adaptive) editorHeight.dp else (24f * rows).dp)
                    .onSizeChanged { if (editorWidth != it.width) { editorWidth = it.width; scheduleMeasure() } },
                factory = {
                    ensureBrowserEditorSelectionStyle()
                    (document.createElement("textarea") as HTMLTextAreaElement).apply {
                        nativeInput = this
                        className = "kodex-browser-editor"
                        style.cssText = "box-sizing:border-box;width:100%;height:100%;resize:none;" +
                            "font-size:16px;line-height:24px;font-weight:400;padding:0;" +
                            "border:0;outline:none;overflow:auto;background:transparent;"
                        style.fontFamily = BrowserInputFontFamily
                        setAttribute("autocomplete", "off")
                        setAttribute("autocapitalize", "off")
                        spellcheck = false
                        bridge.bindFocus { focused ->
                            if (focused && policy.enabled) bridge.focusNative(this)
                            else if (!focused) bridge.restoreCanvasAfterFocusChange(this)
                        }
                        onfocus = {
                            bridge.rememberCanvasForRelease(this)
                            if (!bridge.composeFocused) focus.requestFocus()
                        }
                        onblur = {
                            bridge.nativeBlur(this) { focusManager.clearFocus() }
                        }
                        oninput = { event ->
                            bridge.onNativeInput(
                                input = this,
                                change = change,
                                multiline = policy.multiline,
                                readOnly = policy.liveReadOnly(),
                                isComposing = isComposingInputEvent(event),
                            )
                            scheduleMeasure()
                        }
                        onkeyup = { event ->
                            if (event.key == "Enter") bridge.releaseEnter()
                            bridge.publish(this, change, policy.multiline, policy.liveReadOnly())
                        }
                        onselect = { bridge.publish(this, change, policy.multiline, policy.liveReadOnly()) }
                        addEventListener("selectionchange", {
                            bridge.publish(this, change, policy.multiline, policy.liveReadOnly())
                        })
                        addEventListener("compositionstart", { bridge.startComposition() })
                        addEventListener("compositionend", {
                            bridge.endComposition(this, change, policy.multiline, policy.liveReadOnly())
                            scheduleMeasure()
                        })
                        onkeydown = keyDown@{ event ->
                            val current = policy
                            if (current.liveReadOnly()) {
                                bridge.lockReadOnly(this)
                            }
                            if (bridge.routeBack(event, current.enabled, backAction)) return@keyDown
                            if (bridge.routeVerticalFocus(event, this, current.multiline, focusManager::moveFocus)) {
                                return@keyDown
                            }
                            if (event.key == "Tab" && !event.ctrlKey && !event.altKey && !event.metaKey &&
                                !bridge.composing && !event.isComposing
                            ) {
                                val direction = if (event.shiftKey) FocusDirection.Previous else FocusDirection.Next
                                val moved = bridge.transferFocus(this) { focusManager.moveFocus(direction) }
                                if (moved) {
                                    event.preventDefault()
                                }
                            } else {
                                bridge.routeEnter(event, this, current, change, submit)
                            }
                        }
                    }
                },
                update = { input ->
                    if (!interactive) bridge.deactivate()
                    bridge.observeReadOnlyReprojection()
                    val liveLocked = readOnly || isReadOnly()
                    val unlocking = input.readOnly && !liveLocked
                    configureBrowserEditorInteraction(
                        input = input,
                        enabled = enabled,
                        obscured = obscured,
                        sendHint = sendHint,
                        onBeforeDisable = bridge::beforeDisable,
                        onAfterDisable = { bridge.afterDisable(input.disabled) },
                    )
                    input.readOnly = liveLocked
                    bridge.reconcileReadOnlyReprojection(declarativeReadOnly = readOnly, liveReadOnly = liveLocked)
                    val reenabledFromBusinessDisable = if (enabled) bridge.consumeBusinessDisabled() else false
                    if (interactive && !liveLocked && bridge.reconcileObscuredComposition(
                            input = input,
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
                    input.rows = rows
                    input.wrap = if (multiline) "soft" else "off"
                    syncOverlayElement(
                        input,
                        singleLine = !multiline,
                        adaptive = adaptive,
                        hasMeasuredAdaptive = measurement.lastConfig != null,
                    )
                    input.setAttribute("aria-label", label.ifEmpty { "Message" })
                    input.style.color = (if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f)).css()
                    input.style.setProperty("caret-color", colors.primary.css())
                    input.style.setProperty("color-scheme", if (colors.surface.luminance() < 0.5f) "dark" else "light")
                    input.style.setProperty("scrollbar-color", "${colors.outlineVariant.css()} transparent")
                    input.style.setProperty("--kodex-sel-bg", colors.primaryContainer.css())
                    input.style.setProperty("--kodex-sel-fg", colors.onPrimaryContainer.css())
                    val textChanged = bridge.project(
                        input,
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
                    bridge.focus(input, requested = autoFocus && enabled)
                },
                onRelease = { input ->
                    measurement.cancelAndReset()
                    bridge.release()
                    nativeInput = null
                    input.oninput = null
                    input.onfocus = null
                    input.onblur = null
                    input.onkeyup = null
                    input.onselect = null
                    input.onkeydown = null
                },
            )
        }
        if (LocalBorderlessEditor.current && label.isEmpty()) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp)) {
                innerField()
            }
        } else {
            OutlinedTextFieldDefaults.DecorationBox(
                value = text, enabled = enabled, singleLine = !multiline,
                visualTransformation = VisualTransformation.None, interactionSource = interactions,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = if (allowsFocusProjection()) colors.primary else colors.outline,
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

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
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
) {
    require(cursorOffset in 0..text.length)
    val change by rememberUpdatedState(onChange)
    val submit by rememberUpdatedState(onSubmit)
    val obscured = isUiEditorObscured()
    val interactive = enabled && !obscured
    val policy by rememberUpdatedState(EditorPolicy(interactive, readOnly, multiline = false, submitKey = SubmitKey.Enter, sendHint = false))
    val scene = LocalSceneFocusScope.current
    val bridge = remember { BrowserEditorBridge(scene) }
    val focus = remember { FocusRequester() }
    BindUiEditorFocus {
        if (!policy.enabled) false else try { focus.requestFocus() } catch (_: IllegalStateException) { false }
    }
    val focusManager = LocalFocusManager.current
    val backAction by rememberUpdatedState(rememberBrowserEditorBackAction())
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    var focusInteraction by remember { mutableStateOf<FocusInteraction.Focus?>(null) }
    val focusObserver by rememberUpdatedState(LocalEditorFocusChanged.current)
    DisposableEffect(scene) {
        if (scene != null) scene.editorCount++
        onDispose {
            if (scene != null) {
                scene.editorCount--
                if (bridge.composeFocused) scene.editorFocused = false
            }
            focusObserver?.invoke(false)
        }
    }
    var releaseListeners by remember { mutableStateOf<(() -> Unit)?>(null) }
    Box(
        Modifier.fillMaxWidth().padding(top = if (label.isEmpty()) 0.dp else 8.dp)
            .focusRequester(focus).onFocusChanged {
                if (scene != null && bridge.composeFocused != it.isFocused) {
                    scene.editorFocused = it.isFocused
                    if (it.isFocused) scene.host.advance()
                }
                bridge.composeFocus(it.isFocused)
                focusObserver?.invoke(it.isFocused)
                if (it.isFocused && focusInteraction == null) {
                    FocusInteraction.Focus().also { event -> focusInteraction = event; interactions.tryEmit(event) }
                } else if (!it.isFocused) {
                    focusInteraction?.let { event -> interactions.tryEmit(FocusInteraction.Unfocus(event)) }
                    focusInteraction = null
                }
            }.focusable(interactive)
            .onPointerEvent(PointerEventType.Press) { if (interactive) focus.requestFocus() },
    ) {
        val innerField: @Composable () -> Unit = {
            HtmlElementView(
                modifier = Modifier.fillMaxWidth().height(24.dp),
                factory = {
                    ensureBrowserEditorSelectionStyle()
                    (document.createElement("input") as HTMLInputElement).apply {
                        type = "password"
                        className = "kodex-browser-editor"
                        style.cssText = "box-sizing:border-box;width:100%;height:100%;" +
                            "font-size:16px;line-height:24px;font-weight:400;padding:0;" +
                            "border:0;outline:none;background:transparent;"
                        style.fontFamily = BrowserInputFontFamily
                        setAttribute("autocomplete", "new-password")
                        setAttribute("autocapitalize", "off")
                        setAttribute("autocorrect", "off")
                        setAttribute("data-1p-ignore", "true")
                        setAttribute("data-lpignore", "true")
                        setAttribute("data-bwignore", "true")
                        spellcheck = false
                        val control = InputControl(this)
                        bridge.bindFocus { focused ->
                            if (focused && policy.enabled) bridge.focusNative(control)
                            else if (!focused) bridge.restoreCanvasAfterFocusChange(this)
                        }
                        onfocus = {
                            bridge.rememberCanvasForRelease(this)
                            if (!bridge.composeFocused) focus.requestFocus()
                        }
                        onblur = {
                            bridge.nativeBlur(this) { focusManager.clearFocus() }
                        }
                        oninput = { event ->
                            bridge.onNativeInput(
                                input = control,
                                change = change,
                                multiline = false,
                                readOnly = policy.liveReadOnly(),
                                isComposing = isComposingInputEvent(event),
                            )
                        }
                        onkeyup = { event ->
                            if (event.key == "Enter") bridge.releaseEnter()
                            bridge.publish(control, change, multiline = false, readOnly = policy.liveReadOnly())
                        }
                        onselect = { bridge.publish(control, change, multiline = false, readOnly = policy.liveReadOnly()) }
                        val onSelectionChange: (Event) -> Unit = {
                            bridge.publish(control, change, multiline = false, readOnly = policy.liveReadOnly())
                        }
                        val onCompositionStart: (Event) -> Unit = { bridge.startComposition() }
                        val onCompositionEnd: (Event) -> Unit = {
                            bridge.endComposition(control, change, multiline = false, readOnly = policy.liveReadOnly())
                        }
                        addEventListener("selectionchange", onSelectionChange)
                        addEventListener("compositionstart", onCompositionStart)
                        addEventListener("compositionend", onCompositionEnd)
                        releaseListeners = {
                            removeEventListener("selectionchange", onSelectionChange)
                            removeEventListener("compositionstart", onCompositionStart)
                            removeEventListener("compositionend", onCompositionEnd)
                        }
                        onkeydown = keyDown@{ event ->
                            val current = policy
                            if (bridge.routeBack(event, current.enabled, backAction)) return@keyDown
                            if (bridge.routeVerticalFocus(event, control, multiline = false, focusManager::moveFocus)) {
                                return@keyDown
                            }
                            if (event.key == "Tab" && !event.ctrlKey && !event.altKey && !event.metaKey &&
                                !bridge.composing && !event.isComposing
                            ) {
                                val direction = if (event.shiftKey) FocusDirection.Previous else FocusDirection.Next
                                val moved = bridge.transferFocus(this) { focusManager.moveFocus(direction) }
                                if (moved) {
                                    event.preventDefault()
                                }
                            } else {
                                bridge.routeEnter(event, control, current, change, submit)
                            }
                        }
                    }
                },
                update = { input ->
                    if (!interactive) bridge.deactivate()
                    bridge.observeReadOnlyReprojection()
                    configureBrowserPasswordInteraction(
                        input = input,
                        enabled = enabled,
                        obscured = obscured,
                        onBeforeDisable = bridge::beforeDisable,
                        onAfterDisable = { bridge.afterDisable(input.disabled) },
                    )
                    input.readOnly = readOnly
                    bridge.reconcileReadOnlyReprojection(declarativeReadOnly = readOnly, liveReadOnly = readOnly)
                    val control = InputControl(input)
                    val reenabledFromBusinessDisable = if (enabled) bridge.consumeBusinessDisabled() else false
                    if (interactive && !readOnly) {
                        bridge.reconcileObscuredComposition(
                            input = control,
                            text = text,
                            cursor = cursorOffset,
                            revision = null,
                            change = change,
                            multiline = false,
                            readOnly = readOnly,
                        )
                    }
                    input.setAttribute("aria-label", label.ifEmpty { "Password" })
                    input.style.color = (if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f)).css()
                    input.style.setProperty("caret-color", colors.primary.css())
                    input.style.setProperty("color-scheme", if (colors.surface.luminance() < 0.5f) "dark" else "light")
                    input.style.setProperty("--kodex-sel-bg", colors.primaryContainer.css())
                    input.style.setProperty("--kodex-sel-fg", colors.onPrimaryContainer.css())
                    bridge.project(
                        control,
                        text,
                        cursorOffset,
                        revision = null,
                        disabled = !enabled,
                        alignText = reenabledFromBusinessDisable,
                    )
                    bridge.focus(control, requested = autoFocus && enabled)
                },
                onRelease = { input ->
                    bridge.release()
                    releaseListeners?.invoke()
                    releaseListeners = null
                    input.oninput = null
                    input.onfocus = null
                    input.onblur = null
                    input.onkeyup = null
                    input.onselect = null
                    input.onkeydown = null
                    input.value = ""
                },
            )
        }
        OutlinedTextFieldDefaults.DecorationBox(
            value = text,
            enabled = enabled,
            singleLine = true,
            visualTransformation = VisualTransformation.None,
            interactionSource = interactions,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = if (allowsFocusProjection()) colors.primary else colors.outline,
            ),
            contentPadding = browserEditorContentPadding(adaptive = false, multiline = false),
            label = if (label.isEmpty()) null else { { Text(label) } },
            innerTextField = innerField,
        )
    }
}

internal enum class InterruptedComposition {
    None,
    AwaitingEnd,
    Ended,
}

internal fun configureBrowserEditorInteraction(
    input: HTMLTextAreaElement,
    enabled: Boolean,
    obscured: Boolean,
    sendHint: Boolean = false,
    onBeforeDisable: (temporaryObscure: Boolean) -> Unit = {},
    onAfterDisable: () -> Unit = {},
) {
    configureBrowserControlInteraction(
        element = input,
        isDisabled = { input.disabled },
        setDisabled = { input.disabled = it },
        enabled = enabled,
        obscured = obscured,
        sendHint = sendHint,
        onBeforeDisable = onBeforeDisable,
        onAfterDisable = onAfterDisable,
    )
}

internal fun configureBrowserPasswordInteraction(
    input: HTMLInputElement,
    enabled: Boolean,
    obscured: Boolean,
    onBeforeDisable: (temporaryObscure: Boolean) -> Unit = {},
    onAfterDisable: () -> Unit = {},
) {
    configureBrowserControlInteraction(
        element = input,
        isDisabled = { input.disabled },
        setDisabled = { input.disabled = it },
        enabled = enabled,
        obscured = obscured,
        sendHint = false,
        onBeforeDisable = onBeforeDisable,
        onAfterDisable = onAfterDisable,
    )
}

private fun configureBrowserControlInteraction(
    element: HTMLElement,
    isDisabled: () -> Boolean,
    setDisabled: (Boolean) -> Unit,
    enabled: Boolean,
    obscured: Boolean,
    sendHint: Boolean,
    onBeforeDisable: (temporaryObscure: Boolean) -> Unit = {},
    onAfterDisable: () -> Unit = {},
) {
    val interactive = enabled && !obscured
    val wasDisabled = isDisabled()
    if (!interactive && (!wasDisabled || !enabled)) {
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
    setDisabled(!interactive)
    if (!interactive && isDisabled()) {
        onAfterDisable()
    }
    element.style.visibility = if (obscured) "hidden" else ""
    element.setAttribute("aria-hidden", obscured.toString())
    if (sendHint) element.setAttribute("enterkeyhint", "send") else element.removeAttribute("enterkeyhint")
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
    event: KeyboardEvent, policy: EditorPolicy, composing: Boolean, enterSubmitted: Boolean,
): EditorEnterAction {
    if (event.key != "Enter" || !policy.enabled ||
        composing || event.isComposing || event.keyCode == 229
    ) return EditorEnterAction.Native
    if (policy.liveReadOnly()) return EditorEnterAction.Suppress
    if (policy.sendHint && event.defaultPrevented) return EditorEnterAction.Native
    if (event.altKey || event.metaKey) return EditorEnterAction.Suppress

    // On Android Chrome + Fcitx5 with enterkeyhint="send", soft Send arrives as an unmodified
    // keydown(key="Enter", code="", keyCode=13, isComposing=false), whereas scanned physical Enter
    // carries a non-empty code and Rime candidate confirmation arrives as key="Unidentified", keyCode=229.
    val softSend = policy.sendHint && event.code.isEmpty() && event.keyCode == 13 &&
        !event.shiftKey && !event.ctrlKey
    val submit = softSend || (!event.shiftKey && event.ctrlKey == (policy.submitKey == SubmitKey.CtrlEnter))
    if (submit) {
        return if (policy.sendHint && (enterSubmitted || event.repeat)) EditorEnterAction.Suppress
        else EditorEnterAction.Submit
    }
    val newline = policy.multiline && !event.ctrlKey && event.shiftKey == (policy.submitKey == SubmitKey.Enter)
    return if (newline) EditorEnterAction.Native else EditorEnterAction.Suppress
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
    val disabled: Boolean
    var readOnly: Boolean
    val selectionStart: Int?
    val selectionEnd: Int?
    val selectionDirection: String?
    fun setSelectionRange(start: Int, end: Int)
}

private class TextAreaControl(override val element: HTMLTextAreaElement) : BrowserEditableControl {
    override var value: String
        get() = element.value
        set(next) { element.value = next }
    override val disabled: Boolean get() = element.disabled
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
    override val disabled: Boolean get() = element.disabled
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
internal class BrowserEditorBridge(private val scene: SceneFocusScope? = null) {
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
    var composeFocused: Boolean = false
        private set

    fun bindFocus(handler: (Boolean) -> Unit) { focusBinding = handler }

    fun lockReadOnly(input: HTMLTextAreaElement) = lockReadOnly(TextAreaControl(input))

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
    }

    fun beforeDisable(temporaryObscure: Boolean) {
        if (!alive) return
        if (!temporaryObscure) {
            businessDisabled = true
            interruptedComposition = InterruptedComposition.None
        } else {
            businessDisabled = false
            if (composing) {
                interruptedComposition = InterruptedComposition.AwaitingEnd
            }
        }
    }

    fun afterDisable(controlDisabled: Boolean) {
        if (!alive) return
        if (controlDisabled && composing) {
            composing = false
        }
    }

    fun consumeBusinessDisabled(): Boolean {
        if (!alive || !businessDisabled) return false
        businessDisabled = false
        return true
    }

    fun endComposition(
        input: HTMLTextAreaElement,
        change: (String, Int) -> Long?,
        multiline: Boolean,
        readOnly: Boolean = false,
    ) = endComposition(TextAreaControl(input), change, multiline, readOnly)

    fun endComposition(
        input: BrowserEditableControl,
        change: (String, Int) -> Long?,
        multiline: Boolean,
        readOnly: Boolean = false,
    ) {
        if (!alive) return
        composing = false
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
        input: HTMLTextAreaElement,
        change: (String, Int) -> Long?,
        multiline: Boolean,
        readOnly: Boolean = false,
        isComposing: Boolean = false,
    ) = onNativeInput(TextAreaControl(input), change, multiline, readOnly, isComposing)

    fun onNativeInput(
        input: BrowserEditableControl,
        change: (String, Int) -> Long?,
        multiline: Boolean,
        readOnly: Boolean = false,
        isComposing: Boolean = false,
    ) {
        if (!alive) return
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
        input: HTMLTextAreaElement,
        text: String,
        cursor: Int,
        revision: Long?,
        change: (String, Int) -> Long?,
        multiline: Boolean,
        readOnly: Boolean = false,
    ): Boolean = reconcileObscuredComposition(
        TextAreaControl(input), text, cursor, revision, change, multiline, readOnly,
    )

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
        input: HTMLTextAreaElement,
        change: (String, Int) -> Long?,
    ) = publish(TextAreaControl(input), change, multiline = true)

    fun publish(
        input: HTMLTextAreaElement,
        multiline: Boolean,
        change: (String, Int) -> Long?,
    ) = publish(TextAreaControl(input), change, multiline)

    fun publish(
        input: HTMLTextAreaElement,
        change: (String, Int) -> Long?,
        multiline: Boolean,
        readOnly: Boolean = false,
        allowObscuredSync: Boolean = false,
    ) = publish(TextAreaControl(input), change, multiline, readOnly, allowObscuredSync)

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
        if (!multiline && !composing) {
            val (sanitized, sanitizedCursor) = sanitizeSingleLineText(input.value, input.activeCursor())
            if (sanitized != input.value) {
                input.value = sanitized
                input.setSelectionRange(sanitizedCursor, sanitizedCursor)
            }
        }
        val current = input.value to input.activeCursor()
        if (current == published) return
        published = current
        change(current.first, current.second)?.let { acceptedRevision = it }
    }

    fun routeEnter(
        event: KeyboardEvent, input: HTMLTextAreaElement, policy: EditorPolicy,
        change: (String, Int) -> Long?, submit: (String, Int) -> Unit,
    ) = routeEnter(event, TextAreaControl(input), policy, change, submit)

    fun routeEnter(
        event: KeyboardEvent, input: BrowserEditableControl, policy: EditorPolicy,
        change: (String, Int) -> Long?, submit: (String, Int) -> Unit,
    ) {
        if (!alive) return
        if (policy.liveReadOnly()) lockReadOnly(input)
        when (editorEnterAction(event, policy, composing, enterSubmitted = enterReleaseTask != null)) {
            EditorEnterAction.Native -> Unit
            EditorEnterAction.Suppress -> event.preventDefault()
            EditorEnterAction.Submit -> {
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
        event: KeyboardEvent, input: HTMLTextAreaElement, multiline: Boolean,
        moveFocus: (FocusDirection) -> Boolean,
    ): Boolean = routeVerticalFocus(event, TextAreaControl(input), multiline, moveFocus)

    fun routeVerticalFocus(
        event: KeyboardEvent, input: BrowserEditableControl, multiline: Boolean,
        moveFocus: (FocusDirection) -> Boolean,
    ): Boolean {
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
        ) return false
        val moved = transferFocus(input.element) {
            moveFocus(if (event.key == "ArrowUp") FocusDirection.Up else FocusDirection.Down)
        }
        if (moved) {
            event.preventDefault()
        }
        return moved
    }

    fun routeBack(event: KeyboardEvent, enabled: Boolean, action: (() -> Unit)?): Boolean {
        if (!alive || !enabled || action == null || event.defaultPrevented || event.key != "Escape" ||
            event.ctrlKey || event.altKey || event.metaKey || event.shiftKey ||
            composing || event.isComposing || event.keyCode == 229
        ) return false
        event.preventDefault()
        event.stopPropagation()
        action()
        return true
    }

    fun project(
        input: HTMLTextAreaElement,
        text: String,
        cursor: Int,
        revision: Long?,
        disabled: Boolean = false,
        alignSelection: Boolean = false,
        alignText: Boolean = false,
    ): Boolean = project(TextAreaControl(input), text, cursor, revision, disabled, alignSelection, alignText)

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

    fun focus(input: HTMLTextAreaElement, requested: Boolean) = focus(TextAreaControl(input), requested)

    fun focus(input: BrowserEditableControl, requested: Boolean) {
        if (!alive) return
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

    fun focusNative(input: HTMLTextAreaElement) = focusNative(TextAreaControl(input))

    fun focusNative(input: BrowserEditableControl) {
        if (!alive || !composeFocused) return
        // The first explicit focus request can itself give an embedded document focus.
        if (!input.element.nativeFocused() && input.element.isConnected && !input.disabled) focusWithoutScroll(input.element)
        if (input.element.nativeFocused()) {
            awaitingNativeMount = false
        } else if (composeFocused && focusFrame == null) {
            scheduleNativeFocus(input)
        }
    }

    private fun scheduleNativeFocus(input: BrowserEditableControl) {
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
            if (input.element.isConnected && !input.disabled && (!windowFocused || document.hasFocus()) &&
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
        automaticFrame = !explicit
        focusFrame = window.requestAnimationFrame {
            focusFrame = null
            automaticFrame = false
            request()
        }
    }

    fun release() {
        alive = false
        composing = false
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

internal fun sanitizeSingleLineText(text: String, cursor: Int): Pair<String, Int> {
    val safeCursor = cursor.coerceIn(0, text.length)
    if ('\n' !in text && '\r' !in text) return text to safeCursor
    var firstContent = 0
    while (firstContent < text.length && (text[firstContent] == '\n' || text[firstContent] == '\r')) {
        firstContent++
    }
    var lastContent = text.length
    while (lastContent > firstContent && (text[lastContent - 1] == '\n' || text[lastContent - 1] == '\r')) {
        lastContent--
    }
    if (firstContent >= lastContent) return "" to 0
    val result = StringBuilder(lastContent - firstContent)
    var newCursor = 0
    var pendingBreak = false
    for (index in firstContent until lastContent) {
        val character = text[index]
        if (character == '\n' || character == '\r') {
            if (index == safeCursor) newCursor = result.length
            pendingBreak = true
        } else {
            if (pendingBreak) {
                result.append(' ')
                pendingBreak = false
            }
            if (index == safeCursor) newCursor = result.length
            result.append(character)
        }
    }
    if (safeCursor >= lastContent) newCursor = result.length
    return result.toString() to newCursor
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
    js("input.getBoundingClientRect().width")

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

internal fun browserEditorFontEvents(): org.w3c.dom.events.EventTarget? = js(
    """(typeof document !== "undefined" && document.fonts && typeof document.fonts.addEventListener === "function") ? document.fonts : null""",
)

internal fun ensureBrowserEditorSelectionStyle(): Unit = js("""{
    if (document.getElementById("kodex-browser-editor-style")) return;
    const style = document.createElement("style");
    style.id = "kodex-browser-editor-style";
    style.textContent = ".kodex-browser-editor::selection { background: var(--kodex-sel-bg); color: var(--kodex-sel-fg); }";
    (document.head || document.documentElement).appendChild(style);
}""")

internal fun measureEditorHeight(input: HTMLTextAreaElement, cssWidth: Double): Double = js("""{
    // Textarea scrollHeight can include glyph ink beyond the last line box (e.g. 145px for six
    // 24px lines with the browser font fallback). Size and cap the editor by line boxes instead.
    const mirror = input.ownerDocument.createElement("div");
    mirror.style.cssText = input.style.cssText;
    mirror.style.setProperty("position", "fixed");
    mirror.style.setProperty("visibility", "hidden");
    mirror.style.setProperty("pointer-events", "none");
    mirror.style.setProperty("width", cssWidth + "px");
    mirror.style.setProperty("height", "auto");
    mirror.style.setProperty("overflow", "hidden");
    mirror.setAttribute("aria-hidden", "true");
    const text = input.value;
    // Keep a final empty line without adding a break opportunity to a nonempty final line.
    mirror.textContent = !text || text.endsWith("\n") ? text + "\u200b" : text;
    input.parentElement.appendChild(mirror);
    const height = mirror.getBoundingClientRect().height;
    mirror.remove();
    return height;
}""")

internal fun isComposingInputEvent(event: Event): Boolean =
    js("event != null && event.isComposing === true")

internal fun HTMLElement.nativeFocused(): Boolean = nativeInputFocused(this)

private fun editorMicrotask(action: () -> Unit): Unit = js("queueMicrotask(action)")

private fun nativeInputFocused(input: HTMLElement): Boolean =
    js("input.getRootNode().activeElement === input")

internal fun HTMLElement.focusCanvas() {
    if (document.hasFocus()) editorCanvas(this)?.let(::focusWithoutScroll)
}

private fun editorCanvas(input: HTMLElement): HTMLElement? = js("""{
    const find = root => {
        const direct = root.querySelector("canvas");
        if (direct) return direct;
        if (root.shadowRoot) {
            const own = find(root.shadowRoot);
            if (own) return own;
        }
        for (const node of root.querySelectorAll("*")) {
            if (node.shadowRoot) {
                const nested = find(node.shadowRoot);
                if (nested) return nested;
            }
        }
        return null;
    };
    for (let root = input.parentElement; root; root = root.parentElement) {
        const canvas = find(root);
        if (canvas) return canvas;
    }
    return null;
}""")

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
