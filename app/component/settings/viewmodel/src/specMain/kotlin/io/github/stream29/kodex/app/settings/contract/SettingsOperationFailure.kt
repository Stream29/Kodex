package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.formatBusinessCallFailureMessage

/** The last failed Settings operation. Contains diagnostics, not the submitted configuration. */
public data class SettingsOperationFailure(
    public val operation: String,
    public val message: String,
    public val route: String? = null,
    public val httpStatus: Int? = null,
    public val errorCode: String? = null,
    public val requestId: String? = null,
    public val details: String? = null,
    public val cause: String? = null,
) {
    public fun displayText(): String = buildString {
        append(operation)
        append(": ")
        append(message)
        route?.let { append("\nRoute: ").append(it) }
        httpStatus?.let { append("\nHTTP ").append(it) }
        errorCode?.let { append(if (httpStatus == null) "\nCode: " else " ").append(it) }
        requestId?.let { append("\nRequest ID: ").append(it) }
        details?.let { append("\nDetails: ").append(it) }
        cause?.let { append("\nCause: ").append(it) }
    }
}

/** The same diagnostic projection for page banners and errors owned by a dialog. */
public fun Throwable.toSettingsOperationFailure(operation: String): SettingsOperationFailure {
    val seen = mutableListOf<Throwable>()
    fun findBusinessCall(error: Throwable): BusinessCallException? {
        if (seen.any { it === error }) return null
        seen += error
        if (error is BusinessCallException) return error
        return error.cause?.let(::findBusinessCall) ?: error.suppressedExceptions.firstNotNullOfOrNull(::findBusinessCall)
    }
    val business = findBusinessCall(this)
    val reported = business?.reportedError
    seen.clear()
    seen += this
    fun describe(error: Throwable): String? {
        if (seen.any { it === error }) return null
        seen += error
        return buildString {
            append(if (error === business) business.detail ?: error.toString() else error.toString())
            error.cause?.let(::describe)?.let { append("; caused by ").append(it) }
            error.suppressedExceptions.mapNotNull(::describe).forEach { append("; suppressed: ").append(it) }
        }
    }
    val causes = listOfNotNull(cause?.let(::describe)) +
        suppressedExceptions.mapNotNull(::describe)
    return SettingsOperationFailure(
        operation = operation,
        message = if (business != null && business === this) {
            business.detail?.takeIf(String::isNotBlank) ?: if (reported == null) {
                formatBusinessCallFailureMessage(business.failure)
            } else "The backend rejected the request."
        } else message?.takeIf(String::isNotBlank) ?: toString(),
        route = business?.routeId,
        httpStatus = reported?.code?.status,
        errorCode = reported?.code?.name,
        requestId = reported?.requestId?.takeIf(String::isNotBlank),
        details = reported?.details?.toString(),
        cause = causes.takeIf { it.isNotEmpty() }?.joinToString("; "),
    )
}

public fun Throwable.settingsDiagnostic(operation: String): String = toSettingsOperationFailure(operation).displayText()
