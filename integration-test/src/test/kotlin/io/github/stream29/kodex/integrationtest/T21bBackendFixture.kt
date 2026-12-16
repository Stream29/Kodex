package io.github.stream29.kodex.integrationtest

import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.backend.http.businessProtocolVersion
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.absolute
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal data class T21bCliResult(val exitCode: Int, val stdout: String, val stderr: String) {
    fun ok(): String {
        assertEquals(0, exitCode, "$stdout\n$stderr")
        return stdout
    }
}

/** A real server with UUID-owned Docker resources, with no access to caller credentials. */
internal class T21bBackendFixture : AutoCloseable {
    private val root = generateSequence(Path.of("").absolute()) { it.parent }
        .first { it.resolve("settings.gradle.kts").exists() }
    val protocolVersion = businessProtocolVersion(root.resolve("version.txt").readText().trim())
    private val jar = artifact("KODEX_T21B_BACKEND_JAR", "app/cloud-backend/build/libs", "-dev.jar")
    val cliBin = artifact("KODEX_T21B_CLI", "app/cli/build/bin/macosArm64/releaseExecutable", ".kexe")
    private val id = "kodex-t21b-${UUID.randomUUID()}"
    val pgContainer = "$id-pg"
    val redisContainer = "$id-redis"
    val turnKeyPrefix = "kodex:v7:turn"
    private val adminPassword = UUID.randomUUID().toString()
    private val ownerPassword = UUID.randomUUID().toString()
    private val readerPassword = UUID.randomUUID().toString()
    private val redisPassword = UUID.randomUUID().toString()
    private val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
    private val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    val baseUrl = "http://127.0.0.1:$port"
    val scratch: Path = Files.createTempDirectory("kodex-t21b-")
    private val log = scratch.resolve("supervisor.log")
    private val backendLog = scratch.resolve("backend.log")
    val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2)).version(HttpClient.Version.HTTP_1_1).build()
    private val backendEnv = mapOf(
        "HOME" to scratch.toString(),
        "KODEX_PG_PASSWORD" to ownerPassword,
        "KODEX_PG_RO_PASSWORD" to readerPassword,
        "KODEX_REDIS_PASSWORD" to redisPassword,
    )
    private val supervisor = try {
        ProcessBuilder(listOf("bash", "-c", T21bSupervisor, "t21b-supervisor") + backendCommand(
            "serve", "--host", "127.0.0.1", "--insecure-http",
            "--public-base-url", baseUrl,
            "--redis-uri", "redis://127.0.0.1:56822/0", "--turn-key-prefix", turnKeyPrefix,
            "--turn-lease-ttl-ms", "12000",
            "--command-admission-namespace", id,
        )).directory(scratch.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).apply {
            environment().putAll(backendEnv + mapOf(
                "T21B_PG" to pgContainer, "T21B_REDIS" to redisContainer, "T21B_ADMIN_PASSWORD" to adminPassword,
                "T21B_PORT" to port.toString(),
            ))
        }.start()
    } catch (failure: Throwable) {
        scratch.toFile().deleteRecursively()
        client.close()
        throw failure
    }
    val deviceToken: String

    init {
        try {
            await("PG 17 and Redis 7") { scratch.resolve("services-ready").exists() }
            assertEquals(17, sqlResult("SHOW server_version_num", "fixture_admin").ok().toInt() / 10000)
            assertTrue(redis("INFO", "server").lineSequence().any { it.startsWith("redis_version:7.") })
            sqlResult(
                """
                CREATE ROLE kodex_app LOGIN PASSWORD '$ownerPassword';
                CREATE ROLE kodex_sql_ro LOGIN PASSWORD '$readerPassword';
                ALTER ROLE kodex_sql_ro SET default_transaction_read_only = on;
                CREATE SCHEMA kodex AUTHORIZATION kodex_app;
                """.trimIndent(), "fixture_admin",
            ).ok()
            signal("start")
            ready()
            assertEquals("11", sql("SELECT version FROM kodex.schema_version"))
            deviceToken = issueToken("frontend")
        } catch (failure: Throwable) {
            runCatching { close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    fun issueToken(role: String, environment: String? = null): String {
        val args = listOf("token", "create", "--role", role, "--label", "T21b fixture") +
            if (environment == null) emptyList() else listOf("--environment-id", environment)
        val output = command(backendCommand(*args.toTypedArray()), env = backendEnv).ok()
        val json = requireNotNull(Regex("(?ms)^\\{.*?^\\}").find(output)) { "No token receipt" }.value
        return Json.parseToJsonElement(json).jsonObject.getValue("token").jsonPrimitive.content
    }

    fun initAdmin(password: String) {
        command(backendCommand("user", "init", "--username", "admin", "--password-stdin"), "$password\n", backendEnv).ok()
    }

    fun requestBuilder(
        path: String,
        token: String? = deviceToken,
        cookie: String? = null,
        version: String? = protocolVersion,
    ): HttpRequest.Builder {
        require(path.startsWith("/") && !path.startsWith("//"))
        return HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(150))
            .apply {
                if (version != null) header(BusinessProtocolHeader, version)
                if (token != null) header("Authorization", "Bearer $token")
                if (cookie != null) header("Cookie", cookie)
            }
    }

    fun request(
        method: String,
        path: String,
        body: String? = null,
        token: String? = deviceToken,
        cookie: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse<String> = client.send(requestBuilder(path, token, cookie).apply {
        for ((name, value) in headers) header(name, value)
        method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else {
            header("Content-Type", "application/json")
            HttpRequest.BodyPublishers.ofString(body)
        })
    }.build(), HttpResponse.BodyHandlers.ofString())

    fun cliRequest(vararg args: String): HttpRequest.Builder =
        requestBuilder("/api/cli").header("Content-Type", "application/json").POST(
            HttpRequest.BodyPublishers.ofByteArray(CliWireProtocol.encodeRequest(CliInvocation.Command(args.toList(), tty = false))),
        )

    fun restart() {
        stopBackend()
        startBackend()
    }

    fun stopBackend() {
        Files.deleteIfExists(scratch.resolve("backend-stopped"))
        signal("kill")
        await("backend SIGKILL and reap") { scratch.resolve("backend-stopped").exists() }
    }

    fun startBackend() {
        signal("start")
        ready()
    }

    /** A separate JVM sharing this fixture's database, Redis and admission namespace. */
    fun startReplica(): String {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        signal("replica:$port")
        return "http://127.0.0.1:$port".also { ready(it) }
    }

    fun stopReplica(force: Boolean) {
        Files.deleteIfExists(scratch.resolve("replica-stopped"))
        signal(if (force) "kill-replica" else "drain-replica")
        await("replica shutdown and reap") { scratch.resolve("replica-stopped").exists() }
    }

    /** Feed psql only via this fixture's UUID-owned container, never a configured host. */
    fun sql(statement: String): String = sqlResult(statement).ok()

    fun sqlResult(statement: String, role: String = "kodex_app"): T21bCliResult {
        val password = when (role) {
            "kodex_app" -> ownerPassword
            "kodex_sql_ro" -> readerPassword
            "fixture_admin" -> adminPassword
            else -> error("Not a fixture database role: $role")
        }
        return command(psql(role, password), "SET search_path TO kodex, pg_temp;\n$statement\n")
    }

    private fun psql(role: String, password: String) = listOf(
            "docker", "exec", "-i", "-e", "PGPASSWORD=$password", pgContainer, "psql", "-XqAt",
            "-h", "127.0.0.1", "-U", role, "-d", "t21b", "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose",
    )

    /**
     * Hold a transaction only while the test owns it. The readiness marker is printed
     * after the lock is acquired; EOF rolls the transaction back, including on failure.
     */
    fun <T> withPgLock(lock: String, block: () -> T): T {
        val transcript = Files.createTempFile(scratch, "pg-lock-", ".log")
        try {
            val holder = ProcessBuilder(psql("kodex_app", ownerPassword)).redirectErrorStream(true)
                .redirectOutput(transcript.toFile()).start()
            try {
                holder.outputStream.write("SET search_path TO kodex, pg_temp;\nBEGIN;\n$lock;\nSELECT 'lock-held';\n".toByteArray())
                holder.outputStream.flush()
                await("fixture PG lock") {
                    check(holder.isAlive) { transcript.readText() }
                    transcript.readText().lineSequence().any { it == "lock-held" }
                }
                return block()
            } finally {
                holder.outputStream.close()
                if (!holder.waitFor(5, TimeUnit.SECONDS)) {
                    holder.destroyForcibly()
                    check(holder.waitFor(5, TimeUnit.SECONDS)) { "Could not reap fixture psql" }
                }
            }
        } finally {
            Files.deleteIfExists(transcript)
        }
    }

    fun redis(vararg args: String): String = command(listOf(
        "docker", "exec", "-e", "REDISCLI_AUTH=$redisPassword", redisContainer, "redis-cli", "-e", "--raw", *args,
    )).ok()

    fun cli(
        vararg args: String,
        stdin: String? = null,
        token: String = deviceToken,
        env: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 150,
    ): T21bCliResult = command(listOf(cliBin.toString(), *args), stdin, mapOf(
        "HOME" to scratch.toString(),
        "KODEX_HOME" to scratch.toString(),
        "PATH" to "${cliBin.parent}:/usr/bin:/bin",
        "KODEX_BACKEND_URL" to baseUrl, "KODEX_BACKEND_TOKEN" to token,
        "KODEX_ALLOW_INSECURE_LOOPBACK" to "1",
    ) + env, timeoutSeconds)

    fun startCli(vararg args: String, token: String = deviceToken, pathPrefix: Path? = null): Process {
        val output = Files.createTempFile(scratch, "cli-service-", ".log")
        return ProcessBuilder(cliBin.toString(), *args).directory(scratch.toFile())
            .redirectErrorStream(true).redirectOutput(output.toFile()).apply {
                environment().clear()
                environment().putAll(mapOf(
                    "HOME" to scratch.toString(),
                    "KODEX_HOME" to scratch.toString(),
                    "PATH" to (pathPrefix?.let { "$it:" } ?: "") + "${cliBin.parent}:/usr/bin:/bin",
                    "KODEX_BACKEND_URL" to baseUrl,
                    "KODEX_ALLOW_INSECURE_LOOPBACK" to "1",
                    "KODEX_BACKEND_TOKEN" to token,
                ))
            }.start().also { it.outputStream.close() }
    }

    private fun backendCommand(vararg args: String) = listOf(
        java, "-Xmx384m", "-XX:ActiveProcessorCount=4", "-jar", jar.toString(), *args,
        "--pg-host", "127.0.0.1", "--pg-port", "55822", "--pg-database", "t21b", "--pg-schema", "kodex",
        "--pg-user", "kodex_app", "--pg-ro-user", "kodex_sql_ro",
    )

    private fun ready(url: String = baseUrl) = await("$url/readyz") {
        try {
            client.send(requestBuilder("/readyz", null).uri(URI.create("$url/readyz")).timeout(Duration.ofSeconds(2)).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode() == 200
        } catch (_: IOException) {
            false
        }
    }

    private fun await(stage: String, probe: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35)
        do {
            check(supervisor.isAlive) { "Supervisor exited waiting for $stage\n${diagnostics()}" }
            if (probe()) return
            Thread.sleep(100)
        } while (System.nanoTime() < deadline)
        error("Timed out waiting for $stage\n${diagnostics()}")
    }

    private fun signal(action: String) {
        supervisor.outputStream.write("$action\n".toByteArray())
        supervisor.outputStream.flush()
    }

    private fun diagnostics() = listOf(log, backendLog, scratch.resolve("replica.log")).filter { it.exists() }
        .joinToString("\n") { "${it.fileName}:\n${it.readText().takeLast(10000)}" }

    override fun close() {
        try {
            supervisor.outputStream.close()
            if (!supervisor.waitFor(45, TimeUnit.SECONDS)) {
                supervisor.destroy()
                check(supervisor.waitFor(45, TimeUnit.SECONDS)) { "EXIT cleanup timed out for $id" }
            }
            assertEquals(0, supervisor.exitValue(), diagnostics())
            assertTrue(log.readText().contains("cleanup complete"), diagnostics())
            println("T21b cleanup: $pgContainer and $redisContainer removed; backend reaped")
        } finally {
            client.shutdownNow()
            scratch.toFile().deleteRecursively()
        }
    }

    private fun command(
        args: List<String>, input: String? = null, env: Map<String, String>? = null, timeoutSeconds: Long = 35,
    ): T21bCliResult {
        val stdout = Files.createTempFile(scratch, "command-", ".out")
        val stderr = Files.createTempFile(scratch, "command-", ".err")
        try {
            val process = ProcessBuilder(args).directory(scratch.toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).apply {
                    if (env != null) {
                        environment().clear()
                        environment().putAll(env)
                    }
                }.start()
            try {
                process.outputStream.bufferedWriter().use { if (input != null) it.write(input) }
                check(process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    "${Path.of(args.first()).fileName} timed out\n${stdout.readText()}\n${stderr.readText()}\n${diagnostics()}"
                }
                return T21bCliResult(process.exitValue(), stdout.readText().trimEnd(), stderr.readText().trimEnd())
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                    check(process.waitFor(5, TimeUnit.SECONDS)) { "Fixture command could not be reaped" }
                }
            }
        } finally {
            Files.deleteIfExists(stdout)
            Files.deleteIfExists(stderr)
        }
    }

    private fun artifact(variable: String, relativeDir: String, suffix: String): Path {
        val configured = System.getenv(variable)?.let { Path.of(it).absolute() }
        if (configured != null) return configured.also { require(Files.isRegularFile(it)) { "$variable: $it" } }
        val dir = root.resolve(relativeDir)
        val found = if (!dir.exists()) emptyList() else Files.list(dir).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(suffix) }.toList()
        }
        require(found.size == 1) { "Build the artifact or set $variable; candidates in $dir: $found" }
        return found.single()
    }
}

