@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, androidx.compose.ui.InternalComposeUiApi::class)

package io.github.stream29.kodex.app.web.renderer.ui

import androidx.compose.runtime.*
import androidx.compose.ui.window.LocalActiveClipEventsTarget
import io.github.stream29.kodex.app.ui.compose.SceneFocusHost
import io.github.stream29.kodex.app.ui.compose.SceneFocusScope
import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.EventTarget
import org.w3c.dom.events.KeyboardEvent
import kotlin.js.JsAny
import kotlin.js.js

internal val LocalBrowserFocusHost = staticCompositionLocalOf<BrowserFocusHost?> { null }

@Composable
public actual fun WithBrowserViewportFocusHost(containerElementId: String, content: @Composable () -> Unit) {
    val container = requireNotNull(document.getElementById(containerElementId) as? HTMLElement)
    WithBrowserFocusHost(container, content)
}

@Composable
internal fun WithBrowserFocusHost(container: HTMLElement, content: @Composable () -> Unit) {
    val clipTarget = LocalActiveClipEventsTarget.current
    val host = remember(container, clipTarget) { BrowserFocusHost(container, clipTarget) }
    DisposableEffect(host) {
        host.mount()
        onDispose { host.close() }
    }
    CompositionLocalProvider(LocalBrowserFocusHost provides host, content = content)
}

