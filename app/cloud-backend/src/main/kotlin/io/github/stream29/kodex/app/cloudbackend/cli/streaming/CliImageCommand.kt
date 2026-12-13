package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCommandRegistry
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliOption
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliUsage
import io.github.stream29.kodex.app.cloudbackend.cli.core.optionalAgentTarget
import io.github.stream29.kodex.backend.http.CliInputFile
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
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
import kotlinx.coroutines.flow.flowOf
import kotlin.io.encoding.Base64

internal const val CliImageMaxReferenceImages: Int = 5

internal class CliImageFailure(
    message: String,
    val status: HttpStatusCode = HttpStatusCode.BadGateway,
) : RuntimeException(message)

private val MaxCliImageInputBase64Bytes: Int =
    minOf(CliWireProtocol.MaxInputFilesBase64Bytes, MaxMediaPayloadBytes)

private val MaxCliImageOutputBase64Bytes: Int =
    minOf(CliWireProtocol.MaxFileOutputBase64Bytes, MaxMediaPayloadBytes)

/**
 * Decoupled server-side port backing `kodex image`.
 *
 * Implementations receive strictly in-memory [ImageGenToolArguments] (`referencedImagePaths == null`)
 * decoded from client-uploaded `input_files` and return raw generated payload bytes without any
 * cloud host disk I/O.
 */
internal fun interface CliImageBackend {
    suspend fun generateImage(agentId: AgentId?, arguments: ImageGenToolArguments): GeneratedImagePayload
}

/**
 * Registers the streaming `kodex image` command onto [CliCommandRegistry].
 *
 * Security boundary:
 * - Strictly consumes client-uploaded `request.inputFiles` bytes (1:1 aligned with `-i`/`--image`).
 * - Never opens, resolves, stats, or forwards cloud host filesystem paths from argv.
 * - Returns generated image bytes solely via [CliStreamFrame.FileOutput] + [CliStreamFrame.Exit].
 */
internal fun CliCommandRegistry.registerCliImageCommand(backend: CliImageBackend) {
    streaming(
        "image",
        summary = "Generate or edit a PNG or animated GIF image via the backend; no Agent required.",
        options = listOf(
            CliOption("--prompt", "PROMPT", "Image generation or edit prompt.", aliases = listOf("-p")),
            CliOption(
                "--image",
                "PATH",
                "Client-uploaded reference image for editing (repeatable; server reads uploaded bytes only).",
                aliases = listOf("-i"),
                repeatable = true,
            ),
            CliOption(
                "--gif",
                description = "Request looping animated GIF output (2-16 frames; defaults to 9 frames, 200 ms/frame).",
            ),
            CliOption(
                "--frame-count",
                "N",
                "Animated GIF frame count ($MinImageGifFrameCount-$MaxImageGifFrameCount; requires --gif).",
            ),
            CliOption(
                "--frame-duration-ms",
                "MS",
                "Animated GIF duration per frame in milliseconds ($MinImageGifFrameDurationMs-$MaxImageGifFrameDurationMs; requires --gif).",
            ),
            CliOption("--agent", "ID", "Optional Agent ID context.", aliases = listOf("-a")),
        ),
        acceptsInputFiles = true,
    ) { args ->
        args.operands(0)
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
        val declaredImageArgs = args.values("--image")
        val uploadedFiles = request.inputFiles

        if (declaredImageArgs.size > uploadedFiles.size) {
            cliUsage(
                "Missing uploaded input_files for -i/--image (expected ${declaredImageArgs.size}, " +
                    "got ${uploadedFiles.size}); the server never reads host filesystem paths.",
            )
        }
        if (uploadedFiles.size > declaredImageArgs.size) {
            cliUsage(
                "Unexpected extra uploaded input_files (expected ${declaredImageArgs.size}, got ${uploadedFiles.size}).",
            )
        }
        if (uploadedFiles.size > CliImageMaxReferenceImages) {
            cliUsage("At most $CliImageMaxReferenceImages reference images are supported (got ${uploadedFiles.size}).")
        }

        val referencedImages = decodeBoundedUploadedImages(uploadedFiles)
        val targetAgentId = optionalAgentTarget(args)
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
            return@streaming CliResult.Text(
                body = "${failed.message ?: "Image generation failed."}\n",
                exitCode = 1,
                status = failed.status,
            )
        } catch (rejected: IllegalArgumentException) {
            val original = generateSequence<Throwable>(rejected) { it.cause }.firstOrNull { it is GlobalOperationRejected }
            if (original is GlobalOperationRejected) {
                throw BusinessRejected(original.code, original.effect)
            }
            return@streaming CliResult.Text(
                body = "${rejected.message ?: "Image request failed."}\n",
                exitCode = 1,
                status = HttpStatusCode.BadRequest,
            )
        }

        val fileFrame = buildValidatedFileOutputFrame(payload)
            ?: return@streaming CliResult.Text(
                body = "Generated image payload is empty, invalid, or exceeds the 10 MiB limit.\n",
                exitCode = 1,
                status = HttpStatusCode.BadGateway,
            )

        CliResult.Stream(flowOf(fileFrame, CliStreamFrame.Exit(0)))
    }
}

private fun decodeBoundedUploadedImages(inputFiles: List<CliInputFile>): List<ReferencedImageInput> {
    if (inputFiles.isEmpty()) return emptyList()
    var totalBase64Bytes = 0L
    return inputFiles.mapIndexed { index, file ->
        val raw = file.dataBase64.trim()
        if (raw.isEmpty()) {
            cliUsage("Uploaded input file #${index + 1} must not be empty.")
        }
        totalBase64Bytes += raw.length.toLong()
        if (totalBase64Bytes > MaxCliImageInputBase64Bytes.toLong()) {
            cliUsage("Uploaded input images exceed the $MaxCliImageInputBase64Bytes-byte Base64 limit.")
        }
        val bytes = try {
            Base64.Default.decode(raw)
        } catch (_: IllegalArgumentException) {
            cliUsage("Uploaded input file #${index + 1} contains invalid Base64.")
        }
        if (bytes.isEmpty()) {
            cliUsage("Uploaded input file #${index + 1} must not be empty.")
        }
        val canonicalBase64 = Base64.Default.encode(bytes)
        val mimeType = sniffImageMimeType(bytes)
        val ext = imageExtensionForMimeType(mimeType)
        ReferencedImageInput(
            base64 = canonicalBase64,
            mimeType = mimeType,
            fileName = "input-${index + 1}.$ext",
        )
    }
}

private fun buildValidatedFileOutputFrame(payload: GeneratedImagePayload): CliStreamFrame.FileOutput? {
    val compact = buildString(payload.base64.length) {
        for (ch in payload.base64) {
            if (!ch.isWhitespace()) append(ch)
        }
    }
    if (compact.isEmpty() || compact.length > MaxCliImageOutputBase64Bytes) return null
    val decoded = try {
        Base64.Default.decode(compact)
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (decoded.isEmpty()) return null
    val canonical = Base64.Default.encode(decoded)
    if (canonical.length > MaxCliImageOutputBase64Bytes) return null

    val normalizedMediaType = normalizeImageMediaType(payload.mimeType, decoded)
    val extension = imageExtensionForMimeType(normalizedMediaType)
    return CliStreamFrame.FileOutput(
        suggestedFileName = "image.$extension",
        mediaType = normalizedMediaType,
        dataBase64 = canonical,
    )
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
