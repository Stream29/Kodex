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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
private const val ReadValueBytes = "SELECT CAST(value_text AS BLOB) FROM client_local_kv WHERE $KeyMatch"
private const val ExpectedValueMatch = "($ReadValue) IS ?"
internal const val DeleteValue = "DELETE FROM client_local_kv WHERE $KeyMatch"
private const val DeleteNamespace = "DELETE FROM client_local_kv WHERE $NamespaceMatch"

// Only an admitted move gets a row. Equal contents alone cannot distinguish a copy
// made here from an already populated backend, which must leave the device intact.
private const val CreateMoveGuard = "CREATE TEMP TABLE namespace_move (ok INTEGER NOT NULL CHECK (ok = 1))"
private const val AdmitMove = """
INSERT INTO temp.namespace_move (ok)
SELECT count(*) <= $MaxNamespaceKeys
    AND count(*) = count(CASE WHEN length(entry_key) BETWEEN 1 AND $MaxKeyLength
        AND instr(entry_key, char(0)) = 0
        AND entry_key NOT GLOB '*[^a-zA-Z0-9._:-]*'
        AND length(CAST(value_text AS BLOB)) <= $MaxValueBytes THEN 1 END)
    AND sum(length(CAST(value_text AS BLOB))) <= $MaxNamespaceBytes
FROM client_local_kv
WHERE $NamespaceMatch AND NOT EXISTS ($ReadNamespace)
HAVING count(*) > 0
"""
private const val MoveAdmitted = "EXISTS (SELECT 1 FROM temp.namespace_move)"
private const val CopyNamespace = """
INSERT INTO client_local_kv (scope_kind, scope_id, namespace, entry_key, value_text, updated_at)
SELECT ?, ?, ?, entry_key, value_text, updated_at
FROM client_local_kv
WHERE $NamespaceMatch AND $MoveAdmitted
"""
private const val VerifyCopy = """
UPDATE temp.namespace_move
SET ok = NOT EXISTS ($ReadNamespace EXCEPT $ReadNamespace)
     AND NOT EXISTS ($ReadNamespace EXCEPT $ReadNamespace)
"""
private const val VerifySourceEmpty = "UPDATE temp.namespace_move SET ok = NOT EXISTS ($ReadNamespace)"

// Single-row CTE binds each parameter once (anonymous ? placeholders) while keeping an outer
// WHERE clause to avoid SQLite UPSERT parsing ambiguity with ON CONFLICT.
private const val PutWithinCapacity = """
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
"""
private const val UpsertReturningKey = """
ON CONFLICT (scope_kind, scope_id, namespace, entry_key)
DO UPDATE SET value_text = excluded.value_text, updated_at = excluded.updated_at
RETURNING entry_key
"""

internal const val PutValue = "$PutWithinCapacity$UpsertReturningKey"
private const val ConditionalPutValue = "$PutWithinCapacity AND $ExpectedValueMatch$UpsertReturningKey"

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

internal fun ClientLocalStoreSnapshot.readAt(namespace: String, key: String): ClientLocalStoreReadResult =
    ClientLocalStoreReadResult(values.getValue(namespace).getValue(key), durability)

private fun invalidValueResult(): Nothing =
    throw LocalStorageIOException.InvalidResult("Invalid local SQLite value result.")

private inline fun <R, T : Any> singleValue(rows: List<R>, column: (R) -> T?): T? {
    if (rows.isEmpty()) return null
    return column(rows.singleOrNull() ?: invalidValueResult()) ?: invalidValueResult()
}

// A platform decoder may consume a leading BOM. Keep the entire prefix out of the decoder.
internal fun ByteArray.decodeComparisonText(): String? {
    if (size > MaxValueBytes) throw LocalStorageIOException.InvalidResult("Oversized local value.")
    var offset = 0
    while (offset + 3 <= size && this[offset] == 0xEF.toByte() &&
        this[offset + 1] == 0xBB.toByte() && this[offset + 2] == 0xBF.toByte()
    ) offset += 3
    return try {
        val text = "\uFEFF".repeat(offset / 3) + decodeToString(startIndex = offset, throwOnInvalidSequence = true)
        text.takeIf { it.encodeToByteArray(throwOnInvalidSequence = true).contentEquals(this) }
    } catch (_: CharacterCodingException) {
        null
    }
}

internal fun <R> mapSnapshot(
    addresses: List<Pair<String, String>>,
    results: List<List<R>>,
    durability: SqliteDurability,
    readText: (R) -> String?,
): ClientLocalStoreSnapshot {
    if (results.size != addresses.size) invalidValueResult()
    val values = mutableMapOf<String, MutableMap<String, String?>>()
    for ((index, address) in addresses.withIndex()) {
        val value = singleValue(results[index], readText)?.also { text ->
            try {
                validateConditionalValues(null, text)
            } catch (_: LocalStorageValidationException) {
                invalidValueResult()
            }
        }
        values.getOrPut(address.first) { mutableMapOf() }[address.second] = value
    }
    return ClientLocalStoreSnapshot(values, durability.toLocalStoreDurability())
}

