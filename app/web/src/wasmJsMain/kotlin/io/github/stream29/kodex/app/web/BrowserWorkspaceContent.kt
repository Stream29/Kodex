@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.app.application.contract.WorkspaceEntryKind
import io.github.stream29.kodex.app.application.contract.WorkspaceFileConflictReason
import io.github.stream29.kodex.app.application.contract.WorkspaceFileKind
import io.github.stream29.kodex.app.application.contract.WorkspaceFilePayload
import io.github.stream29.kodex.app.application.contract.WorkspaceFileStat
import io.github.stream29.kodex.app.application.contract.WorkspaceFileUnavailableException
import io.github.stream29.kodex.app.application.contract.WorkspaceFileWriteResult
import io.github.stream29.kodex.app.application.contract.WorkspaceInlineImage
import io.github.stream29.kodex.backend.http.*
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

internal class BrowserWorkspaceContent(
    private val protocol: String,
    private val observer: (BusinessCallException) -> Unit,
    private val fetch: (JsAny) -> Promise<JsAny> = ::fetchFile,
) {
    suspend fun read(
        environmentId: String,
        path: String,
        workingDirectory: String?,
        maxBytes: Long?,
    ): WorkspaceFilePayload = checkNotNull(readVersioned(environmentId, path, workingDirectory, maxBytes)).payload

    suspend fun readVersioned(
        environmentId: String,
        path: String,
        workingDirectory: String?,
        maxBytes: Long?,
        acceptsCanonicalPath: ((String) -> Boolean)? = null,
        ifVersion: String? = null,
    ): WorkspaceInlineImage? {
        val limit = minOf(maxBytes ?: WorkspacePreviewMaxBytes, WorkspacePreviewMaxBytes)
        require(limit > 0)
        val url = contentUrl(environmentId, path, workingDirectory) + "&maxBytes=$limit" +
            (ifVersion?.let { "&$WorkspaceFileIfVersionParameter=${encodeParam(it)}" } ?: "")
        return exchange(url, null) { response ->
            val status = status(response)
            val size = header(response, WorkspaceFileSizeHeader)?.toLongOrNull()
            val name = header(response, WorkspaceFilePathHeader)?.let(::decodePath)?.takeIf { it.isNotBlank() }
            require(name == null || acceptsCanonicalPath?.invoke(name) != false) {
                "The image resolves outside the workspace directory."
            }
            val version = header(response, WorkspaceFileVersionHeader)
            if (status == 204) {
                check(ifVersion?.isSha256() == true && version == ifVersion &&
                    name != null && size != null && size in 0..limit) { "Invalid unchanged workspace file response." }
                return@exchange null
            }
            if (status == 413 && name != null && size != null && size > limit) {
                return@exchange WorkspaceInlineImage(workspaceFileTooLarge(name, size, limit), version = null)
            }
            if (status != 200) {
                val error = readBusinessError(response)
                val reason = when {
                    error.code == BusinessErrorCode.NOT_FOUND -> WorkspaceFileConflictReason.NotFound
                    error.code == BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY &&
                        (error.details as? JsonObject)?.get("category") == JsonPrimitive("workspace_not_a_file") ->
                        WorkspaceFileConflictReason.RevisionMismatch
                    else -> null
                }
                if (reason != null) throw WorkspaceFileUnavailableException(reason, error.asCallException().message.orEmpty())
                throw error.asCallException()
            }
            check(name != null && size != null && size in 0..limit &&
                header(response, "Content-Type")?.substringBefore(';') == BinaryType &&
                header(response, "Content-Length") == null
            ) { "Invalid workspace file response." }
            // A matching byte count is not EOF. The backend can still reset the stream on digest mismatch.
            val raw = readBytes(response, size.toInt()).await()
            val bytes = ByteArray(size.toInt()) { byteAt(raw, it).toByte() }
            val preview = workspaceFilePreview(name, bytes, limit).let {
                if (acceptsCanonicalPath == null && (it.kind == WorkspaceFileKind.Text || it.kind == WorkspaceFileKind.Markdown)) {
                    it.copy(contentSha256 = SHA256().digest(bytes).toHexString())
                } else it
            }
            WorkspaceInlineImage(preview, version?.takeIf { ifVersion != null && it.isSha256() })
        }
    }

    suspend fun write(
        environmentId: String,
        path: String,
        expectedSha256: String,
        bytes: ByteArray,
        submittedSha256: String,
    ): WorkspaceFileWriteResult {
        if (!expectedSha256.isSha256() || !submittedSha256.isSha256()) {
            return WorkspaceFileWriteResult.NotApplied("Expected lowercase SHA-256 revisions.")
        }
        if (bytes.size > WorkspaceTextMaxBytes) {
            return WorkspaceFileWriteResult.NotApplied("Text exceeds the 512 KiB editing limit.")
        }
        if (environmentId.isBlank() || path.isBlank() || '\u0000' in environmentId || '\u0000' in path) {
            return WorkspaceFileWriteResult.NotApplied("Expected a workspace environment and file path.")
        }
        val kind = workspaceFilePreview(path, bytes, WorkspaceTextMaxBytes).kind
        if (kind != WorkspaceFileKind.Text && kind != WorkspaceFileKind.Markdown) {
            return WorkspaceFileWriteResult.NotApplied("Only plain UTF-8 and Markdown files can be saved.")
        }
        val url = contentUrl(environmentId, path, null) + "&expectedSha256=$expectedSha256"
        val body = newBytes(bytes.size)
        for (i in bytes.indices) putByte(body, i, bytes[i].toInt() and 0xff)
        return try {
            exchange(url, body) { response ->
                if (status(response) == 200) {
                    val written = decodeJson(response, WorkspaceFileWrittenWire.serializer())
                    check(written.canonicalPath == path && written.bytesWritten == bytes.size.toLong() &&
                        written.contentSha256 == submittedSha256) { "Incorrect workspace file save receipt." }
                    WorkspaceFileWriteResult.Written(written.canonicalPath, written.bytesWritten, written.contentSha256)
                } else {
                    val error = readBusinessError(response)
                    if (error.code == BusinessErrorCode.WORKSPACE_FILE_CONFLICT && error.effect == BusinessEffect.NotApplied) {
                        val conflict = BusinessJson.decode(WorkspaceFileConflictWire.serializer(), checkNotNull(error.details).toString())
                        WorkspaceFileWriteResult.Conflict(conflict.reason.toPort(), conflict.actualStat?.toPort())
                    } else {
                        throw error.asCallException(writing = true)
                    }
                }
            }
        } catch (failure: BusinessCallException) {
            val message = failure.message.orEmpty()
            val error = failure.reportedError
            when {
                failure.failure == BusinessCallFailure.NotSent -> WorkspaceFileWriteResult.NotApplied(message)
                error != null && error.effect == BusinessEffect.NotApplied &&
                    error.code in WriteNotAppliedCodes -> WorkspaceFileWriteResult.NotApplied(message)
                else -> WorkspaceFileWriteResult.OutcomeUnknown(message)
            }
        }
    }

    private fun contentUrl(environmentId: String, path: String, workingDirectory: String?): String =
        "$WorkspaceFileContentPath?environmentId=${encodeParam(environmentId)}&path=${encodeParam(path)}" +
            (workingDirectory?.let { "&workingDirectory=${encodeParam(it)}" } ?: "")

    private suspend fun <T> exchange(
        url: String,
        body: JsAny?,
        receive: suspend (JsAny) -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        val controller = newController()
        var invokedFetch = false
        try {
            val request = fileRequest(
                url, controller, BinaryType, body, BusinessProtocolHeader, protocol, Uuid.random().toString(),
                BusinessCommandNonceHeader, body?.let { "${Clock.System.now().toEpochMilliseconds()}.${Uuid.random()}" },
            )
            invokedFetch = true
            return receive(fetch(request).await())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unavailable: WorkspaceFileUnavailableException) {
            throw unavailable
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val error = failure as? BusinessCallException ?: BusinessCallException(
                when {
                    !invokedFetch -> BusinessCallFailure.NotSent
                    body == null -> BusinessCallFailure.Transient
                    else -> BusinessCallFailure.Unconfirmed
                },
                WorkspaceFileContentPath, cause = failure,
            )
            observer(error)
            throw error
        } finally {
            abort(controller)
        }
    }

    private suspend fun readBusinessError(response: JsAny): BusinessError {
        val error = decodeJson(response, BusinessError.serializer())
        check(error.code.status == status(response))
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
        WorkspaceFileContentPath, reportedError = this,
    )

private val WriteNotAppliedCodes = setOf(
    BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAUTHENTICATED, BusinessErrorCode.FORBIDDEN,
    BusinessErrorCode.REQUEST_TOO_LARGE, BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE,
    BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, BusinessErrorCode.UPGRADE_REQUIRED, BusinessErrorCode.UNAVAILABLE,
)

private fun String.isSha256(): Boolean = length == 64 && all { it in '0'..'9' || it in 'a'..'f' }

private fun WorkspaceFileConflictReasonWire.toPort() = when (this) {
    WorkspaceFileConflictReasonWire.NotFound -> WorkspaceFileConflictReason.NotFound
    WorkspaceFileConflictReasonWire.RevisionMismatch -> WorkspaceFileConflictReason.RevisionMismatch
}

private fun WorkspaceFileStatWire.toPort(): WorkspaceFileStat {
    val sizeBytes = this.sizeBytes
    val sha256 = this.sha256
    check((sizeBytes == null || sizeBytes >= 0) && (sha256 == null || sha256.isSha256()))
    return WorkspaceFileStat(exists, when (kind) {
        WorkspaceFileKindWire.File -> WorkspaceEntryKind.File
        WorkspaceFileKindWire.Directory -> WorkspaceEntryKind.Directory
        WorkspaceFileKindWire.Other -> WorkspaceEntryKind.Other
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
@JsFun("""(target, controller, type, bytes, versionKey, version, id, nonceKey, nonce) => {
    const headers = { [versionKey]: version, 'X-Request-ID': id, Accept: type + ', application/json' };
    if (bytes !== null) {
        headers[nonceKey] = nonce;
        headers['Content-Type'] = type;
    }
    return new Request(new URL(target, location.origin), {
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
        if (cursor !== size) throw new Error('Incomplete workspace file');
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
            if (remaining < 0) throw new Error('Oversized workspace error');
            text += decoder.decode(value, {stream:true});
        }
    } finally { reader.releaseLock(); }
})()""")
private external fun readJson(response: JsAny): Promise<JsString>
