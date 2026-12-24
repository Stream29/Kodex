package io.github.stream29.kodex.utils.localstorage

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.sqlite.SqlBatchResult
import io.github.stream29.kodex.utils.sqlite.SqlRow
import io.github.stream29.kodex.utils.sqlite.SqlStatement
import io.github.stream29.kodex.utils.sqlite.SqlValue
import io.github.stream29.kodex.utils.sqlite.SqliteDatabase
import io.github.stream29.kodex.utils.sqlite.SqliteDurability
import io.github.stream29.kodex.utils.sqlite.SqliteIOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val device = LocalStorageScope.Device

private class TextSqlRow(
    private val values: List<String>,
) : SqlRow {
    override val columnCount: Int get() = values.size
    override fun isNull(columnIndex: Int): Boolean = false
    override fun getLong(columnIndex: Int): Long = values[columnIndex].toLong()
    override fun getLongOrNull(columnIndex: Int): Long? = values[columnIndex].toLong()
    override fun getDouble(columnIndex: Int): Double = values[columnIndex].toDouble()
    override fun getDoubleOrNull(columnIndex: Int): Double? = values[columnIndex].toDouble()
    override fun getString(columnIndex: Int): String = values[columnIndex]
    override fun getStringOrNull(columnIndex: Int): String? = values[columnIndex]
    override fun getBlob(columnIndex: Int): ByteArray = values[columnIndex].encodeToByteArray()
    override fun getBlobOrNull(columnIndex: Int): ByteArray? = values[columnIndex].encodeToByteArray()
}

private class ContractStubSqliteDatabase(
    private val durability: SqliteDurability = SqliteDurability.Persistent,
    private val entries: MutableMap<List<String>, String> = mutableMapOf(),
    private val closeGate: CompletableDeferred<Unit>? = null,
    private val onCloseEntered: CompletableDeferred<Unit>? = null,
    private val failFirstCloseWith: Throwable? = null,
) : SqliteDatabase {
    val execCalls: MutableList<Pair<List<SqlStatement>, Boolean>> = mutableListOf()
    var closeCalls: Int = 0
        private set
    var closed: Boolean = false
        private set
    var closeRanInActiveContext: Boolean = false
        private set

    override suspend fun exec(
        statements: List<SqlStatement>,
        transactional: Boolean,
    ): SqlBatchResult {
        execCalls += statements to transactional
        check(!closed) { "Stub database is closed." }
        val results = statements.map { statement ->
            if (statement is SqlStatement.Query && statement.sql == ReadValue) {
                val key = statement.params.map { (it as SqlValue.Text).value }
                val value = entries[key]
                if (value == null) emptyList() else listOf(TextSqlRow(listOf(value)))
            } else {
                emptyList()
            }
        }
        return SqlBatchResult(results, durability)
    }

    override suspend fun closeAsync() {
        closeCalls++
        onCloseEntered?.complete(Unit)
        if (closed) return
        closeGate?.await()
        closeRanInActiveContext = currentCoroutineContext().isActive
        closed = true
        if (closeCalls == 1 && failFirstCloseWith != null) {
            throw failFirstCloseWith
        }
    }
}

private class DefaultOnlyLocalStore(
    private val values: Map<Triple<LocalStorageScope, String, String>, String>,
) : ClientLocalStore {
    override suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String? =
        values[Triple(scope, namespace, key)]

    override suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String> =
        values.entries
            .filter { (k, _) -> k.first == scope && k.second == namespace }
            .associate { (k, v) -> k.third to v }

    override suspend fun put(scope: LocalStorageScope, namespace: String, key: String, value: String) = Unit
    override suspend fun delete(scope: LocalStorageScope, namespace: String, key: String) = Unit
    override suspend fun moveDeviceNamespaceIfBackendEmpty(
        backend: LocalStorageScope.Backend,
        namespace: String,
    ): ClientLocalStoreDurability = error("Unexpected namespace migration.")

    override suspend fun closeAsync() = Unit
}

