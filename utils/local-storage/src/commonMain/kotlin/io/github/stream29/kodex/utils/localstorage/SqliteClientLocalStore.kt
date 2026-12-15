package io.github.stream29.kodex.utils.localstorage

internal data class ClientSqliteQueryResult(
    val rows: List<List<String>>,
    val durability: ClientLocalStoreDurability,
)

internal interface ClientSqliteEngine : AutoCloseable {
    suspend fun query(sql: String, parameters: List<String>): List<List<String>>

    suspend fun queryWithDurability(sql: String, parameters: List<String>): ClientSqliteQueryResult =
        ClientSqliteQueryResult(query(sql, parameters), ClientLocalStoreDurability.Unknown)
}

internal const val ReadSchemaVersion = "PRAGMA user_version"
internal const val WriteSchemaVersion = "PRAGMA user_version = 1"
internal const val CreateSchema = """
CREATE TABLE IF NOT EXISTS client_local_kv (
    scope_kind TEXT NOT NULL CHECK (scope_kind IN ('device', 'backend')),
    scope_id TEXT NOT NULL CHECK (
        (scope_kind = 'device' AND scope_id = '') OR
        (scope_kind = 'backend' AND length(scope_id) > 0)
    ),
    namespace TEXT NOT NULL CHECK (length(namespace) BETWEEN 1 AND $MaxNamespaceLength),
    entry_key TEXT NOT NULL CHECK (length(entry_key) BETWEEN 1 AND $MaxKeyLength),
    value_text TEXT NOT NULL CHECK (length(CAST(value_text AS BLOB)) <= $MaxValueBytes),
    updated_at INTEGER NOT NULL,
    PRIMARY KEY (scope_kind, scope_id, namespace, entry_key)
) STRICT
"""

private const val NamespaceMatch = "scope_kind = ?1 AND scope_id = ?2 AND namespace = ?3"
private const val KeyMatch = "$NamespaceMatch AND entry_key = ?4"
internal const val ReadNamespace = "SELECT entry_key, value_text FROM client_local_kv WHERE $NamespaceMatch"
internal const val ReadValue = "SELECT value_text FROM client_local_kv WHERE $KeyMatch"
internal const val DeleteValue = "DELETE FROM client_local_kv WHERE $KeyMatch"

// A single write transaction computes replacement capacity, then inserts or updates.
internal const val PutValue = """
INSERT INTO client_local_kv (scope_kind, scope_id, namespace, entry_key, value_text, updated_at)
SELECT ?1, ?2, ?3, ?4, ?5, unixepoch()
WHERE (
    SELECT COUNT(*) < $MaxNamespaceKeys
        AND COALESCE(SUM(length(CAST(value_text AS BLOB))), 0) + length(CAST(?5 AS BLOB)) <= $MaxNamespaceBytes
    FROM client_local_kv
    WHERE $NamespaceMatch AND entry_key <> ?4
)
ON CONFLICT (scope_kind, scope_id, namespace, entry_key)
DO UPDATE SET value_text = excluded.value_text, updated_at = excluded.updated_at
RETURNING entry_key
"""

internal class SqliteClientLocalStore(private val engine: ClientSqliteEngine) : ClientLocalStore {
    override suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String? =
        engine.query(ReadValue, bindings(scope, namespace, key)).singleOrNull()?.single()

    override suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String> =
        engine.query(ReadNamespace, bindings(scope, namespace)).associate { (key, value) -> key to value }

    override suspend fun put(scope: LocalStorageScope, namespace: String, key: String, value: String) {
        putWithDurability(scope, namespace, key, value)
    }

    override suspend fun putWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
        value: String,
    ): ClientLocalStoreDurability {
        val parameters = bindings(scope, namespace, key)
        validateValue(value)
        val result = engine.queryWithDurability(PutValue, parameters + value)
        if (result.rows.isEmpty()) throw LocalStorageCapacityException()
        return result.durability
    }

    override suspend fun delete(scope: LocalStorageScope, namespace: String, key: String) {
        deleteWithDurability(scope, namespace, key)
    }

    override suspend fun deleteWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability =
        engine.queryWithDurability(DeleteValue, bindings(scope, namespace, key)).durability

    override suspend fun probeDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability =
        engine.queryWithDurability(ReadValue, bindings(scope, namespace, key)).durability

    override fun close() = engine.close()

    private fun bindings(scope: LocalStorageScope, namespace: String, key: String? = null): List<String> {
        validateNamespace(scope, namespace)
        val parts = when (scope) {
            LocalStorageScope.Device -> listOf("device", "", namespace)
            is LocalStorageScope.Backend -> listOf("backend", scope.backendKey, namespace)
        }
        return if (key == null) parts else parts + key.also(::validateKey)
    }
}
