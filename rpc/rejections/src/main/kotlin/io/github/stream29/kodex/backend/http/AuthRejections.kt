package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.auth.*

public fun AuthRejected.toBusinessRejected(): BusinessRejected = BusinessRejected(
    code = when (reason) {
        AuthReason.UNAUTHENTICATED -> BusinessErrorCode.UNAUTHENTICATED
        AuthReason.BUSY -> BusinessErrorCode.BUSY
    },
    effect = BusinessEffect.NotApplied,
    message = message,
)
