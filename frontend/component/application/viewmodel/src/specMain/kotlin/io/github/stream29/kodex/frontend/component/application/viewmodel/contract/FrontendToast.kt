@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.TimeSource

public enum class FrontendToastSeverity { Info, Warning, Error }

public data class FrontendToast(
    public val id: Long,
    public val message: String,
    public val severity: FrontendToastSeverity,
    public val persistent: Boolean,
)

/** Optional capability of the operation failure callback for the distinct archive-and-close intent. */
public interface ArchiveAndCloseFailureReporter {
    public fun reportArchiveAndCloseFailure(error: Throwable)
}

/** Non-modal notices for a single frontend lifetime. Dismissal never changes domain state. */
public expect class FrontendToastHost(scope: CoroutineScope, clock: TimeSource = TimeSource.Monotonic) {
    public val toasts: StateFlow<List<FrontendToast>>
    public fun dismissToast(id: Long)

    /** Updates or silently removes one ongoing notice without throttling its status changes. */
    public fun updatePersistent(key: String, message: String?, severity: FrontendToastSeverity)

    /** Compare immutable operation keys exactly, in a namespace separate from normalized strings. */
    public fun showOperationError(message: String, key: Any)

    /** [key] is diagnostic identity, independent of display text and per-request identifiers. */
    public fun show(
        message: String,
        severity: FrontendToastSeverity,
        persistent: Boolean = false,
        key: String = message,
    )
}
