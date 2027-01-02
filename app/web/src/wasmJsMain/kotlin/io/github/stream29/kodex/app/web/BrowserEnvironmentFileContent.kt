@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileConflictReason
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileKind
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileLocation
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileRead
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileStat
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileUnavailableException
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileWriteResult
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FileReadCondition
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.rpc.browser.resolveBrowserBackendUrl
import io.github.stream29.kodex.utils.browser.abortBrowserController
import io.github.stream29.kodex.utils.browser.browserAbortSignal
import io.github.stream29.kodex.utils.browser.browserUint8ArrayFromByteArray
import io.github.stream29.kodex.utils.browser.copyBrowserBytes
import io.github.stream29.kodex.utils.browser.createBrowserAbortController
import io.github.stream29.kodex.utils.browser.readBoundedBrowserStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.kotlincrypto.hash.sha2.SHA256
import org.w3c.fetch.ERROR
import org.w3c.fetch.Headers
import org.w3c.fetch.NO_STORE
import org.w3c.fetch.RequestCache
import org.w3c.fetch.RequestCredentials
import org.w3c.fetch.RequestMode
import org.w3c.fetch.RequestRedirect
import org.w3c.fetch.SAME_ORIGIN
import org.w3c.files.Blob
import org.w3c.files.BlobPropertyBag
import kotlin.js.JsAny
import kotlin.js.JsArray
import kotlin.js.JsName
import kotlin.js.Promise
import kotlin.js.set
import kotlin.js.unsafeCast
import kotlin.time.Clock
import kotlin.uuid.Uuid

internal class EnvironmentFileProtocolException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

private inline fun protocolCheck(condition: Boolean, message: () -> String) {
    if (!condition) throw EnvironmentFileProtocolException(message())
}

