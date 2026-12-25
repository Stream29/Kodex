package io.github.stream29.kodex.utils.images.codec

import io.github.stream29.kodex.utils.images.EncodedImage
import io.github.stream29.kodex.utils.imageinspection.ImageDimensions
import io.github.stream29.kodex.utils.imageinspection.ImageMimeType
import io.github.stream29.kodex.utils.images.PromptImageTransformRequest
import io.github.stream29.kodex.utils.images.PromptImageTransformer
import kotlin.coroutines.cancellation.CancellationException
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Objects
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.ImageWriteParam
import javax.imageio.ImageWriter
import javax.imageio.metadata.IIOMetadata
import javax.imageio.metadata.IIOMetadataNode
import javax.imageio.stream.MemoryCacheImageInputStream
import org.w3c.dom.Element
import org.w3c.dom.Node

public actual val HostPromptImageTransformer: PromptImageTransformer = AwtPromptImageTransformer

private const val GifImageMetadataFormat = "javax_imageio_gif_image_1.0"
private const val GifStreamMetadataFormat = "javax_imageio_gif_stream_1.0"
private const val JpegImageMetadataFormat = "javax_imageio_jpeg_image_1.0"

internal object AwtPromptImageTransformer : PromptImageTransformer {
    override suspend fun transform(request: PromptImageTransformRequest): EncodedImage {
        val plan = request.plan
        val sourceMimeType = plan.source.mimeType
        val targetDimensions = plan.outputDimensions
        val targetMimeType = plan.outputMimeType
        if (targetMimeType == ImageMimeType.Gif) {
            throw UnsupportedImageCodecException(targetMimeType, "encode")
        }

        val decoded = try {
            RequestSourceInputStream(request).use { input ->
                when (sourceMimeType) {
                    ImageMimeType.Gif -> decodeGifFirstFrame(input, plan.source.dimensions)
                    else -> {
                        val image = ImageIO.read(input)
                            ?: throw ImageCodecException("Unable to decode prompt image with ImageIO")
                        val orientation = if (sourceMimeType == ImageMimeType.Jpeg && targetMimeType == ImageMimeType.Jpeg) {
                            request.detectJpegExifOrientation()
                        } else {
                            null
                        }
                        DecodedSourceImage(
                            image = image,
                            offsetX = 0,
                            offsetY = 0,
                            backgroundColor = null,
                            jpegOrientation = orientation,
                        )
                    }
                }
            }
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
            when {
                targetMimeType == ImageMimeType.Jpeg -> {
                    graphics.color = Color.WHITE
                    graphics.fillRect(0, 0, targetDimensions.width, targetDimensions.height)
                }
                decoded.backgroundColor != null -> {
                    graphics.color = decoded.backgroundColor
                    graphics.fillRect(0, 0, targetDimensions.width, targetDimensions.height)
                }
            }
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            if (sourceMimeType == ImageMimeType.Gif) {
                val canvasDimensions = plan.source.dimensions
                graphics.scale(
                    targetDimensions.width.toDouble() / canvasDimensions.width.toDouble(),
                    targetDimensions.height.toDouble() / canvasDimensions.height.toDouble(),
                )
                graphics.drawImage(decoded.image, decoded.offsetX, decoded.offsetY, null)
            } else {
                graphics.drawImage(decoded.image, 0, 0, targetDimensions.width, targetDimensions.height, null)
            }
        } finally {
            graphics.dispose()
        }

        val outputBytes = try {
            encodeImage(outputImage, targetMimeType, decoded.jpegOrientation)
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

    private fun decodeGifFirstFrame(
        input: InputStream,
        canvasDimensions: ImageDimensions,
    ): DecodedSourceImage {
        MemoryCacheImageInputStream(input).use { imageInput ->
            val readers = ImageIO.getImageReaders(imageInput)
            if (!readers.hasNext()) {
                throw ImageCodecException("Unable to decode prompt image with ImageIO")
            }
            val reader = readers.next()
            try {
                reader.setInput(imageInput, true, true)
                val imageMetadata = reader.getImageMetadata(0)
                    ?: throw ImageCodecException("Missing GIF frame metadata")
                val imageRoot = imageMetadata.getAsTree(GifImageMetadataFormat)
                val descriptor = imageRoot.findChildElement("ImageDescriptor")
                    ?: throw ImageCodecException("Missing GIF ImageDescriptor metadata")

                val offsetX = descriptor.requireIntAttribute("imageLeftPosition")
                val offsetY = descriptor.requireIntAttribute("imageTopPosition")
                val frameWidth = descriptor.requireIntAttribute("imageWidth")
                val frameHeight = descriptor.requireIntAttribute("imageHeight")
                if (
                    frameWidth <= 0 ||
                    frameHeight <= 0 ||
                    frameWidth > canvasDimensions.width ||
                    frameHeight > canvasDimensions.height ||
                    offsetX < 0 ||
                    offsetY < 0 ||
                    offsetX > canvasDimensions.width - frameWidth ||
                    offsetY > canvasDimensions.height - frameHeight
                ) {
                    throw ImageCodecException("GIF frame bounds exceed logical screen")
                }

                val isFullFrame = offsetX == 0 &&
                    offsetY == 0 &&
                    frameWidth == canvasDimensions.width &&
                    frameHeight == canvasDimensions.height
                val declaresTransparency = imageRoot
                    .findChildElement("GraphicControlExtension")
                    ?.attributeOrNull("transparentColorFlag")
                    .equals("TRUE", ignoreCase = true)
                val backgroundColor = if (!isFullFrame && !declaresTransparency) {
                    readGifGlobalBackgroundColor(reader.streamMetadata)
                } else {
                    null
                }

                val frame = reader.read(0)
                    ?: throw ImageCodecException("Unable to decode prompt image with ImageIO")
                if (frame.width != frameWidth || frame.height != frameHeight) {
                    throw ImageCodecException("Decoded GIF frame dimensions do not match ImageDescriptor")
                }
                return DecodedSourceImage(
                    image = frame,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    backgroundColor = backgroundColor,
                    jpegOrientation = null,
                )
            } finally {
                reader.dispose()
            }
        }
    }

    private fun readGifGlobalBackgroundColor(streamMetadata: IIOMetadata?): Color? {
        streamMetadata ?: return null
        val streamRoot = streamMetadata.getAsTree(GifStreamMetadataFormat)
        val globalColorTable = streamRoot.findChildElement("GlobalColorTable") ?: return null
        val backgroundIndex = globalColorTable.intAttributeOrNull("backgroundColorIndex") ?: return null
        val entries = globalColorTable.childNodes
        for (index in 0 until entries.length) {
            val entry = entries.item(index)
            if (entry.nodeName != "ColorTableEntry" || entry !is Element) continue
            if (entry.intAttributeOrNull("index") != backgroundIndex) continue
            val red = entry.intAttributeOrNull("red") ?: return null
            val green = entry.intAttributeOrNull("green") ?: return null
            val blue = entry.intAttributeOrNull("blue") ?: return null
            if (red !in 0..255 || green !in 0..255 || blue !in 0..255) return null
            return Color(red, green, blue)
        }
        return null
    }

    private fun encodeImage(
        image: BufferedImage,
        mimeType: ImageMimeType,
        jpegOrientation: Int?,
    ): ByteArray {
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
                val metadata = if (mimeType == ImageMimeType.Jpeg && jpegOrientation != null && jpegOrientation in 2..8) {
                    createJpegOrientationMetadata(writer, image, param, jpegOrientation)
                } else {
                    null
                }
                writer.write(null, IIOImage(image, null, metadata), param)
            }
        } finally {
            writer.dispose()
        }
        return output.toByteArray()
    }

