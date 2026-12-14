package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import kotlinx.serialization.json.JsonNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal const val AgyColdAttachBudgetMs: Long = 45_000L
internal val AgyColdAttachBudget: Duration = AgyColdAttachBudgetMs.milliseconds
internal const val AgySessionNewRetryBackoffMs: Long = 100L
internal val AgySessionNewRetryBackoff: Duration = AgySessionNewRetryBackoffMs.milliseconds
internal const val AgySessionNewInternalErrorCode: String = "-32603"
internal const val AgySessionNewInternalErrorMessage: String = "Failed to start Antigravity conversation"
private const val MaxDiagnosticDataChars = 512
private const val MaxDiagnosticChoiceCount = 24

internal enum class AcpConfigOptionSource(val label: String) {
    PersistedOverride("persisted configOverrides"),
    RuntimeDefault("runtime clientConfig.defaults"),
    AgyFixedMode("agy fixed mode"),
}

internal data class AgyModelCatalogSnapshot(
    val rawOptionsPresent: Boolean,
    val modelOptionPresent: Boolean,
    val availableModelIds: List<String>,
    val activeModelId: String?,
) {
    val isEmptyCatalog: Boolean
        get() = !rawOptionsPresent || !modelOptionPresent || availableModelIds.isEmpty()

    val hasValidActiveModel: Boolean
        get() = !isEmptyCatalog && activeModelId != null && activeModelId in availableModelIds

    val emptyReason: String
        get() = when {
            !rawOptionsPresent -> "configOptions field was not observed"
            !modelOptionPresent -> "configOptions did not include a 'model' option"
            availableModelIds.isEmpty() -> "'model' option had no valid non-blank choices"
            else -> "model catalog is present"
        }
}

internal fun AcpConfigOption.validChoiceValues(): List<String> =
    options.mapNotNull { choice -> choice.value.takeIf(String::isNotBlank) }.distinct()

internal fun inspectAgyModelCatalog(observedOptions: List<AcpConfigOption>?): AgyModelCatalogSnapshot {
    if (observedOptions == null) {
        return AgyModelCatalogSnapshot(
            rawOptionsPresent = false,
            modelOptionPresent = false,
            availableModelIds = emptyList(),
            activeModelId = null,
        )
    }
    val modelOption = observedOptions.lastOrNull { it.id == "model" }
        ?: return AgyModelCatalogSnapshot(
            rawOptionsPresent = true,
            modelOptionPresent = false,
            availableModelIds = emptyList(),
            activeModelId = null,
        )
    return AgyModelCatalogSnapshot(
        rawOptionsPresent = true,
        modelOptionPresent = true,
        availableModelIds = modelOption.validChoiceValues(),
        activeModelId = modelOption.currentValue.takeIf(String::isNotBlank),
    )
}

internal fun isAgyModelParamRejection(failure: AcpRpcException): Boolean {
    if (failure.code == "-32602") return true
    val raw = failure.rpcMessage
    return raw.contains("unknown model", ignoreCase = true) ||
        raw.contains("invalid model", ignoreCase = true) ||
        raw.contains("model not found", ignoreCase = true) ||
        raw.contains("unsupported model", ignoreCase = true) ||
        raw.contains("plan model not specified", ignoreCase = true)
}

internal fun isRetryableAgySessionNewInternalError(
    client: AcpClientConfig,
    failure: AcpRpcException,
): Boolean = isAgyCommand(client.command) &&
    failure.code == AgySessionNewInternalErrorCode &&
    failure.rpcMessage == AgySessionNewInternalErrorMessage &&
    (failure.data == null || failure.data == JsonNull)

internal fun Throwable.addSuppressedIfSafe(candidate: Throwable) {
    if (candidate === this) return
    var cursor: Throwable? = this
    while (cursor != null) {
        if (cursor === candidate) return
        cursor = cursor.cause
    }
    var candCursor: Throwable? = candidate
    while (candCursor != null) {
        if (candCursor === this) return
        candCursor = candCursor.cause
    }
    if (suppressedExceptions.any { it === candidate }) return
    addSuppressed(candidate)
}

