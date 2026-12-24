package io.github.stream29.kodex.provider.llm.gemini

import io.github.stream29.kodex.provider.llm.RemoteEffectMutability
import io.github.stream29.kodex.provider.llm.SAMPLING_MAX_RECOVERY_RETRIES
import io.github.stream29.kodex.provider.llm.SamplingEvidence
import io.github.stream29.kodex.provider.llm.requireRetries

internal const val GEMINI_PURE_DISPATCH = "Gemini:store=false"
internal const val GEMINI_STORED_DISPATCH = "Gemini:store=true"

// Old pending observations lack a store flag. Only explicit proof of a pure dispatch permits replay.
internal fun SamplingEvidence.geminiRetries(): Int {
    val pure = pending.values.all { it.outcome == "Gemini:DispatchPending" && it.reason == GEMINI_PURE_DISPATCH }
    return decide(
        if (pure) RemoteEffectMutability.Pure else RemoteEffectMutability.Stateful,
        SAMPLING_MAX_RECOVERY_RETRIES,
    ).requireRetries("Gemini")
}
