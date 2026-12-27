@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.server.streaming

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.server.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.utils.imageinspection.InvalidImageException
import io.github.stream29.kodex.utils.images.PromptImageMode
import io.github.stream29.kodex.utils.images.PromptImageTransformRequest
import io.github.stream29.kodex.utils.images.PromptImages
import io.github.stream29.kodex.utils.images.codec.HostPromptImageTransformer
import io.github.stream29.kodex.utils.images.codec.ImageCodecException
import io.github.stream29.kodex.utils.images.codec.UnsupportedImageCodecException
import io.github.stream29.kodex.utils.imageinspection.detectImageInfo
import io.github.stream29.kodex.utils.imageinspection.detectRawMediaMimeType
import io.github.stream29.kodex.utils.imageinspection.detectWebpDimensions
import io.github.stream29.kodex.utils.images.planPromptImage
import io.github.stream29.kodex.utils.images.toPromptImage
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException

private const val CliImageMaxSourceBytes: Long = 64L * 1024 * 1024
private const val CliImageMinResizeDimension: Int = 256
private const val CliImageMaxResizeAttempts: Int = 6

internal fun encodedBase64Length(rawByteCount: Long): Long {
    require(rawByteCount >= 0L) { "rawByteCount must not be negative." }
    return ((rawByteCount + 2L) / 3L) * 4L
}

internal fun maxRawBytesForEncodedBudget(remainingEncodedBytes: Long): Long =
    if (remainingEncodedBytes < 4L) 0L else (remainingEncodedBytes / 4L) * 3L

/** Receives reference bytes in memory; no path is opened on the cloud host. */
public fun interface CliImageBackend {
    public suspend fun generateImage(agentId: AgentId?, arguments: ImageGenToolArguments): GeneratedImagePayload
}

public fun CliHandlers.registerCliImageCommand(media: CliMediaGateway, backend: CliImageBackend): Unit {
    command(CliCommandId.Image) { args ->
        val parsed = args.requireParsed<ParsedStaticArgs.Image>()
        val gif = if (args.flag("--gif")) {
            ImageGifOptions(
                frameCount = parsed.frameCount,
                frameDurationMs = parsed.frameDurationMs,
            )
        } else {
            null
        }
        val paths = args.values("--image")
        val targetAgentId = optionalAgentTarget(args)
        val target = media.target(args.option("--env"), targetAgentId)
        media.requireOutput(target)
        var remainingEncodedBytes = MaxMediaPayloadBytes.toLong()
        val referencedImages = paths.mapIndexed { index, path ->
            if (remainingEncodedBytes < 4L) {
                cliUsage("Reference images exceed the combined $MaxMediaPayloadBytes-byte Base64 encoded payload limit.")
            }
            val sourceBytes = media.readReference(
                target = target,
                rawPath = path,
                maxBytes = CliImageMaxSourceBytes,
                exceededMessage = "Reference image #${index + 1} exceeds the $CliImageMaxSourceBytes-byte source file read limit.",
            )
            if (sourceBytes.isEmpty()) cliUsage("Reference image #${index + 1} is empty.")
            val maxFinalRawBytes = maxRawBytesForEncodedBudget(remainingEncodedBytes)
            val prepared = prepareReferenceImage(index, sourceBytes, maxFinalRawBytes)
            if (prepared.bytes.isEmpty()) cliUsage("Reference image #${index + 1} is empty.")
            val encodedLength = encodedBase64Length(prepared.bytes.size.toLong())
            if (encodedLength > remainingEncodedBytes) {
                cliUsage("Reference images exceed the combined $MaxMediaPayloadBytes-byte Base64 encoded payload limit.")
            }
            val encoded = Base64.Default.encode(prepared.bytes)
            remainingEncodedBytes -= encoded.length.toLong()
            ReferencedImageInput(
                base64 = encoded,
                mimeType = prepared.mimeType,
            )
        }
        val arguments = ImageGenToolArguments(
            prompt = parsed.prompt,
            referencedImages = referencedImages,
            gif = gif,
        )

        if (paths.isNotEmpty()) {
            verifyMediaCaller()
            media.requireAgent(targetAgentId)
            media.requireOutput(target)
        }
        val payload = backend.generateImage(targetAgentId, arguments)
        val bytes = decodeCliMediaBase64(payload.base64)
            ?: throw BusinessRejected(
                BusinessErrorCode.PROVIDER_FAILED,
                BusinessEffect.Unknown,
                message = "Generated image payload is empty, invalid, or exceeds the 10 MiB limit.",
            )
        val extension = imageExtensionForMimeType(payload.mimeType)
        verifyMediaCaller()
        media.requireAgent(targetAgentId)
        val path = media.save(target, "media/generated/global/${Uuid.random()}-image.$extension", bytes)
        CliResult.Text("$path\n")
    }
}

private class PreparedReferenceImage(
    val bytes: ByteArray,
    val mimeType: String,
)

private suspend fun prepareReferenceImage(
    index: Int,
    sourceBytes: ByteArray,
    maxFinalRawBytes: Long,
): PreparedReferenceImage {
    val label = "Reference image #${index + 1}"
    try {
        val info = sourceBytes.detectImageInfo()
        if (info != null) {
            var prepared = sourceBytes.toPromptImage(PromptImageMode.Original, HostPromptImageTransformer)
            var preparedBytes = prepared.bytes
            if (preparedBytes.size.toLong() > maxFinalRawBytes) {
                var currentMaxSide = maxOf(info.dimensions.width, info.dimensions.height)
                for (attempt in 0 until CliImageMaxResizeAttempts) {
                    val targetMaxSide = if (currentMaxSide > PromptImages.MaxDimension) {
                        PromptImages.MaxDimension
                    } else {
                        maxOf(CliImageMinResizeDimension, (currentMaxSide * 3) / 4)
                    }
                    val plan = info.planPromptImage(targetMaxSide)
                    if (plan.outputDimensions == prepared.dimensions) break
                    prepared = HostPromptImageTransformer.transform(PromptImageTransformRequest(sourceBytes, plan))
                    preparedBytes = prepared.bytes
                    currentMaxSide = maxOf(prepared.dimensions.width, prepared.dimensions.height)
                    if (preparedBytes.size.toLong() <= maxFinalRawBytes) break
                }
            }
            return PreparedReferenceImage(bytes = preparedBytes, mimeType = prepared.mimeType.mime)
        }
        if (sourceBytes.detectRawMediaMimeType() == "image/webp") {
            sourceBytes.detectWebpDimensions()
            return PreparedReferenceImage(bytes = sourceBytes, mimeType = "image/webp")
        }
        cliUsage("$label is not a supported image format (supported: PNG, JPEG, GIF, WebP).")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: InvalidImageException) {
        cliUsage("$label is invalid: ${failure.reason}.")
    } catch (_: ImageCodecException) {
        cliUsage("$label could not be decoded or encoded.")
    } catch (failure: UnsupportedImageCodecException) {
        cliUsage("$label uses an unsupported codec capability (${failure.mimeType.mime}).")
    }
}

private fun imageExtensionForMimeType(mediaType: String): String = when (mediaType.trim().lowercase()) {
    "image/gif" -> "gif"
    "image/jpeg", "image/jpg" -> "jpg"
    "image/webp" -> "webp"
    else -> "png"
}
