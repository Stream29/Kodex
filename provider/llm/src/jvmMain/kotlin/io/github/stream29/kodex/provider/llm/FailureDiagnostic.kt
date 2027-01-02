package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.client.contract.OpenAiSelfFormattedFailure
import io.github.stream29.kodex.openai.client.contract.formatOpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.provider.llm.responses.ResponsesAttemptFailure
import java.util.Collections
import java.util.IdentityHashMap

public actual fun Throwable.responsesExitSummary(): String? {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return generateSequence(this) { it.cause }
        .takeWhile(seen::add)
        .firstNotNullOfOrNull { (it as? ResponsesAttemptFailure)?.exitSummary }
}

public actual fun Throwable.failureMessage(): String {
    val raw = message?.takeIf(String::isNotBlank)
    if (this is OpenAiSelfFormattedFailure && raw != null) return raw
    val diagnostic = (this as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
    if (this is OpenAiFailureDiagnosticCarrier && diagnostic != null) {
        if (raw == null) return openAiFailureSummary(this)
        return buildString {
            append(raw)
            append(' ')
            append(formatOpenAiFailureDiagnostic(diagnostic, retries, operationId))
            if (diagnostic.errorMessage.isNullOrBlank() && cause != null) {
                append(" (")
                append(openAiFailureSummary(cause!!, includeDiagnostics = false))
                append(')')
            }
        }
    }
    return raw ?: openAiFailureSummary(this)
}

public actual fun Throwable.compactionFailure(): CompactionFailure {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val diagnostic = generateSequence(this) { it.cause }.takeWhile(seen::add)
        .firstNotNullOfOrNull { (it as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic }
    val reason = when (this) {
        is ProviderUnavailableException -> "ProviderUnavailable"
        is RejectedControl -> code
        else -> diagnostic?.reason?.name ?: diagnostic?.termination?.name ?: message?.takeIf(String::isNotBlank)
    }
    val detail = when (diagnostic?.reason) {
        OpenAiFailureReason.ContextLengthExceeded ->
            "Compaction input exceeds the model context window. Resume or switch to a larger context."
        OpenAiFailureReason.InsufficientQuota, OpenAiFailureReason.SpendLimitExceeded ->
            "Compaction provider quota exhausted. Switch to an available provider."
        else -> if (!message.isNullOrBlank() || diagnostic != null) failureMessage()
            else "Could not generate a compaction checkpoint. Check the provider and compaction settings."
    }
    return CompactionFailure(reason, detail)
}
