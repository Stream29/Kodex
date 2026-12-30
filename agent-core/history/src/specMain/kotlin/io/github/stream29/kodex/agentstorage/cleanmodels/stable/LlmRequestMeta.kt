package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.ResponsesAttemptDiagnostics
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Persisted LLM request metadata and usage snapshot, capturing token consumption,
 * latency, retry records, and request-level diagnostics.
 *
 * @property totalTokens Context total token count reported by the provider, or `null` when
 * the provider did not report a valid context total (distinct from a genuine `0`).
 * @property contextWindowTokens Effective or reported context window capacity in tokens,
 * or `null` when unknown.
 */
@Serializable
public sealed interface LlmRequestMeta : AgentCommit {
    public val totalTokens: Long?
    public val contextWindowTokens: Long? get() = null

    /**
     * Usage-only snapshot (e.g., ACP `usage_update`, legacy usage-only records, or metadata
     * without a valid TPS sample).
     *
     * @property totalTokens Reported context total token count, or `null` when unavailable
     * (distinct from a genuine `0`).
     * @property contextWindowTokens Effective or reported context window capacity in tokens,
     * or `null` when unknown.
     */
    @Serializable
    @SerialName("Log.ProviderRequest.Usage")
    public data class Usage(
        @SerialName("total_tokens")
        override val totalTokens: Long? = null,
        @SerialName("context_window_tokens")
        override val contextWindowTokens: Long? = null,
    ) : LlmRequestMeta {
        init {
            require(totalTokens != null || contextWindowTokens != null) {
                "Usage requires at least one of total_tokens or context_window_tokens."
            }
            require(totalTokens == null || totalTokens >= 0) {
                "Usage total_tokens must be nonnegative when present."
            }
            require(contextWindowTokens == null || contextWindowTokens > 0) {
                "Usage context_window_tokens must be positive when present."
            }
        }
    }

    @Serializable
    public enum class ResponseTimingScope {
        @SerialName("model_response")
        ModelResponse,

        @SerialName("prompt_turn")
        PromptTurn,
    }

    /**
     * Completed LLM response measurement snapshot with positive elapsed time and non-negative output tokens.
     *
     * @property totalTokens Reported context total token count, or `null` when the provider
     * did not report a valid context total (distinct from a genuine `0`).
     * @property usage Structured token usage breakdown, or `null` when omitted or incomplete.
     * @property diagnostics Request-level diagnostic snapshot, or `null` when not recorded.
     * @property latencyMs Legacy millisecond latency field, or `null` when unset.
     * @property contextWindowTokens Effective or reported context window capacity in tokens,
     * or `null` when unknown.
     * @property ttftNanoseconds Successful WS/SSE attempt duration from send invocation to the
     * first meaningful inbound event, or `null` when unavailable.
     */
    @Serializable
    @OptIn(ExperimentalSerializationApi::class)
    @SerialName("Log.ProviderRequest.Response")
    public data class Response(
        @SerialName("total_tokens")
        override val totalTokens: Long? = null,
        @SerialName("elapsed_ns")
        public val elapsedNanoseconds: Long,
        @SerialName("output_tokens")
        public val outputTokens: Long,
        public val usage: TokenUsage? = null,
        public val diagnostics: TokenCountDiagnostics? = null,
        public val retries: Int = 0,
        @SerialName("latency_ms")
        public val latencyMs: Long? = null,
        @SerialName("context_window_tokens")
        override val contextWindowTokens: Long? = null,
        @SerialName("timing_scope")
        public val timingScope: ResponseTimingScope = ResponseTimingScope.ModelResponse,
        /** Successful WS/SSE attempt: send invocation to the first meaningful inbound event. */
        @SerialName("ttft_ns")
        public val ttftNanoseconds: Long? = null,
        /** Successful attempt: send invocation to completion, independent of progress and creation events. */
        @SerialName("total_elapsed_ns")
        public val totalElapsedNanoseconds: Long? = null,
        /** Optional trusted binding provenance recorded with this response when new format writes are enabled. */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName("private_binding")
        public val privateBinding: CompactionPrivateBinding? = null,
    ) : LlmRequestMeta {
        init {
            require(totalTokens == null || totalTokens >= 0) {
                "Response total_tokens must be nonnegative when present."
            }
            require(elapsedNanoseconds > 0) { "Response elapsed_ns must be positive." }
            require(ttftNanoseconds == null || ttftNanoseconds > 0) {
                "Response ttft_ns must be positive when present."
            }
            require(totalElapsedNanoseconds == null || totalElapsedNanoseconds > 0) {
                "Response total_elapsed_ns must be positive when present."
            }
            require(outputTokens >= 0) { "Response output_tokens must be nonnegative." }
            require(contextWindowTokens == null || contextWindowTokens > 0) {
                "Response context_window_tokens must be positive when present."
            }
        }
    }
}

@Serializable
public data class TokenCountDiagnostics(
    @SerialName("turn_id")
    public val turnId: String? = null,
    @SerialName("window_id")
    public val windowId: String? = null,
    @SerialName("requested_model")
    public val requestedModel: String? = null,
    @SerialName("requested_reasoning_effort")
    public val requestedReasoningEffort: String? = null,
    @SerialName("requested_service_tier")
    public val requestedServiceTier: String? = null,
    @SerialName("response_id")
    public val responseId: String? = null,
    @SerialName("request_id")
    public val requestId: String? = null,
    public val model: String? = null,
    @SerialName("service_tier")
    public val serviceTier: String? = null,
    @SerialName("turn_state_sent")
    public val turnStateSent: Boolean? = null,
    @SerialName("turn_state_received")
    public val turnStateReceived: Boolean? = null,
    @SerialName("turn_state_adopted")
    public val turnStateAdopted: Boolean? = null,
    /**
     * Server-reported counts of stripped reasoning items grouped by bounded reason
     * (e.g. `prefix_mismatch`, `turn_boundary`, `model_mismatch`, `other`).
     * Nullable because normal responses report no removals; `null` means none were recorded.
     */
    @SerialName("reasoning_removals")
    public val reasoningRemovals: Map<String, Long>? = null,
    public val responses: ResponsesRequestDiagnostics? = null,
)

/** One sampling operation. The attempt list includes transport retries and WS fallback in dispatch order. */
@Serializable
public data class ResponsesRequestDiagnostics(
    @SerialName("logical_request_id") public val logicalRequestId: String,
    @SerialName("provider_id") public val providerId: String,
    @SerialName("started_at") public val startedAt: String,
    @SerialName("duration_ns") public val durationNs: Long,
    public val outcome: String,
    public val attempts: List<ResponsesAttemptDiagnostics>,
    public val reason: String? = null,
)
