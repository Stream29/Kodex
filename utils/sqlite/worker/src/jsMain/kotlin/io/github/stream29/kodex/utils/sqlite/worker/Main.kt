@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.utils.sqlite.worker

import kotlin.js.JsBigInt
import kotlin.js.Json
import kotlin.js.Promise
import kotlin.js.jsTypeOf
import kotlin.js.json
import kotlin.js.unsafeCast

@JsModule("./kodex-sqlite-runtime.js")
private external fun sqlite3InitModule(options: Json): Promise<SqliteModule>

@JsName("self")
private external object WorkerSelf {
    var onmessage: ((WorkerMessageEvent) -> Unit)?
    fun postMessage(message: Any?)
    fun close()
}

private external interface WorkerMessageEvent { val data: Any? }
@JsName("TextEncoder") private external class JsTextEncoder() { fun encode(input: String): JsUint8Array }
@JsName("TextDecoder") private external class JsTextDecoder(label: String) { fun decode(input: JsUint8Array): String }
@JsName("Reflect") private external object JsReflect { fun construct(target: Any, argumentsList: Array<out Any?>): Any }
@JsName("Array") private external object JsArrayStatics { fun isArray(value: Any?): Boolean }
@JsName("Error") private external class JsError { val message: String }
@JsName("Number") private external fun jsToNumber(value: Any?): Double
@JsName("ArrayBuffer") private external class JsArrayBuffer { companion object { fun isView(value: Any?): Boolean } }
private external interface JsArrayBufferView { val buffer: JsArrayBuffer; val byteOffset: Int; val byteLength: Int }

@JsName("Uint8Array")
private external class JsUint8Array : JsArrayBufferView {
    constructor(length: Int)
    constructor(buffer: JsArrayBuffer, byteOffset: Int, byteLength: Int)
    override val buffer: JsArrayBuffer; override val byteOffset: Int; override val byteLength: Int
    fun set(source: JsUint8Array, offset: Int)
    fun slice(start: Int, end: Int): JsUint8Array
}

private external interface SqliteModule {
    val capi: SqliteCapi?; val wasm: SqliteWasm; val oo1: SqliteOo1
    fun installOpfsSAHPoolVfs(options: Json): Promise<SqlitePool>
}
private external interface SqliteOo1 { val DB: Any }
private external interface SqlitePool { val OpfsSAHPoolDb: Any; fun pauseVfs(); fun wipeFiles(): Promise<Any?> }
private external interface SqliteDb { val pointer: Int?; fun close(); fun exec(sql: String); fun selectValue(sql: String): Any?; fun prepare(sql: String): SqliteStmt }
private external interface SqliteStmt { val pointer: Int; fun finalize() }
private external interface SqliteWasm { fun alloc(size: Int): Int; fun dealloc(ptr: Int); fun heap8u(): JsUint8Array }

private external interface SqliteCapi {
    val SQLITE_OK: Int; val SQLITE_ROW: Int; val SQLITE_DONE: Int
    val SQLITE_NULL: Int; val SQLITE_INTEGER: Int; val SQLITE_FLOAT: Int; val SQLITE_TEXT: Int; val SQLITE_BLOB: Int
    val SQLITE_TRANSIENT: Any?; val sqlite3_get_autocommit: Any?
    fun sqlite3_extended_errcode(dbPtr: Int): Any?
    fun sqlite3_errmsg(dbPtr: Int): String
    fun sqlite3_bind_parameter_count(stmtPtr: Int): Int
    fun sqlite3_bind_null(stmtPtr: Int, bindIndex: Int)
    fun sqlite3_bind_int64(stmtPtr: Int, bindIndex: Int, value: JsBigInt): Int
    fun sqlite3_bind_double(stmtPtr: Int, bindIndex: Int, value: Double): Int
    fun sqlite3_bind_text(stmtPtr: Int, bindIndex: Int, ptr: Int, byteLength: Int, destructor: Any?): Int
    fun sqlite3_bind_blob(stmtPtr: Int, bindIndex: Int, ptr: Int, byteLength: Int, destructor: Any?): Int
    fun sqlite3_column_count(stmtPtr: Int): Int
    fun sqlite3_step(stmtPtr: Int): Int
    fun sqlite3_column_type(stmtPtr: Int, col: Int): Int
    fun sqlite3_column_int64(stmtPtr: Int, col: Int): JsBigInt
    fun sqlite3_column_double(stmtPtr: Int, col: Int): Double
    fun sqlite3_column_bytes(stmtPtr: Int, col: Int): Int
    fun sqlite3_column_blob(stmtPtr: Int, col: Int): Int
}

