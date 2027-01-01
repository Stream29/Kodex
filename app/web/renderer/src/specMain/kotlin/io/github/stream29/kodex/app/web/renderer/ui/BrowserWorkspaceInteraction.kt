package io.github.stream29.kodex.app.web.renderer.ui

/**
 * Synchronous snapshot of browser-local UI interaction blockers for auto-reload safety.
 * Exposes only blocking state flags and elapsed quiet duration; never collects editor text or secrets.
 */
public data class BrowserWorkspaceInteractionSnapshot(
    public val hasActiveImeComposition: Boolean,
    public val msSinceLastEditActivity: Double?,
    public val hasActiveModalOverlay: Boolean,
)

/** Synchronously reads current browser-local editing, IME composition, and modal overlay blockers. */
public expect fun readBrowserWorkspaceInteractionSnapshot(): BrowserWorkspaceInteractionSnapshot
