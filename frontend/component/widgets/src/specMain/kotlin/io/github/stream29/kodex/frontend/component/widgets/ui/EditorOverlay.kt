package io.github.stream29.kodex.frontend.component.widgets.ui

import androidx.compose.runtime.Composable

/**
 * Visual stacking stratum for [UiEditorOverlay], ordered from lowest to highest above the base
 * surface.
 */
public enum class UiEditorOverlayStratum {
    Drawer,
    EnlargedPreview,
    Modal,
}

/**
 * Marks the content of a renderer overlay, including nested dialogs and popup menus.
 * Browser editors below a higher stratum or a later overlay in the same stratum remain mounted
 * but are hidden and cannot accept input or focus.
 * This is a renderer-local stacking boundary, not a ViewModel or application popup owner.
 */
@Composable
public expect fun UiEditorOverlay(
    stratum: UiEditorOverlayStratum = UiEditorOverlayStratum.Modal,
    content: @Composable () -> Unit,
): Unit

/** Renderer-surface overlay scope. It does not create or dispose any business child. */
@Composable
public expect fun WithUiEditorSurface(content: @Composable () -> Unit): Unit

/** True only for an editor below a mounted overlay in this exact renderer surface. */
@Composable
public expect fun isUiEditorObscured(): Boolean
