@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelTransaction
import java.sql.SQLException

public actual class PostgresDatabase internal constructor(
    public actual val config: PostgresConfig,
    internal val appDataSource: HikariDataSource,
    internal val readOnlyDataSource: HikariDataSource?,
    internal val secrets: List<String>,
) : AutoCloseable {
    public actual val hasReadOnlyPool: Boolean
        get() = readOnlyDataSource != null

    public actual val exposedDatabase: Database = Database.connect(
        datasource = appDataSource,
        databaseConfig = DatabaseConfig {
            defaultMaxAttempts = 1
            explicitDialect = PostgreSQLDialect()
        },
    )

    public actual fun <T> transaction(block: JdbcTransaction.() -> T): T {
        return try {
            inTopLevelTransaction(db = exposedDatabase) {
                block()
            }
        } catch (error: PostgresFailure) {
            throw error
        } catch (error: SQLException) {
            throw mapPostgresException(error, secrets)
        } catch (error: Throwable) {
            if (findSqlException(error) != null || hasConnectionCause(error)) {
                throw mapPostgresException(error, secrets)
            }
            throw error
        }
    }

    public actual override fun close() {
        var firstFailure: Throwable? = null
        runCatching { TransactionManager.closeAndUnregister(exposedDatabase) }.onFailure {
            firstFailure = it
        }
        readOnlyDataSource?.let { ro ->
            runCatching { ro.close() }.onFailure {
                if (firstFailure == null) firstFailure = it else firstFailure.addSuppressed(it)
            }
        }
        runCatching { appDataSource.close() }.onFailure {
            if (firstFailure == null) firstFailure = it else firstFailure.addSuppressed(it)
        }
        firstFailure?.let { throw it }
    }

    public actual companion object {
        public actual fun open(
            config: PostgresConfig,
            appCredentials: PostgresCredentials,
            readOnlyCredentials: PostgresCredentials?,
        ): PostgresDatabase {
            val secrets = listOfNotNull(
                appCredentials.password.takeIf(String::isNotEmpty),
                readOnlyCredentials?.password?.takeIf(String::isNotEmpty),
            )
            val appDs = createDataSource(
                config = config,
                credentials = appCredentials,
                poolConfig = config.appPool,
                readOnly = false,
                secrets = secrets,
            )
            val roDs = if (readOnlyCredentials != null) {
                try {
                    createDataSource(
                        config = config,
                        credentials = readOnlyCredentials,
                        poolConfig = config.readOnlyPool,
                        readOnly = true,
                        secrets = secrets,
                    )
                } catch (failure: Throwable) {
                    runCatching { appDs.close() }
                    throw failure
                }
            } else {
                null
            }
            return PostgresDatabase(
                config = config,
                appDataSource = appDs,
                readOnlyDataSource = roDs,
                secrets = secrets,
            )
        }
    }
}

private fun createDataSource(
    config: PostgresConfig,
    credentials: PostgresCredentials,
    poolConfig: PostgresPoolConfig,
    readOnly: Boolean,
    secrets: List<String>,
): HikariDataSource {
    val hikari = HikariConfig().apply {
        jdbcUrl = "jdbc:postgresql://${config.host}:${config.port}/${config.database}"
        username = credentials.username
        password = credentials.password
        poolName = poolConfig.poolName
        maximumPoolSize = poolConfig.maximumPoolSize
        minimumIdle = poolConfig.minimumIdle
        connectionTimeout = poolConfig.connectionTimeoutMillis
        idleTimeout = poolConfig.idleTimeoutMillis
        maxLifetime = poolConfig.maxLifetimeMillis
        leakDetectionThreshold = poolConfig.leakDetectionThresholdMillis
        isReadOnly = readOnly
        isAutoCommit = !readOnly
        addDataSourceProperty("sslmode", config.sslMode.wireValue)
        if (config.sslRootCert != null) {
            addDataSourceProperty("sslrootcert", config.sslRootCert)
        } else if (config.sslMode == PostgresSslMode.VerifyCa || config.sslMode == PostgresSslMode.VerifyFull) {
            addDataSourceProperty("sslrootcert", "system")
        }
        addDataSourceProperty("channelBinding", config.channelBinding.wireValue)
        addDataSourceProperty("ApplicationName", config.applicationName)
        addDataSourceProperty("connectTimeout", config.connectTimeoutSeconds.toString())
        addDataSourceProperty("socketTimeout", config.socketTimeoutSeconds.toString())
        addDataSourceProperty("currentSchema", config.schema)
        if (readOnly) {
            addDataSourceProperty("preferQueryMode", "extended")
        }
    }
    return try {
        HikariDataSource(hikari)
    } catch (error: Throwable) {
        throw mapPostgresException(error, secrets)
    }
}