private external interface WorkerReq { val id: Any?; val type: Any?; val config: Any?; val statements: Any?; val transactional: Any? }
private external interface WorkerOpenConfig {
    val memory: Boolean; val name: String; val poolDirectory: String
    val durabilityPolicy: String; val recoveryPolicy: String; val incrementalVacuum: Boolean; val schema: WorkerSchema
}
private external interface WorkerSchema { val version: Int; val createStatements: Array<String>; val migrations: Any? }
private external interface WorkerMigration { val fromVersion: Int; val toVersion: Int; val statements: Array<String> }
private external interface WorkerStatement { val sql: String; val params: Any?; val expectRows: Any? }
private external interface RawErrorFields { val kind: Any?; val sqliteCode: Any?; val resultCode: Any?; val message: Any? }

private class WorkerError(
    val kind: String,
    val sqliteCode: Int?,
    override val message: String,
    val fatal: Boolean = false,
) : RuntimeException(message)

private fun normalizeZero(value: Double): Double = if (value == 0.0) 0.0 else value

private fun numberAsIntOrNull(value: Any?): Int? {
    if (value == null || jsTypeOf(value) != "number") return null
    val d = value.unsafeCast<Double>()
    return if (d.isFinite()) d.toInt() else null
}

private fun classifyPrimaryCode(sqliteCode: Int?): String = when (sqliteCode?.and(0xFF)) {
    19 -> "constraint"
    13 -> "storage_full"
    11, 26 -> "corrupt"
    else -> "io"
}

private fun classifyError(error: Any?): WorkerError {
    if (error is WorkerError) return error
    if (error != null && jsTypeOf(error) == "object") {
        val raw = error.unsafeCast<RawErrorFields>()
        if (jsTypeOf(raw.kind) == "string" && jsTypeOf(raw.message) == "string") {
            return WorkerError(raw.kind.unsafeCast<String>(), numberAsIntOrNull(raw.sqliteCode), raw.message.unsafeCast<String>())
        }
        val code = numberAsIntOrNull(raw.resultCode) ?: numberAsIntOrNull(raw.sqliteCode)
        val throwableMsg = (error as? Throwable)?.message
        val msg = when {
            error is JsError -> error.message
            throwableMsg != null -> throwableMsg
            jsTypeOf(raw.message) == "string" -> raw.message.unsafeCast<String>()
            else -> "SQLite operation failed."
        }
        return WorkerError(classifyPrimaryCode(code), code, msg)
    }
    return WorkerError("io", null, if (jsTypeOf(error) == "string") error.unsafeCast<String>() else "SQLite operation failed.")
}

private fun asFatal(error: Any?): WorkerError = classifyError(error).let { WorkerError(it.kind, it.sqliteCode, it.message, fatal = true) }

private fun resolveMigrationPlan(currentVersion: Int, schema: WorkerSchema): List<WorkerMigration>? {
    if (currentVersion == schema.version) return emptyList()
    if (currentVersion <= 0 || currentVersion > schema.version) return null
    val byFrom = LinkedHashMap<Int, WorkerMigration>()
    val rawMigrations = schema.migrations
    if (rawMigrations != null && JsArrayStatics.isArray(rawMigrations)) {
        for (m in rawMigrations.unsafeCast<Array<WorkerMigration>>()) byFrom[m.fromVersion] = m
    }
    val plan = mutableListOf<WorkerMigration>()
    var cursor = currentVersion
    while (cursor < schema.version) {
        val step = byFrom[cursor] ?: return null
        if (step.toVersion <= cursor || step.toVersion > schema.version) return null
        plan.add(step)
        cursor = step.toVersion
    }
    return plan
}

