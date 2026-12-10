package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.openai.OpenAiModelId
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insert
import kotlin.random.Random

internal const val StorageTestDaemonId: String = "storage-test-daemon"
internal val StorageTestProvider = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("synthetic"))

internal fun JdbcTransaction.insertTestAgent(id: Int, root: Int = id, parent: Int? = null, path: String = ".") {
    AgentsTable.insert {
        it[agentId] = id
        it[rootAgentId] = root
        it[parentAgentId] = parent
        it[cwdEnvironment] = StorageTestDaemonId
        it[cwdPath] = path
        it[providerConfig] = StorageTestProvider
    }
}

internal fun JdbcTransaction.insertTestSession(id: Int, path: String = ".") {
    SessionsTable.insert {
        it[rootAgentId] = id
        it[cwdEnvironment] = StorageTestDaemonId
        it[cwdPath] = path
    }
}

internal data class PgTestEnv(
    val host: String,
    val port: Int,
    val database: String,
    val appCredentials: PostgresCredentials,
    val roCredentials: PostgresCredentials,
    val tlsPort: Int?,
    val tlsCaPath: String?,
    val tlsWrongCaPath: String?,
)

internal fun readPgTestEnv(): PgTestEnv {
    val host = System.getenv("KODEX_TEST_PG_HOST")?.takeIf(String::isNotBlank) ?: "127.0.0.1"
    val port = System.getenv("KODEX_TEST_PG_PORT")?.toIntOrNull()
        ?: error("KODEX_TEST_PG_PORT must be set to run PostgreSQL integration tests.")
    val database = System.getenv("KODEX_TEST_PG_DB")?.takeIf(String::isNotBlank) ?: "kodex_test"
    val appUser = System.getenv("KODEX_TEST_PG_USER")?.takeIf(String::isNotBlank) ?: "kodex_app"
    val appPassword = System.getenv("KODEX_TEST_PG_PASSWORD")?.takeIf(String::isNotBlank) ?: "kodex_app_secret_pw"
    val roUser = System.getenv("KODEX_TEST_PG_RO_USER")?.takeIf(String::isNotBlank) ?: "kodex_sql_ro"
    val roPassword = System.getenv("KODEX_TEST_PG_RO_PASSWORD")?.takeIf(String::isNotBlank) ?: "kodex_ro_secret_pw"
    val tlsPort = System.getenv("KODEX_TEST_PG_TLS_PORT")?.toIntOrNull()
    val tlsCaPath = System.getenv("KODEX_TEST_PG_TLS_CA")?.takeIf(String::isNotBlank)
    val tlsWrongCaPath = System.getenv("KODEX_TEST_PG_TLS_WRONG_CA")?.takeIf(String::isNotBlank)
    return PgTestEnv(
        host = host,
        port = port,
        database = database,
        appCredentials = PostgresCredentials(appUser, appPassword),
        roCredentials = PostgresCredentials(roUser, roPassword),
        tlsPort = tlsPort,
        tlsCaPath = tlsCaPath,
        tlsWrongCaPath = tlsWrongCaPath,
    )
}

internal fun <T> withIsolatedPostgresDatabase(
    initializeSchema: Boolean = true,
    withReadOnlyPool: Boolean = false,
    maxPoolSize: Int = 6,
    block: (PostgresDatabase) -> T,
): T {
    val env = readPgTestEnv()
    val schemaName = "test_${Random.nextLong().toULong().toString(16)}"
    val adminConfig = PostgresConfig(
        host = env.host,
        port = env.port,
        database = env.database,
        schema = "public",
        sslMode = PostgresSslMode.Disable,
        channelBinding = PostgresChannelBinding.Disable,
        appPool = PostgresPoolConfig(poolName = "admin-$schemaName", maximumPoolSize = 2, minimumIdle = 0),
    )
    PostgresDatabase.open(adminConfig, env.appCredentials).use { admin ->
        admin.transaction { exec("CREATE SCHEMA \"$schemaName\"") }
        val testConfig = PostgresConfig(
            host = env.host,
            port = env.port,
            database = env.database,
            schema = schemaName,
            sslMode = PostgresSslMode.Disable,
            channelBinding = PostgresChannelBinding.Disable,
            appPool = PostgresPoolConfig(poolName = "app-$schemaName", maximumPoolSize = maxPoolSize, minimumIdle = 1),
            readOnlyPool = PostgresPoolConfig(poolName = "ro-$schemaName", maximumPoolSize = 2, minimumIdle = 0),
        )
        try {
            PostgresDatabase.open(
                config = testConfig,
                appCredentials = env.appCredentials,
                readOnlyCredentials = if (withReadOnlyPool) env.roCredentials else null,
            ).use { db ->
                if (initializeSchema) {
                    initializeKodexPostgresSchema(db)
                    if (withReadOnlyPool) {
                        grantReadOnlySqlRole(db, env.roCredentials.username, enforceReadOnlyRole = false)
                    }
                }
                return block(db)
            }
        } finally {
            runCatching {
                admin.transaction { exec("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE") }
            }
        }
    }
}

internal suspend fun <T> withIsolatedPostgresDatabaseSuspend(
    initializeSchema: Boolean = true,
    withReadOnlyPool: Boolean = false,
    maxPoolSize: Int = 6,
    block: suspend (PostgresDatabase) -> T,
): T {
    val env = readPgTestEnv()
    val schemaName = "test_${Random.nextLong().toULong().toString(16)}"
    val adminConfig = PostgresConfig(
        host = env.host,
        port = env.port,
        database = env.database,
        schema = "public",
        sslMode = PostgresSslMode.Disable,
        channelBinding = PostgresChannelBinding.Disable,
        appPool = PostgresPoolConfig(poolName = "admin-$schemaName", maximumPoolSize = 2, minimumIdle = 0),
    )
    PostgresDatabase.open(adminConfig, env.appCredentials).use { admin ->
        admin.transaction { exec("CREATE SCHEMA \"$schemaName\"") }
        val testConfig = PostgresConfig(
            host = env.host,
            port = env.port,
            database = env.database,
            schema = schemaName,
            sslMode = PostgresSslMode.Disable,
            channelBinding = PostgresChannelBinding.Disable,
            appPool = PostgresPoolConfig(poolName = "app-$schemaName", maximumPoolSize = maxPoolSize, minimumIdle = 1),
            readOnlyPool = PostgresPoolConfig(poolName = "ro-$schemaName", maximumPoolSize = 2, minimumIdle = 0),
        )
        try {
            PostgresDatabase.open(
                config = testConfig,
                appCredentials = env.appCredentials,
                readOnlyCredentials = if (withReadOnlyPool) env.roCredentials else null,
            ).use { db ->
                if (initializeSchema) {
                    initializeKodexPostgresSchema(db)
                    if (withReadOnlyPool) {
                        grantReadOnlySqlRole(db, env.roCredentials.username, enforceReadOnlyRole = false)
                    }
                }
                return block(db)
            }
        } finally {
            runCatching {
                admin.transaction { exec("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE") }
            }
        }
    }
}
