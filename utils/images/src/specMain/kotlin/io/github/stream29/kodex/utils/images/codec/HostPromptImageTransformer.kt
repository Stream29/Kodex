package io.github.stream29.kodex.utils.images.codec

import io.github.stream29.kodex.utils.images.PromptImageTransformer

/** Transforms prompt images on the host, or throws [UnsupportedImageCodecException] if no codec is available. */
public expect val HostPromptImageTransformer: PromptImageTransformer
