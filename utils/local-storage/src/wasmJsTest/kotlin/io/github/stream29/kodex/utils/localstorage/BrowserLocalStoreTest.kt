@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.utils.localstorage

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.sqlite.SqliteLocation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

internal actual suspend fun withTempLocalStoreLocation(
    block: suspend (SqliteLocation.Persistent) -> Unit,
) {
    val partition = "-test-${Uuid.random()}"
    val location = SqliteLocation.Persistent(
        name = ClientStateDbName,
        nativeFilePath = "~/.kodex/$ClientStateDbName.db",
        browserPoolDirectory = "$DefaultBrowserPoolDirectory$partition",
    )
    try {
        block(location)
    } finally {
        clearTestPool(partition).await<JsAny?>()
    }
}

private fun partitionedBrowserLocation(partition: String): SqliteLocation.Persistent =
    SqliteLocation.Persistent(
        name = ClientStateDbName,
        nativeFilePath = "~/.kodex/$ClientStateDbName.db",
        browserPoolDirectory = "$DefaultBrowserPoolDirectory$partition",
    )

val browserLocalStoreTest by testSuite {
    test("SQLite Worker isolates multiple Backend scopes, shares Device scope, and reports durability") {
        val partition = "-test-${Uuid.random()}"
        val location = partitionedBrowserLocation(partition)
        val backendA = LocalStorageScope.Backend("550e8400-e29b-41d4-a716-446655440001")
        val backendB = LocalStorageScope.Backend("550e8400-e29b-41d4-a716-446655440002")
        val device = LocalStorageScope.Device
        val first = openClientLocalStoreForTest(location)
        try {
            val durability = first.putWithDurability(backendA, "composer.drafts", "new-session", "draft-A")
            assertEquals(ClientLocalStoreDurability.Persistent, durability)
            first.putWithDurability(backendB, "composer.drafts", "new-session", "draft-B")
            first.putWithDurability(device, "ui.sidebars", "layout", """{"v":1}""")
            assertFailsWith<LocalStorageValidationException> {
                first.put(LocalStorageScope.Backend("bad/id"), "composer.drafts", "new-session", "nope")
            }
            first.closeAsync()

            val reopened = openClientLocalStoreForTest(location)
            try {
                assertEquals("draft-A", reopened.get(backendA, "composer.drafts", "new-session"))
                assertEquals("draft-B", reopened.get(backendB, "composer.drafts", "new-session"))
                assertEquals("""{"v":1}""", reopened.get(device, "ui.sidebars", "layout"))
            } finally {
                reopened.closeAsync()
            }
        } finally {
            first.closeAsync()
            clearTestPool(partition).await<JsAny?>()
        }
    }

    test("Memory mode reports InMemory durability without persisting across instances") {
        val store = openClientLocalStore(ClientLocalStoreLocation.Memory) as SqliteClientLocalStore
        try {
            val durability = store.putWithDurability(LocalStorageScope.Device, "ui.preview-mode", "default", """{"v":1,"mode":"Raw"}""")
            assertEquals(ClientLocalStoreDurability.InMemory, durability)
            assertEquals(ClientLocalStoreDurability.InMemory, store.probeDurability(LocalStorageScope.Device, "ui.preview-mode", "default"))
        } finally {
            store.closeAsync()
        }
        val fresh = openClientLocalStore(ClientLocalStoreLocation.Memory) as SqliteClientLocalStore
        try {
            assertNull(fresh.get(LocalStorageScope.Device, "ui.preview-mode", "default"))
        } finally {
            fresh.closeAsync()
        }
    }

    test("pagehide runs registered flush hooks and drains writes BEFORE closing the SQLite Worker") {
        val partition = "-test-pagehide-${Uuid.random()}"
        val location = partitionedBrowserLocation(partition)
        val backend = LocalStorageScope.Backend("backend-pagehide-1")
        val store = openClientLocalStoreForTest(location, flushOnPageHide = true)
        var unregisterToken: JsAny? = null
        try {
            // Prime the OPFS Worker so the client installs its pagehide listener.
            assertEquals(
                ClientLocalStoreDurability.Persistent,
                store.putWithDurability(backend, "composer.drafts", "new-session", "initial"),
            )

            val flushCompleted = CompletableDeferred<Boolean>()
            coroutineScope {
                val scope = this
                unregisterToken = registerTestBeforePageHideFlush {
                    createTestPromise { resolve ->
                        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                val durability = store.putWithDurability(
                                    backend,
                                    "composer.drafts",
                                    "new-session",
                                    "flushed-on-pagehide",
                                )
                                flushCompleted.complete(durability == ClientLocalStoreDurability.Persistent)
                            } catch (_: Throwable) {
                                flushCompleted.complete(false)
                            }
                        }
                        job.invokeOnCompletion { resolve() }
                    }
                }
                dispatchBrowserPageHide()
                assertTrue(
                    flushCompleted.await(),
                    "Expected pagehide flush write to commit to OPFS before Worker closed.",
                )
            }

            // Allow coordinated close after drain to settle, then reopen from OPFS and verify persistence.
            realDelayMillis(50).await<JsAny?>()
            store.closeAsync()
            val reopened = openClientLocalStoreForTest(location)
            try {
                assertEquals(
                    "flushed-on-pagehide",
                    reopened.get(backend, "composer.drafts", "new-session"),
                )
            } finally {
                reopened.closeAsync()
            }
        } finally {
            unregisterToken?.let(::unregisterTestBeforePageHideFlush)
            store.closeAsync()
            clearTestPool(partition).await<JsAny?>()
        }
    }
}

@JsFun("""(handler) => {
    let handlers = globalThis.__kodexLocalSqliteBeforePageHideFlush;
    if (!(handlers instanceof Set)) {
        handlers = new Set(Array.isArray(handlers) ? handlers : []);
        globalThis.__kodexLocalSqliteBeforePageHideFlush = handlers;
    }
    const fn = () => Promise.resolve(handler());
    handlers.add(fn);
    return fn;
}""")
private external fun registerTestBeforePageHideFlush(handler: () -> Promise<JsAny?>): JsAny

@JsFun("""(token) => {
    const handlers = globalThis.__kodexLocalSqliteBeforePageHideFlush;
    if (handlers instanceof Set) handlers.delete(token);
}""")
private external fun unregisterTestBeforePageHideFlush(token: JsAny)

@JsFun("(executor) => new Promise((resolve) => { executor(() => resolve(null)); })")
private external fun createTestPromise(executor: (() -> Unit) -> Unit): Promise<JsAny?>

@JsFun("() => { window.dispatchEvent(new Event('pagehide')); }")
private external fun dispatchBrowserPageHide()

@JsFun("(ms) => new Promise((resolve) => setTimeout(() => resolve(null), ms))")
private external fun realDelayMillis(ms: Int): Promise<JsAny?>

@JsFun("""async (partition) => navigator.locks.request('kodex-local-sqlite-leader-v1' + partition, async () => {
    const root = await navigator.storage.getDirectory();
    for (let attempt = 0; attempt < 20; attempt++) {
        try {
            await root.removeEntry('.kodex-local-sqlite-v1' + partition, {recursive: true});
            return;
        } catch (error) {
            if (error.name === 'NotFoundError') return;
            if (error.name === 'NoModificationAllowedError' && attempt < 19) {
                await new Promise((r) => setTimeout(r, 50));
                continue;
            }
            throw error;
        }
    }
})""")
private external fun clearTestPool(partition: String): Promise<JsAny?>
