package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.client.contract.OpenAiDiagnosticText
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.ktor.http.HttpStatusCode
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

public class OpenAiModerationBlockedException(
    reason: OpenAiFailureReason? = null,
    httpStatus: Int? = null,
    requestId: String? = null,
    responseId: String? = null,
    diagnostic: OpenAiFailureDiagnostic? = null,
    cause: Throwable? = null,
) : IllegalStateException(
    when (reason) {
        OpenAiFailureReason.CyberSecurityBlocked -> "OpenAI blocked the request under its cybersecurity moderation policy."
        OpenAiFailureReason.BioPolicyBlocked -> "OpenAI blocked the request under its biological safety policy."
        OpenAiFailureReason.MisalignmentPolicyViolation ->
            "OpenAI blocked the request due to a misalignment policy violation."
        OpenAiFailureReason.ContentPolicyViolation ->
            "OpenAI moderation rejected the request for a content policy violation."
        else -> "OpenAI rejected the request due to a content policy or moderation block."
    },
    cause,
), OpenAiFailureDiagnosticCarrier {
    override var failureDiagnostic: OpenAiFailureDiagnostic? =
        (diagnostic ?: OpenAiFailureDiagnostic(OpenAiFailureTermination.ModerationBlocked)).copy(
            termination = OpenAiFailureTermination.ModerationBlocked,
            httpStatus = httpStatus,
            reason = reason,
            requestId = requestId,
            responseId = responseId,
        )
        internal set
    override var retries: Int? = null
        internal set
    override var operationId: Long? = null
        internal set
}


internal fun Response.isSuccessfulCompletion(): Boolean =
    (status == null || status == "completed") && error == null && incompleteDetails == null

/** Fixed reason for an explicit structured block, or null for unknown metadata. */
public fun ResponsesStreamEvent.explicitModerationReason(): OpenAiFailureReason? = when (this) {
    is ResponsesStreamEvent.Metadata -> {
        val moderation = metadata?.get("openai_chatgpt_moderation_metadata") as? JsonObject
        var cyberBlocked = false
        var blocked = false
        listOf("prompt", "response").forEach { side ->
            val categories = moderation?.get(side) as? JsonObject
            categories?.entries?.forEach { (name, category) ->
                val outputs = (category as? JsonObject)?.get("outputs") as? JsonArray
                val categoryBlocked = outputs?.any { output ->
                    val flag = (output as? JsonObject)?.get("is_blocked") as? JsonPrimitive
                    flag != null && !flag.isString && flag.booleanOrNull == true
                } == true
                if (categoryBlocked) blocked = true
                if (categoryBlocked && name == "cyber_security") cyberBlocked = true
            }
        }
        when {
            cyberBlocked -> OpenAiFailureReason.CyberSecurityBlocked
            blocked -> OpenAiFailureReason.ModerationBlocked
            else -> null
        }
    }
    is ResponsesStreamEvent.Completed ->
        providerFailureReason(response.error?.code, response.error?.type)?.takeIf(OpenAiFailureReason::isPolicyBlock)
    is ResponsesStreamEvent.Failed ->
        providerFailureReason(response.error?.code, response.error?.type)?.takeIf(OpenAiFailureReason::isPolicyBlock)
    is ResponsesStreamEvent.Incomplete ->
        providerFailureReason(response.error?.code, response.error?.type)?.takeIf(OpenAiFailureReason::isPolicyBlock)
    is ResponsesStreamEvent.Error ->
        providerFailureReason(error.code, error.type)?.takeIf(OpenAiFailureReason::isPolicyBlock)
    is ResponsesStreamEvent.Other -> {
        val payload = payload as? JsonObject
        val type = payload?.stringField("type")
        val code = payload?.stringField("code")
        val error = payload?.get("error") as? JsonObject
        val errorCode = error?.stringField("code")
        val errorType = error?.stringField("type")
        if (type == "error") {
            listOf(code, errorCode, errorType).firstNotNullOfOrNull {
                safeFailureReason(it)?.takeIf(OpenAiFailureReason::isPolicyBlock)
            }
        } else {
            null
        }
    }
    else -> null
}

/**
 * Preserves selected structured provider fields alongside stable local categories.
 * Only for [ResponsesStreamEvent.Completed] does null mean successful completion.
 * Created and InProgress describe a possible missing terminal; other progress events may return null.
 */
