package io.github.stream29.kodex.openai.modelcatalog

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.contextWindowTokenStatus
import kotlin.test.assertEquals

private fun model(
    slug: String,
    contextWindow: Long? = 272_000L,
    maxContextWindow: Long? = contextWindow,
    autoCompactionTokenLimit: Long? = null,
    effectiveContextWindowPercent: Long = 95L,
): ModelInfo =
    ModelInfo(
        slug = OpenAiModelId(slug),
        displayName = slug,
        contextWindow = contextWindow,
        maxContextWindow = maxContextWindow,
        autoCompactionTokenLimit = autoCompactionTokenLimit,
        effectiveContextWindowPercent = effectiveContextWindowPercent,
    )

val openAiModelCatalogTest by testSuite {
    test("calculates the smaller auto-compaction and context-window budget") {
        val status = model(
            slug = "budget-model",
            contextWindow = 1_000L,
            autoCompactionTokenLimit = 850L,
            effectiveContextWindowPercent = 95L,
        ).contextWindowTokenStatus(
            activeContextTokens = 800L,
            configuredAutoCompactionTokenLimit = null,
        )

        assertEquals(850L, status.autoCompactionTokenLimit)
        assertEquals(950L, status.effectiveContextWindow)
        assertEquals(50L, status.tokensUntilCompaction)
    }
}
