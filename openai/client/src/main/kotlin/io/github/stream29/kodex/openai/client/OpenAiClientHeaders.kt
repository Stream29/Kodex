package io.github.stream29.kodex.openai.client

import io.ktor.http.HttpHeaders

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
