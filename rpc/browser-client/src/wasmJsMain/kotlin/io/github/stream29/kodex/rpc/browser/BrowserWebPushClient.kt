@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.rpc.client.http.WebPushClient
import io.github.stream29.kodex.rpc.contract.http.WebPushScopeHeader
import io.github.stream29.kodex.rpc.contract.http.WebPushStatus
import io.github.stream29.kodex.rpc.contract.http.WebPushSubscriptionPath
import io.github.stream29.kodex.rpc.contract.http.WebPushUpdate
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlin.js.Promise

public actual fun browserWebPushClient(protocolVersion: String): WebPushClient = object : WebPushClient {
    override suspend fun current(root: Int?): WebPushStatus = request(root?.let { "?root=$it" }.orEmpty(), null)

    override suspend fun change(update: WebPushUpdate): WebPushStatus =
        request("", Json.encodeToString(WebPushUpdate.serializer(), update))

    private suspend fun request(query: String, body: String?): WebPushStatus {
        val controller = pushController()
        try {
            currentCoroutineContext().ensureActive()
            val raw = fetchPush(
                resolveBrowserBackendUrl(WebPushSubscriptionPath + query), BusinessProtocolHeader, protocolVersion,
                WebPushScopeHeader, body, controller,
            ).await()
            return Json.decodeFromString(WebPushStatus.serializer(), raw.toString())
        } finally {
            abortPush(controller)
        }
    }
}

@JsFun("() => new AbortController()")
private external fun pushController(): JsAny

@JsFun("controller => controller.abort()")
private external fun abortPush(controller: JsAny)

@JsFun("""async (url, protocolHeader, protocol, scopeHeader, body, controller) => {
    const headers = { [protocolHeader]: protocol, [scopeHeader]: globalThis.kodexBrowserAuth.baseUrl + '/' };
    if (body !== null) headers['Content-Type'] = 'application/json';
    const timer = setTimeout(() => controller.abort(), 10000);
    try {
        const response = await fetch(url, { method: body === null ? 'GET' : 'PUT', body, headers,
            credentials: 'same-origin', mode: 'same-origin', cache: 'no-store', redirect: 'error', signal: controller.signal });
        if (!response.ok) throw new Error('Subscription request failed');
        const reader = response.body.getReader();
        const decoder = new TextDecoder('utf-8', { fatal: true });
        let remaining = 4096, raw = '';
        for (;;) {
            const part = await reader.read();
            if (part.done) return raw + decoder.decode();
            if ((remaining -= part.value.byteLength) < 0) throw new Error('Oversized subscription status');
            raw += decoder.decode(part.value, {stream: true});
        }
    } finally { clearTimeout(timer); }
}""")
private external fun fetchPush(
    url: String, protocolHeader: String, protocol: String, scopeHeader: String, body: String?, controller: JsAny,
): Promise<JsString>
