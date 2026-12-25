package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.provider.catalog.ProviderRejection
import io.github.stream29.kodex.provider.catalog.ProviderRejectionReason

/** Keep the provider's non-disclosing CREDENTIAL_NOT_FOUND even for an owner mismatch. */
public fun ProviderRejection.toBusinessRejected(): BusinessRejected = BusinessRejected(
    when (reason) {
        ProviderRejectionReason.CREDENTIAL_LABEL_CONFLICT -> BusinessErrorCode.CREDENTIAL_LABEL_CONFLICT
        ProviderRejectionReason.CREDENTIAL_NOT_FOUND -> BusinessErrorCode.CREDENTIAL_NOT_FOUND
        ProviderRejectionReason.INVALID_REQUEST -> BusinessErrorCode.INVALID_REQUEST
        ProviderRejectionReason.INVALID_SETTINGS -> BusinessErrorCode.INVALID_SETTINGS
        ProviderRejectionReason.OAUTH_BUSY -> BusinessErrorCode.OAUTH_BUSY
        ProviderRejectionReason.PROVIDER_GENERATION_CONFLICT -> BusinessErrorCode.PROVIDER_GENERATION_CONFLICT
        ProviderRejectionReason.USAGE_RESET_NOT_AVAILABLE -> BusinessErrorCode.USAGE_RESET_NOT_AVAILABLE
    },
    BusinessEffect.NotApplied,
    message = message,
    cause = cause,
)
