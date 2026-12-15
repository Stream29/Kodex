package io.github.stream29.kodex.scheduler.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobAdministration
import io.github.stream29.kodex.scheduler.contract.JobCodec
import io.github.stream29.kodex.scheduler.contract.JobDeadLetters
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobKey
import io.github.stream29.kodex.scheduler.contract.JobKind
import io.github.stream29.kodex.scheduler.contract.JobRef
import io.github.stream29.kodex.scheduler.contract.JobScheduler
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.RetryPolicy
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import io.github.stream29.kodex.scheduler.contract.Version
import io.github.stream29.kodex.scheduler.testing.SchedulerEngineFixture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.inTopLevelTransaction
import org.postgresql.ds.PGSimpleDataSource
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal val schedulerTestTimeout = 8.seconds
internal val schedulerTestNow = Instant.parse("2040-01-01T00:00:00Z")
internal val schedulerTestOptions = EngineOptions(
    capacity = 1,
    lease = 60.seconds,
    heartbeat = 30.seconds,
    rescan = 100.milliseconds,
)

internal suspend fun <T> withSchedulerTestDatabase(
    poolSize: Int = 5,
    clock: Instant? = null,
    block: suspend PostgresSchedulerTestDatabase.() -> T,
): T = withContext(Dispatchers.IO) {
    fun env(name: String, default: String) = System.getenv("KODEX_TEST_PG_$name")?.takeIf(String::isNotBlank) ?: default
    val host = env("HOST", "127.0.0.1")
    val port = env("PORT", "").toIntOrNull() ?: error("KODEX_TEST_PG_PORT must be set to run PostgreSQL integration tests.")
    val databaseName = env("DB", "kodex_test")
    val testUser = env("USER", "kodex_app")
    val secret = env("PASSWORD", "kodex_app_secret_pw")
    val url = "jdbc:postgresql://$host:$port/$databaseName"
    val schema = "test_scheduler_${UUID.randomUUID().toString().replace("-", "")}"
    val admin = PGSimpleDataSource().apply {
        setURL(url)
        user = testUser
        password = secret
        sslMode = "disable"
        channelBinding = "disable"
        connectTimeout = 5
        socketTimeout = 15
    }
    admin.connection.use { connection ->
        connection.createStatement().use { sql ->
            sql.executeQuery("SHOW server_version_num").use {
                check(it.next() && it.getInt(1) >= 170000) { "Scheduler integration tests require PostgreSQL 17 or newer." }
            }
            sql.execute("CREATE SCHEMA \"$schema\"")
        }
    }
    try {
        HikariDataSource(HikariConfig().apply {
            jdbcUrl = url
            username = testUser
            password = secret
            maximumPoolSize = poolSize
            minimumIdle = 0
            connectionTimeout = 3_000
            poolName = schema
            addDataSourceProperty("currentSchema", schema)
            addDataSourceProperty("ApplicationName", schema)
            addDataSourceProperty("sslmode", "disable")
            addDataSourceProperty("channelBinding", "disable")
            addDataSourceProperty("connectTimeout", "5")
            addDataSourceProperty("socketTimeout", "15")
        }).use { pool ->
            PostgresSchedulerTestDatabase(schema, pool).use { fixture ->
                fixture.write {
                    scheduledJobsDdl.forEach { exec(it) }
                    exec("CREATE TABLE scheduler_test_effects (marker text PRIMARY KEY)")
                    if (clock != null) {
                        exec("CREATE TABLE scheduler_test_clock (wall timestamptz NOT NULL)")
                        exec("INSERT INTO scheduler_test_clock VALUES (?::timestamptz)", args = listOf(TextColumnType() to clock.toString()))
                        // Only this schema shadows the server clock; the production runner and global clock are unchanged.
                        exec(
                            """
                            CREATE FUNCTION "$schema".clock_timestamp() RETURNS timestamptz
                            LANGUAGE sql VOLATILE AS 'SELECT wall FROM "$schema".scheduler_test_clock'
                            """.trimIndent(),
                        )
                    }
                }
                fixture.block()
            }
        }
    } finally {
        admin.connection.use { connection ->
            connection.createStatement().use { it.execute("DROP SCHEMA \"$schema\" CASCADE") }
        }
    }
}