internal class BrowserEnvironmentFileContent(
    private val protocol: String,
    private val observer: (BusinessCallException) -> Unit,
    private val fetch: (JsAny) -> Promise<JsAny> = ::fetchFile,
) {
    private var activeReadCount: Int = 0
    private var activeWriteCount: Int = 0

    internal val hasActiveTransfers: Boolean
        get() = activeReadCount > 0 || activeWriteCount > 0

    suspend fun read(
        location: EnvironmentFileLocation,
        maxBytes: Long? = null,
        condition: FileReadCondition = FileReadCondition.Once,
    ): EnvironmentFileRead {
        val limit = minOf(maxBytes ?: EnvironmentPreviewMaxBytes, EnvironmentPreviewMaxBytes)
        require(limit > 0)
        val ifVersion = when (condition) {
            FileReadCondition.Once -> null
            FileReadCondition.Observe -> ""
            is FileReadCondition.IfChanged -> {
                protocolCheck(condition.version.isSha256()) {
                    "Expected a lowercase SHA-256 environment file version."
                }
                condition.version
            }
        }
        val url = contentUrl(location.environmentId, location.path) + "&$EnvironmentFilePreviewParameter=$limit" +
            (ifVersion?.let { "&$EnvironmentFileIfVersionParameter=${encodeParam(it)}" } ?: "")
        activeReadCount++
        return try {
            exchange(url, null) { response, controller ->
            val status = status(response)
            val size = header(response, EnvironmentFileSizeHeader)?.toLongOrNull()
            val rawPathHeader = header(response, EnvironmentFilePathHeader)
            val name = rawPathHeader?.let { encoded ->
                try {
                    decodePath(encoded).takeIf { it.isNotBlank() }
                } catch (failure: Throwable) {
                    if (failure is CancellationException) throw failure
                    throw EnvironmentFileProtocolException("Invalid environment file path header.", failure)
                }
            }
            val effectiveLimit = name?.environmentPreviewLimit(limit)
            val version = header(response, EnvironmentFileVersionHeader)
            if (status == 204) {
                protocolCheck(
                    condition is FileReadCondition.IfChanged &&
                        version == condition.version &&
                        name != null &&
                        effectiveLimit != null &&
                        size != null &&
                        size in 0..effectiveLimit,
                ) { "Invalid unchanged environment file response." }
                return@exchange EnvironmentFileRead.Unchanged
            }
            if (status == 413 && name != null && effectiveLimit != null && size != null && size > effectiveLimit) {
                return@exchange EnvironmentFileRead.Content(
                    environmentFileTooLarge(name, size, effectiveLimit),
                    version = null,
                )
            }
            if (status != 200) {
                val mediaType = responseMediaType(response)
                if (mediaType != BusinessJsonContentType) {
                    val content = if (mediaType == null) "missing Content-Type" else "unexpected Content-Type"
                    val reason = "Environment file GET returned HTTP $status with $content; expected $BusinessJsonContentType."
                    if (status in 502..504 && mediaType?.trim()?.lowercase() != BusinessJsonContentType) {
                        throw BusinessCallException(
                            BusinessCallFailure.Transient,
                            EnvironmentFileContentPath,
                            detail = reason,
                        )
                    }
                    currentCoroutineContext().ensureActive()
                    throw EnvironmentFileProtocolException(reason)
                }
                val error = readBusinessError(response, controller)
                val reason = when {
                    error.code == BusinessErrorCode.NOT_FOUND -> EnvironmentFileConflictReason.NotFound
                    error.code == BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY &&
                        (error.details as? JsonObject)?.get("category") == JsonPrimitive("environment_not_a_file") ->
                        EnvironmentFileConflictReason.RevisionMismatch
                    else -> null
                }
                if (reason != null) throw EnvironmentFileUnavailableException(reason, error.asCallException().message.orEmpty())
                throw error.asCallException()
            }
            val verifiedName = name ?: throw EnvironmentFileProtocolException("Invalid environment file response.")
            val verifiedLimit = effectiveLimit ?: throw EnvironmentFileProtocolException("Invalid environment file response.")
            val verifiedSize = size?.takeIf { it in 0..verifiedLimit }
                ?: throw EnvironmentFileProtocolException("Invalid environment file response.")
            protocolCheck(
                header(response, "Content-Type")?.substringBefore(';') == BinaryType &&
                    header(response, "Content-Length") == null,
            ) { "Invalid environment file response." }
            val validatedVersion = when {
                version == null -> null
                !version.isSha256() -> throw EnvironmentFileProtocolException("Invalid environment file version header.")
                condition == FileReadCondition.Once -> null
                else -> version
            }
            // A matching byte count is not EOF. The backend can still reset the stream on digest mismatch.
            val bytes = readExactBytes(response, verifiedSize.toInt(), controller)
            val preview = environmentFilePreview(verifiedName, bytes, verifiedLimit).let {
                if (it.kind == EnvironmentFileKind.Text || it.kind == EnvironmentFileKind.Markdown) {
                    it.copy(contentSha256 = SHA256().digest(bytes).toHexString())
                } else it
            }
            EnvironmentFileRead.Content(preview, validatedVersion)
        }
        } finally {
            activeReadCount--
        }
    }

    suspend fun write(
        environmentId: String,
        path: String,
        expectedSha256: String,
        bytes: ByteArray,
    ): EnvironmentFileWriteResult {
        if (!expectedSha256.isSha256()) {
            return EnvironmentFileWriteResult.NotApplied("Expected a lowercase SHA-256 revision.")
        }
        if (bytes.size > EnvironmentTextMaxBytes) {
            return EnvironmentFileWriteResult.NotApplied("Text exceeds the 512 KiB editing limit.")
        }
        if (environmentId.isBlank() || path.isBlank() || '\u0000' in environmentId || '\u0000' in path) {
            return EnvironmentFileWriteResult.NotApplied("Expected a environment and file path.")
        }
        if (!hasWritableEnvironmentTextContent(path, bytes)) {
            return EnvironmentFileWriteResult.NotApplied("Only plain UTF-8 and Markdown files can be saved.")
        }
        val url = contentUrl(environmentId, path) + "&expectedSha256=$expectedSha256"
        val body = browserUint8ArrayFromByteArray(bytes)
        activeWriteCount++
        return try {
            exchange(url, body) { response, controller ->
                check(responseMediaType(response) == BusinessJsonContentType)
                if (status(response) == 200) {
                    val written = decodeJson(response, controller, EnvironmentFileWrittenWire.serializer())
                    EnvironmentFileWriteResult.Written(written.canonicalPath, written.bytesWritten, written.contentSha256)
                } else {
                    val error = readBusinessError(response, controller)
                    if (error.code == BusinessErrorCode.ENVIRONMENT_FILE_CONFLICT && error.effect == BusinessEffect.NotApplied) {
                        val details = error.details
                            ?: throw EnvironmentFileProtocolException("Missing environment file conflict details.")
                        val conflict = BusinessJson.decode(EnvironmentFileConflictWire.serializer(), details.toString())
                        EnvironmentFileWriteResult.Conflict(conflict.reason.toPort(), conflict.actualStat?.toPort())
                    } else {
                        throw error.asCallException(writing = true)
                    }
                }
            }
        } catch (violation: EnvironmentFileProtocolException) {
            EnvironmentFileWriteResult.OutcomeUnknown(violation.message.orEmpty())
        } catch (failure: BusinessCallException) {
            val message = failure.message.orEmpty()
            val error = failure.reportedError
            when {
                failure.failure == BusinessCallFailure.NotSent -> EnvironmentFileWriteResult.NotApplied(message)
                error != null && error.effect == BusinessEffect.NotApplied &&
                    error.code in WriteNotAppliedCodes -> EnvironmentFileWriteResult.NotApplied(message)
                else -> EnvironmentFileWriteResult.OutcomeUnknown(message)
            }
        } finally {
            activeWriteCount--
        }
    }

    private fun contentUrl(environmentId: String, path: String): String =
        "$EnvironmentFileContentPath?environmentId=${encodeParam(environmentId)}&path=${encodeParam(path)}"

    private suspend fun <T> exchange(
        url: String,
        body: JsAny?,
        receive: suspend (JsAny, JsAny) -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        val controller = createBrowserAbortController()
        var invokedFetch = false
        try {
            val resolvedUrl = resolveBrowserBackendUrl(url)
            val request = buildFileRequest(
                resolvedUrl, controller, BinaryType, body, BusinessProtocolHeader, protocol, Uuid.random().toString(),
                BusinessCommandNonceHeader, body?.let { "${Clock.System.now().toEpochMilliseconds()}.${Uuid.random()}" },
            )
            invokedFetch = true
            return receive(fetch(request).await(), controller)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unavailable: EnvironmentFileUnavailableException) {
            throw unavailable
        } catch (violation: EnvironmentFileProtocolException) {
            throw violation
        } catch (invalid: IllegalArgumentException) {
            throw invalid
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val error = failure as? BusinessCallException ?: BusinessCallException(
                when {
                    !invokedFetch -> BusinessCallFailure.NotSent
                    body == null -> BusinessCallFailure.Transient
                    else -> BusinessCallFailure.Unconfirmed
                },
                EnvironmentFileContentPath, cause = failure,
            )
            observer(error)
            throw error
        } finally {
            abortBrowserController(controller)
        }
    }

    private suspend fun readBusinessError(response: JsAny, controller: JsAny): BusinessError {
        val error = decodeJson(response, controller, BusinessError.serializer())
        protocolCheck(error.code.status == status(response)) {
            "Environment file error status ${status(response)} does not match ${error.code}."
        }
        return error
    }
}

