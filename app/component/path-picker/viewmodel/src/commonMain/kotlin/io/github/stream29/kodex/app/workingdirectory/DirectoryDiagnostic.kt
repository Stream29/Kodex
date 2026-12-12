package io.github.stream29.kodex.app.workingdirectory

internal fun Throwable.directoryDiagnostic(): String = buildString {
    val seen = mutableListOf<Throwable>()
    fun appendFailure(failure: Throwable, prefix: String) {
        if (seen.any { it === failure }) return
        seen += failure
        append(prefix).append(failure)
        failure.cause?.let { appendFailure(it, "\nCaused by: ") }
        failure.suppressedExceptions.forEach { appendFailure(it, "\nSuppressed: ") }
    }
    appendFailure(this@directoryDiagnostic, "")
}
