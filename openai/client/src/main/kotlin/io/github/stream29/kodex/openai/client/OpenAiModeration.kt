package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.client.contract.OpenAiDiagnosticText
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
    is ResponsesStreamEvent.Failed -> if (
        response.error?.code == "content_policy_violation" ||
        response.error?.type == "content_policy_violation"
    ) OpenAiFailureReason.ContentPolicyViolation else null
    is ResponsesStreamEvent.Incomplete -> if (
        response.error?.code == "content_policy_violation" ||
        response.error?.type == "content_policy_violation"
    ) OpenAiFailureReason.ContentPolicyViolation else null
    is ResponsesStreamEvent.Other -> {
        val payload = payload as? JsonObject
        val type = (payload?.get("type") as? JsonPrimitive)?.contentOrNull
        val code = (payload?.get("code") as? JsonPrimitive)?.contentOrNull
        val error = payload?.get("error") as? JsonObject
        val errorCode = (error?.get("code") as? JsonPrimitive)?.contentOrNull
        val errorType = (error?.get("type") as? JsonPrimitive)?.contentOrNull
        if (type == "error" && listOf(code, errorCode, errorType).any { it == "content_policy_violation" }) {
            OpenAiFailureReason.ContentPolicyViolation
        } else {
            null
        }
    }
    else -> null
}

/** Preserves selected structured provider fields alongside stable local categories. */
public fun ResponsesStreamEvent.toFailureDiagnostic(): OpenAiFailureDiagnostic? = when (this) {
    is ResponsesStreamEvent.Created -> response.missingTerminalDiagnostic()
    is ResponsesStreamEvent.InProgress -> response.missingTerminalDiagnostic()
    is ResponsesStreamEvent.Failed -> OpenAiFailureDiagnostic(
        termination = OpenAiFailureTermination.ResponseFailed,
        reason = providerFailureReason(response.error?.code, response.error?.type),
        responseId = response.id?.takeIf { it.isNotEmpty() },
        errorCode = response.error?.code,
        errorType = response.error?.type,
        errorMessage = response.error?.message,
        incompleteReason = response.incompleteDetails?.reason,
    )
    is ResponsesStreamEvent.Incomplete -> OpenAiFailureDiagnostic(
        termination = OpenAiFailureTermination.ResponseIncomplete,
        reason = providerFailureReason(response.error?.code, response.error?.type)
            ?: safeFailureReason(response.incompleteDetails?.reason),
        responseId = response.id?.takeIf { it.isNotEmpty() },
        errorCode = response.error?.code,
        errorType = response.error?.type,
        errorMessage = response.error?.message,
        incompleteReason = response.incompleteDetails?.reason,
    )
    else -> null
}?.cleanWith(OpenAiDiagnosticText())

private fun Response.missingTerminalDiagnostic(): OpenAiFailureDiagnostic = OpenAiFailureDiagnostic(
    termination = OpenAiFailureTermination.MissingTerminal,
    reason = providerFailureReason(error?.code, error?.type)
        ?: safeFailureReason(incompleteDetails?.reason),
    responseId = id.takeIf { it.isNotEmpty() },
    errorCode = error?.code,
    errorType = error?.type,
    errorMessage = error?.message,
    incompleteReason = incompleteDetails?.reason,
)

internal fun providerFailureReason(code: String?, type: String?): OpenAiFailureReason? {
    val codeReason = safeFailureReason(code)
    val typeReason = safeFailureReason(type)
    return when {
        codeReason == OpenAiFailureReason.ContentPolicyViolation || typeReason == OpenAiFailureReason.ContentPolicyViolation ->
            OpenAiFailureReason.ContentPolicyViolation
        codeReason == OpenAiFailureReason.InsufficientQuota || typeReason == OpenAiFailureReason.InsufficientQuota ->
            OpenAiFailureReason.InsufficientQuota
        codeReason == OpenAiFailureReason.InvalidEncryptedContent || typeReason == OpenAiFailureReason.InvalidEncryptedContent ->
            OpenAiFailureReason.InvalidEncryptedContent
        else -> codeReason ?: typeReason
    }
}

internal fun safeFailureReason(value: String?): OpenAiFailureReason? = when (value) {
    "content_policy_violation" -> OpenAiFailureReason.ContentPolicyViolation
    "server_error" -> OpenAiFailureReason.ServerError
    "rate_limit_exceeded" -> OpenAiFailureReason.RateLimitExceeded
    "insufficient_quota", "usage_limit_reached" -> OpenAiFailureReason.InsufficientQuota
    "invalid_encrypted_content" -> OpenAiFailureReason.InvalidEncryptedContent
    "invalid_request_error" -> OpenAiFailureReason.InvalidRequest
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
    internal var retryAfter: io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter? = null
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
