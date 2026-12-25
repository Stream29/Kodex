package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException

public fun DynamicEventException.toBusinessRejected(): BusinessRejected = BusinessRejected(
    when (code) {
        DynamicEventErrorCode.InvalidEventId -> BusinessErrorCode.INVALID_EVENT_ID
        DynamicEventErrorCode.Forbidden -> BusinessErrorCode.FORBIDDEN
        DynamicEventErrorCode.AskUnavailable -> BusinessErrorCode.ASK_UNAVAILABLE
        DynamicEventErrorCode.NotFound -> BusinessErrorCode.NOT_FOUND
        DynamicEventErrorCode.UnissuedGeneration -> BusinessErrorCode.UNISSUED_GENERATION
        DynamicEventErrorCode.StaleGeneration -> BusinessErrorCode.STALE_GENERATION
        DynamicEventErrorCode.EventExpired -> BusinessErrorCode.EVENT_EXPIRED
        DynamicEventErrorCode.GenerationExhausted -> BusinessErrorCode.GENERATION_EXHAUSTED
    },
    BusinessEffect.NotApplied,
    message = message,
    cause = this,
)