private fun <T, R> Promise<T>.flatThen(transform: (T) -> Promise<R>): Promise<R> = Promise { resolve, reject ->
    then(
        onFulfilled = { v ->
            try {
                transform(v).then(onFulfilled = { resolve(it) }, onRejected = { reject(it) })
            } catch (e: Throwable) {
                reject(e)
            }
            Unit
        },
        onRejected = { reject(it) },
    )
}

private class SqliteWorkerRuntime {
    private val textDecoder = JsTextDecoder("utf-8")
    private val textEncoder = JsTextEncoder()
    private var sqlite: SqliteModule? = null
    private var pool: SqlitePool? = null
    private var database: SqliteDb? = null
    private var persistent: Boolean = false
    private var terminated: Boolean = false

    private fun isInAutocommitMode(): Boolean? {
        val dbPtr = database?.pointer?.takeIf { it != 0 } ?: return null
        val fn = sqlite?.capi?.sqlite3_get_autocommit ?: return null
        if (jsTypeOf(fn) != "function") return null
        return runCatching { fn.unsafeCast<(Int) -> Int>()(dbPtr) != 0 }.getOrNull()
    }

    private fun cleanupResources() {
        runCatching { database?.close() }
        database = null
        runCatching { pool?.pauseVfs() }
        pool = null
        persistent = false
    }

    private fun makeDbError(fallbackCode: Int): WorkerError {
        val capi = sqlite?.capi
        val dbPtr = database?.pointer
        return if (capi != null && dbPtr != null && dbPtr != 0) {
            val ext = numberAsIntOrNull(capi.sqlite3_extended_errcode(dbPtr))
            val code = if (ext != null && ext > 0) ext else fallbackCode
            WorkerError(classifyPrimaryCode(code), code, capi.sqlite3_errmsg(dbPtr))
        } else {
            WorkerError(classifyPrimaryCode(fallbackCode), fallbackCode, "SQLite error $fallbackCode")
        }
    }

    private fun requireDb(): SqliteDb = database ?: throw WorkerError("io", null, "SQLite database is not initialized.", fatal = true)
    private fun execNoParams(sql: String) = requireDb().exec(sql)
    private fun readSingleInt(sql: String): Int = jsToNumber(requireDb().selectValue(sql)).toInt()