private fun responseMediaType(response: JsAny): String? =
    header(response, "Content-Type")?.substringBefore(';')

private suspend fun <T> decodeJson(
    response: JsAny,
    controller: JsAny,
    serializer: kotlinx.serialization.KSerializer<T>,
): T = BusinessJson.decode(serializer, readBoundedUtf8Text(response, controller))

private fun BusinessError.asCallException(writing: Boolean = false): BusinessCallException =
    BusinessCallException(
        if (writing && (effect != BusinessEffect.NotApplied || code !in WriteNotAppliedCodes)) {
            BusinessCallFailure.Unconfirmed
        } else BusinessCallFailure.Reported(this),
        EnvironmentFileContentPath, reportedError = this,
    )

private val WriteNotAppliedCodes = setOf(
    BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAUTHENTICATED, BusinessErrorCode.FORBIDDEN,
    BusinessErrorCode.REQUEST_TOO_LARGE, BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE,
    BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, BusinessErrorCode.UPGRADE_REQUIRED, BusinessErrorCode.UNAVAILABLE,
)

private fun String.isSha256(): Boolean = length == 64 && all { it in '0'..'9' || it in 'a'..'f' }

private fun EnvironmentFileConflictReasonWire.toPort() = when (this) {
    EnvironmentFileConflictReasonWire.NotFound -> EnvironmentFileConflictReason.NotFound
    EnvironmentFileConflictReasonWire.RevisionMismatch -> EnvironmentFileConflictReason.RevisionMismatch
}

private fun EnvironmentFileStatWire.toPort(): EnvironmentFileStat {
    val sizeBytes = this.sizeBytes
    val sha256 = this.sha256
    val canonicalPath = this.canonicalPath
    protocolCheck(
        (sizeBytes == null || sizeBytes >= 0) &&
            (sha256 == null || sha256.isSha256()) &&
            (canonicalPath == null || (canonicalPath.isNotBlank() && '\u0000' !in canonicalPath)),
    ) {
        "Invalid environment file stat."
    }
    return EnvironmentFileStat(exists, when (kind) {
        EnvironmentFileKindWire.File -> EnvironmentEntryKind.File
        EnvironmentFileKindWire.Directory -> EnvironmentEntryKind.Directory
        EnvironmentFileKindWire.Other -> EnvironmentEntryKind.Other
        null -> null
    }, sizeBytes, sha256, canonicalPath)
}

private const val BinaryType = "application/octet-stream"
private const val MaxErrorJsonBytes: Int = 65_536

@JsName("globalThis")
private external object FileContentGlobalThis : JsAny {
    fun encodeURIComponent(value: String): String
    fun decodeURIComponent(value: String): String
    fun fetch(request: JsAny): Promise<JsAny>
}

