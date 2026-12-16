package io.github.stream29.kodex.utils.images.codec

import io.github.stream29.kodex.utils.images.PromptImageTransformer

public actual val HostPromptImageTransformer: PromptImageTransformer = PromptImageTransformer { request ->
    throw UnsupportedImageCodecException(request.plan.outputMimeType, "transform")
}