    private fun openAndInitializeOnce(config: WorkerOpenConfig) {
        val mod = sqlite ?: throw WorkerError("io", null, "SQLite module is not initialized.")
        val activePool = pool
        database = if (activePool != null) {
            JsReflect.construct(activePool.OpfsSAHPoolDb, arrayOf<Any?>("/${config.name}.db")).unsafeCast<SqliteDb>()
        } else {
            JsReflect.construct(mod.oo1.DB, arrayOf<Any?>(":memory:")).unsafeCast<SqliteDb>()
        }
        persistent = activePool != null
        try {
            execNoParams("PRAGMA busy_timeout = 5000")
            val preTxVersion = readSingleInt("PRAGMA user_version")
            if (preTxVersion == 0 && config.incrementalVacuum) {
                execNoParams("PRAGMA auto_vacuum = INCREMENTAL")
                if (readSingleInt("PRAGMA auto_vacuum") != 2) execNoParams("VACUUM")
                val autoVacuum = readSingleInt("PRAGMA auto_vacuum")
                if (autoVacuum != 2) throw WorkerError("io", null, "Failed to enable PRAGMA auto_vacuum = INCREMENTAL (got $autoVacuum).")
            }
            execNoParams("PRAGMA foreign_keys = ON")
            if (config.durabilityPolicy == "normal") {
                execNoParams("PRAGMA synchronous = NORMAL")
                execNoParams("PRAGMA temp_store = MEMORY")
            } else {
                execNoParams("PRAGMA synchronous = FULL")
            }
            if (preTxVersion != 0) readSingleInt("SELECT count(*) FROM sqlite_master")
            execNoParams("BEGIN IMMEDIATE")
            try {
                val currentVersion = readSingleInt("PRAGMA user_version")
                if (currentVersion == 0) {
                    for (stmt in config.schema.createStatements) execNoParams(stmt)
                    execNoParams("PRAGMA user_version = ${config.schema.version}")
                } else if (currentVersion != config.schema.version) {
                    val plan = resolveMigrationPlan(currentVersion, config.schema)
                        ?: throw WorkerError("version_mismatch", null, "Unsupported SQLite schema version $currentVersion; expected ${config.schema.version}.")
                    for (m in plan) for (stmt in m.statements) execNoParams(stmt)
                    execNoParams("PRAGMA user_version = ${config.schema.version}")
                }
                execNoParams("COMMIT")
            } catch (err: Throwable) {
                runCatching { execNoParams("ROLLBACK") }
                throw err
            }
        } catch (err: Throwable) {
            runCatching { database?.close() }
            database = null
            throw err
        }
    }

    private fun openWithOptionalRebuild(config: WorkerOpenConfig, rebuilt: Boolean): Promise<Boolean> = try {
        openAndInitializeOnce(config)
        Promise.resolve(persistent)
    } catch (err: Throwable) {
        val info = classifyError(err)
        val activePool = pool
        if (!rebuilt && config.recoveryPolicy == "rebuild" && activePool != null && (info.kind == "corrupt" || info.kind == "version_mismatch")) {
            runCatching { database?.close() }
            database = null
            activePool.wipeFiles().flatThen { openWithOptionalRebuild(config, rebuilt = true) }
        } else if (info.kind == "version_mismatch") {
            Promise.reject(WorkerError("io", null, info.message))
        } else {
            Promise.reject(WorkerError(info.kind, info.sqliteCode, info.message))
        }
    }

    private fun initialize(config: WorkerOpenConfig): Promise<Boolean> {
        val noop: () -> Unit = {}
        return sqlite3InitModule(json("print" to noop, "printErr" to noop)).flatThen { mod ->
            sqlite = mod
            pool = null
            val vfsReady: Promise<Unit> = if (!config.memory) {
                val vfsName = if (config.poolDirectory.startsWith(".kodex-local-sqlite-v1")) "kodex-local-sqlite" else "kodex-sqlite"
                mod.installOpfsSAHPoolVfs(json("name" to vfsName, "directory" to config.poolDirectory, "initialCapacity" to 4)).then(
                    onFulfilled = { pool = it },
                    onRejected = { _ -> runCatching { pool?.pauseVfs() }; pool = null },
                )
            } else {
                Promise.resolve(Unit)
            }
            vfsReady.flatThen { openWithOptionalRebuild(config, rebuilt = false) }
        }
    }

    private fun bindBytes(wasm: SqliteWasm, bytes: JsUint8Array, bind: (ptr: Int, len: Int) -> Int): Int {
        val ptr = wasm.alloc(if (bytes.byteLength > 0) bytes.byteLength else 1)
        return try {
            if (bytes.byteLength > 0) wasm.heap8u().set(bytes, ptr)
            bind(ptr, bytes.byteLength)
        } finally {
            wasm.dealloc(ptr)
        }
    }

    private fun readColumnBytes(capi: SqliteCapi, wasm: SqliteWasm, stmtPtr: Int, col: Int): JsUint8Array {
        val len = capi.sqlite3_column_bytes(stmtPtr, col)
        if (len == 0) return JsUint8Array(0)
        val ptr = capi.sqlite3_column_blob(stmtPtr, col)
        return wasm.heap8u().slice(ptr, ptr + len)
    }