public fun ResponsesStreamEvent.toFailureDiagnostic(): OpenAiFailureDiagnostic? = when (this) {
    is ResponsesStreamEvent.Created -> response.missingTerminalDiagnostic()
    is ResponsesStreamEvent.InProgress -> response.missingTerminalDiagnostic()
    is ResponsesStreamEvent.Completed -> if (response.isSuccessfulCompletion()) null else responseFailureDiagnostic(
        termination = when {
            response.error != null || response.status == "failed" -> OpenAiFailureTermination.ResponseFailed
            response.status == "incomplete" || response.incompleteDetails != null -> OpenAiFailureTermination.ResponseIncomplete
            else -> OpenAiFailureTermination.StreamError
        },
        // Incomplete details on a completed frame are diagnostic only, not authority to replay it.
        reason = providerFailureReason(response.error?.code, response.error?.type)
            .withExactQuotaMessage(response.error?.message),
        id = response.id,
        error = response.error,
        message = response.completionFailureMessage(),
        incompleteReason = response.incompleteDetails?.reason,
    )
    is ResponsesStreamEvent.Failed -> responseFailureDiagnostic(
        termination = OpenAiFailureTermination.ResponseFailed,
        reason = (providerFailureReason(response.error?.code, response.error?.type)
            ?: safeFailureReason(response.incompleteDetails?.reason))
            .withExactQuotaMessage(response.error?.message),
        id = response.id,
        error = response.error,
        incompleteReason = response.incompleteDetails?.reason,
    )
    is ResponsesStreamEvent.Incomplete -> responseFailureDiagnostic(
        termination = OpenAiFailureTermination.ResponseIncomplete,
        reason = (providerFailureReason(response.error?.code, response.error?.type)
            ?: safeFailureReason(response.incompleteDetails?.reason))
            .withExactQuotaMessage(response.error?.message),
        id = response.id,
        error = response.error,
        incompleteReason = response.incompleteDetails?.reason,
    )
    is ResponsesStreamEvent.Error -> {
        OpenAiFailureDiagnostic(
            termination = if (status != null && status !in 200..299) {
                OpenAiFailureTermination.HttpError
            } else {
                OpenAiFailureTermination.ResponseFailed
            },
            httpStatus = status,
            reason = providerFailureReason(error.code, error.type).withExactQuotaMessage(error.message),
            responseId = responseId?.takeIf { it.isNotEmpty() },
            errorCode = error.code,
            errorType = error.type,
            errorMessage = error.message,
            errorParam = error.param,
        )
    }
    is ResponsesStreamEvent.Other -> {
        val payloadObj = payload as? JsonObject
        if (payloadObj != null && payloadObj.stringField("type") == "error") {
            val errorObj = payloadObj["error"] as? JsonObject
            fun field(name: String): String? = errorObj?.stringField(name) ?: payloadObj.stringField(name)
            val code = field("code")
            val type = errorObj?.stringField("type")
            val message = field("message")
            OpenAiFailureDiagnostic(
                termination = OpenAiFailureTermination.ResponseFailed,
                reason = providerFailureReason(code, type).withExactQuotaMessage(message),
                responseId = field("response_id")?.takeIf(String::isNotEmpty),
                errorCode = code,
                errorType = type,
                errorMessage = message,
                errorParam = field("param"),
            )
        } else {
            null
        }
    }
    else -> null
}?.cleanWith(OpenAiDiagnosticText())

