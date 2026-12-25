package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.ImageBitmap
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DocumentPreviewMode
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileKind
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileLoadState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileLocation
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentHtmlBundleState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentPreviewState
import io.github.stream29.kodex.cli.settings.ToolWindowId

internal class GraphicalRootOwnerKey(private val owner: Any?) {
    override fun equals(other: Any?): Boolean = other is GraphicalRootOwnerKey && other.owner === owner
    override fun hashCode(): Int = 0
}

internal enum class PreviewMediaKind {
    MarkdownRender,
    DirectImage,
}

internal sealed interface EnlargedPreviewOrigin {
    data class Conversation(val tabOwner: GraphicalRootOwnerKey) : EnlargedPreviewOrigin

    data class Preview(
        val vmOwner: GraphicalRootOwnerKey,
        val location: EnvironmentFileLocation,
        val activation: Long,
        val contentKind: PreviewMediaKind,
    ) : EnlargedPreviewOrigin
}

internal sealed interface EnlargedImageAction {
    val label: String

    data class OpenFile(
        override val label: String,
        val location: EnvironmentFileLocation,
        val htmlBundleRoot: String?,
    ) : EnlargedImageAction

    data class OpenExternalUrl(
        override val label: String,
        val url: String,
    ) : EnlargedImageAction
}

internal sealed interface EnlargedPreview
internal object EnlargedHtml : EnlargedPreview

internal sealed interface EnlargedMedia : EnlargedPreview {
    val origin: EnlargedPreviewOrigin
    val triggerFocus: FocusRequester
    var needsFocus: Boolean
    fun dismiss()
}

internal val LocalEnlargeMermaid = compositionLocalOf<((String, FocusRequester) -> Unit)?> { null }
internal val LocalEnlargeImage =
    compositionLocalOf<((ImageBitmap, String, List<EnlargedImageAction>, FocusRequester) -> Unit)?> { null }

internal fun EnvironmentPreviewState.isSavingOrReconciling(): Boolean {
    val edit = (this as? EnvironmentPreviewState.File)?.editSession ?: return false
    return edit.isBusy
}

internal data class EnlargedPreviewHostSnapshot(
    val popupClosed: Boolean,
    val menuClosed: Boolean,
    val pendingPreviewReplacement: Boolean,
    val sceneIsTop: Boolean,
    val selectedTabOwner: GraphicalRootOwnerKey?,
    val previewVmOwner: GraphicalRootOwnerKey?,
    val activeRightTool: ToolWindowId?,
    val rightShown: Boolean,
    val previewFile: EnvironmentPreviewState.File?,
    val previewActivation: Long?,
) {
    val overlayInteractive: Boolean
        get() = popupClosed && menuClosed && !pendingPreviewReplacement && sceneIsTop

    val htmlPreviewShown: Boolean
        get() = rightShown &&
            activeRightTool == ToolWindowId.Preview &&
            previewFile?.documentMode == DocumentPreviewMode.Render &&
            previewFile.htmlBundleState is EnvironmentHtmlBundleState.Loaded

    val enlargedHtml: Boolean
        get() = htmlPreviewShown && previewFile?.expandedInApp == true
}

/**
 * One-shot focus restoration request held by the workspace root.
 * Stores only origin metadata, trigger anchor, host reference, and generations (never viewer or bitmap).
 */
internal data class EnlargedPreviewFocusRestoreRequest(
    val requestGeneration: Long,
    val origin: EnlargedPreviewOrigin,
    val triggerFocus: FocusRequester,
    val focusHost: Any?,
    val requireBrowserFocusHost: Boolean,
    val sceneGeneration: Long?,
)

internal enum class EnlargedPreviewRestoreOutcome {
    Skipped,
    ExactTrigger,
    FallbackPreviewRail,
    FallbackConversation,
}