internal class SqliteClientLocalStore(
    private val database: SqliteDatabase,
) : ConditionalClientLocalStore {
    private val closeOutcome = MutableStateFlow<CompletableDeferred<Result<Unit>>?>(null)

    override suspend fun get(scope: LocalStorageScope, namespace: String, key: String): String? =
        getWithDurability(scope, namespace, key).value

    override suspend fun getWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreReadResult {
        val read = getSnapshotWithDurability(scope, mapOf(namespace to setOf(key)))
        return read.readAt(namespace, key)
    }

    override suspend fun readForComparison(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
    ): ClientLocalStoreReadResult? = runSqlite {
        val query = SqlStatement.Query(ReadValueBytes, bindings(scope, namespace, key))
        currentCoroutineContext().ensureActive()
        val batch = database.exec(listOf(query), transactional = false)
        currentCoroutineContext().ensureActive()
        val bytes = singleValue(batch.results.singleOrNull() ?: invalidValueResult()) { row ->
            if (row.columnCount != 1) invalidValueResult()
            try {
                row.getBlobOrNull(0)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IllegalStateException) {
                invalidValueResult()
            } catch (_: ClassCastException) {
                invalidValueResult()
            }
        }
        val value = if (bytes == null) null else bytes.decodeComparisonText() ?: return@runSqlite null
        ClientLocalStoreReadResult(value, batch.durability.toLocalStoreDurability())
    }

    override suspend fun getSnapshotWithDurability(
        scope: LocalStorageScope,
        keysByNamespace: Map<String, Set<String>>,
    ): ClientLocalStoreSnapshot = runSqlite {
        val addresses = keysByNamespace.flatMap { (name, keys) -> keys.map { name to it } }
        if (addresses.isEmpty()) {
            return@runSqlite ClientLocalStoreSnapshot(emptyMap(), ClientLocalStoreDurability.Unknown)
        }
        val statements = addresses.map { (name, key) -> SqlStatement.Query(ReadValue, bindings(scope, name, key)) }
        currentCoroutineContext().ensureActive()
        val batch = database.exec(statements, transactional = statements.size > 1)
        mapSnapshot(addresses, batch.results, batch.durability) { row ->
            if (row.columnCount == 1) row.getTextOrNull(0) else null
        }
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

    override suspend fun compareAndSetWithDurability(
        scope: LocalStorageScope,
        namespace: String,
        key: String,
        expected: String?,
        value: String?,
    ): ClientLocalStoreDurability? = runSqlite {
        val address = bindings(scope, namespace, key)
        validateConditionalValues(expected, value)
        val match = address + (if (expected == null) SqlValue.Null else SqlValue.Text(expected))
        // The marker distinguishes a stale expectation from a matching put rejected by capacity.
        val marker = SqlStatement.Query("SELECT 1 WHERE $ExpectedValueMatch", match)
        val change = if (value == null) {
            SqlStatement.Execute("$DeleteValue AND value_text IS ?", match)
        } else {
            SqlStatement.Query(ConditionalPutValue, address + SqlValue.Text(value) + match)
        }
        currentCoroutineContext().ensureActive()
        val result = database.exec(listOf(marker, change), transactional = true)
        if (result.results.first().isEmpty()) return@runSqlite null
        if (value != null && result.results[1].isEmpty()) throw LocalStorageCapacityException()
        result.durability.toLocalStoreDurability()
    }

    override suspend fun clearNamespaces(
        targets: Map<LocalStorageScope, Set<String>>,
    ): ClientLocalStoreDurability = runSqlite {
        val statements = buildList {
            for ((scope, namespaces) in targets) {
                for (namespace in namespaces) {
                    add(SqlStatement.Execute(DeleteNamespace, bindings(scope, namespace)))
                }
            }
        }
        if (statements.isEmpty()) return@runSqlite ClientLocalStoreDurability.Unknown
        currentCoroutineContext().ensureActive()
        database.exec(statements, transactional = true).durability.toLocalStoreDurability()
    }

    override suspend fun moveDeviceNamespaceIfBackendEmpty(
        backend: LocalStorageScope.Backend,
        namespace: String,
    ): ClientLocalStoreDurability = runSqlite {
        currentCoroutineContext().ensureActive()
        val source = bindings(LocalStorageScope.Device, namespace)
        val target = bindings(backend, namespace)
        val statements = listOf(
            SqlStatement.Execute(CreateMoveGuard),
            SqlStatement.Execute(AdmitMove, source + target),
            SqlStatement.Execute(CopyNamespace, target + source),
            SqlStatement.Execute(VerifyCopy, source + target + target + source),
            SqlStatement.Execute("$DeleteNamespace AND $MoveAdmitted", source),
            SqlStatement.Execute(VerifySourceEmpty, source),
            SqlStatement.Execute("DROP TABLE temp.namespace_move"),
        )
        database.exec(statements, transactional = true).durability.toLocalStoreDurability()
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
        is SqliteIOException.InvalidResult -> LocalStorageIOException.InvalidResult(
            failure.message ?: "Invalid SQLite result.", failure.definitelyNotDispatched,
        )
        is SqliteIOException -> LocalStorageIOException(
            failure.message ?: "Client local SQLite operation failed.", failure.definitelyNotDispatched,
        )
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
