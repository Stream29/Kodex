@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.utils.sqlite

import kotlin.js.JsAny
import kotlin.js.Promise
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

public actual fun openSqliteDatabase(config: SqliteOpenConfig): SqliteDatabase =
    BrowserSqliteDatabase(config)

internal class BrowserSqliteDatabase(
    private val config: SqliteOpenConfig,
    private val coordinate: Boolean = true,
    private val rpcTimeoutMillis: Int? = null,
) : SqliteDatabase {
    private val mutex = Mutex()
    private var client: JsAny? = null
    private var closed: Boolean = false

    override suspend fun exec(
        statements: List<SqlStatement>,
        transactional: Boolean,
    ): SqlBatchResult = mutex.withLock {
        check(!closed) { "SQLite database is closed." }
        val activeClient: JsAny
        val jsStatements: JsAny
        try {
            activeClient = ensureClientLocked()
            jsStatements = buildJsStatements(statements)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            throw SqliteIOException(failure.message ?: "SQLite initialization failed.", failure, true)
        }
        val envelope = try {
            execBrowserSqlite(activeClient, jsStatements, transactional).await<JsAny>()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            throw SqliteIOException(failure.message ?: "Browser SQLite execution failed.", failure)
        }
        if (!jsEnvelopeIsOk(envelope)) {
            val kind = jsEnvelopeErrorKind(envelope)
            val message = jsEnvelopeErrorMessage(envelope)
            throw when (kind) {
                "constraint" -> SqliteConstraintException(message)
                "storage_full" -> SqliteStorageFullException(message)
                "invalid_result" -> SqliteIOException.InvalidResult(message, jsNotDispatched(envelope))
                else -> SqliteIOException(message, null, jsNotDispatched(envelope))
            }
        }
        val durability = if (jsEnvelopeIsPersistent(envelope)) {
            SqliteDurability.Persistent
        } else {
            SqliteDurability.InMemory
        }
        val jsResults = jsEnvelopeResults(envelope)
        val resultCount = jsArrayLength(jsResults)
        val rowsByStatement = List(resultCount) { stmtIndex ->
            val jsRows = jsArrayGet(jsResults, stmtIndex)!!
            val rowCount = jsArrayLength(jsRows)
            List(rowCount) { rowIndex ->
                BrowserSqlRow(jsArrayGet(jsRows, rowIndex)!!)
            }
        }
        SqlBatchResult(results = rowsByStatement, durability = durability)
    }

    override suspend fun closeAsync() {
        withContext(NonCancellable) {
            mutex.withLock {
                if (closed) return@withLock
                closed = true
                val activeClient = client
                client = null
                if (activeClient != null) {
                    closeBrowserSqlite(activeClient).await<JsAny?>()
                }
            }
        }
    }

    private suspend fun ensureClientLocked(): JsAny {
        client?.let { return it }
        val jsConfig = buildJsOpenConfig(config, coordinate, rpcTimeoutMillis)
        var created: JsAny? = null
        try {
            created = createBrowserSqlite(resolveBrowserSqliteClientUrl(), jsConfig).await<JsAny>()
            if (closed) {
                closeBrowserSqlite(created).await<JsAny?>()
                throw IllegalStateException("SQLite database is closed.")
            }
            client = created
            return created
        } catch (cancelled: CancellationException) {
            if (created != null) {
                withContext(NonCancellable) {
                    runCatching { closeBrowserSqlite(created).await<JsAny?>() }
                }
            }
            throw cancelled
        } catch (failure: Throwable) {
            if (created != null) {
                withContext(NonCancellable) {
                    runCatching { closeBrowserSqlite(created).await<JsAny?>() }
                }
            }
            if (failure is IllegalStateException) throw failure
            throw SqliteIOException(failure.message ?: "Failed to initialize browser SQLite client.", failure)
        }
    }
}

