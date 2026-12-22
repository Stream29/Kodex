@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileConflictReason
import io.github.stream29.kodex.app.application.contract.EnvironmentFileKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFileRead
import io.github.stream29.kodex.app.application.contract.EnvironmentFileStat
import io.github.stream29.kodex.app.application.contract.EnvironmentFileUnavailableException
import io.github.stream29.kodex.app.application.contract.EnvironmentFileWriteResult
import io.github.stream29.kodex.app.application.contract.FileReadCondition
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.rpc.browser.resolveBrowserBackendUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.js.Promise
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
        val url = contentUrl(location.environmentId, location.path) + "&maxBytes=$limit" +
            (ifVersion?.let { "&$EnvironmentFileIfVersionParameter=${encodeParam(it)}" } ?: "")
        return exchange(url, null) { response ->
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
            val version = header(response, EnvironmentFileVersionHeader)
            if (status == 204) {
                protocolCheck(
                    condition is FileReadCondition.IfChanged &&
                        version == condition.version &&
                        name != null &&
                        size != null &&
                        size in 0..limit,
                ) { "Invalid unchanged environment file response." }
                return@exchange EnvironmentFileRead.Unchanged
            }
            if (status == 413 && name != null && size != null && size > limit) {
                return@exchange EnvironmentFileRead.Content(environmentFileTooLarge(name, size, limit), version = null)
            }
            if (status != 200) {
                val error = readBusinessError(response)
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
            val verifiedSize = size?.takeIf { it in 0..limit }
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
            val raw = readBytes(response, verifiedSize.toInt()).await()
            val bytes = ByteArray(verifiedSize.toInt()) { byteAt(raw, it).toByte() }
            val preview = environmentFilePreview(verifiedName, bytes, limit).let {
                if (it.kind == EnvironmentFileKind.Text || it.kind == EnvironmentFileKind.Markdown) {
                    it.copy(contentSha256 = SHA256().digest(bytes).toHexString())
                } else it
            }
            EnvironmentFileRead.Content(preview, validatedVersion)
        }
    }

    suspend fun write(
        environmentId: String,
        path: String,
        expectedSha256: String,
        bytes: ByteArray,
        submittedSha256: String,
    ): EnvironmentFileWriteResult {
        if (!expectedSha256.isSha256() || !submittedSha256.isSha256()) {
            return EnvironmentFileWriteResult.NotApplied("Expected lowercase SHA-256 revisions.")
        }
        if (bytes.size > EnvironmentTextMaxBytes) {
            return EnvironmentFileWriteResult.NotApplied("Text exceeds the 512 KiB editing limit.")
        }
        if (environmentId.isBlank() || path.isBlank() || '\u0000' in environmentId || '\u0000' in path) {
            return EnvironmentFileWriteResult.NotApplied("Expected a environment and file path.")
        }
        val kind = environmentFilePreview(path, bytes, EnvironmentTextMaxBytes).kind
        if (kind != EnvironmentFileKind.Text && kind != EnvironmentFileKind.Markdown) {
            return EnvironmentFileWriteResult.NotApplied("Only plain UTF-8 and Markdown files can be saved.")
        }
        val url = contentUrl(environmentId, path) + "&expectedSha256=$expectedSha256"
        val body = newBytes(bytes.size)
        for (i in bytes.indices) putByte(body, i, bytes[i].toInt() and 0xff)
        return try {
            exchange(url, body) { response ->
                if (status(response) == 200) {
                    val written = decodeJson(response, EnvironmentFileWrittenWire.serializer())
                    protocolCheck(
                        written.canonicalPath == path &&
                            written.bytesWritten == bytes.size.toLong() &&
                            written.contentSha256 == submittedSha256,
                    ) { "Incorrect environment file save receipt." }
                    EnvironmentFileWriteResult.Written(written.canonicalPath, written.bytesWritten, written.contentSha256)
                } else {
                    val error = readBusinessError(response)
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
        }
    }

    private fun contentUrl(environmentId: String, path: String): String =
        "$EnvironmentFileContentPath?environmentId=${encodeParam(environmentId)}&path=${encodeParam(path)}"

    private suspend fun <T> exchange(
        url: String,
        body: JsAny?,
        receive: suspend (JsAny) -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        val controller = newController()
        var invokedFetch = false
        try {
            val resolvedUrl = resolveBrowserBackendUrl(url)
            val request = fileRequest(
                resolvedUrl, controller, BinaryType, body, BusinessProtocolHeader, protocol, Uuid.random().toString(),
                BusinessCommandNonceHeader, body?.let { "${Clock.System.now().toEpochMilliseconds()}.${Uuid.random()}" },
            )
            invokedFetch = true
            return receive(fetch(request).await())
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
            abort(controller)
        }
    }

    private suspend fun readBusinessError(response: JsAny): BusinessError {
        val error = decodeJson(response, BusinessError.serializer())
        protocolCheck(error.code.status == status(response)) {
            "Environment file error status ${status(response)} does not match ${error.code}."
        }
        return error
    }
}

private suspend fun <T> decodeJson(response: JsAny, serializer: kotlinx.serialization.KSerializer<T>): T {
    check(header(response, "Content-Type")?.substringBefore(';') == BusinessJsonContentType)
    return BusinessJson.decode(serializer, readJson(response).await().toString())
}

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
    protocolCheck((sizeBytes == null || sizeBytes >= 0) && (sha256 == null || sha256.isSha256())) {
        "Invalid environment file stat."
    }
    return EnvironmentFileStat(exists, when (kind) {
        EnvironmentFileKindWire.File -> EnvironmentEntryKind.File
        EnvironmentFileKindWire.Directory -> EnvironmentEntryKind.Directory
        EnvironmentFileKindWire.Other -> EnvironmentEntryKind.Other
        null -> null
    }, sizeBytes, sha256)
}

