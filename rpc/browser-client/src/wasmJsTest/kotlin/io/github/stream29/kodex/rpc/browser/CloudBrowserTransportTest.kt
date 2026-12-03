@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.rpc.browser

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.js.JsAny
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private const val CloudTestOrigin = "https://cloud.kodex.test"
private val fetchOwner = Mutex()

private suspend fun withCloudFetch(mode: String, block: suspend (JsAny) -> Unit) {
    withContext(Dispatchers.Default.limitedParallelism(1)) {
        fetchOwner.withLock {
            val state = interceptCloudFetch(mode, BackendBusinessProtocol)
            try {
                block(state)
            } finally {
                restoreCloudFetch(state)
            }
        }
    }
}

internal val cloudBrowserTransportTest by testSuite {
    test("fetchCloudSession parses 200 authenticated, 200 unauthenticated, and 401 responses") {
        withCloudFetch("session-auth") { state ->
            val status = fetchCloudSession(CloudTestOrigin)
            assertTrue(status.authenticated)
            assertEquals(BackendBusinessProtocol, status.businessProtocol)
            assertNull(status.backendUrl)
            assertEquals("my-laptop", status.tokenLabel)
            assertEquals(1, cloudFetchCalls(state))
            assertTrue(cloudFetchClean(state))
        }
        withCloudFetch("session-unauth-200") { state ->
            val status = fetchCloudSession(CloudTestOrigin)
            assertFalse(status.authenticated)
            assertEquals(BackendBusinessProtocol, status.businessProtocol)
            assertEquals(1, cloudFetchCalls(state))
        }
        withCloudFetch("session-unauth-401") { state ->
            val status = fetchCloudSession(CloudTestOrigin)
            assertFalse(status.authenticated)
            assertEquals(BackendBusinessProtocol, status.businessProtocol)
            assertEquals(1, cloudFetchCalls(state))
        }
    }

    test("loginCloudSession posts token JSON and surfaces 401 server errors") {
        assertFailsWith<IllegalArgumentException> { loginCloudSession(CloudTestOrigin, "   ") }

        withCloudFetch("login-ok") { state ->
            val status = loginCloudSession(CloudTestOrigin, "device-token-123")
            assertTrue(status.authenticated)
            assertEquals(BackendBusinessProtocol, status.businessProtocol)
            assertEquals("my-laptop", status.tokenLabel)
            assertEquals(1, cloudFetchCalls(state))
            assertTrue(cloudFetchClean(state))
        }

        withCloudFetch("login-401") { state ->
            val failure = assertFailsWith<IllegalStateException> {
                loginCloudSession(CloudTestOrigin, "wrong-token")
            }
            assertContains(failure.message.orEmpty(), "Token revoked or invalid")
            assertEquals(1, cloudFetchCalls(state))
        }
    }

    test("logoutCloudSession posts to logout endpoint and handles 204 and failure statuses") {
        withCloudFetch("logout-204") { state ->
            logoutCloudSession(CloudTestOrigin)
            assertEquals(1, cloudFetchCalls(state))
            assertTrue(cloudFetchClean(state))
        }

        withCloudFetch("logout-500") { state ->
            assertFailsWith<IllegalStateException> { logoutCloudSession(CloudTestOrigin) }
            assertEquals(1, cloudFetchCalls(state))
        }
    }

    test("withCloudBrowserClient rejects unauthenticated and protocol mismatch before opening WebSocket") {
        withCloudFetch("session-unauth-200") { state ->
            assertFailsWith<IllegalStateException> {
                withCloudBrowserClient(CloudTestOrigin) { _, _ -> fail("Should not enter block") }
            }
            assertEquals(1, cloudFetchCalls(state))
        }

        withCloudFetch("session-protocol-mismatch") { state ->
            assertFailsWith<IllegalArgumentException> {
                withCloudBrowserClient(CloudTestOrigin) { _, _ -> fail("Should not enter block") }
            }
            assertEquals(1, cloudFetchCalls(state))
        }
    }

    test("desktop relay errors retain host-managed auth and the host's banner message") {
        for (code in listOf(401, 426)) {
            withCloudFetch("host-$code") { state ->
                val failure = assertFailsWith<CloudSessionException> {
                    withCloudBrowserClient(CloudTestOrigin) { _, _ -> fail("Should not enter block") }
                }
                assertTrue(failure.hostManagedAuth)
                assertEquals("Desktop relay rejected the session (HTTP $code).", failure.message)
                assertEquals(1, cloudFetchCalls(state))
            }
        }
    }
}