val commonLocalStoreTest by testSuite {
    test("validates names and isolates all scopes in pure in-memory store") {
        inMemoryClientLocalStore().useAsync { store ->
            val backendA = LocalStorageScope.Backend("host-A")
            val backendB = LocalStorageScope.Backend("host-B")
            assertEquals(ClientLocalStoreDurability.InMemory, store.putWithDurability(device, "editor.drafts", "A:1", "device"))
            assertEquals(ClientLocalStoreDurability.InMemory, store.putWithDurability(backendA, "editor.drafts", "A:1", "backend"))
            assertEquals(ClientLocalStoreDurability.InMemory, store.probeDurability(device, "editor.drafts", "A:1"))
            assertEquals("device", store.get(device, "editor.drafts", "A:1"))
            assertEquals(mapOf("A:1" to "backend"), store.getNamespace(backendA, "editor.drafts"))
            assertEquals(emptyMap(), store.getNamespace(backendB, "editor.drafts"))
            assertFailsWith<LocalStorageValidationException> { store.getNamespace(device, "UI") }
            assertFailsWith<LocalStorageValidationException> { store.getNamespace(LocalStorageScope.Backend(""), "ui") }
            assertFailsWith<LocalStorageValidationException> { store.getNamespace(LocalStorageScope.Backend("a/b"), "ui") }
            assertFailsWith<LocalStorageValidationException> { store.delete(device, "ui", "/") }
            assertFailsWith<LocalStorageValidationException> { store.get(device, "ui", "x".repeat(MaxKeyLength + 1)) }
            assertEquals(ClientLocalStoreDurability.InMemory, store.deleteWithDurability(device, "editor.drafts", "A:1"))
            assertNull(store.get(device, "editor.drafts", "A:1"))
        }
    }

    test("enforces key and UTF-8 capacity limits without losing existing entries") {
        inMemoryClientLocalStore().useAsync { store ->
            val exact = "é".repeat(MaxValueBytes / 2)
            assertFailsWith<LocalStorageValidationException> { store.put(device, "bytes", "big", exact + "x") }
            repeat(MaxNamespaceBytes / MaxValueBytes) { store.put(device, "bytes", "$it", exact) }
            assertFailsWith<LocalStorageCapacityException> { store.put(device, "bytes", "9", "x") }
            assertFailsWith<LocalStorageValidationException> { store.put(device, "bytes", "0", exact + "x") }
            assertEquals(exact, store.get(device, "bytes", "0"))
            // Replacing an existing entry at the capacity ceiling must succeed without double-counting.
            store.put(device, "bytes", "0", exact)
            repeat(MaxNamespaceKeys) { store.put(device, "keys", "$it", "") }
            assertFailsWith<LocalStorageCapacityException> { store.put(device, "keys", "$MaxNamespaceKeys", "") }
            assertEquals(MaxNamespaceKeys, store.getNamespace(device, "keys").size)
        }
    }

    test("closed store rejects subsequent reads and writes") {
        val store = inMemoryClientLocalStore()
        store.put(device, "ui.theme", "mode", "dark")
        store.closeAsync()
        assertFailsWith<IllegalStateException> { store.get(device, "ui.theme", "mode") }
        assertFailsWith<IllegalStateException> { store.getWithDurability(device, "ui.theme", "mode") }
        assertFailsWith<IllegalStateException> { store.put(device, "ui.theme", "mode", "light") }
    }

    test("SqliteClientLocalStore closeAsync rejects reads and writes immediately, coalesces concurrent closes, and shares cached failures") {
        // 1. In-flight close rejects new ops immediately, coalesces concurrent callers, and never re-enters closeAsync.
        coroutineScope {
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val db = ContractStubSqliteDatabase(closeGate = gate, onCloseEntered = entered)
            val store = SqliteClientLocalStore(db)

            val firstClose = async(start = CoroutineStart.UNDISPATCHED) { store.closeAsync() }
            entered.await()
            assertFalse(firstClose.isCompleted)
            assertEquals(1, db.closeCalls)

            assertFailsWith<IllegalStateException> { store.get(device, "ui", "k") }
            assertFailsWith<IllegalStateException> { store.getWithDurability(device, "ui", "k") }
            assertFailsWith<IllegalStateException> { store.getNamespace(device, "ui") }
            assertFailsWith<IllegalStateException> { store.put(device, "ui", "k", "v") }
            assertFailsWith<IllegalStateException> { store.delete(device, "ui", "k") }
            assertFailsWith<IllegalStateException> { store.probeDurability(device, "ui", "k") }
            assertTrue(db.execCalls.isEmpty())

            val secondClose = async(start = CoroutineStart.UNDISPATCHED) { store.closeAsync() }
            assertFalse(secondClose.isCompleted)
            assertEquals(1, db.closeCalls)

            gate.complete(Unit)
            firstClose.await()
            secondClose.await()
            store.closeAsync()
            assertEquals(1, db.closeCalls)
            assertTrue(db.closed)
        }

        // 2. SqliteIOException maps to LocalStorageIOException and is shared across concurrent and later closes.
        coroutineScope {
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val db = ContractStubSqliteDatabase(
                closeGate = gate,
                onCloseEntered = entered,
                failFirstCloseWith = SqliteIOException("sqlite close io failure"),
            )
            val store = SqliteClientLocalStore(db)

            val c1 = async(start = CoroutineStart.UNDISPATCHED) { runCatching { store.closeAsync() } }
            entered.await()
            val c2 = async(start = CoroutineStart.UNDISPATCHED) { runCatching { store.closeAsync() } }
            gate.complete(Unit)

            val f1 = c1.await().exceptionOrNull()
            val f2 = c2.await().exceptionOrNull()
            val f3 = assertFailsWith<LocalStorageIOException> { store.closeAsync() }
            assertTrue(f1 is LocalStorageIOException)
            assertSame(f1, f2)
            assertSame(f1, f3)
            assertEquals(1, db.closeCalls)
        }

        // 3. Non-SQLite RuntimeException passes through unchanged and is shared across concurrent and later closes.
        coroutineScope {
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val boom = IllegalStateException("unexpected runtime failure")
            val db = ContractStubSqliteDatabase(
                closeGate = gate,
                onCloseEntered = entered,
                failFirstCloseWith = boom,
            )
            val store = SqliteClientLocalStore(db)

            val c1 = async(start = CoroutineStart.UNDISPATCHED) { runCatching { store.closeAsync() } }
            entered.await()
            val c2 = async(start = CoroutineStart.UNDISPATCHED) { runCatching { store.closeAsync() } }
            gate.complete(Unit)

            val f1 = c1.await().exceptionOrNull()
            val f2 = c2.await().exceptionOrNull()
            val f3 = assertFailsWith<IllegalStateException> { store.closeAsync() }
            assertTrue(f1 is IllegalStateException)
            assertEquals(boom.message, f1.message)
            assertSame(f1, f2)
            assertSame(f1, f3)
            assertEquals(1, db.closeCalls)
        }
    }

    test("SqliteClientLocalStore closeAsync runs to completion under caller cancellation") {
        // Already-cancelled caller invokes closeAsync in finally/cleanup path.
        coroutineScope {
            val db = ContractStubSqliteDatabase()
            val store = SqliteClientLocalStore(db)
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                coroutineContext.cancel()
                store.closeAsync()
            }
            job.join()
            assertEquals(1, db.closeCalls)
            assertTrue(db.closed)
            assertTrue(db.closeRanInActiveContext)
        }

        // Caller is cancelled while database.closeAsync is suspended.
        coroutineScope {
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val db = ContractStubSqliteDatabase(closeGate = gate, onCloseEntered = entered)
            val store = SqliteClientLocalStore(db)
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                store.closeAsync()
            }
            entered.await()
            job.cancel()
            gate.complete(Unit)
            job.join()
            assertEquals(1, db.closeCalls)
            assertTrue(db.closed)
            assertTrue(db.closeRanInActiveContext)
        }
    }

    test("ClientLocalStore useAsync preserves primary errors, cancellation, and avoids self-suppression") {
        // Normal return closes the store once.
        val normalDb = ContractStubSqliteDatabase()
        val normalValue = SqliteClientLocalStore(normalDb).useAsync { "ok" }
        assertEquals("ok", normalValue)
        assertEquals(1, normalDb.closeCalls)
        assertTrue(normalDb.closed)

        // Primary exception wins and close failure is attached as suppressed.
        val closeError = SqliteIOException("close failed")
        val primaryError = IllegalArgumentException("business failure")
        val bothFailDb = ContractStubSqliteDatabase(failFirstCloseWith = closeError)
        val thrownPrimary = assertFailsWith<IllegalArgumentException> {
            SqliteClientLocalStore(bothFailDb).useAsync {
                throw primaryError
            }
        }
        assertSame(primaryError, thrownPrimary)
        assertEquals(1, thrownPrimary.suppressedExceptions.size)
        assertTrue(thrownPrimary.suppressedExceptions.single() is LocalStorageIOException)
        assertEquals(1, bothFailDb.closeCalls)

        // Cancellation + successful close propagates the original cancellation and completes close.
        val cancelOkDb = ContractStubSqliteDatabase()
        val cancelReason = CancellationException("cancelled-ok")
        val thrownCancelOk = assertFailsWith<CancellationException> {
            SqliteClientLocalStore(cancelOkDb).useAsync {
                throw cancelReason
            }
        }
        assertSame(cancelReason, thrownCancelOk)
        assertTrue(cancelOkDb.closed)
        assertTrue(cancelOkDb.closeRanInActiveContext)

        // Cancellation + failed close keeps cancellation primary and attaches close failure as suppressed.
        val cancelFailDb = ContractStubSqliteDatabase(failFirstCloseWith = SqliteIOException("close failed on cancel"))
        val cancelFailReason = CancellationException("cancelled-fail")
        val thrownCancelFail = assertFailsWith<CancellationException> {
            SqliteClientLocalStore(cancelFailDb).useAsync {
                throw cancelFailReason
            }
        }
        assertSame(cancelFailReason, thrownCancelFail)
        assertEquals(1, thrownCancelFail.suppressedExceptions.size)
        assertTrue(thrownCancelFail.suppressedExceptions.single() is LocalStorageIOException)

        // Calling closeAsync inside block when close fails rethrows the same failure instance in finally without self-suppression.
        val selfSuppressDb = ContractStubSqliteDatabase(failFirstCloseWith = SqliteIOException("same failure"))
        val selfSuppressStore = SqliteClientLocalStore(selfSuppressDb)
        val thrownSelf = assertFailsWith<LocalStorageIOException> {
            selfSuppressStore.useAsync { store ->
                store.closeAsync()
            }
        }
        assertTrue(thrownSelf.suppressedExceptions.isEmpty())
        assertEquals(1, selfSuppressDb.closeCalls)
    }

    test("getWithDurability returns same-query durability across default, in-memory, and SQLite stores") {
        val backend = LocalStorageScope.Backend("backend-1")

        // 1. Default interface implementation fails closed to Unknown for hits and misses.
        val defaultStore = DefaultOnlyLocalStore(mapOf(Triple(backend, "composer.drafts", "k1") to "draft"))
        assertEquals(
            ClientLocalStoreReadResult("draft", ClientLocalStoreDurability.Unknown),
            defaultStore.getWithDurability(backend, "composer.drafts", "k1"),
        )
        assertEquals(
            ClientLocalStoreReadResult(null, ClientLocalStoreDurability.Unknown),
            defaultStore.getWithDurability(backend, "composer.drafts", "missing"),
        )

        // 2. InMemoryClientLocalStore returns InMemory, validates names, matches probeDurability, and rejects after close.
        val memStore = inMemoryClientLocalStore()
        memStore.put(backend, "composer.drafts", "k1", "draft")
        assertEquals(
            ClientLocalStoreReadResult("draft", ClientLocalStoreDurability.InMemory),
            memStore.getWithDurability(backend, "composer.drafts", "k1"),
        )
        assertEquals(
            ClientLocalStoreReadResult(null, ClientLocalStoreDurability.InMemory),
            memStore.getWithDurability(backend, "composer.drafts", "missing"),
        )
        assertEquals(ClientLocalStoreDurability.InMemory, memStore.probeDurability(backend, "composer.drafts", "k1"))
        assertFailsWith<LocalStorageValidationException> { memStore.getWithDurability(device, "UI", "k1") }
        assertFailsWith<LocalStorageValidationException> { memStore.getWithDurability(LocalStorageScope.Backend(""), "ui", "k1") }
        assertFailsWith<LocalStorageValidationException> { memStore.getWithDurability(device, "ui", "/") }
        memStore.closeAsync()
        assertFailsWith<IllegalStateException> { memStore.getWithDurability(backend, "composer.drafts", "k1") }

        // 3. SqliteClientLocalStore executes one non-transactional ReadValue query and maps both Persistent and InMemory.
        for ((sqliteDurability, expectedDurability) in listOf(
            SqliteDurability.Persistent to ClientLocalStoreDurability.Persistent,
            SqliteDurability.InMemory to ClientLocalStoreDurability.InMemory,
        )) {
            val db = ContractStubSqliteDatabase(
                durability = sqliteDurability,
                entries = mutableMapOf(
                    listOf("backend", "backend-1", "composer.drafts", "k1") to "saved-draft",
                ),
            )
            SqliteClientLocalStore(db).useAsync { store ->
                val hit = store.getWithDurability(backend, "composer.drafts", "k1")
                assertEquals(ClientLocalStoreReadResult("saved-draft", expectedDurability), hit)
                assertEquals(1, db.execCalls.size)
                val (hitStatements, hitTransactional) = db.execCalls.single()
                assertFalse(hitTransactional)
                assertEquals(1, hitStatements.size)
                assertEquals(ReadValue, (hitStatements.single() as SqlStatement.Query).sql)

                db.execCalls.clear()
                val miss = store.getWithDurability(backend, "composer.drafts", "missing")
                assertEquals(ClientLocalStoreReadResult(null, expectedDurability), miss)
                assertEquals(1, db.execCalls.size)
                val (missStatements, missTransactional) = db.execCalls.single()
                assertFalse(missTransactional)
                assertEquals(ReadValue, (missStatements.single() as SqlStatement.Query).sql)

                assertEquals("saved-draft", store.get(backend, "composer.drafts", "k1"))
                assertNull(store.get(backend, "composer.drafts", "missing"))
                assertEquals(expectedDurability, store.probeDurability(backend, "composer.drafts", "k1"))

                val callsBeforeValidation = db.execCalls.size
                assertFailsWith<LocalStorageValidationException> { store.getWithDurability(device, "UI", "k1") }
                assertFailsWith<LocalStorageValidationException> { store.getWithDurability(LocalStorageScope.Backend("a/b"), "ui", "k1") }
                assertFailsWith<LocalStorageValidationException> { store.getWithDurability(device, "ui", "/") }
                assertEquals(callsBeforeValidation, db.execCalls.size)
            }
        }
    }
}
