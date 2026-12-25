package io.github.stream29.kodex.provider.catalog

public enum class ProviderRejectionReason {
    CREDENTIAL_LABEL_CONFLICT,
    CREDENTIAL_NOT_FOUND,
    INVALID_REQUEST,
    INVALID_SETTINGS,
    OAUTH_BUSY,
    PROVIDER_GENERATION_CONFLICT,
    USAGE_RESET_NOT_AVAILABLE,
}

public class ProviderRejection(
    public val reason: ProviderRejectionReason,
    public val globalMarker: Boolean = false,
    cause: Throwable? = null,
) : Exception(null, cause)

public fun providerRejection(
    reason: ProviderRejectionReason,
    message: String,
    cause: Throwable? = null,
): IllegalArgumentException = IllegalArgumentException(message, ProviderRejection(reason, globalMarker = true, cause = cause))
