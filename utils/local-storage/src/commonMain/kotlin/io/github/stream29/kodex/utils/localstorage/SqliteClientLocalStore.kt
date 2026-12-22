package io.github.stream29.kodex.utils.localstorage

import io.github.stream29.kodex.utils.sqlite.SqlStatement
import io.github.stream29.kodex.utils.sqlite.SqlValue
import io.github.stream29.kodex.utils.sqlite.SqliteConstraintException
import io.github.stream29.kodex.utils.sqlite.SqliteDatabase
import io.github.stream29.kodex.utils.sqlite.SqliteDurability
import io.github.stream29.kodex.utils.sqlite.SqliteDurabilityPolicy
import io.github.stream29.kodex.utils.sqlite.SqliteIOException
import io.github.stream29.kodex.utils.sqlite.SqliteLocation
import io.github.stream29.kodex.utils.sqlite.SqliteOpenConfig
import io.github.stream29.kodex.utils.sqlite.SqliteRecoveryPolicy
import io.github.stream29.kodex.utils.sqlite.SqliteSchema
import io.github.stream29.kodex.utils.sqlite.SqliteStorageFullException
import io.github.stream29.kodex.utils.sqlite.openSqliteDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

internal const val ClientStateDbName = "client-state"
internal const val DefaultBrowserPoolDirectory = ".kodex-local-sqlite-v1"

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

internal val ClientLocalStoreSchema = SqliteSchema(
    version = 1,
    createStatements = listOf(CreateSchema),
)

private const val NamespaceMatch = "scope_kind = ? AND scope_id = ? AND namespace = ?"
private const val KeyMatch = "$NamespaceMatch AND entry_key = ?"
internal const val ReadNamespace = "SELECT entry_key, value_text FROM client_local_kv WHERE $NamespaceMatch"
internal const val ReadValue = "SELECT value_text FROM client_local_kv WHERE $KeyMatch"
internal const val DeleteValue = "DELETE FROM client_local_kv WHERE $KeyMatch"

// Single-row CTE binds each parameter once (anonymous ? placeholders) while keeping an outer
// WHERE clause to avoid SQLite UPSERT parsing ambiguity with ON CONFLICT.
internal const val PutValue = """
WITH input(sk, si, ns, k, v) AS (VALUES (?, ?, ?, ?, ?))
INSERT INTO client_local_kv (scope_kind, scope_id, namespace, entry_key, value_text, updated_at)
SELECT input.sk, input.si, input.ns, input.k, input.v, unixepoch()
FROM input
WHERE (
    SELECT COUNT(*) < $MaxNamespaceKeys
        AND COALESCE(SUM(length(CAST(value_text AS BLOB))), 0) + length(CAST(input.v AS BLOB)) <= $MaxNamespaceBytes
    FROM client_local_kv
    WHERE scope_kind = input.sk
        AND scope_id = input.si
        AND namespace = input.ns
        AND entry_key <> input.k
)
ON CONFLICT (scope_kind, scope_id, namespace, entry_key)
DO UPDATE SET value_text = excluded.value_text, updated_at = excluded.updated_at
RETURNING entry_key
"""

internal expect fun defaultClientStateNativePath(): String

public actual fun openClientLocalStore(location: ClientLocalStoreLocation): ClientLocalStore = when (location) {
    ClientLocalStoreLocation.Default -> SqliteClientLocalStore(
        openSqliteDatabase(
            SqliteOpenConfig(
                location = SqliteLocation.Persistent(
                    name = ClientStateDbName,
                    nativeFilePath = defaultClientStateNativePath(),
                    browserPoolDirectory = DefaultBrowserPoolDirectory,
                ),
                schema = ClientLocalStoreSchema,
                durability = SqliteDurabilityPolicy.Full,
                recovery = SqliteRecoveryPolicy.Strict,
                incrementalVacuum = false,
                flushOnPageHide = true,
            ),
        ),
    )
    ClientLocalStoreLocation.Memory -> SqliteClientLocalStore(
        openSqliteDatabase(
            SqliteOpenConfig(
                location = SqliteLocation.Memory,
                schema = ClientLocalStoreSchema,
                durability = SqliteDurabilityPolicy.Full,
                recovery = SqliteRecoveryPolicy.Strict,
                incrementalVacuum = false,
                flushOnPageHide = false,
            ),
        ),
    )
}