/**
 * Base type for classified online ACP attach/config/catalog/timeout failures that must NOT be
 * treated as transport disconnects, external-session missing, Ask cleanup triggers, or
 * recoverable Watchdog interruptions.
 */
internal sealed class AcpNonRecoverableAttachException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(redactMcpDiagnostic(message).withoutNul(), cause)

internal class AcpEmptyModelCatalogException(
    val operation: String,
    val clientId: String,
    val environmentId: String,
    val externalSessionId: String?,
    val catalogReason: String,
    val attempts: Int,
    val elapsedMs: Long,
    message: String,
    cause: Throwable? = null,
) : AcpNonRecoverableAttachException(message, cause)

internal class AcpConfigOptionRejectedException(
    val operation: String,
    val clientId: String,
    val environmentId: String,
    val optionSource: AcpConfigOptionSource?,
    val optionKey: String,
    val targetValue: String?,
    val observedValue: String?,
    val availableValues: List<String>,
    message: String,
    cause: Throwable? = null,
) : AcpNonRecoverableAttachException(message, cause)

internal class AcpColdAttachTimeoutException(
    val operation: String,
    val stage: String,
    val clientId: String,
    val environmentId: String,
    val attempts: Int,
    val elapsedMs: Long,
    val budgetMs: Long?,
    message: String,
    cause: Throwable? = null,
) : AcpNonRecoverableAttachException(message, cause)

internal class AcpInitializeRejectedException(
    val operation: String,
    val clientId: String,
    val environmentId: String,
    val attempts: Int,
    val elapsedMs: Long,
    val rpcCause: AcpRpcException,
    message: String,
) : AcpNonRecoverableAttachException(message, rpcCause)

internal class AcpSessionNewRejectedException(
    val clientId: String,
    val environmentId: String,
    val attempts: Int,
    val elapsedMs: Long,
    val retryableAgyInternalError: Boolean,
    val rpcCause: AcpRpcException,
    message: String,
    cause: Throwable = rpcCause,
) : AcpNonRecoverableAttachException(message, cause)

internal fun formatAvailableChoices(values: List<String>, maxCount: Int = MaxDiagnosticChoiceCount): String {
    if (values.isEmpty()) return "[]"
    val shown = values.take(maxCount).map { redactMcpDiagnostic(it).withoutNul() }
    val suffix = if (values.size > maxCount) ", ... (${values.size} total)" else ""
    return "[${shown.joinToString(", ")}$suffix]"
}

internal fun formatRpcDiagnosticSummary(rpc: AcpRpcException): String {
    val parts = buildList {
        if (rpc.code.isNotBlank()) add("code=${rpc.code.withoutNul()}")
        val safeMessage = redactMcpDiagnostic(rpc.rpcMessage).withoutNul().trim()
        if (safeMessage.isNotBlank()) add("message=$safeMessage")
        val data = rpc.data
        if (data != null) {
            val rawData = redactMcpDiagnostic(data.toString()).withoutNul()
            val bounded = if (rawData.length > MaxDiagnosticDataChars) {
                rawData.take(MaxDiagnosticDataChars) + "...(truncated)"
            } else {
                rawData
            }
            add("data=$bounded")
        }
    }
    val base = if (parts.isEmpty()) "ACP RPC error" else "ACP RPC error (${parts.joinToString(", ")})"
    val nested = buildList {
        rpc.cause?.let { add("cause=${formatMcpDiagnostic(it).withoutNul()}") }
        rpc.suppressedExceptions.forEach { suppressed ->
            add("suppressed=${formatMcpDiagnostic(suppressed).withoutNul()}")
        }
    }
    return if (nested.isEmpty()) base else "$base; ${nested.joinToString("; ")}"
}

