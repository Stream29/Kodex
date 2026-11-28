package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.PostgresChannelBinding
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import kotlin.random.Random

internal suspend fun <T> withIsolatedSessionPostgres(
    initializeSchema: Boolean = true,
    maxPoolSize: Int = 8,
    block: suspend (PostgresDatabase) -> T,
): T {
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
    PostgresDatabase.open(adminConfig, creds).use { admin ->
        admin.withConnection { it.execute("CREATE SCHEMA \"$schemaName\"") }
        val testConfig = PostgresConfig(
            host = host,
            port = port,
            database = database,
            schema = schemaName,
            sslMode = PostgresSslMode.Disable,
            channelBinding = PostgresChannelBinding.Disable,
            appPool = PostgresPoolConfig(poolName = "sess-$schemaName", maximumPoolSize = maxPoolSize, minimumIdle = 1),
        )
        try {
            PostgresDatabase.open(testConfig, creds).use { db ->
                if (initializeSchema) initializeKodexPostgresSchema(db)
                return block(db)
            }
        } finally {
            runCatching {
                admin.withConnection { it.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE") }
            }
        }
    }
}
