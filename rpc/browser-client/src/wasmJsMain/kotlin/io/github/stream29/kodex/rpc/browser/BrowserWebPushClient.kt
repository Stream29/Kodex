@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.WebPushClient
import io.github.stream29.kodex.rpc.client.http.WebPushRequestException
import io.github.stream29.kodex.rpc.client.http.WebPushRequestException.Reason
import io.github.stream29.kodex.rpc.contract.http.WebPushScopeHeader
import io.github.stream29.kodex.rpc.contract.http.WebPushStatus
import io.github.stream29.kodex.rpc.contract.http.WebPushSubscriptionPath
import io.github.stream29.kodex.rpc.contract.http.WebPushUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlin.js.Promise

public actual fun browserWebPushClient(protocolVersion: String): WebPushClient = object : WebPushClient {
    override suspend fun current(root: Int?): WebPushStatus = request(root, null)

    override suspend fun change(update: WebPushUpdate): WebPushStatus = request(null, update)

    /**
     * @param root Null for settings; only a root read can retain a click across transport loss.
     * @param update Null for a read; otherwise the single update to send.
     */
    private suspend fun request(root: Int?, update: WebPushUpdate?): WebPushStatus {
        val reply = try {
            currentCoroutineContext().ensureActive()
            val query = root?.let { "?root=$it" }.orEmpty()
            val body = update?.let { Json.encodeToString(WebPushUpdate.serializer(), it) }
            val controller = pushController()
            try {
                fetchPush(
                    resolveBrowserBackendUrl(WebPushSubscriptionPath + query), BusinessProtocolHeader, protocolVersion,
                    WebPushScopeHeader, body, controller,
                ).await()
            } finally {
                abortPush(controller)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            throw WebPushRequestException(null, Reason.Request)
        }
        val status = reply.status.takeIf { it != 0 }
        reply.failure?.let {
            if (root != null && (reply.interrupted || status == 502 || status == 503 || status == 504)) {
                throw BusinessTransportUnavailable()
            }
            val failure = WebPushRequestException(status, Reason.valueOf(it))
            if (root == null && update == null && reply.interrupted) {
                currentCoroutineContext().ensureActive()
                throw BusinessTransportUnavailable(cause = failure)
            }
            throw failure
        }
        return try {
            Json.decodeFromString(WebPushStatus.serializer(), reply.text)
        } catch (_: IllegalArgumentException) {
            throw WebPushRequestException(status, Reason.InvalidJson)
        }
    }
}

@JsFun("() => new AbortController()")
private external fun pushController(): JsAny

@JsFun("controller => controller.abort()")
private external fun abortPush(controller: JsAny)

/** @property failure Null only when [text] holds the complete, strictly decoded response. */
private external interface PushReply : JsAny {
    val status: Int
    val text: String
    val failure: String?
    val interrupted: Boolean
}

/** @param body Null for GET; otherwise the encoded PUT body. */
@JsFun("""async (url, protocolHeader, protocol, scopeHeader, body, controller) => {
    const headers = { [protocolHeader]: protocol, [scopeHeader]: globalThis.kodexBrowserAuth.baseUrl + '/' };
    if (body !== null) headers['Content-Type'] = 'application/json';
    const timer = setTimeout(() => controller.abort(), 10000);
    let status = 0;
    const failed = (failure, interrupted = false) => ({ status, failure, interrupted, text: '' });
    const interrupted = reason => failed(controller.signal.aborted ? 'Timeout' : reason, true);
    try {
        const request = fetch(url, { method: body === null ? 'GET' : 'PUT', body, headers,
            credentials: 'same-origin', mode: 'same-origin', cache: 'no-store', redirect: 'error', signal: controller.signal });
        let response;
        try { response = await request; } catch { return interrupted('Request'); }
        status = response.status;
        if (!response.ok) return failed('Http');
        const reader = response.body.getReader();
        const decoder = new TextDecoder('utf-8', { fatal: true });
        let remaining = 4096, raw = '';
        for (;;) {
            const read = reader.read();
            let part;
            try { part = await read; } catch { return interrupted('Read'); }
            if (!part.done && (remaining -= part.value.byteLength) < 0) return failed('TooLarge');
            try {
                if (part.done) return { status, failure: null, interrupted: false, text: raw + decoder.decode() };
                raw += decoder.decode(part.value, {stream: true});
            } catch { return failed('InvalidUtf8'); }
        }
    } catch {
        if (controller.signal.aborted) return failed('Timeout');
        return failed(status ? 'Read' : 'Request');
    } finally { clearTimeout(timer); }
}""")
private external fun fetchPush(
    url: String, protocolHeader: String, protocol: String, scopeHeader: String, body: String?, controller: JsAny,
): Promise<PushReply>
