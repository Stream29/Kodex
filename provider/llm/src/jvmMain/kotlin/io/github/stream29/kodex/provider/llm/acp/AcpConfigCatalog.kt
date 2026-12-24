package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.acp.backend.AcpLaunchKey
import io.github.stream29.kodex.acp.backend.filterVisibleAcpConfigOptions
import io.github.stream29.kodex.acp.backend.isAgyCommand
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import kotlinx.serialization.json.JsonNull

internal const val AcpAttachStageEmptyCatalog: String = "inspect_catalog"
private const val AgySessionNewInternalErrorCode: String = "-32603"
private const val AgySessionNewInternalErrorMessage: String = "Failed to start Antigravity conversation"
private const val MaxDiagnosticDataChars = 512
private const val MaxDiagnosticChoiceCount = 24

internal enum class AcpConfigOptionSource(val label: String) {
    PersistedOverride("persisted configOverrides"),
    FrozenDefault("frozen default model"),
    RuntimeDefault("runtime clientConfig.defaults"),
    AgyFixedMode("agy fixed mode"),
}

internal fun resolveExpectedAcpModel(
    configOverrides: Map<String, String>,
    frozenDefaultModel: String?,
    clientDefaults: Map<String, String>,
    allowRuntimeDefault: Boolean,
): Pair<String?, AcpConfigOptionSource?> = when {
    "model" in configOverrides -> configOverrides["model"] to AcpConfigOptionSource.PersistedOverride
    frozenDefaultModel != null -> frozenDefaultModel to AcpConfigOptionSource.FrozenDefault
    allowRuntimeDefault && "model" in clientDefaults -> clientDefaults["model"] to AcpConfigOptionSource.RuntimeDefault
    else -> null to null
}