internal class SqliteClientLocalStore(
    private val database: SqliteDatabase,
) : ClientLocalStore {
    private val closeOutcome = MutableStateFlow<CompletableDeferred<Result<Unit>>?>(null)

    override suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String? =
        getWithDurability(scope, namespace, key).value

    override suspend fun getWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreReadResult {
        val params = bindings(scope, namespace, key)
        val result = runSqlite {
            database.exec(listOf(SqlStatement.Query(ReadValue, params)), transactional = false)
        }
        return ClientLocalStoreReadResult(
            value = result.results.single().singleOrNull()?.getString(0),
            durability = result.durability.toLocalStoreDurability(),
        )
    }

    override suspend fun getNamespace(scope: LocalStorageScope, namespace: String): Map<String, String> {
        val params = bindings(scope, namespace)
        val result = runSqlite {
            database.exec(listOf(SqlStatement.Query(ReadNamespace, params)), transactional = false)
        }
        return result.results.single().associate { row -> row.getString(0) to row.getString(1) }
    }

    override suspend fun put(scope: LocalStorageScope, namespace: String, key: String, value: String) {
        putWithDurability(scope, namespace, key, value)
    }

    override suspend fun putWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
        value: String,
    ): ClientLocalStoreDurability {
        val params = bindings(scope, namespace, key)
        validateValue(value)
        val result = runSqlite {
            database.exec(
                listOf(SqlStatement.Query(PutValue, params + SqlValue.Text(value))),
                transactional = true,
            )
        }
        if (result.results.single().isEmpty()) throw LocalStorageCapacityException()
        return result.durability.toLocalStoreDurability()
    }

    override suspend fun delete(scope: LocalStorageScope, namespace: String, key: String) {
        deleteWithDurability(scope, namespace, key)
    }

    override suspend fun deleteWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability {
        val params = bindings(scope, namespace, key)
        val result = runSqlite {
            database.exec(listOf(SqlStatement.Execute(DeleteValue, params)), transactional = true)
        }
        return result.durability.toLocalStoreDurability()
    }

    override suspend fun probeDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreDurability = getWithDurability(scope, namespace, key).durability

    override suspend fun closeAsync() {
        val existing = closeOutcome.value
        if (existing != null) {
            withContext(NonCancellable) { existing.await() }.getOrThrow()
            return
        }
        val candidate = CompletableDeferred<Result<Unit>>()
        if (closeOutcome.compareAndSet(expect = null, update = candidate)) {
            val outcome = try {
                withContext(NonCancellable) {
                    database.closeAsync()
                }
                Result.success(Unit)
            } catch (failure: Throwable) {
                Result.failure(translateSqliteFailure(failure))
            }
            candidate.complete(outcome)
            outcome.getOrThrow()
        } else {
            val winner = checkNotNull(closeOutcome.value)
            withContext(NonCancellable) { winner.await() }.getOrThrow()
        }
    }

    private suspend inline fun <T> runSqlite(block: () -> T): T {
        check(closeOutcome.value == null) { "Client local store is closed." }
        return try {
            block()
        } catch (failure: Throwable) {
            throw translateSqliteFailure(failure)
        }
    }

    private fun translateSqliteFailure(failure: Throwable): Throwable = when (failure) {
        is SqliteConstraintException -> LocalStorageIOException(failure.message ?: "Client local SQLite constraint error.")
        is SqliteStorageFullException -> LocalStorageIOException(failure.message ?: "Client local SQLite storage full.")
        is SqliteIOException -> LocalStorageIOException(failure.message ?: "Client local SQLite operation failed.")
        else -> failure
    }

    private fun bindings(scope: LocalStorageScope, namespace: String, key: String? = null): List<SqlValue> {
        validateNamespace(scope, namespace)
        val parts = when (scope) {
            LocalStorageScope.Device -> listOf(
                SqlValue.Text("device"),
                SqlValue.Text(""),
                SqlValue.Text(namespace),
            )
            is LocalStorageScope.Backend -> listOf(
                SqlValue.Text("backend"),
                SqlValue.Text(scope.backendKey),
                SqlValue.Text(namespace),
            )
        }
        return if (key == null) parts else parts + SqlValue.Text(key.also(::validateKey))
    }
}

private fun SqliteDurability.toLocalStoreDurability(): ClientLocalStoreDurability = when (this) {
    SqliteDurability.Persistent -> ClientLocalStoreDurability.Persistent
    SqliteDurability.InMemory -> ClientLocalStoreDurability.InMemory
}
