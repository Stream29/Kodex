package io.github.stream29.kodex.provider

import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.MaxImageReferenceImages

public val ImageGenDefaultModel: OpenAiModelId = OpenAiModelId("gpt-image-2")
public const val ImageGenMaxEditImages: Int = MaxImageReferenceImages
