package io.github.stream29.kodex.utils.localstorage

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Runs on the I/O dispatcher; the platform lock makes synchronous close linearizable with queries. */
internal abstract class BlockingSqliteEngine(
    private val dispatcher: CoroutineDispatcher,
    private val open: () -> Connection,
) : ClientSqliteEngine {
    internal interface Connection : AutoCloseable {
        fun query(sql: String, parameters: List<String> = emptyList()): List<List<String>>
    }

    private var closed = false
    private var connection: Connection? = null

    protected abstract fun <T> locked(action: () -> T): T

    override suspend fun query(sql: String, parameters: List<String>): List<List<String>> = withContext(dispatcher) {
        locked {
            check(!closed) { "Client local store is closed." }
            val db = connection ?: open().also {
                try {
                    it.migrate()
                } catch (failure: Throwable) {
                    runCatching { it.close() }
                    throw failure
                }
                connection = it
            }
            db.query(sql, parameters)
        }
    }

    override fun close(): Unit = locked {
        closed = true
        val db = connection
        connection = null
        db?.close()
    }

    private fun Connection.migrate() {
        query("BEGIN IMMEDIATE")
        try {
            when (query(ReadSchemaVersion).single().single()) {
                "0" -> {
                    query(CreateSchema)
                    query(WriteSchemaVersion)
                }
                "1" -> Unit
                else -> throw LocalStorageIOException("Unsupported client local SQLite schema version.")
            }
            query("COMMIT")
        } catch (failure: Throwable) {
            runCatching { query("ROLLBACK") }
            throw failure
        }
    }
}
