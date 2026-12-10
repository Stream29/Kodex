@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.utils.localstorage

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.await
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.uuid.Uuid

val browserLocalStoreTest by testSuite {
    test("SQLite Worker memory mode preserves strings and rolls back rejected writes") {
        openClientLocalStore(ClientLocalStoreLocation.Memory).use { store ->
            val device = LocalStorageScope.Device
            store.put(device, "ui", "value", "a\u0000💾")
            assertEquals("a\u0000💾", store.get(device, "ui", "value"))
            val exact = "a".repeat(65_536)
            repeat(8) { store.put(device, "bytes", "$it", exact) }
            assertFailsWith<LocalStorageCapacityException> { store.put(device, "bytes", "new", "x") }
            assertEquals(8, store.getNamespace(device, "bytes").size)
        }
        openClientLocalStore(ClientLocalStoreLocation.Memory).use { fresh ->
            assertNull(fresh.get(LocalStorageScope.Device, "ui", "value"))
        }
    }

    test("OPFS shares one database through a follower, promotes it, and persists across restart") {
        val partition = "-test-${Uuid.random()}"
        val scope = LocalStorageScope.Backend("backend-A")
        val leader = SqliteClientLocalStore(WasmSqliteClientLocalStore(false, partition))
        val follower = SqliteClientLocalStore(WasmSqliteClientLocalStore(false, partition))
        try {
            leader.put(scope, "ui", "leader", "pre-election")
            assertEquals("pre-election", follower.get(scope, "ui", "leader"))
            follower.put(scope, "ui", "follower", "proxied")
            assertEquals("proxied", leader.get(scope, "ui", "follower"))
            leader.close()
            follower.put(scope, "ui", "promoted", "persisted")
            follower.close()
            SqliteClientLocalStore(WasmSqliteClientLocalStore(false, partition)).use { reopened ->
                assertEquals(mapOf("leader" to "pre-election", "follower" to "proxied", "promoted" to "persisted"),
                    reopened.getNamespace(scope, "ui"))
                reopened.delete(scope, "ui", "follower")
                assertNull(reopened.get(scope, "ui", "follower"))
            }
        } finally {
            leader.close()
            follower.close()
            clearTestPool(partition).await()
        }
    }

    test("an unavailable OPFS pool falls back to isolated in-memory SQLite") {
        val partition = "-test-${Uuid.random()}"
        val device = LocalStorageScope.Device
        val owner = SqliteClientLocalStore(WasmSqliteClientLocalStore(false, partition))
        try {
            owner.put(device, "ui", "k", "persistent")
            SqliteClientLocalStore(WasmSqliteClientLocalStore(false, partition, coordinate = false)).use { fallback ->
                assertNull(fallback.get(device, "ui", "k"))
                fallback.put(device, "ui", "k", "temporary")
                assertEquals("temporary", fallback.get(device, "ui", "k"))
                assertEquals("persistent", owner.get(device, "ui", "k"))
            }
        } finally {
            owner.close()
            clearTestPool(partition).await()
        }
    }

    test("loopback reads use only the host API and do not load SQLite") {
        val prefix = "/api/v1/local-state/device/"
        val fixture = interceptLoopback(prefix)
        try {
            openClientLocalStore(ClientLocalStoreLocation.Loopback).use { store ->
                assertEquals(mapOf("k" to "desktop"), store.getNamespace(LocalStorageScope.Device, "fixture"))
            }
            assertEquals("${prefix}fixture", loopbackRequests(fixture))
        } finally {
            restoreFetch(fixture)
        }
    }
}

@JsFun("""(prefix) => {
    const original = globalThis.fetch;
    const calls = [];
    globalThis.fetch = (path, options) => {
        calls.push(String(path));
        if (!String(path).startsWith(prefix) || options.credentials !== 'same-origin') {
            throw Error('Unexpected local storage fetch');
        }
        return Promise.resolve(new Response('{"entries":{"k":"desktop"}}'));
    };
    return {original, calls};
}""")
private external fun interceptLoopback(prefix: String): JsAny

@JsFun("(fixture) => fixture.calls.join(',')")
private external fun loopbackRequests(fixture: JsAny): String

@JsFun("(fixture) => { globalThis.fetch = fixture.original; }")
private external fun restoreFetch(fixture: JsAny)

@JsFun("""async (partition) => navigator.locks.request('kodex-local-sqlite-leader-v1' + partition, async () => {
    const root = await navigator.storage.getDirectory();
    try {
        await root.removeEntry('.kodex-local-sqlite-v1' + partition, {recursive: true});
    } catch (error) {
        if (error.name !== 'NotFoundError') throw error;
    }
})""")
private external fun clearTestPool(partition: String): Promise<JsAny?>