internal data class AcpModelCatalogSnapshot(
    val rawOptionsPresent: Boolean,
    val modelOptionPresent: Boolean,
    val availableModelIds: List<String>,
    val activeModelId: String?,
) {
    val isEmptyCatalog: Boolean
        get() = !rawOptionsPresent || !modelOptionPresent || availableModelIds.isEmpty()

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

/** Client cache is separate UI metadata, never evidence of a session observation. */
internal fun listModels(
    launchKey: AcpLaunchKey?,
    live: List<AcpConfigOption>?,
    lastKnown: List<AcpConfigOption>?,
): List<AcpConfigOption>? = (live ?: lastKnown)?.let { options ->
    filterVisibleAcpConfigOptions(options, launchKey != null && isAgyCommand(launchKey.command))
}

internal fun listModels(observedOptions: List<AcpConfigOption>?): AcpModelCatalogSnapshot {
    if (observedOptions == null) {
        return AcpModelCatalogSnapshot(
            rawOptionsPresent = false,
            modelOptionPresent = false,
            availableModelIds = emptyList(),
            activeModelId = null,
        )
    }
    val modelOption = observedOptions.lastOrNull { it.id == "model" }
        ?: return AcpModelCatalogSnapshot(
            rawOptionsPresent = true,
            modelOptionPresent = false,
            availableModelIds = emptyList(),
            activeModelId = null,
        )
    return AcpModelCatalogSnapshot(
        rawOptionsPresent = true,
        modelOptionPresent = true,
        availableModelIds = modelOption.validChoiceValues(),
        activeModelId = modelOption.currentValue.takeIf(String::isNotBlank),
    )
}

internal fun isAgyModelParamRejection(failure: AcpRpcException): Boolean {
    if (failure.code == InvalidParams) return true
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
 * Single two-state online attach/config failure type. Must NEVER be treated as a transport
 * disconnect, external-session missing, or recoverable Watchdog interruption.
 */
internal class AcpAttachFailure(
    val retryable: Boolean,
    val stage: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(redactMcpDiagnostic(message).withoutNul(), cause)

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

internal fun buildAttachFailure(
    operation: String,
    stage: String,
    client: AcpClientConfig,
    detail: String,
    retryable: Boolean = false,
    cause: Throwable? = null,
    rpcCause: AcpRpcException? = null,
): AcpAttachFailure {
    val message = buildString {
        append("ACP ")
        append(operation)
        append(" failed at stage '")
        append(stage)
        append("' for client '")
        append(client.id)
        append("' on environment '")
        append(client.environmentId)
        append("': ")
        append(detail)
        if (rpcCause != null) {
            append("; ")
            append(formatRpcDiagnosticSummary(rpcCause))
        } else if (cause != null) {
            append(": ")
            append(formatMcpDiagnostic(cause).withoutNul())
        }
    }
    return AcpAttachFailure(
        retryable = retryable,
        stage = stage,
        message = message,
        cause = cause ?: rpcCause,
    )
}

internal fun buildEmptyModelCatalogFailure(
    operation: String,
    client: AcpClientConfig,
    externalSessionId: String?,
    catalog: AcpModelCatalogSnapshot,
    retryable: Boolean,
    rpcCause: AcpRpcException? = null,
): AcpAttachFailure {
    val sessionPart = externalSessionId?.let { " for session '$it'" } ?: ""
    return buildAttachFailure(
        operation = operation,
        stage = AcpAttachStageEmptyCatalog,
        client = client,
        detail = "agy observed an empty model catalog (${catalog.emptyReason})$sessionPart",
        retryable = retryable,
        rpcCause = rpcCause,
    )
}

internal fun buildConfigOptionRejection(
    operation: String,
    client: AcpClientConfig,
    source: AcpConfigOptionSource?,
    optionKey: String,
    targetValue: String?,
    observedValue: String?,
    availableValues: List<String>,
    detail: String,
    rpcCause: AcpRpcException? = null,
): AcpAttachFailure {
    val fullDetail = buildString {
        append("rejected config option '")
        append(optionKey)
        append("' (source=")
        append(source?.label ?: "active session model")
        append("): ")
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
    }
    return buildAttachFailure(
        operation = operation,
        stage = "config_option:$optionKey",
        client = client,
        detail = fullDetail,
        retryable = false,
        rpcCause = rpcCause,
    )
}

internal fun buildActivityAttachFailure(
    client: AcpClientConfig,
    attempts: Int,
    elapsedMs: Long,
    budgetMs: Long?,
    finalFailure: AcpAttachFailure,
    firstFailure: AcpAttachFailure? = null,
): AcpAttachFailure {
    val finalSummary = finalFailure.message?.takeIf(String::isNotBlank)
        ?: formatMcpDiagnostic(finalFailure).withoutNul()
    val stats = buildString {
        append("attempts=")
        append(attempts)
        append(", elapsedMs=")
        append(elapsedMs)
        if (budgetMs != null) {
            append(", budgetMs=")
            append(budgetMs)
        }
    }
    val hasPrior = firstFailure != null && firstFailure !== finalFailure
    val message = if (hasPrior) {
        val firstSummary = firstFailure.message?.takeIf(String::isNotBlank)
            ?: formatMcpDiagnostic(firstFailure).withoutNul()
        "ACP attach failed at stage '${finalFailure.stage}' for client '${client.id}' " +
            "on environment '${client.environmentId}' ($stats). " +
            "First failure: $firstSummary Final failure: $finalSummary"
    } else {
        "$finalSummary ($stats)"
    }
    val cause = if (hasPrior) finalFailure else (finalFailure.cause ?: finalFailure)
    return AcpAttachFailure(
        retryable = false,
        stage = finalFailure.stage,
        message = message,
        cause = cause,
    ).also { terminal ->
        if (hasPrior) terminal.addSuppressedIfSafe(firstFailure)
    }
}

internal fun checkAgyCatalogForProbe(
    client: AcpClientConfig,
    externalSessionId: String,
    observedOptions: List<AcpConfigOption>?,
): AcpAttachFailure? {
    val catalog = listModels(observedOptions)
    if (!catalog.isEmptyCatalog) return null
    return buildEmptyModelCatalogFailure(
        operation = "probe",
        client = client,
        externalSessionId = externalSessionId,
        catalog = catalog,
        retryable = false,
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
    val catalog = listModels(observedOptions)
    if (catalog.isEmptyCatalog) {
        throw buildEmptyModelCatalogFailure(
            operation = operation,
            client = client,
            externalSessionId = externalSessionId,
            catalog = catalog,
            retryable = false,
        )
    }
    val active = catalog.activeModelId
    if (active == null) {
        val detail = when {
            expectedModelTarget != null && expectedModelSource == AcpConfigOptionSource.RuntimeDefault ->
                "agy active model is unconfirmed (no echo or blank currentValue) for runtime default model; update the ACP client default model or select a model explicitly."
            expectedModelTarget != null && expectedModelSource == AcpConfigOptionSource.FrozenDefault ->
                "agy active model is unconfirmed (no echo or blank currentValue) for session frozen default model '$expectedModelTarget'; select another model explicitly or unset the session model."
            expectedModelTarget != null ->
                "agy active model is unconfirmed (no echo or blank currentValue) after requesting model '$expectedModelTarget'; refusing to send."
            else ->
                "agy session '$externalSessionId' has no active model selected; explicitly select a model before sending."
        }
        throw buildConfigOptionRejection(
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
        val detail = when (expectedModelSource) {
            AcpConfigOptionSource.RuntimeDefault ->
                "agy active model '$active' is not in this bridge's available model choices; update the ACP client default model."
            AcpConfigOptionSource.FrozenDefault ->
                "agy active model '$active' is not in this bridge's available model choices for session frozen default model '$expectedModelTarget'; select another model explicitly or unset the session model."
            else ->
                "agy active model '$active' is not in this bridge's available model choices; refusing to send."
        }
        throw buildConfigOptionRejection(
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
        val detail = when (expectedModelSource) {
            AcpConfigOptionSource.RuntimeDefault ->
                "agy active model '$active' does not match runtime default model '$expectedModelTarget'; update the ACP client default model."
            AcpConfigOptionSource.FrozenDefault ->
                "agy active model '$active' does not match session frozen default model '$expectedModelTarget'; select another model explicitly or unset the session model."
            else ->
                "agy active model '$active' does not match expected model '$expectedModelTarget'; refusing to send."
        }
        throw buildConfigOptionRejection(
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
