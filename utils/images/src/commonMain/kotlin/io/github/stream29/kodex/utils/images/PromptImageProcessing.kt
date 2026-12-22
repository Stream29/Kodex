package io.github.stream29.kodex.utils.images

public actual fun ImageInfo.planPromptImage(mode: PromptImageMode): PromptImagePlan =
    when (mode) {
        PromptImageMode.Original -> {
            val outputMimeType = if (mimeType.canPreserveSourceBytes) mimeType else ImageMimeType.Png
            PromptImagePlan(
                source = this,
                outputDimensions = dimensions,
                outputMimeType = outputMimeType,
                preservesSourceBytes = mimeType.canPreserveSourceBytes,
            )
        }
        PromptImageMode.ResizeToFit -> planPromptImage(PromptImages.MaxDimension)
    }

public actual fun ImageInfo.planPromptImage(maxDimension: Int): PromptImagePlan {
    val outputDimensions = dimensions.fitWithinMaxDimension(maxDimension)
    val outputMimeType = if (mimeType.canPreserveSourceBytes) mimeType else ImageMimeType.Png
    val preservesSourceBytes = outputDimensions == dimensions && mimeType.canPreserveSourceBytes
    return PromptImagePlan(
        source = this,
        outputDimensions = outputDimensions,
        outputMimeType = outputMimeType,
        preservesSourceBytes = preservesSourceBytes,
    )
}

public actual suspend fun ByteArray.toPromptImage(
    mode: PromptImageMode,
    transformer: PromptImageTransformer,
): EncodedImage {
    val info = requireImageInfo()
    val plan = info.planPromptImage(mode)
    if (!plan.requiresTransformation) {
        return EncodedImage(this, info.mimeType, info.dimensions)
    }

    val transformed = transformer.transform(PromptImageTransformRequest(this, plan))
    require(transformed.mimeType == plan.outputMimeType) {
        "transformed image MIME type must be ${plan.outputMimeType.mime}"
    }
    require(transformed.dimensions == plan.outputDimensions) {
        "transformed image dimensions must be ${plan.outputDimensions}"
    }
    return transformed
}