internal class BrowserSqlRow(
    private val jsRow: JsAny,
) : SqlRow {
    override val columnCount: Int = jsArrayLength(jsRow)

    private fun checkBounds(columnIndex: Int) {
        if (columnIndex !in 0 until columnCount) {
            throw IndexOutOfBoundsException("Column index $columnIndex out of bounds for columnCount=$columnCount.")
        }
    }

    override fun isNull(columnIndex: Int): Boolean {
        checkBounds(columnIndex)
        return jsRowCellIsNull(jsRow, columnIndex)
    }

    override fun getLong(columnIndex: Int): Long =
        getLongOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")

    override fun getLongOrNull(columnIndex: Int): Long? {
        if (isNull(columnIndex)) return null
        return jsRowCellAsLong(jsRow, columnIndex)
    }

    override fun getDouble(columnIndex: Int): Double =
        getDoubleOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")

    override fun getDoubleOrNull(columnIndex: Int): Double? {
        if (isNull(columnIndex)) return null
        return normalizeSqliteZero(jsRowCellAsDouble(jsRow, columnIndex))
    }

    override fun getString(columnIndex: Int): String =
        getStringOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")

    override fun getStringOrNull(columnIndex: Int): String? {
        if (isNull(columnIndex)) return null
        return jsRowCellAsString(jsRow, columnIndex)
    }

    override fun getTextOrNull(columnIndex: Int): String? {
        checkBounds(columnIndex)
        return if (jsRowCellIsText(jsRow, columnIndex)) jsRowCellAsString(jsRow, columnIndex) else null
    }

    override fun getBlob(columnIndex: Int): ByteArray =
        getBlobOrNull(columnIndex) ?: throw IllegalStateException("Column $columnIndex is NULL.")

    override fun getBlobOrNull(columnIndex: Int): ByteArray? {
        if (isNull(columnIndex)) return null
        val uint8 = jsRowCellAsUint8Array(jsRow, columnIndex)
            ?: throw IllegalStateException("Column $columnIndex is not a BLOB.")
        return uint8ArrayToByteArray(uint8)
    }
}

private fun buildJsOpenConfig(
    config: SqliteOpenConfig,
    coordinate: Boolean,
    rpcTimeoutMillis: Int?,
): JsAny {
    val createStmts = jsNewArray()
    for (sql in config.schema.createStatements) {
        jsArrayPushString(createStmts, sql)
    }
    val migrations = jsNewArray()
    for (migration in config.schema.migrations) {
        val stmts = jsNewArray()
        for (sql in migration.statements) {
            jsArrayPushString(stmts, sql)
        }
        jsArrayPushAny(migrations, jsNewMigration(migration.fromVersion, migration.toVersion, stmts))
    }
    val jsSchema = jsNewSchema(config.schema.version, createStmts, migrations)
    val memory = config.location is SqliteLocation.Memory
    val persistentLocation = config.location as? SqliteLocation.Persistent
    val name = persistentLocation?.name ?: "memory"
    val poolDirectory = persistentLocation?.browserPoolDirectory ?: ""
    val durabilityPolicy = when (config.durability) {
        SqliteDurabilityPolicy.Full -> "full"
        SqliteDurabilityPolicy.Normal -> "normal"
    }
    val recoveryPolicy = when (config.recovery) {
        SqliteRecoveryPolicy.Strict -> "strict"
        SqliteRecoveryPolicy.Rebuild -> "rebuild"
    }
    return jsNewOpenConfig(
        memory = memory,
        name = name,
        poolDirectory = poolDirectory,
        durabilityPolicy = durabilityPolicy,
        recoveryPolicy = recoveryPolicy,
        incrementalVacuum = config.incrementalVacuum,
        flushOnPageHide = config.flushOnPageHide,
        coordinate = coordinate,
        rpcTimeoutMillis = rpcTimeoutMillis ?: -1,
        schema = jsSchema,
    )
}

