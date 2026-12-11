package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.formatBusinessCallFailureMessage

internal fun Throwable.findBusinessCall(): BusinessCallException? {
    val seen = mutableListOf<Throwable>()
    fun find(error: Throwable): BusinessCallException? {
        if (seen.any { it === error }) return null
        if (error is BusinessCallException) return error
        seen += error
        return error.cause?.let(::find) ?: error.suppressedExceptions.firstNotNullOfOrNull(::find)
    }
    return find(this)
}

/** Preserve local cause chains without repeating the diagnostics already formatted by RPC. */
internal fun Throwable.frontendDiagnostic(): String = buildString {
    val seen = mutableListOf<Throwable>()
    fun appendFailure(error: Throwable, relation: String) {
        if (seen.any { it === error }) return
        seen += error
        append(relation)
        append(error.toString())
        if (error is BusinessCallException && error.failure !is BusinessCallFailure.Reported) {
            error.reportedError?.let {
                append("; backend response: ").append(formatBusinessCallFailureMessage(BusinessCallFailure.Reported(it)))
            }
        }
        error.suppressedExceptions.forEach {
            appendFailure(it, "; suppressed: ")
        }
        if (error !is BusinessCallException) error.cause?.let { appendFailure(it, "; caused by ") }
    }
    appendFailure(this@frontendDiagnostic, "")
}