    private fun executeSingleStatement(statement: WorkerStatement): Array<Array<Any?>> {
        val mod = sqlite ?: throw WorkerError("io", null, "SQLite module is not initialized.", fatal = true)
        val capi = mod.capi ?: throw WorkerError("io", null, "SQLite C API is unavailable.", fatal = true)
        val wasm = mod.wasm
        val stmt = requireDb().prepare(statement.sql)
        try {
            val stmtPtr = stmt.pointer
            val rawParams = statement.params
            val params: Array<Any?> = if (rawParams != null && JsArrayStatics.isArray(rawParams)) rawParams.unsafeCast<Array<Any?>>() else emptyArray()
            val expected = capi.sqlite3_bind_parameter_count(stmtPtr)
            if (expected != params.size) {
                throw WorkerError("io", null, "SQL positional parameter count mismatch: statement expects $expected, got ${params.size}.")
            }
            for (i in params.indices) {
                val bindIndex = i + 1
                val value = params[i]
                if (value == null) {
                    capi.sqlite3_bind_null(stmtPtr, bindIndex)
                } else {
                    val rc = when (jsTypeOf(value)) {
                        "bigint" -> capi.sqlite3_bind_int64(stmtPtr, bindIndex, value.unsafeCast<JsBigInt>())
                        "number" -> {
                            val num = value.unsafeCast<Double>()
                            if (num.isNaN()) throw WorkerError("io", null, "SQLite Float64 binding does not accept NaN.")
                            capi.sqlite3_bind_double(stmtPtr, bindIndex, normalizeZero(num))
                        }
                        "string" -> bindBytes(wasm, textEncoder.encode(value.unsafeCast<String>())) { ptr, len ->
                            capi.sqlite3_bind_text(stmtPtr, bindIndex, ptr, len, capi.SQLITE_TRANSIENT)
                        }
                        else -> if (value is JsUint8Array || JsArrayBuffer.isView(value)) {
                            val bytes = if (value is JsUint8Array) value else value.unsafeCast<JsArrayBufferView>().let {
                                JsUint8Array(it.buffer, it.byteOffset, it.byteLength)
                            }
                            bindBytes(wasm, bytes) { ptr, len -> capi.sqlite3_bind_blob(stmtPtr, bindIndex, ptr, len, capi.SQLITE_TRANSIENT) }
                        } else {
                            throw WorkerError("io", null, "Unsupported SQLite bind value type: ${jsTypeOf(value)}")
                        }
                    }
                    if (rc != capi.SQLITE_OK) throw makeDbError(rc)
                }
            }
            val expectRows = statement.expectRows == true
            val rows = mutableListOf<Array<Any?>>()
            val colCount = if (expectRows) capi.sqlite3_column_count(stmtPtr) else 0
            var rc = capi.sqlite3_step(stmtPtr)
            while (rc == capi.SQLITE_ROW) {
                if (expectRows) {
                    rows.add(Array(colCount) { col ->
                        when (capi.sqlite3_column_type(stmtPtr, col)) {
                            capi.SQLITE_NULL -> null
                            capi.SQLITE_INTEGER -> capi.sqlite3_column_int64(stmtPtr, col)
                            capi.SQLITE_FLOAT -> normalizeZero(capi.sqlite3_column_double(stmtPtr, col))
                            capi.SQLITE_TEXT -> readColumnBytes(capi, wasm, stmtPtr, col).let { if (it.byteLength == 0) "" else textDecoder.decode(it) }
                            capi.SQLITE_BLOB -> readColumnBytes(capi, wasm, stmtPtr, col)
                            else -> null
                        }
                    })
                }
                rc = capi.sqlite3_step(stmtPtr)
            }
            if (rc != capi.SQLITE_DONE) throw makeDbError(rc)
            return if (expectRows) rows.toTypedArray() else emptyArray()
        } finally {
            stmt.finalize()
        }
    }

