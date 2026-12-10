package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import java.nio.file.Files
import java.nio.file.Path

private val PgEndpoint = listOf("KODEX_TEST_CLOUD_PG_HOST", "KODEX_TEST_PG_HOST")
private val RedisEndpoint = listOf("KODEX_TEST_CLOUD_REDIS_URI", "KODEX_TEST_REDIS_URI")
private val CliExecutable = listOf("KODEX_TEST_CLOUD_CLI")

private fun configured(names: List<String>): String? =
    names.firstNotNullOfOrNull { System.getenv(it)?.takeIf(String::isNotBlank) }

private fun preflight(vararg requirements: List<String>): List<String> {
    val values = requirements.map(::configured)
    val missing = requirements.zip(values).filter { (_, value) -> value == null }.map { (names, _) ->
        names.joinToString(" or ")
    }
    check(missing.isEmpty()) {
        "Missing cloud storage integration test environment: ${missing.joinToString("; ")}. " +
            "Configure isolated services (and the native CLI for cases that launch it)."
    }
    return values.filterNotNull()
}

internal data class CloudTestPostgres(
    val host: String,
    val port: Int,
    val db: String,
    val user: String,
    val password: String,
    val roUser: String,
    val roPassword: String,
) {
    val config get() = PostgresConfig(host, port, db, sslMode = PostgresSslMode.Disable)
    val credentials get() = PostgresCredentials(user, password)
    val readOnlyCredentials get() = PostgresCredentials(roUser, roPassword)
}

private fun cloudTestPostgres(host: String): CloudTestPostgres {
    val generic = "KODEX_TEST_PG"
    val cloud = "KODEX_TEST_CLOUD_PG"
    val prefix = if (configured(listOf(PgEndpoint.first())) != null) cloud else generic
    fun setting(key: String, default: String) = configured(listOf("${prefix}_$key")) ?: default
    val port = setting("PORT", "5432").toIntOrNull()
    check(port != null && port in 1..65535) { "${prefix}_PORT must be a valid port." }
    return CloudTestPostgres(
        host, port, setting("DB", "kodex_test"),
        setting("USER", if (prefix == generic) "kodex_app" else "postgres"),
        setting("PASSWORD", if (prefix == generic) "kodex_app_secret_pw" else "postgres"),
        setting("RO_USER", "kodex_sql_ro"),
        setting("RO_PASSWORD", if (prefix == generic) "kodex_ro_secret_pw" else "kodex_ro_pass"),
    )
}

internal fun requireCloudTestPostgres(): CloudTestPostgres = cloudTestPostgres(preflight(PgEndpoint).single())

internal fun requireCloudTestRedis(): String = preflight(RedisEndpoint).single()

internal fun requireCloudTestCli(): String {
    val path = Path.of(preflight(CliExecutable).single()).toAbsolutePath()
    check(Files.isRegularFile(path) && Files.isExecutable(path)) { "KODEX_TEST_CLOUD_CLI must name an executable file: $path" }
    return path.toString()
}

internal class CloudTestServices private constructor(val postgres: CloudTestPostgres, val redisUri: String) {
    val pgHost get() = postgres.host
    val pgPort get() = postgres.port
    val pgDb get() = postgres.db
    val pgUser get() = postgres.user
    val pgPassword get() = postgres.password
    val pgRoUser get() = postgres.roUser
    val pgRoPassword get() = postgres.roPassword

    companion object {
        fun fromEnvironment(): CloudTestServices {
            val (host, redis) = preflight(PgEndpoint, RedisEndpoint)
            return CloudTestServices(cloudTestPostgres(host), redis)
        }
    }
}
