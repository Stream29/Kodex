@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web.renderer.ui

import io.github.stream29.kodex.app.ui.compose.SceneFocusScope

internal object BrowserWorkspaceInteractionTracker {
    private val activeCompositions = mutableSetOf<Any>()
    private val activeModalScopes = mutableSetOf<SceneFocusScope>()
    private var lastEditMonotonicMs: Double? = null

    fun setComposing(owner: Any, active: Boolean) {
        if (active) {
            activeCompositions.add(owner)
            markEditActivity()
        } else {
            activeCompositions.remove(owner)
        }
    }

    fun markEditActivity() {
        lastEditMonotonicMs = browserMonotonicNowMs()
    }

    fun syncModalScope(scope: SceneFocusScope, attached: Boolean) {
        if (!scope.root && attached && scope.enabled) {
            activeModalScopes.add(scope)
        } else {
            activeModalScopes.remove(scope)
        }
    }

    fun snapshot(): BrowserWorkspaceInteractionSnapshot {
        val elapsed = lastEditMonotonicMs?.let { last ->
            val delta = browserMonotonicNowMs() - last
            if (delta.isFinite() && delta >= 0.0) delta else 0.0
        }
        return BrowserWorkspaceInteractionSnapshot(
            hasActiveImeComposition = activeCompositions.isNotEmpty(),
            msSinceLastEditActivity = elapsed,
            hasActiveModalOverlay = activeModalScopes.any { it.enabled },
        )
    }
}

public actual fun readBrowserWorkspaceInteractionSnapshot(): BrowserWorkspaceInteractionSnapshot =
    BrowserWorkspaceInteractionTracker.snapshot()

private fun browserMonotonicNowMs(): Double {
    val perf = BrowserGlobal.performance
    return if (perf != null && perf.nowRef is JsFunctionClass) perf.now() else JsDateGlobal.now()
}