@JsFun("""(mode, businessProtocol) => {
    const original = globalThis.fetch;
    const prefix = 'https://cloud.kodex.test';
    const state = {calls: 0, clean: true};
    const replacement = async function(input, init) {
        const url = typeof input === 'string' ? input : input.url;
        if (!url.startsWith(prefix)) return original.call(globalThis, input, init);
        state.calls++;
        const method = (init && init.method) || 'GET';
        if (mode === 'session-auth') {
            state.clean &&= url === prefix + '/api/v1/auth/session' && method === 'GET' && init.redirect === 'manual';
            return new Response(JSON.stringify({
                authenticated: true,
                business_protocol: businessProtocol,
                token_label: 'my-laptop'
            }), {status: 200, headers: {'Content-Type': 'application/json'}});
        }
        if (mode === 'session-unauth-200') {
            state.clean &&= url === prefix + '/api/v1/auth/session' && method === 'GET';
            return new Response(JSON.stringify({
                authenticated: false,
                business_protocol: businessProtocol
            }), {status: 200, headers: {'Content-Type': 'application/json'}});
        }
        if (mode === 'session-unauth-401') {
            state.clean &&= url === prefix + '/api/v1/auth/session' && method === 'GET';
            return new Response(JSON.stringify({error: 'Unauthorized'}), {status: 401});
        }
        if (mode === 'session-protocol-mismatch') {
            return new Response(JSON.stringify({
                authenticated: true,
                business_protocol: '0.10.0',
                token_label: 'my-laptop'
            }), {status: 200});
        }
        if (mode.startsWith('host-')) {
            const status = Number(mode.slice(5));
            return new Response(JSON.stringify({
                hostManagedAuth: true, error: 'Desktop relay rejected the session (HTTP ' + status + ').'
            }), {status});
        }
        if (mode === 'login-ok') {
            const body = JSON.parse(await new Response(init.body).text());
            const headers = new Headers(init.headers);
            state.clean &&= url === prefix + '/api/v1/auth/login'
                && method === 'POST'
                && (headers.get('content-type') || '').includes('application/json')
                && body.token === 'device-token-123'
                && Object.keys(body).length === 1;
            return new Response(JSON.stringify({
                authenticated: true,
                business_protocol: businessProtocol,
                token_label: 'my-laptop'
            }), {status: 200, headers: {'Content-Type': 'application/json'}});
        }
        if (mode === 'login-401') {
            return new Response(JSON.stringify({error: 'Token revoked or invalid'}), {status: 401});
        }
        if (mode === 'logout-204') {
            state.clean &&= url === prefix + '/api/v1/auth/logout' && method === 'POST';
            return new Response(null, {status: 204});
        }
        if (mode === 'logout-500') {
            return new Response(JSON.stringify({error: 'Server error'}), {status: 500});
        }
        throw new Error('Unknown test mode: ' + mode);
    };
    state.restore = () => {
        if (globalThis.fetch !== replacement) throw new Error('Fetch ownership changed');
        globalThis.fetch = original;
    };
    globalThis.fetch = replacement;
    return state;
}""")
private external fun interceptCloudFetch(mode: String, businessProtocol: String): JsAny

@JsFun("(state) => state.calls")
private external fun cloudFetchCalls(state: JsAny): Int

@JsFun("(state) => state.clean")
private external fun cloudFetchClean(state: JsAny): Boolean

@JsFun("(state) => state.restore()")
private external fun restoreCloudFetch(state: JsAny)