/**
 * Workspace-scoped single-slot controller for enlarged previews.
 * Keeps `|E| <= 1` with orthogonal admission, survival, and focus-restoration predicates.
 */
internal class EnlargedPreviewController {
    var media by mutableStateOf<EnlargedMedia?>(null)
        private set
    var pendingRestore by mutableStateOf<EnlargedPreviewFocusRestoreRequest?>(null)
        private set
    private var nextRequestGeneration = 0L

    fun canRemainOpen(origin: EnlargedPreviewOrigin, snapshot: EnlargedPreviewHostSnapshot): Boolean =
        when (origin) {
            is EnlargedPreviewOrigin.Conversation ->
                snapshot.selectedTabOwner != null && snapshot.selectedTabOwner == origin.tabOwner
            is EnlargedPreviewOrigin.Preview -> {
                val file = snapshot.previewFile
                val loadedKind = (file?.loadState as? EnvironmentFileLoadState.Loaded)?.payload?.kind
                snapshot.previewVmOwner != null &&
                    snapshot.previewVmOwner == origin.vmOwner &&
                    snapshot.activeRightTool == ToolWindowId.Preview &&
                    file != null &&
                    file.location == origin.location &&
                    file.editSession == null &&
                    when (origin.contentKind) {
                        PreviewMediaKind.MarkdownRender ->
                            file.documentMode == DocumentPreviewMode.Render &&
                                (loadedKind == null || loadedKind == EnvironmentFileKind.Markdown)
                        PreviewMediaKind.DirectImage ->
                            loadedKind == null || loadedKind == EnvironmentFileKind.Image
                    }
            }
        }

    fun canRestoreExactTrigger(origin: EnlargedPreviewOrigin, snapshot: EnlargedPreviewHostSnapshot): Boolean {
        if (!canRemainOpen(origin, snapshot)) return false
        return when (origin) {
            is EnlargedPreviewOrigin.Conversation -> true
            is EnlargedPreviewOrigin.Preview -> snapshot.previewActivation == origin.activation
        }
    }

    fun validMedia(snapshot: EnlargedPreviewHostSnapshot): EnlargedMedia? {
        if (snapshot.enlargedHtml) return null
        val current = media ?: return null
        return current.takeIf { canRemainOpen(it.origin, snapshot) }
    }

    fun activePreview(snapshot: EnlargedPreviewHostSnapshot): EnlargedPreview? =
        if (snapshot.enlargedHtml) EnlargedHtml else validMedia(snapshot)

    fun canOpen(
        origin: EnlargedPreviewOrigin,
        snapshot: EnlargedPreviewHostSnapshot,
        expectedLoadState: EnvironmentFileLoadState? = null,
    ): Boolean {
        if (!snapshot.overlayInteractive) return false
        if (activePreview(snapshot) != null) return false
        return when (origin) {
            is EnlargedPreviewOrigin.Conversation ->
                snapshot.selectedTabOwner != null && snapshot.selectedTabOwner == origin.tabOwner
            is EnlargedPreviewOrigin.Preview -> {
                val file = snapshot.previewFile ?: return false
                val loadedKind = (file.loadState as? EnvironmentFileLoadState.Loaded)?.payload?.kind
                snapshot.previewVmOwner != null &&
                    snapshot.previewVmOwner == origin.vmOwner &&
                    snapshot.rightShown &&
                    snapshot.activeRightTool == ToolWindowId.Preview &&
                    file.location == origin.location &&
                    file.editSession == null &&
                    snapshot.previewActivation == origin.activation &&
                    file.loadState === expectedLoadState &&
                    when (origin.contentKind) {
                        PreviewMediaKind.MarkdownRender ->
                            file.documentMode == DocumentPreviewMode.Render &&
                                loadedKind == EnvironmentFileKind.Markdown
                        PreviewMediaKind.DirectImage ->
                            loadedKind == EnvironmentFileKind.Image
                    }
            }
        }
    }

