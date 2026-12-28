package io.github.stream29.kodex.cli.sessiontitle

import io.github.stream29.kodex.openai.OpenAiModelId

/** Preferred remote Codex model for title recommendations, not a fallback for an unset title. */
public val DefaultSessionTitleModel: OpenAiModelId = OpenAiModelId("gpt-6-luna")
