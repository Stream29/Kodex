package io.github.stream29.kodex.app.agent.contract

/** Output and client-observed duration of one completed response. */
public data class ResponseTpsSample(
    public val outputTokens: Long,
    public val elapsedNanoseconds: Long,
) {
    init {
        require(outputTokens >= 0L) { "Response output tokens must be nonnegative." }
        require(elapsedNanoseconds > 0L) { "Response duration must be positive." }
    }
}