    fun reconcile(snapshot: EnlargedPreviewHostSnapshot): EnlargedPreview? {
        val current = media
        if (current != null && (snapshot.enlargedHtml || !canRemainOpen(current.origin, snapshot))) {
            current.dismiss()
            media = null
            cancelPendingRestore()
        }
        return activePreview(snapshot)
    }

    fun open(
        origin: EnlargedPreviewOrigin,
        snapshot: EnlargedPreviewHostSnapshot,
        expectedLoadState: EnvironmentFileLoadState? = null,
        create: () -> EnlargedMedia?,
    ): Boolean {
        reconcile(snapshot)
        if (!canOpen(origin, snapshot, expectedLoadState)) return false
        val created = create() ?: return false
        cancelPendingRestore()
        media = created
        return true
    }

    fun close(
        expected: EnlargedMedia,
        snapshot: EnlargedPreviewHostSnapshot,
        restoreFocus: Boolean,
        requireBrowserFocusHost: Boolean = false,
        captureFocusHost: () -> Any? = { null },
        captureSceneGeneration: () -> Long? = { null },
    ): Boolean {
        reconcile(snapshot)
        if (media !== expected || !snapshot.overlayInteractive) return false
        val origin = expected.origin
        val triggerFocus = expected.triggerFocus
        expected.dismiss()
        media = null
        cancelPendingRestore()
        if (restoreFocus) {
            val capturedHost = if (requireBrowserFocusHost) {
                captureFocusHost() ?: return true
            } else {
                null
            }
            val generation = ++nextRequestGeneration
            pendingRestore = EnlargedPreviewFocusRestoreRequest(
                requestGeneration = generation,
                origin = origin,
                triggerFocus = triggerFocus,
                focusHost = capturedHost,
                requireBrowserFocusHost = requireBrowserFocusHost,
                sceneGeneration = captureSceneGeneration(),
            )
        }
        return true
    }

    fun consumeRestorePlan(
        request: EnlargedPreviewFocusRestoreRequest,
        snapshot: EnlargedPreviewHostSnapshot,
        currentSceneGeneration: Long?,
        sceneHasFocus: Boolean,
        currentFocusHost: () -> Any? = { null },
        browserHostAllowsRecovery: Boolean = true,
    ): EnlargedPreviewRestoreOutcome {
        if (pendingRestore !== request) return EnlargedPreviewRestoreOutcome.Skipped
        pendingRestore = null
        if (!snapshot.overlayInteractive) return EnlargedPreviewRestoreOutcome.Skipped
        if (activePreview(snapshot) != null || media != null) return EnlargedPreviewRestoreOutcome.Skipped
        if (sceneHasFocus) return EnlargedPreviewRestoreOutcome.Skipped
        if (request.sceneGeneration != null && currentSceneGeneration != request.sceneGeneration) {
            return EnlargedPreviewRestoreOutcome.Skipped
        }
        if (request.requireBrowserFocusHost) {
            if (!browserHostAllowsRecovery) return EnlargedPreviewRestoreOutcome.Skipped
            if (currentFocusHost() !== request.focusHost) return EnlargedPreviewRestoreOutcome.Skipped
        }
        if (!canRemainOpen(request.origin, snapshot)) return EnlargedPreviewRestoreOutcome.Skipped
        return if (canRestoreExactTrigger(request.origin, snapshot)) {
            EnlargedPreviewRestoreOutcome.ExactTrigger
        } else {
            when (request.origin) {
                is EnlargedPreviewOrigin.Preview -> EnlargedPreviewRestoreOutcome.FallbackPreviewRail
                is EnlargedPreviewOrigin.Conversation -> EnlargedPreviewRestoreOutcome.FallbackConversation
            }
        }
    }

    fun cancelPendingRestore() {
        nextRequestGeneration++
        pendingRestore = null
    }

    fun dispose() {
        media?.dismiss()
        media = null
        cancelPendingRestore()
    }
}