internal class BrowserFocusHost(
    private val container: HTMLElement,
    private val clipTarget: () -> HTMLElement?,
) {
    val scenes = SceneFocusHost(this)
    val revocationGeneration get() = scenes.revocationGeneration
    val viewportReady get() = canvas?.isConnected == true && viewportAdmitted(container)

    fun inApp(active: HTMLElement?): Boolean {
        if (active == null || escapedToPage(active)) return true
        val target = canvas ?: return false
        return active === target || isBrowserEditor(container, target, active) || isPrivateInput(target, active, clipTarget())
    }
    var hostAllowsProjection by mutableStateOf(false)
        private set
    var allowsRecovery by mutableStateOf(false)
        private set
    private var canvas: HTMLElement? = null
    private var shadow: EventTarget? = null
    private var backing: HTMLElement? = null
    private var backingScene: SceneFocusScope? = null
    private var backingRevocation = 0L
    private var observer: JsAny? = null
    private var frame: Int? = null
    private val refresh: (Event) -> Unit = { sync() }
    private val blur: (Event) -> Unit = {
        BrowserWorkspaceInteractionTracker.setComposing(this, false)
        scenes.revoke()
        allowsRecovery = false
        hostAllowsProjection = false
    }
    private val admit: (Event) -> Unit = { sync(returnToCanvas = true) }
    private val input: (Event) -> Unit = { scenes.advance() }
    private val onShadowCompositionStart: (Event) -> Unit = { event ->
        val target = canvas
        val origin = eventOrigin(event)
        if (target != null && origin != null && isPrivateInput(target, origin, clipTarget())) {
            BrowserWorkspaceInteractionTracker.setComposing(this, true)
        }
    }
    private val onShadowCompositionEnd: (Event) -> Unit = { event ->
        val target = canvas
        val origin = eventOrigin(event)
        BrowserWorkspaceInteractionTracker.setComposing(this, false)
        if (target != null && origin != null && isPrivateInput(target, origin, clipTarget())) {
            BrowserWorkspaceInteractionTracker.markEditActivity()
        }
    }
    private val onShadowPrivateEdit: (Event) -> Unit = { event ->
        val target = canvas
        val origin = eventOrigin(event)
        if (target != null && origin != null && isPrivateInput(target, origin, clipTarget())) {
            BrowserWorkspaceInteractionTracker.markEditActivity()
        }
    }
    private val onCanvasKey: (Event) -> Unit = { navigate(it as KeyboardEvent, escaped = false) }
    private val onWindowKey: (Event) -> Unit = {
        scenes.advance()
        navigate(it as KeyboardEvent, escaped = true)
    }

    fun mount() {
        if (!attachCanvas()) {
            frame = window.requestAnimationFrame {
                frame = null
                attachCanvas()
            }
        }
    }

    private fun attachCanvas(): Boolean {
        val target = viewportCanvas(container) ?: return false
        canvas = target
        shadow = shadowRootOf(target)
        shadow?.addEventListener("focusin", refresh)
        shadow?.addEventListener("focusout", refresh)
        shadow?.addEventListener("compositionstart", onShadowCompositionStart)
        shadow?.addEventListener("compositionend", onShadowCompositionEnd)
        shadow?.addEventListener("beforeinput", onShadowPrivateEdit)
        shadow?.addEventListener("input", onShadowPrivateEdit)
        document.addEventListener("focusin", refresh)
        document.addEventListener("focusout", refresh)
        document.addEventListener("visibilitychange", refresh)
        window.addEventListener("focus", refresh)
        window.addEventListener("blur", blur)
        window.addEventListener("pageshow", refresh)
        window.addEventListener("kodex-app-admitted", admit)
        window.addEventListener("pointerdown", input, true)
        window.addEventListener("keydown", onWindowKey, true)
        target.addEventListener("keydown", onCanvasKey, true)
        observer = observeViewport(container, target) { sync() }
        sync(returnToCanvas = true)
        return true
    }

    fun close() {
        frame?.let(window::cancelAnimationFrame)
        frame = null
        observer?.let(::stopObserving)
        observer = null
        shadow?.removeEventListener("focusin", refresh)
        shadow?.removeEventListener("focusout", refresh)
        shadow?.removeEventListener("compositionstart", onShadowCompositionStart)
        shadow?.removeEventListener("compositionend", onShadowCompositionEnd)
        shadow?.removeEventListener("beforeinput", onShadowPrivateEdit)
        shadow?.removeEventListener("input", onShadowPrivateEdit)
        BrowserWorkspaceInteractionTracker.setComposing(this, false)
        document.removeEventListener("focusin", refresh)
        document.removeEventListener("focusout", refresh)
        document.removeEventListener("visibilitychange", refresh)
        window.removeEventListener("focus", refresh)
        window.removeEventListener("blur", blur)
        window.removeEventListener("pageshow", refresh)
        window.removeEventListener("kodex-app-admitted", admit)
        window.removeEventListener("pointerdown", input, true)
        window.removeEventListener("keydown", onWindowKey, true)
        canvas?.removeEventListener("keydown", onCanvasKey, true)
        shadow = null
        backing = null
        backingScene = null
        scenes.revoke()
        allowsRecovery = false
        hostAllowsProjection = false
        canvas = null
    }

    private fun sync(returnToCanvas: Boolean = false) {
        val target = canvas ?: return
        val admitted = viewportReady
        var active = deepActiveElement()
        val scene = scenes.top
        val detached = backing?.isConnected == false && scene === backingScene && scene?.isTop == true &&
            scene.enabled && !scene.editorFocused && revocationGeneration == backingRevocation
        if (admitted && (returnToCanvas || detached) && escapedToPage(active)) {
            backing = null
            focusWithoutScroll(target)
            active = deepActiveElement()
        }
        val editor = active != null && isBrowserEditor(container, target, active)
        val privateInput = !editor && active != null && active !== target &&
            isPrivateInput(target, active, clipTarget())
        // focusout may arrive before remove(); retain the old input across that brief body gap.
        if (!admitted || active != null && active !== target && !editor && !privateInput && !escapedToPage(active)) {
            scenes.revoke()
        }
        if (privateInput && backing !== active) {
            backing = active
            backingScene = scene
            backingRevocation = revocationGeneration
        } else if (!privateInput && !escapedToPage(active)) {
            BrowserWorkspaceInteractionTracker.setComposing(this, false)
            backing = null
            backingScene = null
        }
        allowsRecovery = admitted && active === target
        hostAllowsProjection = allowsRecovery || admitted && (editor || privateInput)
    }

    fun relinquishFrame(frame: HTMLElement) {
        val target = canvas ?: return
        if (deepActiveElement() === frame && target.isConnected && viewportAdmitted(container)) {
            focusWithoutScroll(target)
        }
    }

    private fun navigate(event: KeyboardEvent, escaped: Boolean) {
        val target = canvas ?: return
        if (event.defaultPrevented || event.isComposing || event.keyCode == 229 ||
            event.ctrlKey || event.altKey || event.metaKey
        ) return
        val scene = scenes.top ?: return
        when (event.key) {
            "Tab" -> Unit
            "ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown" ->
                if (event.shiftKey || scene.deferEmptyArrowsToMenu) return
            else -> return
        }
        val source = eventOrigin(event) ?: return
        if (escaped) {
            if (!escapedToPage(source) || !escapedToPage(deepActiveElement())) return
        } else if (source !== target || deepActiveElement() !== target || scene.hasFocus) return
        if (!scene.hasSafeAnchor || !target.isConnected || !viewportAdmitted(container)) return
        sync(returnToCanvas = escaped)
        if (allowsRecovery && scene.focusSafeAnchor(allowOccupied = escaped)) {
            event.preventDefault()
            event.stopImmediatePropagation()
        }
    }
}

