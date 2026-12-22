package io.github.stream29.kodex.provider

import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.openai.ImageBackground
import io.github.stream29.kodex.openai.ImageEditRequest
import io.github.stream29.kodex.openai.ImageGenerationRequest
import io.github.stream29.kodex.openai.ImageOutputFormat
import io.github.stream29.kodex.openai.ImageQuality
import io.github.stream29.kodex.openai.ImageUrl
import io.github.stream29.kodex.openai.OpenAiErrorResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponseResultException
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.getOrThrow
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.MaxImageReferenceImages
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.github.stream29.kodex.utils.images.ImageMimeType

public open class ImageGenerationToolException(
    message: String,
) : IllegalArgumentException(message)

public class ImagePayloadInputRejected(message: String) : ImageGenerationToolException(message)
public class ImagePayloadProviderFailed(message: String) : ImageGenerationToolException(message)

/**
 * Backend in-process image-generation client used by `kodex image`.
 */
public class ImageGenerationToolClient(
    private val client: OpenAiClient,
    private val model: OpenAiModelId = ImageGenDefaultModel,
    private val target: ProviderTarget,
) {
    /**
     * Generates or edits a PNG or animated GIF image purely in memory from prepared [arguments],
     * enforcing the 10 MiB encoded payload budget on both input and output with zero backend disk I/O.
     */
    public suspend fun generatePayload(
        arguments: ImageGenToolArguments,
    ): GeneratedImagePayload {
        val response = when (val request = inMemoryRequestFor(arguments)) {
            is ImageToolRequest.Generate -> client.generateImage(request.value, target = target)
            is ImageToolRequest.Edit -> client.editImage(request.value, target = target)
        }
        val b64Json = try {
            response.getOrThrow()
        } catch (failure: OpenAiResponseResultException) {
            throw ImagePayloadProviderFailed(
                formatImageProviderFailure(failure.error, target.bearerToken),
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
        val gif = arguments.gif
        val refs = arguments.referencedImages
        if (refs.size > MaxImageReferenceImages) {
            throw ImagePayloadInputRejected("`referenced_images` must contain at most $MaxImageReferenceImages images")
        }
        return if (refs.isEmpty()) {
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
        } else {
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
    }

    private fun formatImageProviderFailure(
        error: OpenAiErrorResponse,
        bearerToken: String,
    ): String {
        fun sanitize(raw: String?, maxChars: Int): String? {
            val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
            val withoutToken = bearerToken.takeIf(String::isNotEmpty)?.let { token ->
                val trimmedToken = token.trim()
                val replaced = trimmed.replace(token, "[redacted]")
                if (trimmedToken.isNotEmpty() && trimmedToken != token) {
                    replaced.replace(trimmedToken, "[redacted]")
                } else {
                    replaced
                }
            } ?: trimmed
            return withoutToken
                .protectDiagnosticCredentials()
                .singleLineDiagnostic()
                .trim()
                .takeIf(String::isNotEmpty)
                ?.boundDiagnostic(maxChars)
        }

        val meta = buildList {
            error.diagnostic?.httpStatus?.let { add("HTTP $it") }
            error.diagnostic?.reason?.name?.let { add(it) }
            val errorType = sanitize(error.error?.type ?: error.type ?: error.diagnostic?.errorType, 128)
            val errorCode = sanitize(error.error?.code ?: error.code ?: error.diagnostic?.errorCode, 128)
            errorType?.let { add("type=$it") }
            errorCode?.let { if (it != errorType) add("code=$it") }
        }.joinToString(", ")

        val rawDetail = (error.messageText ?: error.diagnostic?.errorMessage)?.substringBefore("; preview")
        val detail = sanitize(rawDetail, 512)

        val message = when {
            meta.isNotEmpty() && detail != null -> "image generation failed ($meta): $detail"
            detail != null -> "image generation failed: $detail"
            meta.isNotEmpty() -> "image generation failed ($meta)"
            else -> "image generation failed: provider returned an error without details"
        }
        return message.boundDiagnostic(512)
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

    private sealed interface ImageToolRequest {
        data class Generate(val value: ImageGenerationRequest) : ImageToolRequest
        data class Edit(val value: ImageEditRequest) : ImageToolRequest
    }
}
