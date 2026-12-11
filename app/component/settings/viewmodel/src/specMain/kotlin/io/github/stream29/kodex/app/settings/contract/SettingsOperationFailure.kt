package io.github.stream29.kodex.app.settings.contract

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
