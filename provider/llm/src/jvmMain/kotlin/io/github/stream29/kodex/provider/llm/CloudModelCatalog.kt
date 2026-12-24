package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.builtInCatalog
import io.github.stream29.kodex.openai.enrichModelCatalog
import io.github.stream29.kodex.openai.enrichesCatalogWithBuiltIn

/** Gemini has its own binding and never enters Responses dispatch. */
internal fun <T> OpenAiResponsesProtocol.selectResponsesLlm(openAi: T, deepSeek: T): T = when (this) {
    OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi -> openAi
    OpenAiResponsesProtocol.DeepSeekResponses -> deepSeek
    OpenAiResponsesProtocol.Unknown -> error("Unknown Responses protocol")
}

/** A null Responses protocol denotes Gemini. Even an empty store snapshot is authoritative. */
public actual fun <S : Any> listModels(
    providerId: String,
    responsesProtocol: OpenAiResponsesProtocol?,
    extraModelIds: List<OpenAiModelId>,
    snapshot: S?,
    createSnapshot: (String, List<ModelInfo>, ModelCatalogStatus) -> S,
): S {
    if (snapshot != null) return snapshot
    val models = if (responsesProtocol == null) emptyList() else {
        val builtIn = responsesProtocol.selectResponsesLlm(
            openAi = responsesProtocol.builtInCatalog,
            deepSeek = OpenAiResponsesProtocol.DeepSeekResponses.builtInCatalog,
        )
        if (extraModelIds.isEmpty()) builtIn else enrichModelCatalog(
            builtIn, extraModelIds, enrichWithBuiltIn = responsesProtocol.enrichesCatalogWithBuiltIn,
        )
    }
    return createSnapshot(
        providerId, models, ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = models.size),
    )
}
