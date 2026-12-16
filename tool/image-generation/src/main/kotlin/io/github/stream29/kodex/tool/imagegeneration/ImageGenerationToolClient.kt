package io.github.stream29.kodex.tool.imagegeneration

import io.github.stream29.kodex.openai.ImageBackground
import io.github.stream29.kodex.openai.ImageEditRequest
import io.github.stream29.kodex.openai.ImageGenerationRequest
import io.github.stream29.kodex.openai.ImageOutputFormat
import io.github.stream29.kodex.openai.ImageQuality
import io.github.stream29.kodex.openai.ImageUrl
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponseResultException
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.getOrThrow
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.ImageGifOptions
import io.github.stream29.kodex.rpc.models.MaxImageGifFrameCount
import io.github.stream29.kodex.rpc.models.MaxImageGifFrameDurationMs
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.github.stream29.kodex.rpc.models.MinImageGifFrameCount
import io.github.stream29.kodex.rpc.models.MinImageGifFrameDurationMs
import io.github.stream29.kodex.utils.images.ImageMimeType

public open class ImageGenerationToolException(
    message: String,
) : IllegalArgumentException(message)

public class ImagePayloadInputRejected(message: String) : ImageGenerationToolException(message)
public class ImagePayloadProviderFailed(message: String) : ImageGenerationToolException(message)

/**
 * Backend image-generation client used by `AgentRuntimeRpc.generateImage` and `kodex image`.
 */