internal fun buildEmptyModelCatalogException(
    operation: String,
    client: AcpClientConfig,
    externalSessionId: String?,
    catalog: AgyModelCatalogSnapshot,
    attempts: Int,
    elapsedMs: Long,
    rpcCause: AcpRpcException? = null,
): AcpEmptyModelCatalogException {
    val message = buildString {
        append("ACP agy ")
        append(operation)
        append(" observed an empty model catalog (")
        append(catalog.emptyReason)
        append(") for client '")
        append(client.id)
        append("' on environment '")
        append(client.environmentId)
        append("'")
        if (attempts > 0) {
            append(" [attempt=")
            append(attempts)
            if (elapsedMs > 0L) {
                append(", elapsedMs=")
                append(elapsedMs)
            }
            append("]")
        }
        if (rpcCause != null) {
            append(": ")
            append(formatRpcDiagnosticSummary(rpcCause))
        }
        append('.')
    }
    return AcpEmptyModelCatalogException(
        operation = operation,
        clientId = client.id,
        environmentId = client.environmentId,
        externalSessionId = externalSessionId,
        catalogReason = catalog.emptyReason,
        attempts = attempts,
        elapsedMs = elapsedMs,
        message = message,
        cause = rpcCause,
    )
}

internal fun buildExhaustedEmptyModelCatalogException(
    first: AcpNonRecoverableAttachException,
    last: AcpEmptyModelCatalogException,
    attempts: Int,
    elapsedMs: Long,
): AcpEmptyModelCatalogException {
    val firstSummary = first.message?.takeIf(String::isNotBlank) ?: formatMcpDiagnostic(first).withoutNul()
    val lastSummary = last.message?.takeIf(String::isNotBlank) ?: formatMcpDiagnostic(last).withoutNul()
    val message = buildString {
        append("ACP agy ")
        append(last.operation)
        append(" still observed an empty model catalog after ")
        append(attempts)
        append(" attempts (")
        append(elapsedMs)
        append(" ms) for client '")
        append(last.clientId)
        append("' on environment '")
        append(last.environmentId)
        append("'. First failure: ")
        append(firstSummary)
        append(" Final failure: ")
        append(lastSummary)
    }
    return AcpEmptyModelCatalogException(
        operation = last.operation,
        clientId = last.clientId,
        environmentId = last.environmentId,
        externalSessionId = last.externalSessionId,
        catalogReason = last.catalogReason,
        attempts = attempts,
        elapsedMs = elapsedMs,
        message = message,
        cause = last,
    ).also { exhausted ->
        exhausted.addSuppressedIfSafe(first)
    }
}

internal fun buildInitializeRejectedException(
    operation: String,
    client: AcpClientConfig,
    attempts: Int,
    elapsedMs: Long,
    rpcCause: AcpRpcException,
): AcpInitializeRejectedException {
    val message = buildString {
        append("ACP ")
        append(operation)
        append(" failed at stage 'initialize' for client '")
        append(client.id)
        append("' on environment '")
        append(client.environmentId)
        append("' (attempts=")
        append(attempts)
        append(", elapsedMs=")
        append(elapsedMs)
        append("): ")
        append(formatRpcDiagnosticSummary(rpcCause))
        append('.')
    }
    return AcpInitializeRejectedException(
        operation = operation,
        clientId = client.id,
        environmentId = client.environmentId,
        attempts = attempts,
        elapsedMs = elapsedMs,
        rpcCause = rpcCause,
        message = message,
    )
}

internal fun buildSessionNewRejectedException(
    client: AcpClientConfig,
    attempts: Int,
    elapsedMs: Long,
    rpcCause: AcpRpcException,
    retryableAgyInternalError: Boolean,
): AcpSessionNewRejectedException {
    val message = buildString {
        append("ACP newSession failed at stage 'session_new' for client '")
        append(client.id)
        append("' on environment '")
        append(client.environmentId)
        append("' (attempts=")
        append(attempts)
        append(", elapsedMs=")
        append(elapsedMs)
        append("): ")
        append(formatRpcDiagnosticSummary(rpcCause))
        append('.')
    }
    return AcpSessionNewRejectedException(
        clientId = client.id,
        environmentId = client.environmentId,
        attempts = attempts,
        elapsedMs = elapsedMs,
        retryableAgyInternalError = retryableAgyInternalError,
        rpcCause = rpcCause,
        message = message,
    )
}

