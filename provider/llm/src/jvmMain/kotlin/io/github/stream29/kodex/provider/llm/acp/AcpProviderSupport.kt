package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.acp.contract.AcpAttachFailure
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpPromptNotAttemptedException
import io.github.stream29.kodex.acp.contract.AcpRpcException
import io.github.stream29.kodex.acp.contract.AcpSystemPromptDelivery
import io.github.stream29.kodex.acp.contract.AcpTransportClosedException
import io.github.stream29.kodex.acp.contract.AcpV1PromptResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

internal const val CancelTotalBudgetMs: Long = 8_000L
internal const val NonAgyStageTimeoutMs: Long = 30_000L
internal const val LiveConfigWriteTimeoutMs: Long = 30_000L

internal enum class AcpConfigCommit { Committed, NotCommitted, Unknown }

/** Outcome of awaiting environment availability before ACP dispatch. */
internal enum class AcpEnvironmentWaitResult {
    AlreadyOnline,
    EnvironmentOnline,
    ControlsChanged,
}

internal class AcpCancelTimeoutException(
    public val externalSessionId: String,
    message: String = "ACP cancellation for session '$externalSessionId' timed out after $CancelTotalBudgetMs ms.",
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal class AcpCancelWriteFailedException(
    public val externalSessionId: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal class StageTimedOutInternal(val stage: String) : IllegalStateException("ACP cold attach stage '$stage' timed out.")

internal suspend fun <T> withAttachStageBudget(stage: String, attemptTimeout: Duration?, block: suspend () -> T): T =
    if (attemptTimeout == null) {
        withTimeoutOrNull(NonAgyStageTimeoutMs) { block() } ?: throw StageTimedOutInternal(stage)
    } else {
        block()
    }

internal suspend fun <T : Any> withLiveConfigBudget(write: suspend () -> T, retire: () -> Unit): T? =
    withTimeoutOrNull(LiveConfigWriteTimeoutMs) { write() } ?: run {
        retire()
        null
    }

internal class AcpAttachPreemptedCancellation : CancellationException("ACP cold attach preempted by valid control.")

internal fun Throwable.isAcpAttachPreemptedCancellation(): Boolean {
    var cursor: Throwable? = this
    var depth = 0
    while (cursor != null && depth < 16) {
        if (cursor is AcpAttachPreemptedCancellation) return true
        cursor = cursor.cause
        depth++
    }
    return false
}

/** Worker-side projection of retained input, before the final prompt is prepared. */
internal sealed interface AcpPromptPart {
    data class Text(val text: String) : AcpPromptPart
    data class Image(val mimeType: String, val dataBase64: String) : AcpPromptPart
}

internal sealed interface AcpPromptOutcome {
    data object NotSent : AcpPromptOutcome

    data class Completed(
        val result: AcpV1PromptResult,
        val preemptionWon: Boolean,
        val cancelWritesEntered: Int,
        val dirtyCancelExit: Boolean,
        val quarantinedBeforeResend: Boolean,
        val disconnectedUnexpectedly: Boolean,
    ) : AcpPromptOutcome

    data class TimedOut(
        val externalSessionId: String,
        val quarantined: Boolean,
        val disconnectedUnexpectedly: Boolean,
    ) : AcpPromptOutcome
}

/** Thrown when the configured ACP client profile was deleted or cannot be resolved. */
internal class AcpClientUnavailableException(
    public val clientConfigId: String,
    message: String = "ACP client profile '$clientConfigId' was not found. Switch to an available ACP client or Responses provider.",
) : IllegalStateException(message)

/** Outcome of acquiring or opening an ACP external session via Daemon. */
internal sealed interface AcpAttachResult {
    public val externalSessionId: String
    public val configOptions: List<AcpConfigOption>

    public data class Reused(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
        public val systemPromptDelivery: AcpSystemPromptDelivery = AcpSystemPromptDelivery.Disabled,
    ) : AcpAttachResult

    public data class Resumed(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
        public val systemPromptDelivery: AcpSystemPromptDelivery = AcpSystemPromptDelivery.Disabled,
    ) : AcpAttachResult

    public data class Created(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
        public val systemPromptDelivery: AcpSystemPromptDelivery,
    ) : AcpAttachResult {
        public val systemPromptAppendApplied: Boolean
            get() = systemPromptDelivery == AcpSystemPromptDelivery.Applied
    }

    public data class ExternalMissing(
        override val externalSessionId: String,
        public val cause: AcpRpcException,
    ) : AcpAttachResult {
        override val configOptions: List<AcpConfigOption> = emptyList()
    }
}

internal data class PlannedConfigOption(
    val id: String,
    val value: String,
    val source: AcpConfigOptionSource,
) {
    fun required(isAgy: Boolean): Boolean = when (source) {
        AcpConfigOptionSource.PersistedOverride, AcpConfigOptionSource.FrozenDefault -> true
        AcpConfigOptionSource.RuntimeDefault -> isAgy && id == "model"
        AcpConfigOptionSource.AgyFixedMode -> false
    }

    fun unavailable(isAgy: Boolean, choices: List<String>): Boolean =
        ((isAgy && id == "model") || choices.isNotEmpty()) && value !in choices
}

/** Pure config-plan and failure-classification helpers shared by the stateless ACP provider. */
internal object AcpProviderSupport {
    internal fun buildConfigPlan(
        clientConfig: AcpClientConfig,
        configOverrides: Map<String, String>,
        frozenDefaultModel: String?,
        includeDefaults: Boolean,
        includeAgyFixedMode: Boolean,
        isAgy: Boolean,
    ): List<PlannedConfigOption> = buildList {
        val (model, source) = resolveExpectedAcpModel(
            configOverrides, frozenDefaultModel, clientConfig.defaults, allowRuntimeDefault = includeDefaults,
        )
        if (model != null && source != null) add(PlannedConfigOption("model", model, source))
        for ((id, value) in configOverrides) {
            if (id == "model" || (isAgy && id == "mode")) continue
            add(PlannedConfigOption(id, value, AcpConfigOptionSource.PersistedOverride))
        }
        if (includeDefaults) {
            for ((id, value) in clientConfig.defaults) {
                if (id == "model" || id in configOverrides || (isAgy && id == "mode")) continue
                add(PlannedConfigOption(id, value, AcpConfigOptionSource.RuntimeDefault))
            }
        }
        if (isAgy && includeAgyFixedMode) {
            add(PlannedConfigOption("mode", "accept-edits", AcpConfigOptionSource.AgyFixedMode))
        }
    }

    // Only after checking environment generation: later EOF is secondary evidence.
    internal inline fun confirmedOnlineFailure(failure: Throwable, eof: () -> Throwable?): AcpAttachFailure? {
        if (failure !is AcpAttachFailure) return null
        eof()?.let { failure.addSuppressedIfSafe(it) }
        return failure
    }

    internal fun isDisconnectError(failure: Throwable): Boolean {
        if (failure is AcpCancelTimeoutException || failure is AcpAttachFailure) return false
        if (failure is AcpTransportClosedException || failure is AcpPromptNotAttemptedException) return true
        val message = failure.message ?: return false
        return message.contains("ACP transport closed", ignoreCase = true) ||
            message.contains("environment is no longer available", ignoreCase = true) ||
            message.contains("is offline", ignoreCase = true) ||
            message.contains("Environment disconnected", ignoreCase = true) ||
            message.contains("bridge disconnected", ignoreCase = true)
    }
}