private fun JsonObject.stringField(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun responseFailureDiagnostic(
    termination: OpenAiFailureTermination,
    reason: OpenAiFailureReason?,
    id: String?,
    error: ResponseError?,
    incompleteReason: String?,
    message: String? = error?.message,
): OpenAiFailureDiagnostic = OpenAiFailureDiagnostic(
    termination = termination,
    reason = reason,
    responseId = id?.takeIf(String::isNotEmpty),
    errorCode = error?.code,
    errorType = error?.type,
    errorMessage = message,
    errorParam = error?.param,
    incompleteReason = incompleteReason,
)

private fun Response.completionFailureMessage(): String? {
    error?.message?.takeIf(String::isNotBlank)?.let { return it }
    val unusualStatus = status != null && status != "completed" && status != "failed" && status != "incomplete"
    val missingDetail = error?.code.isNullOrBlank() && error?.type.isNullOrBlank() && incompleteDetails?.reason.isNullOrBlank()
    if (!unusualStatus && !missingDetail) return null
    return when {
        status != null && status != "completed" -> "response.completed carried non-completed status '$status'."
        error != null -> "response.completed carried an empty error object."
        else -> "response.completed carried incomplete details without a reason."
    }
}

private fun Response.missingTerminalDiagnostic(): OpenAiFailureDiagnostic = OpenAiFailureDiagnostic(
    termination = OpenAiFailureTermination.MissingTerminal,
    reason = providerFailureReason(error?.code, error?.type)
        ?: safeFailureReason(incompleteDetails?.reason),
    responseId = id.takeIf { it.isNotEmpty() },
    errorCode = error?.code,
    errorType = error?.type,
    errorMessage = error?.message,
    errorParam = error?.param,
    incompleteReason = incompleteDetails?.reason,
)

internal fun OpenAiFailureReason.isPolicyBlock(): Boolean = when (this) {
    OpenAiFailureReason.ContentPolicyViolation,
    OpenAiFailureReason.ModerationBlocked,
    OpenAiFailureReason.CyberSecurityBlocked,
    OpenAiFailureReason.BioPolicyBlocked,
    OpenAiFailureReason.MisalignmentPolicyViolation,
    -> true
    else -> false
}

internal fun OpenAiFailureReason.isBillingOrQuotaExhausted(): Boolean =
    this == OpenAiFailureReason.InsufficientQuota || this == OpenAiFailureReason.SpendLimitExceeded

/** Transient provider errors. The caller must separately establish that replay is safe. */
public fun OpenAiFailureReason.isRetryableProtocolReason(): Boolean = when (this) {
    OpenAiFailureReason.ServerError,
    OpenAiFailureReason.ServerOverloaded,
    OpenAiFailureReason.PolicyCapacityUnavailable,
    OpenAiFailureReason.RateLimitExceeded,
    -> true
    else -> false
}

internal fun OpenAiFailureReason?.withExactQuotaMessage(message: String?): OpenAiFailureReason? {
    if (this?.isPolicyBlock() == true || this?.isBillingOrQuotaExhausted() == true) return this
    return safeFailureReason(message?.trim())
        ?.takeIf(OpenAiFailureReason::isBillingOrQuotaExhausted)
        ?: this
}

internal fun OpenAiFailureReason.isTerminalNonRetryable(): Boolean = !isRetryableProtocolReason()

private val DefaultOpenAiRetryConfig = OpenAiClientRetryConfig()

/** Retryability of a non-2xx HTTP status diagnostic under default client retry settings. */
public fun OpenAiFailureDiagnostic.isRetryableHttpFailure(): Boolean {
    if (termination != OpenAiFailureTermination.HttpError) return false
    val status = httpStatus ?: return false
    return HttpStatusCode.fromValue(status).isRetryableOpenAiStatus(DefaultOpenAiRetryConfig, this)
}

internal fun HttpStatusCode.isRetryableOpenAiStatus(
    retry: OpenAiClientRetryConfig,
    diagnostic: OpenAiFailureDiagnostic? = null,
): Boolean {
    if (diagnostic?.reason?.isTerminalNonRetryable() == true) return false
    return when (value) {
        408 -> retry.retryTransport
        429 -> retry.retryRateLimited
        in 500..599 -> retry.retryServerErrors
        400 -> retry.retryServerErrors &&
            diagnostic?.reason == OpenAiFailureReason.ServerError &&
            (diagnostic.errorCode == "upstream_error" || diagnostic.errorType == "upstream_error")
        else -> false
    }
}

internal fun providerFailureReason(code: String?, type: String?): OpenAiFailureReason? {
    val codeReason = safeFailureReason(code)
    val typeReason = safeFailureReason(type)
    return when {
        codeReason?.isPolicyBlock() == true -> codeReason
        typeReason?.isPolicyBlock() == true -> typeReason
        codeReason == OpenAiFailureReason.SpendLimitExceeded || typeReason == OpenAiFailureReason.SpendLimitExceeded ->
            OpenAiFailureReason.SpendLimitExceeded
        codeReason == OpenAiFailureReason.InsufficientQuota || typeReason == OpenAiFailureReason.InsufficientQuota ->
            OpenAiFailureReason.InsufficientQuota
        codeReason == OpenAiFailureReason.FlexUnavailable || typeReason == OpenAiFailureReason.FlexUnavailable ->
            OpenAiFailureReason.FlexUnavailable
        codeReason == OpenAiFailureReason.InvalidEncryptedContent || typeReason == OpenAiFailureReason.InvalidEncryptedContent ->
            OpenAiFailureReason.InvalidEncryptedContent
        else -> codeReason ?: typeReason
    }
}

internal fun safeFailureReason(value: String?): OpenAiFailureReason? = when (value) {
    "content_policy_violation" -> OpenAiFailureReason.ContentPolicyViolation
    "cyber_policy" -> OpenAiFailureReason.CyberSecurityBlocked
    "bio_policy" -> OpenAiFailureReason.BioPolicyBlocked
    "misalignment_policy_violation" -> OpenAiFailureReason.MisalignmentPolicyViolation
    "inference_hook_denied" -> OpenAiFailureReason.InferenceHookDenied
    "access_program_not_enabled" -> OpenAiFailureReason.AccessProgramNotEnabled
    "model_not_found" -> OpenAiFailureReason.ModelNotFound
    "server_error", "Outbound.DeadlineExceeded", "upstream_error" -> OpenAiFailureReason.ServerError
    "server_is_overloaded" -> OpenAiFailureReason.ServerOverloaded
    "policy_capacity_unavailable" -> OpenAiFailureReason.PolicyCapacityUnavailable
    "rate_limit_exceeded", "slow_down" -> OpenAiFailureReason.RateLimitExceeded
    "insufficient_quota",
    "usage_limit_reached",
    "credit_balance_exhausted",
    "organization_usage_limit_exceeded",
    "usage_not_included",
    -> OpenAiFailureReason.InsufficientQuota
    "api_key_spend_limit_exceeded",
    "project_spend_limit_exceeded",
    "organization_spend_limit_exceeded",
    "spend_limit_reached",
    "budget_reached",
    -> OpenAiFailureReason.SpendLimitExceeded
    "flex_unavailable" -> OpenAiFailureReason.FlexUnavailable
    "invalid_encrypted_content" -> OpenAiFailureReason.InvalidEncryptedContent
    "invalid_request_error",
    "invalid_prompt",
    "invalid_access_program",
    "unsupported_access_program",
    "audio_too_large",
    "audio_too_short",
    "invalid_audio",
    "invalid_audio_data",
    "invalid_audio_format",
    "missing_audio_sample_rate",
    -> OpenAiFailureReason.InvalidRequest
    "authentication_error" -> OpenAiFailureReason.AuthenticationError
    "context_length_exceeded" -> OpenAiFailureReason.ContextLengthExceeded
    "max_output_tokens" -> OpenAiFailureReason.MaxOutputTokens
    "content_filter" -> OpenAiFailureReason.ContentFilter
    else -> null
}

/** Retryable streaming transport failure with structured provider diagnostics. */
public class OpenAiRetryableStreamException(
    public val diagnostic: OpenAiFailureDiagnostic,
    cause: Throwable? = null,
    public val retryAfter: OpenAiRetryAfter? = null,
) : IOException("OpenAI streaming transport failed.", cause), OpenAiFailureDiagnosticCarrier {
    override var failureDiagnostic: OpenAiFailureDiagnostic? = diagnostic
        internal set
    override var retries: Int? = null
        internal set
    override var operationId: Long? = null
        internal set
}

/** HTTP failure without provider-controlled exception text. */
public class OpenAiHttpStreamException(
    public val status: Int,
    requestId: String? = null,
    cause: Throwable? = null,
) : IllegalStateException("OpenAI streaming request failed (HTTP $status).", cause), OpenAiFailureDiagnosticCarrier {
    internal var bodyLimitExceeded: Boolean = false
    public var retryAfter: OpenAiRetryAfter? = null
        internal set
    override var failureDiagnostic: OpenAiFailureDiagnostic? =
        OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, httpStatus = status, requestId = requestId)
        internal set
    override var retries: Int? = null
        internal set
    override var operationId: Long? = null
        internal set
}

/** A malformed or otherwise unrecognized stream failure, with no raw payload. */
public class OpenAiStreamException(
    httpStatus: Int? = null,
    cause: Throwable? = null,
) : IllegalStateException("OpenAI response stream failed.", cause),
    OpenAiFailureDiagnosticCarrier {
    override var failureDiagnostic: OpenAiFailureDiagnostic? =
        OpenAiFailureDiagnostic(
            OpenAiFailureTermination.StreamError,
            httpStatus = httpStatus,
        )
        internal set
    override var retries: Int? = null
        internal set
    override var operationId: Long? = null
        internal set
}
