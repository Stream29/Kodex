package io.github.stream29.kodex.provider.llm.gemini

import io.github.stream29.kodex.provider.llm.RemoteEffectMutability
import io.github.stream29.kodex.provider.llm.SAMPLING_MAX_RECOVERY_RETRIES
import io.github.stream29.kodex.provider.llm.SamplingEvidence
import io.github.stream29.kodex.provider.llm.SamplingProtocolFamily
import io.github.stream29.kodex.provider.llm.SamplingRecoveryDecision
import io.github.stream29.kodex.provider.llm.requireRetries

internal const val GEMINI_PURE_DISPATCH = "Gemini:store=false"
internal const val GEMINI_STORED_DISPATCH = "Gemini:store=true"

// Both markers belong exclusively to foreground SSE sampling. Stored continuations
// branch from an immutable parent. Takeover never replays an unconfirmed Gemini
// dispatch or same-ID retry plan; only cleanly rejected attempts consume retry budget.
internal fun SamplingEvidence.geminiRecoveryDecision(
    maxRetries: Int = SAMPLING_MAX_RECOVERY_RETRIES,
): SamplingRecoveryDecision {
    require(target.protocol == SamplingProtocolFamily.Gemini) {
        "Expected Gemini sampling evidence, got ${target.protocol}."
    }
    return decide(RemoteEffectMutability.Stateful, maxRetries)
}

internal fun SamplingEvidence.geminiRetries(
    maxRetries: Int = SAMPLING_MAX_RECOVERY_RETRIES,
): Int = geminiRecoveryDecision(maxRetries).requireRetries("Gemini")
