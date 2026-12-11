@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.CliInputFile
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writeBytes
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

internal class CliFileBridge(
    private val outputDirectory: () -> Path,
    private val mcpMediaRoot: () -> Path,
) {
    constructor(outputDirectory: () -> Path) : this(
        outputDirectory = outputDirectory,
        mcpMediaRoot = { Path(KodexHome, "media", "mcp") },
    )
    suspend fun readInputs(paths: List<String>): List<CliInputFile> {
        require(paths.size <= CliWireProtocol.MaxInputFiles) {
            "Too many CLI input files (max ${CliWireProtocol.MaxInputFiles})."
        }
        var remaining = CliWireProtocol.MaxInputFilesBase64Bytes
        return paths.map { name ->
            require(name.isNotBlank()) { "Image path must not be blank." }
            val path = Path(name)
            val metadata = SystemCoroutineFileSystem.metadataOrNull(path)
            require(metadata?.isRegularFile == true) { "Image input is not a regular file: $name" }
            val maxBytes = (remaining / 4) * 3L
            require(metadata.size <= maxBytes) { "CLI input images exceed their total Base64 byte limit." }
            val bytes = SystemCoroutineFileSystem.readBytes(path, maxByteCount = maxBytes + 1)
            require(bytes.size <= maxBytes) { "CLI input images exceed their total Base64 byte limit." }
            val encoded = Base64.encode(bytes)
            remaining -= encoded.length
            CliInputFile(encoded)
        }
    }

    suspend fun writeOutput(frame: CliStreamFrame.FileOutput): Path {
        val name = frame.suggestedFileName
        val extension = when (frame.mediaType.lowercase()) {
            "image/png" -> ".png"
            "image/jpeg" -> ".jpg"
            "image/webp" -> ".webp"
            "image/gif" -> ".gif"
            else -> ""
        }
        val safeName = name.takeIf { it.matches(SafeFileName) } ?: "output$extension"
        val directory = outputDirectory()
        SystemCoroutineFileSystem.createDirectories(directory)
        val path = Path(directory, "${Uuid.random()}-$safeName")
        val bytes = Base64.decode(frame.dataBase64)
        var created = false
        try {
            SystemCoroutineFileSystem.useSink(path, mustCreate = true) { sink ->
                created = true
                sink.writeBytes(bytes)
                sink.flush()
            }
        } catch (failure: Throwable) {
            if (created) withContext(NonCancellable) {
                runCatching { SystemCoroutineFileSystem.delete(path, mustExist = false) }
            }
            throw failure
        }
        return path
    }

    suspend fun materializeMcpResult(serverName: String, body: String): String {
        if (!serverName.matches(SafeFileName)) return body
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return body
        val content = root["content"] as? JsonArray ?: return body
        var rewritten = false
        val updatedContent = content.map { item ->
            val obj = item as? JsonObject ?: return@map item
            val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val data = (obj["data"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val mimeType = (obj["mimeType"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (type != "image" || data == null || mimeType == null) return@map item
            val savedPath = writeMcpMediaFile(serverName, mimeType, data)
            rewritten = true
            buildJsonObject {
                for ((key, value) in obj) {
                    if (key != "type" && key != "data" && key != "mimeType" && key != "path") {
                        put(key, value)
                    }
                }
                put("type", "image_file")
                put("mimeType", mimeType)
                put("path", savedPath.toString())
            }
        }
        if (!rewritten) return body
        val trailingNewline = if (body.endsWith("\n")) "\n" else ""
        val updatedRoot = buildJsonObject {
            for ((key, value) in root) {
                if (key == "content") put(key, JsonArray(updatedContent)) else put(key, value)
            }
        }
        return Json.encodeToString(JsonObject.serializer(), updatedRoot) + trailingNewline
    }

    private suspend fun writeMcpMediaFile(serverName: String, mediaType: String, dataBase64: String): Path {
        val extension = mediaExtension(mediaType)
        val directory = Path(mcpMediaRoot(), serverName)
        SystemCoroutineFileSystem.createDirectories(directory)
        val path = Path(directory, "${Uuid.random()}$extension")
        val bytes = Base64.decode(dataBase64)
        var created = false
        try {
            SystemCoroutineFileSystem.useSink(path, mustCreate = true) { sink ->
                created = true
                sink.writeBytes(bytes)
                sink.flush()
            }
        } catch (failure: Throwable) {
            if (created) withContext(NonCancellable) {
                runCatching { SystemCoroutineFileSystem.delete(path, mustExist = false) }
            }
            throw failure
        }
        return path
    }
}

private fun mediaExtension(mediaType: String): String = when (mediaType.lowercase()) {
    "image/png" -> ".png"
    "image/jpeg" -> ".jpg"
    "image/webp" -> ".webp"
    "image/gif" -> ".gif"
    else -> ".bin"
}

private val SafeFileName = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,119}")
