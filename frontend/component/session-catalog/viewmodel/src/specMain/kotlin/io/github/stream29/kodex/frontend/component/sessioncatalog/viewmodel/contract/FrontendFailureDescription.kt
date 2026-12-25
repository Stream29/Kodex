package io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract

import io.github.stream29.kodex.backend.http.BusinessCallException

/** Format a non-credential operation failure without discarding nested causes. */
public fun describeFrontendFailure(failure: Throwable): String = buildString {
    val seen = mutableListOf<Throwable>()
    fun appendFailure(current: Throwable, prefix: String, alreadyFormatted: Boolean = false) {
        if (seen.any { it === current }) return
        seen += current
        if (!alreadyFormatted) append(prefix).append(current)
        // BusinessCallException already formats the cause chain, but not suppressed diagnostics.
        current.cause?.let { appendFailure(it, "; caused by ", alreadyFormatted || current is BusinessCallException) }
        for (suppressed in current.suppressedExceptions) appendFailure(suppressed, "; suppressed: ")
    }
    appendFailure(failure, "")
}