private const val BinaryType = "application/octet-stream"

@JsFun("(s) => encodeURIComponent(s)")
private external fun encodeParam(value: String): String
@JsFun("(s) => decodeURIComponent(s)")
private external fun decodePath(value: String): String
@JsFun("() => new AbortController()")
private external fun newController(): JsAny
@JsFun("(c) => c.abort()")
private external fun abort(controller: JsAny)
@JsFun("(size) => new Uint8Array(size)")
private external fun newBytes(size: Int): JsAny
@JsFun("(bytes, index, value) => { bytes[index] = value; }")
private external fun putByte(bytes: JsAny, index: Int, value: Int)
@JsFun("""(url, controller, type, bytes, versionKey, version, id, nonceKey, nonce) => {
    const headers = { [versionKey]: version, 'X-Request-ID': id, Accept: type + ', application/json' };
    if (bytes !== null) {
        headers[nonceKey] = nonce;
        headers['Content-Type'] = type;
    }
    return new Request(url, {
        method: bytes === null ? 'GET' : 'PUT', headers, signal: controller.signal,
        body: bytes === null ? null : new Blob([bytes], {type}),
        mode: 'same-origin', credentials: 'same-origin', cache: 'no-store', redirect: 'error'
    });
}""")
private external fun fileRequest(
    url: String, controller: JsAny, type: String, bytes: JsAny?, versionKey: String, version: String,
    id: String, nonceKey: String, nonce: String?,
): JsAny
@JsFun("(request) => fetch(request)")
private external fun fetchFile(request: JsAny): Promise<JsAny>
@JsFun("(r) => r.status")
private external fun status(response: JsAny): Int
@JsFun("(r, key) => r.headers.get(key)")
private external fun header(response: JsAny, key: String): String?
@JsFun("""(response, size) => (async () => {
    const reader = response.body.getReader();
    const bytes = new Uint8Array(size);
    let cursor = 0;
    try {
        for (;;) {
            const {done, value} = await reader.read();
            if (done) break;
            bytes.set(value, cursor);
            cursor += value.byteLength;
        }
        if (cursor !== size) throw new Error('Incomplete environment file');
        return bytes;
    } finally { reader.releaseLock(); }
})()""")
private external fun readBytes(response: JsAny, size: Int): Promise<JsAny>
@JsFun("(bytes, i) => bytes[i]")
private external fun byteAt(bytes: JsAny, index: Int): Int
@JsFun("""(response) => (async () => {
    const reader = response.body.getReader(), decoder = new TextDecoder('utf-8', {fatal:true});
    let remaining = 65536, text = '';
    try {
        for (;;) {
            const {value, done} = await reader.read();
            if (done) return text + decoder.decode();
            remaining -= value.byteLength;
            if (remaining < 0) throw new Error('Oversized file error');
            text += decoder.decode(value, {stream:true});
        }
    } finally { reader.releaseLock(); }
})()""")
private external fun readJson(response: JsAny): Promise<JsString>
