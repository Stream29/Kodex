package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.OpenAiErrorResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64
import kotlin.test.fail

internal val ImageGenerationTestModel: OpenAiModelId = OpenAiModelId("gpt-image-2")
internal val ResponsesTestModel: OpenAiModelId = OpenAiModelId("gpt-5.6-sol")

internal fun <T> OpenAiResult<T, OpenAiErrorResponse>.successOrFail(): T =
    when (this) {
        is OpenAiResult.Success -> value
        is OpenAiResult.Failure -> fail("OpenAI request failed: ${error.messageText ?: error}")
    }

internal suspend fun kodexTarget(): ProviderTarget = requireCodexSubscriptionAuth().let { credentials ->
    ProviderTarget(OpenAiClientConfig().baseUrl, credentials.accessToken, credentials.accountId,
        protocol = OpenAiResponsesProtocol.ChatGptOAuth)
}

private suspend fun readTestCodexTokens(): OpenAiSubscriptionTokens? {
    val authPath = Path(testCodexDirectory(), "auth.json")
    if (!SystemCoroutineFileSystem.exists(authPath)) return null
    val root = OpenAiJsonCodec.parseToJsonElement(SystemCoroutineFileSystem.readString(authPath)) as? JsonObject
        ?: return null
    val tokens = root["tokens"]?.takeUnless { it is JsonNull } ?: return null
    return OpenAiJsonCodec.decodeFromJsonElement(OpenAiSubscriptionTokens.serializer(), tokens)
}

internal suspend fun requireCodexSubscriptionAuth(): OpenAiSubscriptionAuthState {
    val tokens = readTestCodexTokens() ?: error("Codex CLI auth tokens are required for live probes.")
    return OpenAiSubscriptionAuthState(
        accessToken = tokens.accessToken,
        accountId = tokens.accountId?.takeIf(String::isNotBlank),
    )
}

private fun testCodexDirectory(): Path {
    val explicitCodexHome = environmentVariable("CODEX_HOME")?.takeIf(String::isNotBlank)
    if (explicitCodexHome != null) {
        return Path(explicitCodexHome)
    }
    return userHomeDirectory()?.let { home -> Path(home, ".codex") }
        ?: throw IllegalStateException("CODEX_HOME or a readable user home directory must be set for real OpenAI client tests.")
}

internal fun decodePng64x32(): ByteArray = Base64.decode(png64x32Base64)

internal val png64x32DataUrl: String
    get() = "data:image/png;base64,$png64x32Base64"

private const val png64x32Base64: String =
    "iVBORw0KGgoAAAANSUhEUgAAAEAAAAAgCAYAAACinX6EAAAAgklEQVR4Xu3QoRHDABADQeNgY+MUkf6rcC82XxKskcASgZ/5Oz7n9TQ7HNosgEObBXBoswAObf4GuH/faP6jBXCQB9P4jxbAQR5M4z9aAAd5MI3/aAEc5ME0/qMFcJAH0/iPFsBBHkzjP1oAB3kwjf9oARzaLIBDmwVwaLMADm3qA7y8LuS12WzThwAAAABJRU5ErkJggg=="
