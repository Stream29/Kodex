@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant

internal class JdbcPostgresSqlSession(
    private val connection: Connection,
    private val secrets: List<String>,
) : PostgresSqlSession {
    override fun query(sql: String, parameters: List<Any?>): List<List<Any?>> {
        return try {
            connection.prepareStatement(sql).use { statement ->
                bindParameters(statement, parameters)
                statement.executeQuery().use { rs ->
                    val columnCount = rs.metaData.columnCount
                    val meta = rs.metaData
                    val rows = ArrayList<List<Any?>>()
                    while (rs.next()) {
                        val row = ArrayList<Any?>(columnCount)
                        for (col in 1..columnCount) {
                            row.add(decodeCell(rs, col, meta.getColumnType(col), meta.getColumnTypeName(col)))
                        }
                        rows.add(row)
                    }
                    rows
                }
            }
        } catch (error: SQLException) {
            throw mapPostgresException(error, secrets)
        }
    }

    override fun execute(sql: String, parameters: List<Any?>): Int {
        return try {
            connection.prepareStatement(sql).use { statement ->
                bindParameters(statement, parameters)
                statement.executeUpdate()
            }
        } catch (error: SQLException) {
            throw mapPostgresException(error, secrets)
        }
    }
}

private fun bindParameters(statement: PreparedStatement, parameters: List<Any?>) {
    for (i in parameters.indices) {
        val index = i + 1
        when (val value = parameters[i]) {
            null -> statement.setNull(index, Types.OTHER)
            is Int -> statement.setInt(index, value)
            is Long -> statement.setLong(index, value)
            is Double -> statement.setDouble(index, value)
            is Boolean -> statement.setBoolean(index, value)
            is String -> statement.setString(index, value)
            is ByteArray -> statement.setBytes(index, value)
            is Instant -> {
                val javaInstant = java.time.Instant.ofEpochSecond(value.epochSeconds, value.nanosecondsOfSecond.toLong())
                statement.setObject(index, OffsetDateTime.ofInstant(javaInstant, ZoneOffset.UTC))
            }
            else -> throw IllegalArgumentException("Unsupported PostgreSQL parameter type: ${value::class.qualifiedName}")
        }
    }
}

private fun decodeCell(rs: ResultSet, col: Int, jdbcType: Int, typeName: String): Any? {
    val normalized = typeName.lowercase()
    if (jdbcType == Types.TIMESTAMP_WITH_TIMEZONE || normalized == "timestamptz") {
        val odt = rs.getObject(col, OffsetDateTime::class.java) ?: return null
        val ji = odt.toInstant()
        return Instant.fromEpochSeconds(ji.epochSecond, ji.nano)
    }
    val raw = rs.getObject(col) ?: return null
    return when (raw) {
        is Short -> raw.toInt()
        is Int -> raw
        is Long -> raw
        is Boolean -> raw
        is String -> raw
        is ByteArray -> raw
        is Number -> raw.toDouble()
        is OffsetDateTime -> {
            val ji = raw.toInstant()
            Instant.fromEpochSeconds(ji.epochSecond, ji.nano)
        }
        else -> raw.toString()
    }
}

public actual class PostgresDatabase internal constructor(
    public actual val config: PostgresConfig,
    internal val appDataSource: HikariDataSource,
    internal val readOnlyDataSource: HikariDataSource?,
    internal val secrets: List<String>,
) : AutoCloseable {
    public actual val hasReadOnlyPool: Boolean
        get() = readOnlyDataSource != null

    public actual fun <T> withConnection(block: (PostgresSqlSession) -> T): T {
        val conn = try {
            appDataSource.connection
        } catch (error: Throwable) {
            throw mapPostgresException(error, secrets)
        }
        try {
            if (!conn.autoCommit) conn.autoCommit = true
            return block(JdbcPostgresSqlSession(conn, secrets))
        } catch (error: SQLException) {
            throw mapPostgresException(error, secrets)
        } finally {
            runCatching { conn.close() }
        }
    }

    public actual fun <T> transaction(block: (PostgresSqlSession) -> T): T {
        val conn = try {
            appDataSource.connection
        } catch (error: Throwable) {
            throw mapPostgresException(error, secrets)
        }
        var committed = false
        try {
            conn.autoCommit = false
            val result = block(JdbcPostgresSqlSession(conn, secrets))
            conn.commit()
            committed = true
            return result
        } catch (error: Throwable) {
            if (!committed) {
                runCatching { conn.rollback() }
            }
            if (error is SQLException) {
                throw mapPostgresException(error, secrets)
            }
            throw error
        } finally {
            runCatching {
                if (!conn.isClosed) conn.autoCommit = true
            }
            runCatching { conn.close() }
        }
    }

    public actual override fun close() {
        var firstFailure: Throwable? = null
        readOnlyDataSource?.let { ro ->
            runCatching { ro.close() }.onFailure { firstFailure = it }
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
