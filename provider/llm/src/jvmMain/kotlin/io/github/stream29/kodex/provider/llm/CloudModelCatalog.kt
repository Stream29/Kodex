package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol

/** Gemini has its own binding and never enters Responses dispatch. */
internal fun <T> OpenAiResponsesProtocol.selectResponsesLlm(openAi: T, deepSeek: T): T = when (this) {
    OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi -> openAi
    OpenAiResponsesProtocol.DeepSeekResponses -> deepSeek
    OpenAiResponsesProtocol.Unknown -> error("Unknown Responses protocol")
}

/** A null Responses protocol denotes Gemini. Without a live snapshot, emit an empty unready catalog (no built-in fallback). */
public actual fun <S : Any> listModels(
    providerId: String,
    responsesProtocol: OpenAiResponsesProtocol?,
    extraModelIds: List<OpenAiModelId>,
    snapshot: S?,
    createSnapshot: (String, List<ModelInfo>, ModelCatalogStatus) -> S,
): S {
    if (snapshot != null) return snapshot
    return createSnapshot(
        providerId, emptyList(), ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = 0),
    )
}
