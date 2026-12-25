package io.github.stream29.kodex.frontend.component.agent.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta

/** Output tokens and client-observed duration of a completed response or prompt turn. */
public data class ResponseTpsSample(
    public val outputTokens: Long,
    public val elapsedNanoseconds: Long,
    public val timingScope: LlmRequestMeta.ResponseTimingScope = LlmRequestMeta.ResponseTimingScope.ModelResponse,
) {
    init {
        require(outputTokens >= 0L) { "Response output tokens must be nonnegative." }
        require(elapsedNanoseconds > 0L) { "Response duration must be positive." }
    }
}
