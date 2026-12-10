package io.github.stream29.kodex.utils.localstorage

import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import kotlinx.coroutines.Dispatchers
import org.sqlite.SQLiteConfig

public actual fun openClientLocalStore(location: ClientLocalStoreLocation): ClientLocalStore =
    SqliteClientLocalStore(JvmSqliteEngine(location))

internal class JvmSqliteEngine(location: ClientLocalStoreLocation) :
    BlockingSqliteEngine(Dispatchers.IO, { openJvm(location) }) {
    private val lock = Any()
    override fun <T> locked(action: () -> T): T = synchronized(lock, action)
}

private fun openJvm(location: ClientLocalStoreLocation): BlockingSqliteEngine.Connection {
    val path = when (location) {
        ClientLocalStoreLocation.Default -> Path.of(System.getProperty("user.home"), ".kodex", "client-state.db")
        is ClientLocalStoreLocation.File -> Path.of(location.path).also {
            require(location.path.isNotBlank() && location.path != ":memory:") { "Invalid client local SQLite file." }
        }
        ClientLocalStoreLocation.Memory -> null
        ClientLocalStoreLocation.Loopback -> error("Loopback client storage is browser-only.")
    }
    val config = SQLiteConfig().apply {
        setBusyTimeout(5_000)
        setSynchronous(SQLiteConfig.SynchronousMode.FULL)
        enforceForeignKeys(true)
        if (path != null) setJournalMode(SQLiteConfig.JournalMode.WAL)
    }
    val connection = try {
        path?.toAbsolutePath()?.parent?.let { Files.createDirectories(it) }
        DriverManager.getConnection("jdbc:sqlite:${path?.toAbsolutePath() ?: ":memory:"}", config.toProperties())
    } catch (_: Exception) {
        throw LocalStorageIOException("Client local SQLite open failed.")
    }
    return object : BlockingSqliteEngine.Connection {
        override fun query(sql: String, parameters: List<String>): List<List<String>> = guarded {
            connection.prepareStatement(sql).use { statement ->
                parameters.forEachIndexed { i, value -> statement.setString(i + 1, value) }
                if (!statement.execute()) emptyList() else statement.resultSet.use { rows ->
                    val columns = rows.metaData.columnCount
                    buildList { while (rows.next()) add(List(columns) { rows.getString(it + 1) }) }
                }
            }
        }

        override fun close(): Unit = guarded { connection.close() }
    }
}

private inline fun <T> guarded(action: () -> T): T = try {
    action()
} catch (failure: SQLException) {
    throw LocalStorageIOException("Client local SQLite operation failed (code=${failure.errorCode}).")
}
