@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliHandlers
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliMediaGateway
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.decodeCliMediaBase64
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliUsage
import io.github.stream29.kodex.app.cloudbackend.cli.core.optionalAgentTarget
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.ImageGifOptions
import io.github.stream29.kodex.rpc.models.MaxImageGifFrameCount
import io.github.stream29.kodex.rpc.models.MaxImageGifFrameDurationMs
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.github.stream29.kodex.rpc.models.MinImageGifFrameCount
import io.github.stream29.kodex.rpc.models.MinImageGifFrameDurationMs
import io.github.stream29.kodex.rpc.models.ReferencedImageInput
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import io.ktor.http.HttpStatusCode
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

internal const val CliImageMaxReferenceImages: Int = 5

internal class CliImageFailure(
    message: String,
    val status: HttpStatusCode = HttpStatusCode.BadGateway,
) : RuntimeException(message)

/** Receives reference bytes in memory; no path is opened on the cloud host. */
internal fun interface CliImageBackend {
    suspend fun generateImage(agentId: AgentId?, arguments: ImageGenToolArguments): GeneratedImagePayload
}

internal fun CliHandlers.registerCliImageCommand(media: CliMediaGateway, backend: CliImageBackend) {
    command(CliCommandId.Image) { args ->
        val prompt = args.option("--prompt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: cliUsage("Missing or blank --prompt.")
        val gifRequested = args.flag("--gif")
        val frameCountRaw = args.option("--frame-count")
        val frameDurationMsRaw = args.option("--frame-duration-ms")
        if ((frameCountRaw != null || frameDurationMsRaw != null) && !gifRequested) {
            cliUsage("--frame-count and --frame-duration-ms require --gif.")
        }
        val frameCount = frameCountRaw?.let { raw ->
            val parsed = raw.trim().toIntOrNull()
                ?: cliUsage("Invalid --frame-count '$raw'; expected an integer between $MinImageGifFrameCount and $MaxImageGifFrameCount.")
            if (parsed !in MinImageGifFrameCount..MaxImageGifFrameCount) {
                cliUsage("--frame-count must be between $MinImageGifFrameCount and $MaxImageGifFrameCount (got $parsed).")
            }
            parsed
        }
        val frameDurationMs = frameDurationMsRaw?.let { raw ->
            val parsed = raw.trim().toIntOrNull()
                ?: cliUsage("Invalid --frame-duration-ms '$raw'; expected an integer between $MinImageGifFrameDurationMs and $MaxImageGifFrameDurationMs.")
            if (parsed !in MinImageGifFrameDurationMs..MaxImageGifFrameDurationMs) {
                cliUsage("--frame-duration-ms must be between $MinImageGifFrameDurationMs and $MaxImageGifFrameDurationMs (got $parsed).")
            }
            parsed
        }
        val gif = if (gifRequested) {
            ImageGifOptions(frameCount = frameCount, frameDurationMs = frameDurationMs)
        } else {
            null
        }
        val paths = args.values("--image")
        if (paths.size > CliImageMaxReferenceImages) {
            cliUsage("At most $CliImageMaxReferenceImages reference images are supported (got ${paths.size}).")
        }
        val targetAgentId = optionalAgentTarget(args)
        val target = media.target(args.option("--env"), targetAgentId)
        var remainingBytes = MaxMediaPayloadBytes.toLong()
        val referencedImages = paths.mapIndexed { index, path ->
            if (remainingBytes <= 0) cliUsage("Reference images exceed the combined $MaxMediaPayloadBytes-byte limit.")
            val bytes = media.readReference(target, path, remainingBytes)
            if (bytes.isEmpty()) cliUsage("Reference image #${index + 1} is empty.")
            remainingBytes -= bytes.size
            val mimeType = sniffImageMimeType(bytes)
            ReferencedImageInput(
                base64 = Base64.Default.encode(bytes),
                mimeType = mimeType,
                fileName = "input-${index + 1}.${imageExtensionForMimeType(mimeType)}",
            )
        }
        val arguments = ImageGenToolArguments(
            prompt = prompt,
            referencedImages = referencedImages,
            referencedImagePaths = null,
            numLastImagesToInclude = null,
            gif = gif,
        )

        val payload = try {
            backend.generateImage(targetAgentId, arguments)
        } catch (failed: CliImageFailure) {
            return@command CliResult.Text(
                body = "${failed.message ?: "Image generation failed."}\n",
                exitCode = 1,
                status = failed.status,
            )
        } catch (rejected: IllegalArgumentException) {
            val original = generateSequence<Throwable>(rejected) { it.cause }.firstOrNull { it is GlobalOperationRejected }
            if (original is GlobalOperationRejected) {
                throw BusinessRejected(original.code, original.effect)
            }
            return@command CliResult.Text(
                body = "${rejected.message ?: "Image request failed."}\n",
                exitCode = 1,
                status = HttpStatusCode.BadRequest,
            )
        }

        val bytes = decodeCliMediaBase64(payload.base64)
            ?: return@command CliResult.Text(
                body = "Generated image payload is empty, invalid, or exceeds the 10 MiB limit.\n",
                exitCode = 1,
                status = HttpStatusCode.BadGateway,
            )
        val extension = imageExtensionForMimeType(normalizeImageMediaType(payload.mimeType, bytes))
        val path = media.save(target, "media/generated/global/${Uuid.random()}-image.$extension", bytes)
        CliResult.Text("$path\n")
    }
}

private fun normalizeImageMediaType(rawMimeType: String, bytes: ByteArray): String =
    when (rawMimeType.trim().lowercase()) {
        "image/png" -> if (sniffImageMimeType(bytes) == "image/gif") "image/gif" else "image/png"
        "image/jpeg", "image/jpg" -> "image/jpeg"
        "image/webp" -> "image/webp"
        "image/gif" -> "image/gif"
        else -> sniffImageMimeType(bytes)
    }

private fun sniffImageMimeType(bytes: ByteArray): String {
    if (bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte() &&
        bytes[4] == 0x0D.toByte() &&
        bytes[5] == 0x0A.toByte() &&
        bytes[6] == 0x1A.toByte() &&
        bytes[7] == 0x0A.toByte()
    ) {
        return "image/png"
    }
    if (bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() &&
        bytes[1] == 0xD8.toByte() &&
        bytes[2] == 0xFF.toByte()
    ) {
        return "image/jpeg"
    }
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte()
    ) {
        return "image/webp"
    }
    if (bytes.size >= 6 &&
        bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() &&
        (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
        bytes[5] == 'a'.code.toByte()
    ) {
        return "image/gif"
    }
    return "image/png"
}

private fun imageExtensionForMimeType(mediaType: String): String = when (mediaType.lowercase()) {
    "image/jpeg", "image/jpg" -> "jpg"
    "image/webp" -> "webp"
    "image/gif" -> "gif"
    else -> "png"
}