public class ImageGenerationToolClient(
    private val client: OpenAiClient,
    private val model: OpenAiModelId = ImageGenDefaultModel,
    private val target: ProviderTarget,
) {
    /**
     * Generates or edits a PNG or animated GIF image purely in memory from client-supplied [arguments],
     * enforcing the 10 MiB encoded payload budget on both input and output with zero backend disk I/O.
     */
    public suspend fun generatePayload(
        arguments: ImageGenToolArguments,
    ): GeneratedImagePayload {
        if (!arguments.referencedImagePaths.isNullOrEmpty()) {
            throw ImagePayloadInputRejected(
                "Backend image generation does not read host filesystem paths; supply inline `referenced_images` from the CLI host.",
            )
        }
        val response = when (val request = inMemoryRequestFor(arguments)) {
            is ImageToolRequest.Generate -> client.generateImage(request.value, target = target)
            is ImageToolRequest.Edit -> client.editImage(request.value, target = target)
        }
        val b64Json = try {
            response.getOrThrow()
        } catch (failure: OpenAiResponseResultException) {
            throw ImagePayloadProviderFailed(
                "image generation failed: ${failure.error.messageText ?: failure.error}",
            )
        }.data.firstOrNull()?.b64Json?.trim()
            ?: throw ImagePayloadProviderFailed("image generation returned no image data")

        if (b64Json.length > MaxMediaPayloadBytes) {
            throw ImagePayloadProviderFailed(
                "generated image encoded payload (${b64Json.length} bytes) exceeds 10 MiB limit ($MaxMediaPayloadBytes bytes)",
            )
        }
        return GeneratedImagePayload(
            base64 = b64Json,
            mimeType = detectGeneratedImageMimeType(b64Json).mime,
        )
    }

    private fun inMemoryRequestFor(
        arguments: ImageGenToolArguments,
    ): ImageToolRequest {
        if (arguments.prompt.isBlank()) {
            throw ImagePayloadInputRejected("`prompt` must not be blank")
        }
        val gif = validateGifOptions(arguments.gif)
        val refs = arguments.referencedImages
        if (refs.size > ImageGenMaxEditImages) {
            throw ImagePayloadInputRejected("`referenced_images` must contain at most $ImageGenMaxEditImages images")
        }
        return when {
            refs.isEmpty() && arguments.numLastImagesToInclude == null -> {
                ImageToolRequest.Generate(
                    ImageGenerationRequest(
                        prompt = arguments.prompt,
                        background = ImageBackground.Auto,
                        model = model,
                        n = null,
                        quality = ImageQuality.Auto,
                        size = "auto",
                        outputFormat = gif?.let { ImageOutputFormat.Gif },
                        frameCount = gif?.frameCount,
                        frameDurationMs = gif?.frameDurationMs,
                    ),
                )
            }
            refs.isNotEmpty() && arguments.numLastImagesToInclude == null -> {
                var totalEncodedBytes = 0L
                val imageUrls = refs.map { ref ->
                    val cleaned = ref.base64.trim()
                    if (cleaned.isEmpty()) {
                        throw ImagePayloadInputRejected("`referenced_images` must not contain blank image data")
                    }
                    totalEncodedBytes += cleaned.length.toLong()
                    if (totalEncodedBytes > MaxMediaPayloadBytes.toLong()) {
                        throw ImagePayloadInputRejected(
                            "referenced images encoded payload ($totalEncodedBytes bytes) exceeds 10 MiB limit ($MaxMediaPayloadBytes bytes)",
                        )
                    }
                    val mime = ref.mimeType.trim().ifEmpty { "image/png" }
                    ImageUrl("data:$mime;base64,$cleaned")
                }
                ImageToolRequest.Edit(
                    ImageEditRequest(
                        images = imageUrls,
                        prompt = arguments.prompt,
                        background = ImageBackground.Auto,
                        model = model,
                        n = null,
                        quality = ImageQuality.Auto,
                        size = "auto",
                        outputFormat = gif?.let { ImageOutputFormat.Gif },
                        frameCount = gif?.frameCount,
                        frameDurationMs = gif?.frameDurationMs,
                    ),
                )
            }
            refs.isEmpty() && arguments.numLastImagesToInclude != null -> {
                val conversationImageCount = requireNotNull(arguments.numLastImagesToInclude)
                validateConversationImageCount(conversationImageCount)
                throw ImagePayloadInputRejected("`num_last_images_to_include` requires conversation history from the agent loop")
            }
            else -> {
                throw ImagePayloadInputRejected(
                    "provide only one of `referenced_images` or `num_last_images_to_include`",
                )
            }
        }
    }

    private fun validateGifOptions(
        gif: ImageGifOptions?,
    ): ImageGifOptions? {
        if (gif == null) return null
        gif.frameCount?.let { count ->
            if (count !in MinImageGifFrameCount..MaxImageGifFrameCount) {
                throw ImagePayloadInputRejected(
                    "`gif.frame_count` must be between $MinImageGifFrameCount and $MaxImageGifFrameCount",
                )
            }
        }
        gif.frameDurationMs?.let { durationMs ->
            if (durationMs !in MinImageGifFrameDurationMs..MaxImageGifFrameDurationMs) {
                throw ImagePayloadInputRejected(
                    "`gif.frame_duration_ms` must be between $MinImageGifFrameDurationMs and $MaxImageGifFrameDurationMs",
                )
            }
        }
        return gif
    }

    private fun detectGeneratedImageMimeType(b64Json: String): ImageMimeType {
        val header = buildString(8) {
            for (ch in b64Json) {
                if (!ch.isWhitespace()) {
                    append(ch)
                    if (length == 8) break
                }
            }
        }
        return if (header == "R0lGODdh" || header == "R0lGODlh") {
            ImageMimeType.Gif
        } else {
            ImageMimeType.Png
        }
    }

    private fun validateConversationImageCount(
        count: Long,
    ) {
        if (count !in 1L..ImageGenMaxEditImages.toLong()) {
            throw ImagePayloadInputRejected("`num_last_images_to_include` must be between 1 and $ImageGenMaxEditImages")
        }
    }

    private sealed interface ImageToolRequest {
        data class Generate(val value: ImageGenerationRequest) : ImageToolRequest
        data class Edit(val value: ImageEditRequest) : ImageToolRequest
    }
}
