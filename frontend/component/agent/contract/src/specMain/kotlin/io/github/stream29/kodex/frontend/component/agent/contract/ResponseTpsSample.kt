package io.github.stream29.kodex.frontend.component.agent.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.rpc.models.TpsEstimateMode

/** Latest single measurement, plus the backend's window estimate when available. */
public data class ResponseTpsSample(
    public val outputTokens: Long,
    public val elapsedNanoseconds: Long,
    public val timingScope: LlmRequestMeta.ResponseTimingScope = LlmRequestMeta.ResponseTimingScope.ModelResponse,
    public val estimateMode: TpsEstimateMode? = null,
    public val decodeTps: Long? = null,
    public val effectiveE2eTps: Long? = null,
    public val fixedOverheadNs: Long? = null,
    public val windowSampleCount: Int? = null,
) {
    init {
        require(outputTokens >= 0L) { "Response output tokens must be nonnegative." }
        require(elapsedNanoseconds > 0L) { "Response duration must be positive." }
    }
}