@JsName("Object")
private external class FilePlainObject : JsAny

@JsName("Reflect")
private external object FileContentReflect : JsAny {
    fun get(target: JsAny, propertyKey: String): JsAny?
}

@JsName("Function")
private external class FileContentJsFunction : JsAny

private external interface FileRequestInitJs : JsAny {
    var method: String?
    var headers: JsAny?
    var body: JsAny?
    var signal: JsAny?
    var mode: RequestMode?
    var credentials: RequestCredentials?
    var cache: RequestCache?
    var redirect: RequestRedirect?
}

@JsName("Request")
private external class FileRequestJs(input: String, init: FileRequestInitJs) : JsAny

private external interface FileHeadersJs : JsAny {
    fun get(name: String): String?
}

private external interface FileResponseJs : JsAny {
    val status: Int
    val headers: FileHeadersJs
    val body: JsAny?
}

private external interface FileTextDecoderOptionsJs : JsAny {
    var fatal: Boolean?
}

private external interface FileTextDecodeOptionsJs : JsAny {
    var stream: Boolean?
}

@JsName("TextDecoder")
private external class FileTextDecoder(
    label: String,
    options: FileTextDecoderOptionsJs,
) : JsAny {
    fun decode(): String
    fun decode(input: JsAny, options: FileTextDecodeOptionsJs): String
}

private fun encodeParam(value: String): String = FileContentGlobalThis.encodeURIComponent(value)

private fun decodePath(value: String): String = FileContentGlobalThis.decodeURIComponent(value)

private fun fetchFile(request: JsAny): Promise<JsAny> = FileContentGlobalThis.fetch(request)

private fun status(response: JsAny): Int = response.unsafeCast<FileResponseJs>().status

private fun header(response: JsAny, key: String): String? = response.unsafeCast<FileResponseJs>().headers.get(key)

private fun buildFileRequest(
    url: String,
    controller: JsAny,
    type: String,
    bytes: JsAny?,
    versionKey: String,
    version: String,
    id: String,
    nonceKey: String,
    nonce: String?,
): JsAny {
    val headers = Headers()
    headers.set(versionKey, version)
    headers.set("X-Request-ID", id)
    headers.set("Accept", "$type, application/json")
    val init = FilePlainObject().unsafeCast<FileRequestInitJs>()
    init.method = if (bytes == null) "GET" else "PUT"
    init.headers = headers
    init.signal = browserAbortSignal(controller)
    if (bytes != null) {
        if (nonce != null) headers.set(nonceKey, nonce)
        headers.set("Content-Type", type)
        val parts = JsArray<JsAny?>()
        parts[0] = bytes
        init.body = Blob(parts, BlobPropertyBag(type = type))
    }
    init.mode = RequestMode.SAME_ORIGIN
    init.credentials = RequestCredentials.SAME_ORIGIN
    init.cache = RequestCache.NO_STORE
    init.redirect = RequestRedirect.ERROR
    return FileRequestJs(url, init)
}

private fun requireResponseStream(response: JsAny, label: String): JsAny {
    val stream = response.unsafeCast<FileResponseJs>().body
    if (stream == null || FileContentReflect.get(stream, "getReader") !is FileContentJsFunction) {
        throw IllegalStateException("Missing $label response stream.")
    }
    return stream
}

private suspend fun readExactBytes(response: JsAny, expectedSize: Int, controller: JsAny): ByteArray {
    val stream = requireResponseStream(response, "environment file")
    val bytes = ByteArray(expectedSize)
    var cursor = 0
    val received = readBoundedBrowserStream(
        stream = stream,
        maxBytes = expectedSize,
        abortController = controller,
    ) { chunk, chunkLen, _ ->
        copyBrowserBytes(chunk, 0, bytes, cursor, chunkLen)
        cursor += chunkLen
    }
    if (received != expectedSize) {
        throw IllegalStateException("Incomplete environment file")
    }
    return bytes
}

private suspend fun readBoundedUtf8Text(response: JsAny, controller: JsAny): String {
    val stream = requireResponseStream(response, "environment file JSON")
    val decoderOpts = FilePlainObject().unsafeCast<FileTextDecoderOptionsJs>()
    decoderOpts.fatal = true
    val decoder = FileTextDecoder("utf-8", decoderOpts)
    val streamOpts = FilePlainObject().unsafeCast<FileTextDecodeOptionsJs>()
    streamOpts.stream = true
    val text = StringBuilder()
    readBoundedBrowserStream(
        stream = stream,
        maxBytes = MaxErrorJsonBytes,
        abortController = controller,
    ) { chunk, _, _ ->
        text.append(decoder.decode(chunk, streamOpts))
    }
    text.append(decoder.decode())
    return text.toString()
}
