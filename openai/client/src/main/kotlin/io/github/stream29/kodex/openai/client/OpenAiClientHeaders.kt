package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers as OkHttpHeaders
import okhttp3.Response

internal fun Headers.firstNonBlank(name: String): String? = getAll(name)?.firstOrNull(String::isNotBlank)

internal fun OkHttpHeaders.firstNonBlankHeader(name: String): String? = values(name).firstOrNull(String::isNotBlank)

internal fun Response.firstNonBlankHeader(name: String): String? = headers.firstNonBlankHeader(name)

internal fun JsonObject.firstNonBlankHeader(name: String): String? =
    entries.firstNotNullOfOrNull { (key, value) ->
        if (!key.equals(name, ignoreCase = true)) return@firstNotNullOfOrNull null
        when (value) {
            is JsonArray -> value.firstNotNullOfOrNull { it.headerStringOrNull() }
            else -> value.headerStringOrNull()
        }
    }

// Unlike HTTP headers, frame metadata has not been checked for use on a later request.
private fun JsonElement.headerStringOrNull(): String? {
    if (this !is JsonPrimitive || !isString) return null
    return content.takeIf { value -> value.isNotBlank() && value.all { it == '\t' || it in ' '..'~' } }
}

internal fun Headers.providerRequestId(protocol: OpenAiResponsesProtocol): String? =
    firstNonBlank(if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) "x-ds-trace-id" else "x-oai-request-id")
        ?: firstNonBlank("x-request-id")

/** Codex CLI origin marker header used by OpenAI subscription endpoints. */
internal val HttpHeaders.CodexOriginator: String
    get() = "originator"

/** ChatGPT account selector header used by OpenAI subscription endpoints. */
internal val HttpHeaders.ChatGptAccountId: String
    get() = "ChatGPT-Account-ID"

/** Codex client version header used by the OpenAI search endpoint. */
internal val HttpHeaders.OpenAiSearchVersion: String
    get() = "version"

internal fun codexUserAgent(
    originator: String,
    clientVersion: String,
): String =
    sanitizeHeaderValue("$originator/$clientVersion (Kodex)")

private fun sanitizeHeaderValue(candidate: String): String {
    val sanitized = candidate.map { char ->
        if (char in ' '..'~') char else '_'
    }.joinToString(separator = "")
    return sanitized.ifBlank { DefaultCodexOriginator }
}