internal fun deepActiveElement(): HTMLElement? = js("""{
    let active = document.activeElement;
    while (active && active.shadowRoot && active.shadowRoot.activeElement) {
        active = active.shadowRoot.activeElement;
    }
    return active;
}""")

internal fun focusWithoutScroll(element: HTMLElement): Unit = js("element.focus({preventScroll: true})")

private fun viewportCanvas(container: HTMLElement): HTMLElement? = js("""{
    if (container.shadowRoot) return container.shadowRoot.querySelector('canvas');
    for (const node of container.querySelectorAll('div')) {
        if (!node.shadowRoot) continue;
        const canvas = node.shadowRoot.querySelector('canvas');
        if (canvas) return canvas;
    }
    return container.querySelector('canvas');
}""")

private fun shadowRootOf(canvas: HTMLElement): EventTarget? =
    js("canvas.getRootNode() instanceof ShadowRoot ? canvas.getRootNode() : null")

internal fun escapedToPage(active: HTMLElement?): Boolean =
    js("active === document.body || active === document.documentElement")

private fun eventOrigin(event: Event): HTMLElement? = js("event.composedPath()[0] || null")

private fun viewportAdmitted(container: HTMLElement): Boolean = js("""{
    if (document.hidden || !document.hasFocus() || !container.isConnected ||
        container.closest('[hidden],[inert]')) return false;
    for (const id of ['kodex-gate', 'kodex-renderer-recovery', 'kodex-bfcache-veil']) {
        const overlay = document.getElementById(id);
        if (overlay && !overlay.hidden) return false;
    }
    return true;
}""")

private fun isBrowserEditor(container: HTMLElement, canvas: HTMLElement, active: HTMLElement): Boolean = js("""{
    const root = canvas.getRootNode();
    return active.matches('.kodex-browser-editor') && (container.contains(active) || (!!root.host && root.contains(active)));
}""")

private fun isPrivateInput(canvas: HTMLElement, active: HTMLElement, clip: HTMLElement?): Boolean =
    js("active.getRootNode() === canvas.getRootNode() && active === clip && active.matches('input,textarea')")

private fun observeViewport(container: HTMLElement, canvas: HTMLElement, refresh: () -> Unit): JsAny = js("""{
    const observer = new MutationObserver(() => refresh());
    const flags = {attributeFilter: ['hidden', 'inert']};
    observer.observe(container, flags);
    for (const id of ['kodex-gate', 'kodex-renderer-recovery', 'kodex-bfcache-veil']) {
        const overlay = document.getElementById(id);
        if (overlay) observer.observe(overlay, flags);
    }
    const root = canvas.getRootNode();
    if (root.host) observer.observe(root, {childList: true, subtree: true});
    return observer;
}""")

private fun stopObserving(observer: JsAny): Unit = js("observer.disconnect()")