internal fun buildExhaustedSessionNewRejectedException(
    first: AcpNonRecoverableAttachException,
    last: AcpSessionNewRejectedException,
    attempts: Int,
    elapsedMs: Long,
): AcpSessionNewRejectedException {
    val firstSummary = first.message?.takeIf(String::isNotBlank) ?: formatMcpDiagnostic(first).withoutNul()
    val lastSummary = last.message?.takeIf(String::isNotBlank) ?: formatMcpDiagnostic(last).withoutNul()
    val message = buildString {
        append("ACP newSession failed at stage 'session_new' after ")
        append(attempts)
        append(" attempts (")
        append(elapsedMs)
        append(" ms) for client '")
        append(last.clientId)
        append("' on environment '")
        append(last.environmentId)
        append("'. First failure: ")
        append(firstSummary)
        append(" Final failure: ")
        append(lastSummary)
    }
    return AcpSessionNewRejectedException(
        clientId = last.clientId,
        environmentId = last.environmentId,
        attempts = attempts,
        elapsedMs = elapsedMs,
        retryableAgyInternalError = last.retryableAgyInternalError,
        rpcCause = last.rpcCause,
        message = message,
        cause = last,
    ).also { exhausted ->
        exhausted.addSuppressedIfSafe(first)
    }
}

internal fun buildConfigOptionRejectedException(
    operation: String,
    client: AcpClientConfig,
    source: AcpConfigOptionSource?,
    optionKey: String,
    targetValue: String?,
    observedValue: String?,
    availableValues: List<String>,
    detail: String,
    rpcCause: AcpRpcException? = null,
): AcpConfigOptionRejectedException {
    val message = buildString {
        append("ACP ")
        append(operation)
        append(" rejected config option '")
        append(optionKey)
        append("' (source=")
        append(source?.label ?: "active session model")
        append(", client='")
        append(client.id)
        append("', environment='")
        append(client.environmentId)
        append("'): ")
        append(detail)
        if (targetValue != null) {
            append(" target='")
            append(targetValue)
            append('\'')
        }
        append(" observed='")
        append(observedValue ?: "<none>")
        append('\'')
        if (availableValues.isNotEmpty()) {
            append(" available=")
            append(formatAvailableChoices(availableValues))
        }
        if (rpcCause != null) {
            append("; ")
            append(formatRpcDiagnosticSummary(rpcCause))
        }
    }
    return AcpConfigOptionRejectedException(
        operation = operation,
        clientId = client.id,
        environmentId = client.environmentId,
        optionSource = source,
        optionKey = optionKey,
        targetValue = targetValue,
        observedValue = observedValue,
        availableValues = availableValues,
        message = message,
        cause = rpcCause,
    )
}

internal fun buildColdAttachTimeoutException(
    operation: String,
    stage: String,
    client: AcpClientConfig,
    attempts: Int,
    elapsedMs: Long,
    budgetMs: Long?,
    cause: Throwable? = null,
    priorFailure: AcpNonRecoverableAttachException? = null,
): AcpColdAttachTimeoutException {
    val message = buildString {
        append("ACP ")
        append(operation)
        append(" timed out at stage '")
        append(stage)
        append("' for client '")
        append(client.id)
        append("' on environment '")
        append(client.environmentId)
        append("' (attempts=")
        append(attempts)
        append(", elapsedMs=")
        append(elapsedMs)
        if (budgetMs != null) {
            append(", budgetMs=")
            append(budgetMs)
        }
        append(')')
        if (cause != null) {
            append(": ")
            append(formatMcpDiagnostic(cause).withoutNul())
        }
        if (priorFailure != null && priorFailure !== cause) {
            append(". Prior attempt failure: ")
            append(priorFailure.message?.takeIf(String::isNotBlank) ?: formatMcpDiagnostic(priorFailure).withoutNul())
        }
    }
    return AcpColdAttachTimeoutException(
        operation = operation,
        stage = stage,
        clientId = client.id,
        environmentId = client.environmentId,
        attempts = attempts,
        elapsedMs = elapsedMs,
        budgetMs = budgetMs,
        message = message,
        cause = cause,
    ).also { timeoutEx ->
        if (priorFailure != null) {
            timeoutEx.addSuppressedIfSafe(priorFailure)
        }
    }
}