private fun buildJsStatements(statements: List<SqlStatement>): JsAny {
    val jsStatements = jsNewArray()
    for (statement in statements) {
        val jsParams = jsNewArray()
        for (param in statement.params) {
            when (param) {
                SqlValue.Null -> jsArrayPushNull(jsParams)
                is SqlValue.Int64 -> jsArrayPushLong(jsParams, param.value)
                is SqlValue.Float64 -> jsArrayPushDouble(jsParams, normalizeSqliteZero(param.value))
                is SqlValue.Text -> jsArrayPushString(jsParams, param.value)
                is SqlValue.Blob -> jsArrayPushAny(jsParams, byteArrayToUint8Array(param.value))
            }
        }
        val expectRows = statement is SqlStatement.Query
        jsArrayPushAny(jsStatements, jsNewStatement(statement.sql, jsParams, expectRows))
    }
    return jsStatements
}

private fun byteArrayToUint8Array(bytes: ByteArray): JsAny {
    val array = jsNewUint8Array(bytes.size)
    for (i in bytes.indices) {
        jsUint8ArraySet(array, i, bytes[i].toInt() and 0xFF)
    }
    return array
}

private fun uint8ArrayToByteArray(array: JsAny): ByteArray {
    val size = jsUint8ArrayLength(array)
    return ByteArray(size) { i -> jsUint8ArrayGet(array, i).toByte() }
}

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

@JsFun("""(clientUrl, config) =>
    import(/* webpackIgnore: true */ clientUrl)
        .then(module => module.createSqliteClient(config))""")
private external fun createBrowserSqlite(clientUrl: String, config: JsAny): Promise<JsAny>

@JsFun("""(client, statements, transactional) =>
    client.exec(statements, transactional).then(
        (res) => {
            const invalid = { ok: false, kind: 'invalid_result', message: 'Invalid SQLite batch response.' };
            if (typeof res?.persistent !== 'boolean' || !Array.isArray(res.results) ||
                res.results.length !== statements.length) return invalid;
            for (const rows of res.results) {
                if (!Array.isArray(rows)) return invalid;
                for (const row of rows) if (!Array.isArray(row)) return invalid;
            }
            return { ok: true, results: res.results, persistent: res.persistent };
        },
        (err) => ({
            ok: false,
            definitelyNotDispatched: err?.definitelyNotDispatched === true,
            kind: typeof err?.kind === 'string' ? err.kind : 'io',
            sqliteCode: typeof err?.sqliteCode === 'number' ? err.sqliteCode : -1,
            message: typeof err?.message === 'string' ? err.message : String(err ?? 'Browser SQLite operation failed.'),
        }),
    )""")
private external fun execBrowserSqlite(
    client: JsAny,
    statements: JsAny,
    transactional: Boolean,
): Promise<JsAny>

@JsFun("(client) => Promise.resolve(client.close()).then(() => null)")
private external fun closeBrowserSqlite(client: JsAny): Promise<JsAny?>

@JsFun("() => []")
private external fun jsNewArray(): JsAny

@JsFun("(arr) => arr.length")
private external fun jsArrayLength(arr: JsAny): Int

@JsFun("(arr, index) => arr[index] ?? null")
private external fun jsArrayGet(arr: JsAny, index: Int): JsAny?

@JsFun("(arr) => { arr.push(null); }")
private external fun jsArrayPushNull(arr: JsAny)

@JsFun("(arr, value) => { arr.push(value); }")
private external fun jsArrayPushLong(arr: JsAny, value: Long)

@JsFun("(arr, value) => { arr.push(value); }")
private external fun jsArrayPushDouble(arr: JsAny, value: Double)

@JsFun("(arr, value) => { arr.push(value); }")
private external fun jsArrayPushString(arr: JsAny, value: String)

@JsFun("(arr, value) => { arr.push(value); }")
private external fun jsArrayPushAny(arr: JsAny, value: JsAny)

@JsFun("(size) => new Uint8Array(size)")
private external fun jsNewUint8Array(size: Int): JsAny

@JsFun("(arr) => arr.byteLength")
private external fun jsUint8ArrayLength(arr: JsAny): Int

