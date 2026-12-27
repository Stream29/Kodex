package io.github.stream29.kodex.provider.llm.gemini

import io.github.stream29.kodex.provider.llm.RemoteEffectMutability
import io.github.stream29.kodex.provider.llm.SAMPLING_MAX_RECOVERY_RETRIES
import io.github.stream29.kodex.provider.llm.SamplingEvidence
import io.github.stream29.kodex.provider.llm.requireRetries

internal const val GEMINI_PURE_DISPATCH = "Gemini:store=false"
internal const val GEMINI_STORED_DISPATCH = "Gemini:store=true"

// Both markers belong exclusively to foreground SSE sampling. Stored continuations
// branch from an immutable parent. Never infer an old dispatch from current settings.
internal fun SamplingEvidence.geminiRetries(): Int {
    val replayable = pending.values.all {
        (it.outcome == "Gemini:DispatchPending" || it.outcome == "Gemini:TransientFailure") &&
            (it.reason == GEMINI_PURE_DISPATCH || it.reason == GEMINI_STORED_DISPATCH)
    }
    return decide(
        if (replayable) RemoteEffectMutability.Pure else RemoteEffectMutability.Stateful,
        SAMPLING_MAX_RECOVERY_RETRIES,
    ).requireRetries("Gemini")
}
