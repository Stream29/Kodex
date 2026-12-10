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
    ClientLocalStoreLocation.Loopback -> LoopbackClientLocalStore()
    is ClientLocalStoreLocation.File -> error("Browser local storage does not accept a file path.")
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

internal class LoopbackClientLocalStore : ClientLocalStore {
    private val controller = newAbortController()
    private var closed = false

    override suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String? {
        validateKey(key)
        return getNamespace(scope, namespace)[key]
    }

    override suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String> =
        Json.decodeFromString<NamespaceResponse>(request("GET", endpoint(scope, namespace))).entries

    override suspend fun put(scope: LocalStorageScope, namespace: String, key: String, value: String) {
        validateValue(value)
        request("PUT", endpoint(scope, namespace, key), Json.encodeToString(ValueBody(value)))
    }

    override suspend fun delete(scope: LocalStorageScope, namespace: String, key: String) {
        request("DELETE", endpoint(scope, namespace, key))
    }

    override fun close() {
        closed = true
        abort(controller)
    }

    private fun endpoint(scope: LocalStorageScope, namespace: String, key: String? = null): String {
        validateNamespace(scope, namespace)
        if (namespace.startsWith("desktop.")) throw LocalStorageValidationException("Reserved client local namespace.")
        // URL dot segments are not representable as HTTP path components.
        if (key == "." || key == "..") throw LocalStorageValidationException("Invalid loopback local entry key.")
        key?.let(::validateKey)
        val kind = if (scope is LocalStorageScope.Backend) "backend" else "device"
        return "/api/v1/local-state/$kind/$namespace" + if (key == null) "" else "/$key"
    }

    private suspend fun request(method: String, path: String, body: String? = null): String {
        check(!closed) { "Client local store is closed." }
        val response = try {
            loopbackFetch(method, path, body, controller).await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw LocalStorageIOException("Client local loopback request failed.")
        }
        return when (val status = httpStatus(response)) {
            200 -> if (method == "GET") httpText(response).await().toString()
                else throw LocalStorageIOException("Unexpected client local loopback response.")
            204 -> if (method != "GET") "" else throw LocalStorageIOException("Unexpected client local loopback response.")
            400, 413 -> throw LocalStorageValidationException("Invalid client local loopback input.")
            409 -> throw LocalStorageCapacityException()
            else -> throw LocalStorageIOException("Client local loopback request failed (HTTP $status).")
        }
    }
}

@Serializable
private data class NamespaceResponse(val entries: Map<String, String>)

@Serializable
private data class ValueBody(val value: String)

@JsFun("""(schema, memory, partition, coordinate) =>
    import(/* webpackIgnore: true */ new URL('/kodex-sqlite-client.js', location.href).href)
        .then(module => module.createSqliteClient(JSON.parse(schema), memory, partition, coordinate))""")
private external fun createBrowserSqlite(schema: String, memory: Boolean, partition: String, coordinate: Boolean): Promise<JsAny>

@JsFun("(client, operation, parameters) => client.query(operation, JSON.parse(parameters)).then(JSON.stringify)")
private external fun queryBrowserSqlite(client: JsAny, operation: String, parameters: String): Promise<JsString>

@JsFun("(client) => client.close()")
private external fun closeBrowserSqlite(client: JsAny)

@JsFun("() => new AbortController()")
private external fun newAbortController(): JsAny

@JsFun("(controller) => controller.abort()")
private external fun abort(controller: JsAny)

@JsFun("""(method, url, body, controller) => fetch(url, {
    method, credentials: 'same-origin', mode: 'same-origin', redirect: 'error', cache: 'no-store',
    referrerPolicy: 'strict-origin',
    body: body ?? undefined, headers: body == null ? {} : {'Content-Type':'application/json'},
    signal: AbortSignal.any?.([controller.signal, AbortSignal.timeout(10000)]) ?? controller.signal
})""")
private external fun loopbackFetch(method: String, url: String, body: String?, controller: JsAny): Promise<JsAny>

@JsFun("(response) => response.status")
private external fun httpStatus(response: JsAny): Int

@JsFun("(response) => response.text()")
private external fun httpText(response: JsAny): Promise<JsString>
