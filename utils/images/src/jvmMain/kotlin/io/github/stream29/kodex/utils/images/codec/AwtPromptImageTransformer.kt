package io.github.stream29.kodex.utils.images.codec

import io.github.stream29.kodex.utils.images.EncodedImage
import io.github.stream29.kodex.utils.images.ImageMimeType
import io.github.stream29.kodex.utils.images.PromptImageTransformRequest
import io.github.stream29.kodex.utils.images.PromptImageTransformer
import kotlin.coroutines.cancellation.CancellationException
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

public actual val HostPromptImageTransformer: PromptImageTransformer = AwtPromptImageTransformer

internal object AwtPromptImageTransformer : PromptImageTransformer {
    override suspend fun transform(request: PromptImageTransformRequest): EncodedImage {
        val plan = request.plan
        val targetDimensions = plan.outputDimensions
        val targetMimeType = plan.outputMimeType
        if (targetMimeType == ImageMimeType.Gif) {
            throw UnsupportedImageCodecException(targetMimeType, "encode")
        }

        val source = try {
            ImageIO.read(ByteArrayInputStream(request.sourceBytes))
                ?: throw ImageCodecException("Unable to decode prompt image with ImageIO")
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable
            if (throwable is ImageCodecException) throw throwable
            throw ImageCodecException("Unable to decode prompt image with ImageIO", throwable)
        }

        val outputImage = BufferedImage(
            targetDimensions.width,
            targetDimensions.height,
            when (targetMimeType) {
                ImageMimeType.Jpeg -> BufferedImage.TYPE_INT_RGB
                ImageMimeType.Png -> BufferedImage.TYPE_INT_ARGB
                ImageMimeType.Gif -> throw UnsupportedImageCodecException(targetMimeType, "encode")
            },
        )
        val graphics = outputImage.createGraphics()
        try {
            if (targetMimeType == ImageMimeType.Jpeg) {
                graphics.color = Color.WHITE
                graphics.fillRect(0, 0, targetDimensions.width, targetDimensions.height)
            }
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.drawImage(source, 0, 0, targetDimensions.width, targetDimensions.height, null)
        } finally {
            graphics.dispose()
        }

        val outputBytes = try {
            encodeImage(outputImage, targetMimeType)
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable
            if (throwable is UnsupportedImageCodecException) throw throwable
            if (throwable is ImageCodecException) throw throwable
            throw ImageCodecException("Unable to encode prompt image with ImageIO", throwable)
        }

        return EncodedImage(
            bytes = outputBytes,
            mimeType = targetMimeType,
            dimensions = targetDimensions,
        )
    }

    private fun encodeImage(image: BufferedImage, mimeType: ImageMimeType): ByteArray {
        val formatName = when (mimeType) {
            ImageMimeType.Png -> "png"
            ImageMimeType.Jpeg -> "jpeg"
            ImageMimeType.Gif -> throw UnsupportedImageCodecException(mimeType, "encode")
        }
        val output = ByteArrayOutputStream()
        val writers = ImageIO.getImageWritersByFormatName(formatName)
        if (!writers.hasNext()) {
            throw UnsupportedImageCodecException(mimeType, "encode")
        }
        val writer = writers.next()
        try {
            ImageIO.createImageOutputStream(output).use { imageStream ->
                writer.output = imageStream
                val param = writer.defaultWriteParam
                if (mimeType == ImageMimeType.Jpeg && param.canWriteCompressed()) {
                    param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    param.compressionQuality = 0.85f
                }
                writer.write(null, IIOImage(image, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return output.toByteArray()
    }
}