internal fun checkAgyCatalogForProbe(
    client: AcpClientConfig,
    externalSessionId: String,
    observedOptions: List<AcpConfigOption>?,
): AcpEmptyModelCatalogException? {
    val catalog = inspectAgyModelCatalog(observedOptions)
    if (!catalog.isEmptyCatalog) return null
    return buildEmptyModelCatalogException(
        operation = "probe",
        client = client,
        externalSessionId = externalSessionId,
        catalog = catalog,
        attempts = 1,
        elapsedMs = 0L,
    )
}

internal fun requireAgyActiveModelReady(
    client: AcpClientConfig,
    externalSessionId: String,
    observedOptions: List<AcpConfigOption>?,
    expectedModelTarget: String?,
    expectedModelSource: AcpConfigOptionSource?,
    operation: String,
) {
    val catalog = inspectAgyModelCatalog(observedOptions)
    if (catalog.isEmptyCatalog) {
        throw buildConfigOptionRejectedException(
            operation = operation,
            client = client,
            source = expectedModelSource,
            optionKey = "model",
            targetValue = expectedModelTarget,
            observedValue = catalog.activeModelId,
            availableValues = catalog.availableModelIds,
            detail = "agy model catalog for session '$externalSessionId' is no longer available (${catalog.emptyReason}); refusing to send.",
        )
    }
    val active = catalog.activeModelId
    if (active == null) {
        val detail = when {
            expectedModelTarget != null && expectedModelSource == AcpConfigOptionSource.RuntimeDefault ->
                "agy active model is unconfirmed (no echo or blank currentValue) for runtime default model; update the ACP client default model or select a model explicitly."
            expectedModelTarget != null ->
                "agy active model is unconfirmed (no echo or blank currentValue) after requesting model '$expectedModelTarget'; refusing to send."
            else ->
                "agy session '$externalSessionId' has no active model selected; explicitly select a model before sending."
        }
        throw buildConfigOptionRejectedException(
            operation = operation,
            client = client,
            source = expectedModelSource,
            optionKey = "model",
            targetValue = expectedModelTarget,
            observedValue = null,
            availableValues = catalog.availableModelIds,
            detail = detail,
        )
    }
    if (active !in catalog.availableModelIds) {
        val detail = if (expectedModelSource == AcpConfigOptionSource.RuntimeDefault) {
            "agy active model '$active' is not in this bridge's available model choices; update the ACP client default model."
        } else {
            "agy active model '$active' is not in this bridge's available model choices; refusing to send."
        }
        throw buildConfigOptionRejectedException(
            operation = operation,
            client = client,
            source = expectedModelSource,
            optionKey = "model",
            targetValue = expectedModelTarget,
            observedValue = active,
            availableValues = catalog.availableModelIds,
            detail = detail,
        )
    }
    if (expectedModelTarget != null && active != expectedModelTarget) {
        val detail = if (expectedModelSource == AcpConfigOptionSource.RuntimeDefault) {
            "agy active model '$active' does not match runtime default model '$expectedModelTarget'; update the ACP client default model."
        } else {
            "agy active model '$active' does not match expected model '$expectedModelTarget'; refusing to send."
        }
        throw buildConfigOptionRejectedException(
            operation = operation,
            client = client,
            source = expectedModelSource,
            optionKey = "model",
            targetValue = expectedModelTarget,
            observedValue = active,
            availableValues = catalog.availableModelIds,
            detail = detail,
        )
    }
}
