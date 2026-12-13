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

    override suspend fun query(sql: String, parameters: List<String>): List<List<String>> = mutex.withLock {
        check(!closed) { "Client local store is closed." }
        val operation = operations.entries.single { it.value == sql }.key
        try {
            val client = bridge ?: createBrowserSqlite(
                Json.encodeToString(BrowserSchema(ReadSchemaVersion, CreateSchema, WriteSchemaVersion, operations)),
                memory, partition, coordinate,
            ).await().also {
                if (closed) {
                    closeBrowserSqlite(it)
                    throw LocalStorageIOException("Client local store is closed.")
                }
                bridge = it
            }
            Json.decodeFromString(queryBrowserSqlite(client, operation, Json.encodeToString(parameters)).await().toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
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

@JsFun("""(schema, memory, partition, coordinate) =>
    import(/* webpackIgnore: true */ new URL('/kodex-sqlite-client.js', location.href).href)
        .then(module => module.createSqliteClient(JSON.parse(schema), memory, partition, coordinate))""")
private external fun createBrowserSqlite(schema: String, memory: Boolean, partition: String, coordinate: Boolean): Promise<JsAny>

@JsFun("(client, operation, parameters) => client.query(operation, JSON.parse(parameters)).then(JSON.stringify)")
private external fun queryBrowserSqlite(client: JsAny, operation: String, parameters: String): Promise<JsString>

@JsFun("(client) => client.close()")
private external fun closeBrowserSqlite(client: JsAny)
