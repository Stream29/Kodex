@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.viewinterop.HtmlElementView
import io.github.stream29.kodex.app.ui.browser.BrowserInputFontFamily
import io.github.stream29.kodex.app.ui.compose.LocalSceneFocusScope
import kotlinx.browser.document
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent

/** One native mount. The preview ViewModel owns the draft; the DOM owns selection, undo and scroll. */
internal class EnvironmentDocumentInput {
    var composing by mutableStateOf(false)
        private set

    private var element: HTMLTextAreaElement? = null
    private var latestRevision: Long? = null
    private var interruptedComposition = InterruptedComposition.None
    private var currentOnDraft: ((String) -> Long?)? = null
    private val readOnlyReprojection = ReadOnlyReprojection()

    private val compositionStart: (Event) -> Unit = {
        composing = true
        interruptedComposition = InterruptedComposition.None
    }
    private lateinit var compositionEnd: (Event) -> Unit

    fun mount(input: HTMLTextAreaElement, onDraft: (String) -> Long?, onBack: () -> (() -> Unit)?) {
        readOnlyReprojection.reset()
        element = input
        currentOnDraft = onDraft
        interruptedComposition = InterruptedComposition.None
        compositionEnd = {
            composing = false
            if (interruptedComposition == InterruptedComposition.AwaitingEnd) {
                interruptedComposition = InterruptedComposition.Ended
            }
            publish(onDraft, allowObscuredSync = interruptedComposition == InterruptedComposition.Ended)
        }
        input.addEventListener("compositionstart", compositionStart)
        input.addEventListener("compositionend", compositionEnd)
        input.oninput = { event ->
            val isComposing = isComposingInputEvent(event)
            if (!isComposing) {
                publish(
                    onDraft = onDraft,
                    allowObscuredSync = interruptedComposition == InterruptedComposition.Ended,
                )
            }
        }
        input.onkeydown = { event -> routeBack(event, onBack()) }
    }

    fun release(input: HTMLTextAreaElement) {
        if (element !== input) return
        input.removeEventListener("compositionstart", compositionStart)
        input.removeEventListener("compositionend", compositionEnd)
        input.oninput = null
        input.onkeydown = null
        element = null
        latestRevision = null
        composing = false
        interruptedComposition = InterruptedComposition.None
        currentOnDraft = null
        readOnlyReprojection.release()
    }

    /** Read in the click handler, before a Compose frame can overwrite or miss a native input. */
    fun committedText(): String? = element?.takeUnless { it.disabled || composing }?.value

    fun textForSave(): String? = if (element?.readOnly == false) committedText() else null

    fun lock() {
        val target = element ?: return
        target.readOnly = true
        readOnlyReprojection.onImperativeLock()
    }

    fun observeReadOnlyReprojection() = readOnlyReprojection.observe()

    fun reconcileReadOnlyReprojection(declarativeReadOnly: Boolean, liveReadOnly: Boolean) =
        readOnlyReprojection.sync(declarativeReadOnly, liveReadOnly)

    fun beforeDisable(temporaryObscure: Boolean) {
        if (!temporaryObscure) {
            interruptedComposition = InterruptedComposition.None
        } else if (composing) {
            interruptedComposition = InterruptedComposition.AwaitingEnd
        }
    }

    fun afterDisable() {
        if (composing && element?.disabled == true) {
            composing = false
        }
    }

    fun reconcileObscuredComposition(incomingRevision: Long) {
        val state = interruptedComposition
        if (state == InterruptedComposition.None) return
        if (latestRevision?.let { incomingRevision > it } == true) {
            interruptedComposition = InterruptedComposition.None
            return
        }
        when (state) {
            InterruptedComposition.None -> Unit
            InterruptedComposition.Ended -> {
                if (publish(currentOnDraft, allowObscuredSync = false)) {
                    interruptedComposition = InterruptedComposition.None
                }
            }
            InterruptedComposition.AwaitingEnd -> {
                // Empirical Chrome 159.0.8154.113 probe confirmed that when no compositionend
                // arrives, DOM .value still holds uncommitted preedit text; keep composing reset
                // without auto-dirtying the document.
                interruptedComposition = InterruptedComposition.None
            }
        }
    }

    private fun publish(onDraft: ((String) -> Long?)?, allowObscuredSync: Boolean = false): Boolean {
        val input = element ?: return false
        if (onDraft == null || input.readOnly || composing || (input.disabled && !allowObscuredSync)) return false
        val accepted = onDraft(input.value) ?: return false
        if (latestRevision?.let { accepted <= it } != true) latestRevision = accepted
        return true
    }

    fun project(text: String, revision: Long) {
        val input = element ?: return
        if (composing || latestRevision?.let { revision <= it } == true) return
        latestRevision = revision
        interruptedComposition = InterruptedComposition.None
        // An acknowledgment must not assign .value, which would reset native selection/undo.
        if (input.value != text) input.value = text
    }

