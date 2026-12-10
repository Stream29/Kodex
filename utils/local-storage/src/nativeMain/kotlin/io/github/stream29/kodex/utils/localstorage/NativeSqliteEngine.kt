@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.utils.localstorage

import cnames.structs.sqlite3_stmt
import co.touchlab.sqliter.DatabaseConfiguration
import co.touchlab.sqliter.DatabaseConnection
import co.touchlab.sqliter.NO_VERSION_CHECK
import co.touchlab.sqliter.SynchronousFlag
import co.touchlab.sqliter.createDatabaseManager
import co.touchlab.sqliter.interop.Logger
import io.github.stream29.kodex.utils.localstorage.bundled.*
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

public actual fun openClientLocalStore(location: ClientLocalStoreLocation): ClientLocalStore =
    SqliteClientLocalStore(NativeSqliteEngine(location))

internal class NativeSqliteEngine(location: ClientLocalStoreLocation) :
    BlockingSqliteEngine(Dispatchers.IO, { openNative(location) }) {
    private val lock = SynchronizedObject()
    override fun <T> locked(action: () -> T): T = synchronized(lock) { action() }
}

private object RedactedLogger : Logger {
    override val vActive = false
    override val eActive = false
    override fun trace(message: String) = Unit
    override fun vWrite(message: String) = Unit
    override fun eWrite(message: String, exception: Throwable?) = Unit
}

private fun openNative(location: ClientLocalStoreLocation): BlockingSqliteEngine.Connection {
    val path = when (location) {
        ClientLocalStoreLocation.Default -> Path(requireUserHomeDirectory(), ".kodex", "client-state.db")
        is ClientLocalStoreLocation.File -> Path(location.path).also {
            require(location.path.isNotBlank() && location.path != ":memory:" && '\u0000' !in location.path) {
                "Invalid client local SQLite file."
            }
        }
        ClientLocalStoreLocation.Memory -> null
        ClientLocalStoreLocation.Loopback -> error("Loopback client storage is browser-only.")
    }
    var opening: DatabaseConnection? = null
    val connection = try {
        path?.parent?.let { SystemFileSystem.createDirectories(it) }
        createDatabaseManager(
            DatabaseConfiguration(
                name = path?.name,
                version = NO_VERSION_CHECK,
                create = {},
                inMemory = path == null,
                extendedConfig = DatabaseConfiguration.Extended(
                    basePath = path?.parent?.toString() ?: ".",
                    foreignKeyConstraints = true,
                    busyTimeout = 5_000,
                    synchronousFlag = SynchronousFlag.FULL,
                ),
                loggingConfig = DatabaseConfiguration.Logging(logger = RedactedLogger),
                lifecycleConfig = DatabaseConfiguration.Lifecycle(onCreateConnection = { opening = it }),
            ),
        ).createSingleThreadedConnection()
    } catch (_: Exception) {
        runCatching { opening?.close() }
        throw LocalStorageIOException("Client local SQLite open failed.")
    }
    opening = null
    val db = connection.getDbPointer()
    return object : BlockingSqliteEngine.Connection {
        override fun query(sql: String, parameters: List<String>): List<List<String>> = memScoped {
            val reference = alloc<CPointerVar<sqlite3_stmt>>()
            requireOk(sqlite3_prepare_v2(db, sql.cstr, -1, reference.ptr, null))
            val statement = requireNotNull(reference.value)
            try {
                // The backing buffers live until finalize; explicit lengths preserve embedded NULs.
                parameters.forEachIndexed { index, text ->
                    val bytes = text.encodeToByteArray() + 0.toByte()
                    val pointer = bytes.toCValues().getPointer(this)
                    requireOk(sqlite3_bind_text(statement, index + 1, pointer, bytes.size - 1, null))
                }
                buildList {
                    while (true) {
                        when (val code = sqlite3_step(statement)) {
                            SQLITE_DONE -> break
                            SQLITE_ROW -> add(List(sqlite3_column_count(statement)) { column ->
                                val text = checkNotNull(sqlite3_column_text(statement, column))
                                text.readBytes(sqlite3_column_bytes(statement, column)).decodeToString()
                            })
                            else -> requireOk(code)
                        }
                    }
                }
            } finally {
                sqlite3_finalize(statement)
            }
        }

        override fun close() {
            try {
                connection.close()
            } catch (_: Exception) {
                throw LocalStorageIOException("Client local SQLite close failed.")
            }
        }
    }
}

private fun requireOk(code: Int) {
    if (code != SQLITE_OK) throw LocalStorageIOException("Client local SQLite operation failed (code=$code).")
}