private val T21bSupervisor = """
    set -euo pipefail
    backend=
    replica=
    stop() {
        local pid=${'$'}2
        if [ -n "${'$'}pid" ]; then
            kill "-${'$'}1" "${'$'}pid" 2>/dev/null || true
            for attempt in {1..60}; do
                kill -0 "${'$'}pid" 2>/dev/null || break
                sleep 0.25
            done
            kill -KILL "${'$'}pid" 2>/dev/null || true
            wait "${'$'}pid" || true
        fi
    }
    cleanup() {
        status=${'$'}?
        trap - EXIT
        trap '' HUP INT TERM
        stop TERM "${'$'}replica"
        stop TERM "${'$'}backend"
        for container in "${'$'}T21B_REDIS" "${'$'}T21B_PG"; do
            if docker container inspect "${'$'}container" >/dev/null 2>&1; then
                docker rm -fv "${'$'}container" || status=1
            fi
        done
        remaining=${'$'}(docker ps -a --format '{{.Names}}') || status=1
        if printf '%s\n' "${'$'}remaining" | grep -Fx -e "${'$'}T21B_REDIS" -e "${'$'}T21B_PG"; then status=1; fi
        if [ "${'$'}status" -eq 0 ]; then echo 'cleanup complete'; fi
        exit "${'$'}status"
    }
    trap cleanup EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM
    docker run -d --pull=never --name "${'$'}T21B_PG" -p 127.0.0.1:55822:5432 \
        -e POSTGRES_DB=t21b -e POSTGRES_USER=fixture_admin -e POSTGRES_PASSWORD="${'$'}T21B_ADMIN_PASSWORD" postgres:17-alpine
    docker run -d --pull=never --name "${'$'}T21B_REDIS" -p 127.0.0.1:56822:6379 redis:7-alpine \
        redis-server --appendonly yes --maxmemory-policy noeviction --requirepass "${'$'}KODEX_REDIS_PASSWORD"
    for attempt in {1..80}; do
        if docker exec -e PGPASSWORD="${'$'}T21B_ADMIN_PASSWORD" "${'$'}T21B_PG" \
               psql -XqAt -h 127.0.0.1 -U fixture_admin -d t21b -c 'SELECT 1' >/dev/null 2>&1 &&
           docker exec -e REDISCLI_AUTH="${'$'}KODEX_REDIS_PASSWORD" "${'$'}T21B_REDIS" \
               redis-cli -e PING >/dev/null 2>&1; then
            touch services-ready
            break
        fi
        sleep 0.25
    done
    test -f services-ready
    while read -r action; do
        case "${'$'}action" in
            start|replica:*)
                if [ "${'$'}action" = start ]; then
                    test -z "${'$'}backend"
                    port=${'$'}T21B_PORT
                    log=backend.log
                else
                    test -z "${'$'}replica"
                    port=${'$'}{action#replica:}
                    log=replica.log
                fi
                env -i HOME="${'$'}PWD" KODEX_PG_PASSWORD="${'$'}KODEX_PG_PASSWORD" \
                    KODEX_PG_RO_PASSWORD="${'$'}KODEX_PG_RO_PASSWORD" KODEX_REDIS_PASSWORD="${'$'}KODEX_REDIS_PASSWORD" \
                    "${'$'}@" --port "${'$'}port" </dev/null >>"${'$'}log" 2>&1 &
                if [ "${'$'}action" = start ]; then backend=${'$'}!; else replica=${'$'}!; fi
                ;;
            kill) stop KILL "${'$'}backend"; backend=; touch backend-stopped ;;
            kill-replica|drain-replica)
                test -n "${'$'}replica"
                if [ "${'$'}action" = kill-replica ]; then sig=KILL; else sig=TERM; fi
                stop "${'$'}sig" "${'$'}replica"
                replica=
                touch replica-stopped
                ;;
            *) exit 2 ;;
        esac
    done
""".trimIndent()