@JsFun("(arr, index) => arr[index]")
private external fun jsUint8ArrayGet(arr: JsAny, index: Int): Int

@JsFun("(arr, index, value) => { arr[index] = value; }")
private external fun jsUint8ArraySet(arr: JsAny, index: Int, value: Int)

@JsFun("(fromVersion, toVersion, statements) => ({ fromVersion, toVersion, statements })")
private external fun jsNewMigration(fromVersion: Int, toVersion: Int, statements: JsAny): JsAny

@JsFun("(version, createStatements, migrations) => ({ version, createStatements, migrations })")
private external fun jsNewSchema(version: Int, createStatements: JsAny, migrations: JsAny): JsAny

@JsFun("""(memory, name, poolDirectory, durabilityPolicy, recoveryPolicy, incrementalVacuum, flushOnPageHide, coordinate, rpcTimeoutMillis, schema) => ({
    memory,
    name,
    poolDirectory,
    durabilityPolicy,
    recoveryPolicy,
    incrementalVacuum,
    flushOnPageHide,
    coordinate,
    rpcTimeoutMillis: rpcTimeoutMillis > 0 ? rpcTimeoutMillis : undefined,
    schema,
})""")
private external fun jsNewOpenConfig(
    memory: Boolean,
    name: String,
    poolDirectory: String,
    durabilityPolicy: String,
    recoveryPolicy: String,
    incrementalVacuum: Boolean,
    flushOnPageHide: Boolean,
    coordinate: Boolean,
    rpcTimeoutMillis: Int,
    schema: JsAny,
): JsAny

@JsFun("(sql, params, expectRows) => ({ sql, params, expectRows })")
private external fun jsNewStatement(sql: String, params: JsAny, expectRows: Boolean): JsAny

@JsFun("(env) => Boolean(env.ok)")
private external fun jsEnvelopeIsOk(env: JsAny): Boolean

@JsFun("(env) => env.definitelyNotDispatched === true")
private external fun jsNotDispatched(env: JsAny): Boolean

@JsFun("(env) => env.persistent === true")
private external fun jsEnvelopeIsPersistent(env: JsAny): Boolean

@JsFun("(env) => env.results")
private external fun jsEnvelopeResults(env: JsAny): JsAny

@JsFun("(env) => String(env.kind ?? 'io')")
private external fun jsEnvelopeErrorKind(env: JsAny): String

@JsFun("(env) => String(env.message ?? 'Browser SQLite operation failed.')")
private external fun jsEnvelopeErrorMessage(env: JsAny): String

@JsFun("(row, index) => row[index] === null || row[index] === undefined")
private external fun jsRowCellIsNull(row: JsAny, index: Int): Boolean

@JsFun("""(row, index) => {
    const v = row[index];
    if (typeof v === 'bigint') return v;
    if (typeof v === 'number' && Number.isSafeInteger(v)) return BigInt(v);
    return BigInt(String(v));
}""")
private external fun jsRowCellAsLong(row: JsAny, index: Int): Long

@JsFun("""(row, index) => {
    const v = row[index];
    if (typeof v === 'number') return Object.is(v, -0) ? 0 : v;
    if (typeof v === 'bigint') return Number(v);
    if (v === 'Inf' || v === '+Inf' || v === 'Infinity' || v === '+Infinity') return Infinity;
    if (v === '-Inf' || v === '-Infinity') return -Infinity;
    const d = Number(v);
    return Object.is(d, -0) ? 0 : d;
}""")
private external fun jsRowCellAsDouble(row: JsAny, index: Int): Double

@JsFun("(row, index) => typeof row[index] === 'string'")
private external fun jsRowCellIsText(row: JsAny, index: Int): Boolean

@JsFun("(row, index) => typeof row[index] === 'string' ? row[index] : String(row[index])")
private external fun jsRowCellAsString(row: JsAny, index: Int): String

@JsFun("(row, index) => row[index] instanceof Uint8Array ? row[index] : null")
private external fun jsRowCellAsUint8Array(row: JsAny, index: Int): JsAny?