    private fun execBatch(rawStatements: Any?, transactional: Boolean): Array<Array<Array<Any?>>> {
        val dbPtr = database?.pointer
        if (terminated || database == null || dbPtr == null || dbPtr == 0) {
            throw WorkerError("io", null, "SQLite database is not initialized.", fatal = true)
        }
        val list = if (rawStatements != null && JsArrayStatics.isArray(rawStatements)) rawStatements.unsafeCast<Array<WorkerStatement>>() else emptyArray()
        if (list.isEmpty()) return emptyArray()
        if (!transactional) {
            return try {
                Array(list.size) { executeSingleStatement(list[it]) }
            } catch (err: Throwable) {
                if (isInAutocommitMode() == null) throw asFatal(err)
                throw err
            }
        }
        var inTx = false
        return try {
            execNoParams("BEGIN IMMEDIATE")
            inTx = true
            val results = Array(list.size) { executeSingleStatement(list[it]) }
            execNoParams("COMMIT")
            results
        } catch (err: Throwable) {
            if (inTx) {
                val autocommit = isInAutocommitMode()
                if (autocommit == true) throw err
                if (autocommit == false) {
                    runCatching { execNoParams("ROLLBACK") }
                    if (isInAutocommitMode() == true) throw err
                }
                throw asFatal(err)
            }
            if (isInAutocommitMode() == null) throw asFatal(err)
            throw err
        }
    }

    fun handleMessage(rawMessage: Any?): Promise<Unit> {
        if (terminated || rawMessage == null || jsTypeOf(rawMessage) != "object") return Promise.resolve(Unit)
        val message = rawMessage.unsafeCast<WorkerReq>()
        val id = message.id
        val type = if (jsTypeOf(message.type) == "string") message.type.unsafeCast<String>() else ""

        fun fail(error: Any?) {
            val info = classifyError(error)
            val errPayload = json("kind" to info.kind, "sqliteCode" to info.sqliteCode, "message" to info.message)
            if (type == "initialize" || info.fatal) {
                cleanupResources()
                terminated = true
                WorkerSelf.postMessage(json("id" to id, "ok" to false, "error" to errPayload, "fatal" to true))
                WorkerSelf.close()
            } else {
                WorkerSelf.postMessage(json("id" to id, "ok" to false, "error" to errPayload))
            }
        }

        return when (type) {
            "initialize" -> {
                val rawConfig = message.config
                if (rawConfig == null || jsTypeOf(rawConfig) != "object") {
                    fail(WorkerError("io", null, "Missing SQLite worker configuration."))
                    Promise.resolve(Unit)
                } else {
                    try {
                        initialize(rawConfig.unsafeCast<WorkerOpenConfig>()).then(
                            onFulfilled = { WorkerSelf.postMessage(json("id" to id, "ok" to true, "result" to it)) },
                            onRejected = { fail(it) },
                        )
                    } catch (err: Throwable) {
                        fail(err)
                        Promise.resolve(Unit)
                    }
                }
            }
            "close" -> {
                cleanupResources()
                terminated = true
                WorkerSelf.postMessage(json("id" to id, "ok" to true, "result" to null))
                WorkerSelf.close()
                Promise.resolve(Unit)
            }
            "exec" -> {
                try {
                    WorkerSelf.postMessage(json("id" to id, "ok" to true, "result" to execBatch(message.statements, message.transactional == true)))
                } catch (err: Throwable) {
                    fail(err)
                }
                Promise.resolve(Unit)
            }
            else -> {
                fail(WorkerError("io", null, "Unknown worker message type: $type"))
                Promise.resolve(Unit)
            }
        }
    }
}

public actual fun main() {
    val runtime = SqliteWorkerRuntime()
    var queue: Promise<Unit> = Promise.resolve(Unit)
    WorkerSelf.onmessage = { event ->
        val data = event.data
        queue = queue.flatThen { runtime.handleMessage(data) }
    }
}
