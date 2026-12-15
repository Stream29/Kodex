@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.utils.localstorage

import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

public actual fun openClientLocalStore(location: ClientLocalStoreLocation): ClientLocalStore = when (location) {
    ClientLocalStoreLocation.Default -> SqliteClientLocalStore(WasmSqliteClientLocalStore(false))
    ClientLocalStoreLocation.Memory -> SqliteClientLocalStore(WasmSqliteClientLocalStore(true))
}

// All SQL originates in commonMain; the Worker never accepts SQL from the BroadcastChannel.
private val operations = mapOf("get" to ReadValue, "list" to ReadNamespace, "put" to PutValue, "delete" to DeleteValue)

internal class WasmSqliteClientLocalStore(
    private val memory: Boolean,
    private val partition: String = "",
    private val coordinate: Boolean = true,
) : ClientSqliteEngine {
    private val mutex = Mutex()
    private var bridge: JsAny? = null
    private var closed = false

    override suspend fun query(sql: String, parameters: List<String>): List<List<String>> =
        queryWithDurability(sql, parameters).rows

    override suspend fun queryWithDurability(sql: String, parameters: List<String>): ClientSqliteQueryResult =
        mutex.withLock {
            check(!closed) { "Client local store is closed." }
            val operation = operations.entries.single { it.value == sql }.key
            try {
                val client = bridge ?: createBrowserSqlite(
                    resolveBrowserSqliteClientUrl(),
                    Json.encodeToString(BrowserSchema(ReadSchemaVersion, CreateSchema, WriteSchemaVersion, operations)),
                    memory, partition, coordinate,
                ).await().also {
                    if (closed) {
                        closeBrowserSqlite(it)
                        throw LocalStorageIOException("Client local store is closed.")
                    }
                    bridge = it
                }
                val raw = queryBrowserSqlite(client, operation, Json.encodeToString(parameters)).await().toString()
                val envelope = Json.decodeFromString<BrowserSqliteQueryEnvelope>(raw)
                val durability = when (envelope.persistent) {
                    true -> ClientLocalStoreDurability.Persistent
                    false -> ClientLocalStoreDurability.InMemory
                    null -> ClientLocalStoreDurability.Unknown
                }
                ClientSqliteQueryResult(rows = envelope.rows, durability = durability)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                throw LocalStorageIOException("Browser client local SQLite operation failed.")
            }
        }

    override fun close() {
        closed = true
        bridge?.let(::closeBrowserSqlite)
        bridge = null
    }
}

@Serializable
private data class BrowserSchema(
    val versionQuery: String,
    val create: String,
    val setVersion: String,
    val operations: Map<String, String>,
)

@Serializable
private data class BrowserSqliteQueryEnvelope(
    val rows: List<List<String>>,
    val persistent: Boolean? = null,
)

@JsFun("""() => {
    const raw = typeof document !== 'undefined'
        ? document.getElementById('kodex-app')?.getAttribute('data-sqlite-client')?.trim()
        : null;
    if (raw) {
        const base = (typeof document !== 'undefined' && document.baseURI) || location.href;
        const resolved = new URL(raw, base);
        if (resolved.origin === location.origin) return resolved.href;
    }
    return new URL('/kodex-sqlite-client.js', location.href).href;
}""")
internal external fun resolveBrowserSqliteClientUrl(): String

@JsFun("""(clientUrl, schema, memory, partition, coordinate) =>
    import(/* webpackIgnore: true */ clientUrl)
        .then(module => module.createSqliteClient(JSON.parse(schema), memory, partition, coordinate))""")
private external fun createBrowserSqlite(
    clientUrl: String,
    schema: String,
    memory: Boolean,
    partition: String,
    coordinate: Boolean,
): Promise<JsAny>

@JsFun("(client, operation, parameters) => client.query(operation, JSON.parse(parameters)).then(JSON.stringify)")
private external fun queryBrowserSqlite(client: JsAny, operation: String, parameters: String): Promise<JsString>

@JsFun("(client) => client.close()")
private external fun closeBrowserSqlite(client: JsAny)
