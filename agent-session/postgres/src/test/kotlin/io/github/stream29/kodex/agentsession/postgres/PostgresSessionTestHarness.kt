package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.PostgresChannelBinding
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

internal suspend fun <T> withIsolatedSessionPostgres(
    initializeSchema: Boolean = true,
    maxPoolSize: Int = 8,
    block: suspend (PostgresDatabase) -> T,
): T = openSessionTestDatabase(initializeSchema, maxPoolSize).use { block(it.database) }

internal fun openSessionTestDatabase(
    initializeSchema: Boolean = true,
    maxPoolSize: Int = 8,
): SessionTestDatabase {
    val host = System.getenv("KODEX_TEST_PG_HOST")?.takeIf(String::isNotBlank) ?: "127.0.0.1"
    val port = System.getenv("KODEX_TEST_PG_PORT")?.toIntOrNull()
        ?: error("KODEX_TEST_PG_PORT must be set to run PostgreSQL session tests.")
    val database = System.getenv("KODEX_TEST_PG_DB")?.takeIf(String::isNotBlank) ?: "kodex_test"
    val appUser = System.getenv("KODEX_TEST_PG_USER")?.takeIf(String::isNotBlank) ?: "kodex_app"
    val appPassword = System.getenv("KODEX_TEST_PG_PASSWORD")?.takeIf(String::isNotBlank) ?: "kodex_app_secret_pw"
    val creds = PostgresCredentials(appUser, appPassword)
    val schemaName = "sess_${Random.nextLong().toULong().toString(16)}"

    val adminConfig = PostgresConfig(
        host = host,
        port = port,
        database = database,
        schema = "public",
        sslMode = PostgresSslMode.Disable,
        channelBinding = PostgresChannelBinding.Disable,
        appPool = PostgresPoolConfig(poolName = "admin-$schemaName", maximumPoolSize = 2, minimumIdle = 0),
    )
    val admin = PostgresDatabase.open(adminConfig, creds)
    try {
        admin.transaction { exec("CREATE SCHEMA \"$schemaName\"") }
        val testConfig = adminConfig.copy(
            schema = schemaName,
            appPool = PostgresPoolConfig(poolName = "sess-$schemaName", maximumPoolSize = maxPoolSize, minimumIdle = 1),
        )
        val db = PostgresDatabase.open(testConfig, creds)
        try {
            if (initializeSchema) initializeKodexPostgresSchema(db)
            return SessionTestDatabase(admin, schemaName, db)
        } catch (failure: Throwable) {
            runCatching { db.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    } catch (failure: Throwable) {
        runCatching { dropSessionTestSchema(admin, schemaName) }.exceptionOrNull()?.let(failure::addSuppressed)
        runCatching { admin.close() }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
    }
}

internal class SessionTestDatabase(
    private val admin: PostgresDatabase,
    private val schema: String,
    val database: PostgresDatabase,
) : AutoCloseable {
    private val useLock = Mutex()

    suspend fun <T> withCleanAgentData(block: suspend (PostgresDatabase) -> T): T = useLock.withLock {
        database.transaction { exec("TRUNCATE agents, sessions RESTART IDENTITY CASCADE") }
        block(database)
    }

    override fun close() = admin.use {
        try {
            database.close()
        } finally {
            dropSessionTestSchema(admin, schema)
        }
    }
}

private fun dropSessionTestSchema(admin: PostgresDatabase, schema: String) {
    admin.transaction { exec("DROP SCHEMA IF EXISTS \"$schema\" CASCADE") }
}
