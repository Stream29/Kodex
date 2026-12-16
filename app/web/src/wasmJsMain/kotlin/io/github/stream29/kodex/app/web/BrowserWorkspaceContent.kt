@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.app.application.contract.WorkspaceFilePayload
import io.github.stream29.kodex.backend.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.js.Promise
import kotlin.time.Clock
import kotlin.uuid.Uuid

internal class BrowserWorkspaceContent(
    private val protocol: String,
    private val observer: (BusinessCallException) -> Unit,
    private val fetch: (JsAny) -> Promise<JsAny> = ::fetchFile,
) {
    suspend fun read(environmentId: String, path: String, workingDirectory: String?, maxBytes: Long?): WorkspaceFilePayload {
        val limit = minOf(maxBytes ?: WorkspacePreviewMaxBytes, WorkspacePreviewMaxBytes)
        require(limit > 0)
        val url = contentUrl(environmentId, path, workingDirectory) + "&maxBytes=$limit"
        return exchange(url, null) { response ->
            val status = status(response)
            val size = header(response, WorkspaceFileSizeHeader)?.toLongOrNull()
            val name = header(response, WorkspaceFilePathHeader)?.let(::decodePath)?.takeIf { it.isNotBlank() }
            if (status == 413 && name != null && size != null && size > limit) {
                return@exchange workspaceFileTooLarge(name, size, limit)
            }
            if (status != 200) reject(response, writing = false)
            check(name != null && size != null && size in 0..limit &&
                header(response, "Content-Type")?.substringBefore(';') == BinaryType &&
                header(response, "Content-Length") == null
            ) { "Invalid workspace file response." }
            // A matching byte count is not EOF. The backend can still reset the stream on digest mismatch.
            val raw = readBytes(response, size.toInt()).await()
            val bytes = ByteArray(size.toInt()) { byteAt(raw, it).toByte() }
            val preview = workspaceFilePreview(name, bytes, limit)
            if (preview.textContent == null || maxBytes != null) preview
            else preview.copy(contentSha256 = digest(raw).await().toString())
        }
    }

    suspend fun write(environmentId: String, path: String, expectedSha256: String, text: String): WorkspaceFilePayload {
        require(expectedSha256.length == 64 && expectedSha256.all { it in '0'..'9' || it in 'a'..'f' })
        require(text.length <= WorkspaceTextMaxBytes) { "Text exceeds the 512 KiB editing limit." }
        val bytes = text.encodeToByteArray(throwOnInvalidSequence = true)
        require(bytes.size <= WorkspaceTextMaxBytes) { "Text exceeds the 512 KiB editing limit." }
        val preview = workspaceFilePreview(path, bytes, WorkspaceTextMaxBytes)
        require(preview.textContent == text) { "Only plain UTF-8 files can be saved." }
        val body = encodeText(text)
        val sha256 = digest(body).await().toString()
        val url = contentUrl(environmentId, path, null) + "&expectedSha256=$expectedSha256"
        return exchange(url, body) { response ->
            if (status(response) != 204) reject(response, writing = true)
            check(header(response, WorkspaceFileSha256Header) == sha256) { "Missing or incorrect file save receipt." }
            preview.copy(contentSha256 = sha256)
        }
    }

    private fun contentUrl(environmentId: String, path: String, workingDirectory: String?): String =
        "$WorkspaceFileContentPath?environmentId=${encodeParam(environmentId)}&path=${encodeParam(path)}" +
            (workingDirectory?.let { "&workingDirectory=${encodeParam(it)}" } ?: "")

    private suspend fun exchange(
        url: String,
        body: JsAny?,
        receive: suspend (JsAny) -> WorkspaceFilePayload,
    ): WorkspaceFilePayload {
        currentCoroutineContext().ensureActive()
        val controller = newController()
        try {
            val request = fileRequest(
                url, controller, BinaryType, body, BusinessProtocolHeader, protocol, Uuid.random().toString(),
                BusinessCommandNonceHeader, body?.let { "${Clock.System.now().toEpochMilliseconds()}.${Uuid.random()}" },
            )
            return receive(fetch(request).await())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val error = failure as? BusinessCallException ?: BusinessCallException(
                if (body == null) BusinessCallFailure.Transient else BusinessCallFailure.Unconfirmed,
                WorkspaceFileContentPath, cause = failure,
            )
            observer(error)
            throw error
        } finally {
            abort(controller)
        }
    }

    private suspend fun reject(response: JsAny, writing: Boolean): Nothing {
        val error = BusinessJson.decode(BusinessError.serializer(), readError(response).await().toString())
        check(error.code.status == status(response))
        val failure = if (writing && error.effect == BusinessEffect.Unknown) BusinessCallFailure.Unconfirmed
            else BusinessCallFailure.Reported(error)
        throw BusinessCallException(failure, WorkspaceFileContentPath, reportedError = error)
    }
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
@JsFun("(s) => new TextEncoder().encode(s)")
private external fun encodeText(text: String): JsAny
@JsFun("""(bytes) => crypto.subtle.digest('SHA-256', bytes).then(buf =>
    Array.from(new Uint8Array(buf), b => b.toString(16).padStart(2, '0')).join(''))""")
private external fun digest(bytes: JsAny): Promise<JsString>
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
private external fun readError(response: JsAny): Promise<JsString>