    private fun routeBack(event: KeyboardEvent, back: (() -> Unit)?) {
        if (event.key != "Escape") return
        // The window Back adapter does not retain modifiers, repeat or IME information.
        event.stopPropagation()
        if (back == null || event.defaultPrevented || event.repeat || composing ||
            event.isComposing || event.keyCode == 229 || event.shiftKey || event.ctrlKey ||
            event.altKey || event.metaKey || element?.disabled != false
        ) return
        event.preventDefault()
        back()
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun BrowserEnvironmentDocumentEditor(
    input: EnvironmentDocumentInput,
    text: String,
    revision: Long,
    label: String,
    readOnly: Boolean,
    requestInitialFocus: Boolean,
    onInitialFocusConsumed: () -> Unit,
    onDraft: (String) -> Long?,
    onBack: () -> (() -> Unit)?,
    isReadOnly: () -> Boolean = { readOnly },
) {
    val latestDraft by rememberUpdatedState(onDraft)
    val latestBack by rememberUpdatedState(onBack)
    val obscured = isUiEditorObscured()
    val scene = LocalSceneFocusScope.current
    val bridge = remember(input, scene) { BrowserEditorBridge(scene) }
    val focus = remember(input) { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    // Re-run projection if an authoritative draft landed during native composition.
    input.composing
    DisposableEffect(scene) {
        if (scene != null) scene.editorCount++
        onDispose {
            if (scene != null) {
                scene.editorCount--
                if (bridge.composeFocused) scene.editorFocused = false
            }
        }
    }
    LaunchedEffect(requestInitialFocus, obscured) {
        if (requestInitialFocus && !obscured) {
            onInitialFocusConsumed()
            focus.requestFocus()
        }
    }
    HtmlElementView(
        modifier = Modifier.fillMaxSize().focusRequester(focus).onFocusChanged {
            if (scene != null && bridge.composeFocused != it.isFocused) {
                scene.editorFocused = it.isFocused
                if (it.isFocused) scene.host.advance()
            }
            bridge.composeFocus(it.isFocused)
        }.focusable(!obscured),
        factory = {
            ensureBrowserEditorSelectionStyle()
            (document.createElement("textarea") as HTMLTextAreaElement).apply {
                className = "kodex-browser-editor"
                setAttribute("data-kodex-environment-editor", "")
                style.cssText = "box-sizing:border-box;width:100%;height:100%;resize:none;" +
                    "font-size:14px;line-height:21px;padding:8px 10px;border:0;outline:none;" +
                    "overflow:auto;background:transparent;white-space:pre;"
                style.fontFamily = "monospace, $BrowserInputFontFamily"
                wrap = "off"
                spellcheck = false
                setAttribute("autocomplete", "off")
                setAttribute("autocapitalize", "off")
                input.mount(this, { latestDraft(it) }, { latestBack() })
                bridge.bindFocus { focused ->
                    if (focused && !disabled) bridge.focusNative(this)
                    else if (!focused) bridge.restoreCanvasAfterFocusChange(this)
                }
                onfocus = {
                    bridge.rememberCanvasForRelease(this)
                    if (!bridge.composeFocused) focus.requestFocus()
                }
                onblur = { bridge.nativeBlur(this) { focusManager.clearFocus() } }
            }
        },
        update = { textarea ->
            if (obscured) bridge.deactivate()
            input.observeReadOnlyReprojection()
            val liveLocked = readOnly || isReadOnly()
            configureBrowserEditorInteraction(
                input = textarea,
                enabled = true,
                obscured = obscured,
                onBeforeDisable = input::beforeDisable,
                onAfterDisable = input::afterDisable,
            )
            textarea.readOnly = liveLocked
            input.reconcileReadOnlyReprojection(declarativeReadOnly = readOnly, liveReadOnly = liveLocked)
            if (!obscured && !liveLocked) {
                input.reconcileObscuredComposition(incomingRevision = revision)
            }
            textarea.setAttribute("aria-label", label)
            textarea.style.color = colors.onSurface.css()
            textarea.style.setProperty("caret-color", colors.primary.css())
            textarea.style.setProperty("color-scheme", if (colors.surface.luminance() < 0.5f) "dark" else "light")
            textarea.style.setProperty("scrollbar-color", "${colors.outlineVariant.css()} transparent")
            textarea.style.setProperty("--kodex-sel-bg", colors.primaryContainer.css())
            textarea.style.setProperty("--kodex-sel-fg", colors.onPrimaryContainer.css())
            if (!input.composing) input.project(text, revision)
            bridge.focus(textarea, requested = false)
        },
        onRelease = { textarea ->
            textarea.onfocus = null
            textarea.onblur = null
            input.release(textarea)
            bridge.release()
        },
    )
}