    private fun createJpegOrientationMetadata(
        writer: ImageWriter,
        image: BufferedImage,
        param: ImageWriteParam,
        orientation: Int,
    ): IIOMetadata {
        val metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(image), param)
            ?: throw ImageCodecException("Unable to create default JPEG image metadata")
        val root = metadata.getAsTree(JpegImageMetadataFormat)
        val markerSequence = root.findChildElement("markerSequence")
            ?: throw ImageCodecException("Missing JPEG markerSequence metadata node")
        val exifNode = IIOMetadataNode("unknown").apply {
            setAttribute("MarkerTag", "225")
            userObject = buildJpegExifOrientationPayload(orientation)
        }
        val firstChild = markerSequence.firstChild
        if (firstChild != null) {
            markerSequence.insertBefore(exifNode, firstChild)
        } else {
            markerSequence.appendChild(exifNode)
        }
        metadata.setFromTree(JpegImageMetadataFormat, root)
        return metadata
    }

    private fun buildJpegExifOrientationPayload(orientation: Int): ByteArray =
        byteArrayOf(
            0x45, 0x78, 0x69, 0x66, 0x00, 0x00,
            0x4d, 0x4d, 0x00, 0x2a, 0x00, 0x00, 0x00, 0x08,
            0x00, 0x01,
            0x01, 0x12, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01,
            0x00, orientation.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
        )
}

private class DecodedSourceImage(
    val image: BufferedImage,
    val offsetX: Int,
    val offsetY: Int,
    val backgroundColor: Color?,
    val jpegOrientation: Int?,
)

private class RequestSourceInputStream(
    private val request: PromptImageTransformRequest,
) : InputStream() {
    private var position: Int = 0
    private val singleByte = ByteArray(1)

    override fun read(): Int {
        val readCount = read(singleByte, 0, 1)
        return if (readCount == -1) -1 else singleByte[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        Objects.checkFromIndexSize(off, len, b.size)
        if (len == 0) return 0
        val count = request.copySourceRange(position, b, off, len)
        if (count == 0) return -1
        position += count
        return count
    }
}

private fun Node.findChildElement(name: String): Element? {
    val children = childNodes
    for (index in 0 until children.length) {
        val child = children.item(index)
        if (child.nodeName == name && child is Element) return child
    }
    return null
}

private fun Element.attributeOrNull(name: String): String? =
    attributes?.getNamedItem(name)?.nodeValue

private fun Element.intAttributeOrNull(name: String): Int? =
    attributeOrNull(name)?.toIntOrNull()

private fun Element.requireIntAttribute(name: String): Int =
    intAttributeOrNull(name)
        ?: throw ImageCodecException("Missing or invalid GIF metadata attribute: $name")
