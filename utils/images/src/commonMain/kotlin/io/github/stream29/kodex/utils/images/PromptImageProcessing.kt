package io.github.stream29.kodex.utils.images

import io.github.stream29.kodex.utils.imageinspection.ImageDimensions
import io.github.stream29.kodex.utils.imageinspection.ImageInfo
import io.github.stream29.kodex.utils.imageinspection.ImageMimeType
import io.github.stream29.kodex.utils.imageinspection.canPreserveSourceBytes
import io.github.stream29.kodex.utils.imageinspection.detectJpegExifOrientation
import io.github.stream29.kodex.utils.imageinspection.requireImageInfo

public actual fun ImageInfo.planPromptImage(mode: PromptImageMode): PromptImagePlan =
    when (mode) {
        PromptImageMode.Original -> planAt(dimensions)
        PromptImageMode.ResizeToFit -> planPromptImage(PromptImages.MaxDimension)
    }

public actual fun ImageInfo.planPromptImage(maxDimension: Int): PromptImagePlan =
    planAt(dimensions.fitWithinMaxDimension(maxDimension))

private fun ImageInfo.planAt(outputDimensions: ImageDimensions): PromptImagePlan {
    val canPreserve = mimeType.canPreserveSourceBytes
    return PromptImagePlan(
        source = this,
        outputDimensions = outputDimensions,
        outputMimeType = if (canPreserve) mimeType else ImageMimeType.Png,
        preservesSourceBytes = canPreserve && outputDimensions == dimensions,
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

public actual class PromptImageTransformRequest actual constructor(
    sourceBytes: ByteArray,
    public actual val plan: PromptImagePlan,
) {
    private val content: ByteArray = sourceBytes.copyOf()

    public actual val sourceBytes: ByteArray
        get() = content.copyOf()

    internal fun copySourceRange(
        position: Int,
        destination: ByteArray,
        destinationOffset: Int,
        length: Int,
    ): Int {
        if (position !in 0..content.size) {
            throw IndexOutOfBoundsException("source position out of range: $position")
        }
        if (length < 0) {
            throw IllegalArgumentException("length must not be negative: $length")
        }
        val count = minOf(length, content.size - position)
        if (count > 0) {
            content.copyInto(
                destination = destination,
                destinationOffset = destinationOffset,
                startIndex = position,
                endIndex = position + count,
            )
        }
        return count
    }

    internal fun detectJpegExifOrientation(): Int? =
        content.detectJpegExifOrientation()
}
