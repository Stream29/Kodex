@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web.renderer.ui

import io.github.stream29.kodex.frontend.component.widgets.ui.isUiEditorObscured

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import io.github.stream29.kodex.app.ui.browser.BrowserInputFontFamily
import kotlinx.browser.document
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement

/** One native mount. The preview ViewModel owns the draft; the DOM owns selection, undo and scroll. */
internal class EnvironmentDocumentInput {
    var composing by mutableStateOf(false)
        private set

    private var element: HTMLTextAreaElement? = null
    private var latestRevision: Long? = null
    private var interruptedComposition = InterruptedComposition.None
    private var currentOnDraft: ((String) -> Long?)? = null
    private val readOnlyReprojection = ReadOnlyReprojection()

    fun startComposition() {
        composing = true
        interruptedComposition = InterruptedComposition.None
        BrowserWorkspaceInteractionTracker.setComposing(this, true)
    }

    fun endComposition() {
        composing = false
        BrowserWorkspaceInteractionTracker.setComposing(this, false)
        BrowserWorkspaceInteractionTracker.markEditActivity()
        if (interruptedComposition == InterruptedComposition.AwaitingEnd) {
            interruptedComposition = InterruptedComposition.Ended
        }
        publish(allowObscuredSync = interruptedComposition == InterruptedComposition.Ended)
    }

    fun mount(input: HTMLTextAreaElement, onDraft: (String) -> Long?) {
        readOnlyReprojection.reset()
        element = input
        currentOnDraft = onDraft
        interruptedComposition = InterruptedComposition.None
        input.oninput = { event ->
            BrowserWorkspaceInteractionTracker.markEditActivity()
            if (!isComposingInputEvent(event)) {
                publish(allowObscuredSync = interruptedComposition == InterruptedComposition.Ended)
            }
        }
    }

    fun release(input: HTMLElement) {
        if (element !== input) return
        element = null
        latestRevision = null
        composing = false
        BrowserWorkspaceInteractionTracker.setComposing(this, false)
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
            BrowserWorkspaceInteractionTracker.setComposing(this, false)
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
                if (publish(allowObscuredSync = false)) {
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

    private fun publish(allowObscuredSync: Boolean): Boolean {
        val input = element ?: return false
        val onDraft = currentOnDraft ?: return false
        if (input.readOnly || composing || (input.disabled && !allowObscuredSync)) return false
        val accepted = onDraft(input.value) ?: return false
        BrowserWorkspaceInteractionTracker.markEditActivity()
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
}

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
    val interactive by rememberUpdatedState(!obscured)
    val bridge = rememberBrowserEditorBridge(input)
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(bridge, requestInitialFocus, obscured) {
        if (requestInitialFocus && !obscured) {
            onInitialFocusConsumed()
            bridge.requester.requestFocus()
        }
    }
    bridge.NativeView(
        modifier = Modifier.fillMaxSize().browserEditorFocus(bridge, !obscured),
        factory = {
            val control = TextAreaControl(document.createElement("textarea") as HTMLTextAreaElement)
            control.element.apply {
                setAttribute("data-kodex-environment-editor", "")
                style.cssText = "box-sizing:border-box;width:100%;height:100%;resize:none;" +
                    "font-size:14px;line-height:21px;padding:8px 10px;border:0;outline:none;" +
                    "overflow:auto;background:transparent;white-space:pre;"
                style.fontFamily = "monospace, $BrowserInputFontFamily"
                wrap = "off"
                input.mount(this) { latestDraft(it) }
                bridge.mount(
                    control,
                    interactive = { interactive },
                    onCompositionStart = { input.startComposition() },
                    onCompositionEnd = { input.endComposition() },
                )
                onkeydown = { event ->
                    bridge.routeNavigation(event, control, interactive, input.composing, latestBack)
                }
            }
        },
        update = { control ->
            if (obscured) bridge.deactivate()
            input.observeReadOnlyReprojection()
            val liveLocked = readOnly || isReadOnly()
            control.configureInteraction(
                label = label,
                colors = colors,
                enabled = true,
                obscured = obscured,
                onBeforeDisable = input::beforeDisable,
                onAfterDisable = input::afterDisable,
            )
            control.readOnly = liveLocked
            input.reconcileReadOnlyReprojection(declarativeReadOnly = readOnly, liveReadOnly = liveLocked)
            if (!obscured && !liveLocked) {
                input.reconcileObscuredComposition(incomingRevision = revision)
            }
            // Re-run projection if an authoritative draft landed during native composition.
            if (!input.composing) input.project(text, revision)
            bridge.focus(control, requested = false)
        },
        onRelease = input::release,
    )
}