internal class PostgresSchedulerTestDatabase(
    val schema: String,
    val pool: HikariDataSource,
) : PgTransactionRunner, SchedulerEngineFixture, AutoCloseable {
    private val database = Database.connect(
        datasource = pool,
        databaseConfig = DatabaseConfig {
            defaultMaxAttempts = 1
            explicitDialect = PostgreSQLDialect()
        },
    )

    override suspend fun <R> write(block: JdbcTransaction.() -> R): R = withContext(Dispatchers.IO) {
        inTopLevelTransaction(db = database) {
            // Explicit position of pg_catalog enables the test-only clock override, when installed.
            exec("""SET LOCAL search_path TO "$schema", pg_catalog""")
            exec("SET LOCAL statement_timeout = '6s'")
            block()
        }
    }

    override suspend fun <R> jobs(block: JobScheduler.() -> R): R = write { withJobs(block) }

    override suspend fun <R> admin(block: JobAdministration.() -> R): R = write { withJobAdministration(block) }

    override suspend fun <R> deadLetters(block: JobDeadLetters.() -> R): R = write { withJobDeadLetters(block) }

    override suspend fun elapse(duration: Duration) = delay(duration)

    suspend fun setClock(at: Instant) = write {
        exec("UPDATE scheduler_test_clock SET wall = ?::timestamptz", args = listOf(TextColumnType() to at.toString()))
    }

    suspend fun schedule(definition: JobDefinition<String>, key: String, at: Instant? = null): Version = jobs {
        assertIs<Mutation.Written>(upsert(definition, key, ScheduleSpec.OneShot(at ?: now), Guard.Missing)).version
    }

    suspend fun <T> runEngine(
        options: EngineOptions = schedulerTestOptions,
        connections: DataSource = pool,
        diagnostics: (SchedulerDiagnostic) -> Unit = {},
        externalWakeups: Flow<Unit>? = null,
        configure: PgHandlers.() -> Unit,
        block: suspend (SchedulerEngine) -> T,
    ): T = coroutineScope {
        val engine = postgresScheduler(
            transactions = this@PostgresSchedulerTestDatabase,
            connections = connections,
            schema = schema,
            options = options,
            diagnostics = diagnostics,
            externalWakeups = externalWakeups,
            configure = configure,
        )
        val running = launch { engine.run() }
        try {
            block(engine)
        } finally {
            withContext(NonCancellable) { withTimeout(schedulerTestTimeout) { running.cancelAndJoin() } }
        }
    }

    override fun close() = TransactionManager.closeAndUnregister(database)
}

internal class PgTestJob(attempts: Int = 4, backoff: Duration = 1.seconds) : JobDefinition<String> {
    override val kind = JobKind("test.pg.scheduler")
    override val retry = RetryPolicy(attempts, backoff, backoff)
    override val codec = object : JobCodec<String> {
        override fun encode(value: String): String = "\"$value\""
        override fun decode(encoded: String): String = encoded.removeSurrounding("\"")
    }
    override fun key(value: String): JobKey = JobKey(value)
    fun ref(key: String): JobRef<String> = JobRef(this, JobKey(key))
}

internal fun ResultSet.instant(column: Int): Instant = getObject(column, OffsetDateTime::class.java).toInstant().let {
    Instant.fromEpochSeconds(it.epochSecond, it.nano)
}

internal suspend fun <T : Any> eventually(probe: suspend () -> T?): T = withTimeout(schedulerTestTimeout) {
    var result = probe()
    while (result == null) {
        delay(20.milliseconds)
        result = probe()
    }
    result
}
