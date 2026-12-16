@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.launcher

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentCliCore
import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliLauncher
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.launcher.testinterop.kodex_test_spawn
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.cinterop.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.io.writeString
import kotlinx.serialization.json.Json
import platform.posix.*
import kotlin.io.encoding.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

val launcherAcceptanceTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("backend URL precedence and read-only top-level auth.yml parsing") {
        withSandbox { sandbox ->
            val auth = Path(sandbox.home, ".kodex", "auth.yml")
            val alternate = Path(sandbox.home, "auth-alternate.yml")
            val explicit = Path(sandbox.home, "custom profile.yml")
            val text = "daemon:\n  backend_url: https://not-top-level.invalid\n" +
                "backend_url: \"https://DEFAULT.example:443/sub/\" # comment\nclient_token: ignored\n"
            write(auth, text)
            write(alternate, "backend_url: 'https://env-config.example/'\n")
            write(explicit, "backend_url: https://explicit-config.example\n")
            val env = mutableMapOf<String, String>()
            fun resolve(vararg args: String) = LauncherOptions(args.toList(), env::get) { sandbox.home }.backendUrl()
            assertEquals("https://default.example/sub", resolve())
            env["KODEX_AUTH_CONFIG"] = alternate.toString()
            assertEquals("https://env-config.example", resolve())
            assertEquals("https://explicit-config.example", resolve("daemon", "run", "--config=$explicit"))
            env["KODEX_BACKEND_URL"] = " https://ENV.example/ "
            assertEquals("https://env.example", resolve("--config", explicit.toString()))
            assertEquals("https://flag.example", resolve("tui", "--backend-url", "https://FLAG.example"))
            assertEquals("https://env.example", resolve("tool", "--", "--backend-url", "https://ignored.example"))
            assertEquals(text, launcherReadText(auth))
            assertNull(decodeBackendUrl("daemon:\n  backend_url: https://not-top-level.invalid\n"))
            env["LOCALAPPDATA"] = "local"
            assertEquals(Path("local", "kodex", "cache"), LauncherOptions(emptyList(), env::get) { sandbox.home }.cacheRoot(true))
        }
    }

    test("cold start guides without a URL and verified gzip can bootstrap with --backend-url") {
        withSandbox { sandbox ->
            val help = sandbox.launch("--help")
            assertEquals(0, help.status)
            assertTrue(help.stdout.contains("KODEX_BACKEND_URL"))
            val empty = sandbox.launch()
            assertNotEquals(0, empty.status)
            assertTrue(empty.stderr.contains("connect script"))
            assertFalse(Fs.exists(sandbox.cache.root))
            val cold = Release(
                "1.0.0", "cold", bytes = "#!/bin/sh\nprintf \"cold\\n\"\n".encodeToByteArray(),
                wire = Base64.decode("H4sIAAAAAAAAA1NW1E/KzNMvzuAqKMrMK0lTUErOz0mJyVPiAgDmah58GgAAAA=="),
            )
            // A proxy can strip Content-Encoding; the installed bytes still must be the raw core.
            withBackend(cold) { backend ->
                val coldStart = sandbox.launch("tui", "--backend-url", backend.url())
                assertEquals(0, coldStart.status, coldStart.stderr)
                assertEquals("cold", coldStart.stdout.trim())
                assertTrue(coldStart.stderr.contains("Downloading Kodex core 1.0.0"))
                assertEquals(listOf(EnvironmentCliManifestPath, cold.path), backend.paths())
                assertTrue(backend.requests.value.last().acceptEncoding.orEmpty().contains("gzip"))
                val path = sandbox.cache.binary(cold.sha)
                assertContentEquals(cold.bytes, Fs.source(path).buffered().use { it.readByteArray() })
                assertEquals(0, access(path.toString(), X_OK))
            }
            val encoded = cold.copy(encoding = "gzip")
            withSandbox { alternate ->
                withBackend(encoded) { backend ->
                    val result = alternate.launch("tui", "--backend-url", backend.url())
                    assertEquals(0, result.status, result.stderr)
                    assertEquals("cold", result.stdout.trim())
                }
            }
        }
    }

    test("corrupt core, wrong size and 404 leave the working core and pointer unchanged") {
        withSandbox { sandbox ->
            withBackend(Release("1.0.0", "old")) { backend ->
                assertEquals("old", sandbox.launch("tool", "--backend-url", backend.url()).stdout.trim())
                val old = sandbox.cache.cached(backend.url())!!
                val next = Release("2.0.0", "new")
                val forced = listOf("launcher", "update", "--backend-url", backend.url()).toTypedArray()
                for ((release, diagnostic) in listOf(
                    next.copy(wire = next.bytes.copyOf().apply { this[lastIndex - 2] = 'x'.code.toByte() }) to "SHA-256",
                    next.copy(size = next.bytes.size.toLong() + 1) to "size",
                    next.copy(coreStatus = HttpStatusCode.NotFound) to "Core download failed (HTTP 404)",
                    next.copy(manifestStatus = HttpStatusCode.NotFound) to "does not serve a CLI manifest",
                )) {
                    backend.stage(release)
                    val result = sandbox.launch(*forced)
                    assertNotEquals(0, result.status)
                    assertTrue(result.stderr.contains(diagnostic), result.stderr)
                    assertEquals(old, sandbox.cache.cached(backend.url()))
                    assertFalse(Fs.exists(sandbox.cache.binary(next.sha)))
                    val staged = sandbox.cache.binary(next.sha).parent!!
                    assertTrue(!Fs.exists(staged) || Fs.list(staged).none { it.name.startsWith(".kodex-core.tmp.") })
                }
                val fallback = sandbox.launch("tui", "--backend-url", backend.url())
                assertEquals(0, fallback.status)
                assertEquals("old", fallback.stdout.trim())
                assertTrue(fallback.stderr.contains("HTTP 404"))
            }
        }
    }

    test("interactive entries revalidate with ETag, replace changed cores, and silently fall back offline or on timeout") {
        withSandbox { sandbox ->
            var url = ""
            withBackend(Release("1.0.0", "v1")) { backend ->
                url = backend.url()
                assertEquals("v1", sandbox.launch("tui", "--backend-url", url).stdout.trim())
                backend.requests.value = emptyList()
                val unchanged = sandbox.launch("tui", "--backend-url", url)
                assertEquals("v1", unchanged.stdout.trim())
                assertTrue(unchanged.stderr.isEmpty())
                assertEquals(listOf(EnvironmentCliManifestPath), backend.paths())
                assertEquals("\"1.0.0\"", backend.requests.value.single().tag)
                for (version in listOf("2.0.0", "3.0.0", "4.0.0")) {
                    val new = Release(version, version)
                    backend.stage(new)
                    backend.requests.value = emptyList()
                    val result = sandbox.launch("tui", "--backend-url", url)
                    assertEquals(0, result.status, result.stderr)
                    assertEquals(version, result.stdout.trim())
                    assertEquals(listOf(EnvironmentCliManifestPath, new.path), backend.paths())
                    assertEquals(1, result.stderr.lineSequence().count { it.contains("Downloading Kodex core") })
                }
                backend.stage(Release("5.0.0", "slow", manifestDelay = 3_000))
                val timeout = sandbox.launch("tui", "--backend-url", url)
                assertEquals("4.0.0", timeout.stdout.trim())
                assertTrue(timeout.stderr.isEmpty(), timeout.stderr)
            }
            val offline = sandbox.launch("tui", "--backend-url", url)
            assertEquals("4.0.0", offline.stdout.trim())
            assertTrue(offline.stderr.isEmpty(), offline.stderr)
        }
    }

    test("cached short commands, daemon run, and disabled auto-update send zero requests") {
        withSandbox { sandbox ->
            val first = Release("1.0.0", "first")
            withBackend(first) { backend ->
                val url = backend.url()
                assertEquals(0, sandbox.launch("launcher", "update", "--backend-url", url).status)
                backend.stage(Release("2.0.0", "second"))
                backend.requests.value = emptyList()
                for (command in listOf(listOf("tool", "list"), listOf("agent", "status"), listOf("config", "status"), listOf("daemon", "run"))) {
                    assertEquals("first", sandbox.launch(*(command + listOf("--backend-url", url)).toTypedArray()).stdout.trim())
                }
                assertEquals("first", sandbox.launch("tui", "--backend-url", url, env = mapOf("KODEX_NO_AUTO_UPDATE" to "1")).stdout.trim())
                val status = sandbox.launch("launcher", "status", "--backend-url", url)
                assertTrue(status.stdout.contains("core_sha256: ${first.sha}"))
                assertTrue(backend.paths().isEmpty())
                val forced = sandbox.launch("tool", "--backend-url", url, env = mapOf("KODEX_LAUNCHER_FORCE_UPDATE" to "1"))
                assertEquals("second", forced.stdout.trim())
                assertEquals(2, backend.paths().size)
                assertNull(backend.requests.value.first().tag)
            }
        }
    }

    test("multiple backend bases stay independent and cleanup keeps every reference and the latest three historical hashes") {
        withSandbox { sandbox ->
            val first = Release("1.0.0", "stable-first")
            withBackend(first) { backend ->
                val a = backend.url("/a")
                val b = backend.url("/b")
                assertEquals(0, sandbox.launch("launcher", "update", "--backend-url", a).status)
                val history = (2..7).map { Release("$it.0.0", "b-$it") }
                for (release in history) {
                    backend.stage(release, "/b")
                    val result = sandbox.launch("launcher", "update", "--backend-url", b)
                    assertEquals(0, result.status, result.stderr)
                }
                assertEquals(0, sandbox.launch("launcher", "clean").status)
                assertEquals(first.sha, sandbox.cache.cached(a)?.sha256)
                assertEquals(history.last().sha, sandbox.cache.cached(b)?.sha256)
                assertNotEquals(originHash(a), originHash(b))
                assertEquals(history.takeLast(4).map { it.sha }.toSet() + first.sha, sandbox.cache.versions().toSet())
                backend.requests.value = emptyList()
                assertEquals("stable-first", sandbox.launch("tool", "--backend-url", a).stdout.trim())
                assertEquals("b-7", sandbox.launch("tool", "--backend-url", b).stdout.trim())
                assertTrue(backend.paths().isEmpty())
            }
        }
    }

    test("POSIX exec preserves PID, argv, the environment, and the core exit status") {
        withSandbox { sandbox ->
            val script = """
                #!/bin/sh
                printf 'pid=%s\nlauncher=%s\nsha=%s\norigin=%s\ninherited=%s\n' "${'$'}${'$'}" "${'$'}KODEX_LAUNCHER_BIN" "${'$'}KODEX_CORE_SHA256" "${'$'}KODEX_BACKEND_ORIGIN_HASH" "${'$'}PASS_THROUGH"
                printf '<%s>\n' "${'$'}@"
                exit 37
            """.trimIndent() + "\n"
            val release = Release("1.0.0", "pid", bytes = script.encodeToByteArray())
            withBackend(release) { backend ->
                val url = backend.url()
                val args = arrayOf("daemon", "run", "--backend-url", url, "--", "", "two words", "中文\"\\")
                val result = sandbox.launch(*args, env = mapOf("PASS_THROUGH" to "inherited value"))
                assertEquals(37, result.status, result.stderr)
                assertEquals(
                    listOf(
                        "pid=${result.pid}", "launcher=${Fs.resolve(LauncherExecutable)}", "sha=${release.sha}",
                        "origin=${originHash(url)}", "inherited=inherited value",
                    ) + args.map { "<$it>" },
                    result.stdout.trimEnd().lines(),
                )
            }
        }
    }

    test("a preflight upgrade bounce forces an unconditional refresh once and passes the retry guard") {
        withSandbox { sandbox ->
            val initial = """
                #!/bin/sh
                [ "${'$'}KODEX_LAUNCHER_RETRIED" != 1 ] || exit 98
                KODEX_LAUNCHER_RETRIED=1 KODEX_LAUNCHER_FORCE_UPDATE=1 exec "${'$'}KODEX_LAUNCHER_BIN" "${'$'}@"
            """.trimIndent() + "\n"
            val upgraded = """
                #!/bin/sh
                [ "${'$'}KODEX_LAUNCHER_RETRIED" = 1 ] && [ -z "${'$'}{KODEX_LAUNCHER_FORCE_UPDATE:-}" ] || exit 99
                printf 'retried:%s\n' "${'$'}1"
                exit 26
            """.trimIndent() + "\n"
            withBackend(Release("1.0.0", "initial", bytes = initial.encodeToByteArray())) { backend ->
                val url = backend.url()
                assertEquals(0, sandbox.launch("launcher", "update", "--backend-url", url).status)
                backend.requests.value = emptyList()
                val next = Release("2.0.0", "next", bytes = upgraded.encodeToByteArray())
                backend.stage(next)
                val result = sandbox.launch("tool", "--backend-url", url)
                assertEquals(26, result.status, result.stderr)
                assertEquals("retried:tool", result.stdout.trim())
                assertEquals(listOf(EnvironmentCliManifestPath, next.path), backend.paths())
                assertNull(backend.requests.value.first().tag)
            }
        }
    }
}

private val Fs = SystemFileSystem
private val LauncherExecutable get() = Path(checkNotNull(environmentVariable("KODEX_TEST_LAUNCHER")))

private data class Release(
    val version: String,
    val label: String,
    val bytes: ByteArray = "#!/bin/sh\nprintf '%s\\n' '$label'\n".encodeToByteArray(),
    val wire: ByteArray? = null,
    val encoding: String? = null,
    val size: Long = bytes.size.toLong(),
    val coreStatus: HttpStatusCode = HttpStatusCode.OK,
    val manifestStatus: HttpStatusCode = HttpStatusCode.OK,
    val manifestDelay: Long = 0,
) {
    val target get() = launcherPlatform().target
    val path get() = "$EnvironmentCliDownloadPrefix/kodex-core-$version-$target"
    val sha get() = launcherSha256(bytes)
    val etag get() = "\"$version\""
    val manifest get() = EnvironmentCliManifest(
        1, version, "0.10.2",
        mapOf(target to EnvironmentCliTarget(EnvironmentCliCore(path, sha, size, wire != null), EnvironmentCliLauncher("/irrelevant", sha))),
    )
}

private data class Requested(val path: String, val tag: String?, val acceptEncoding: String?)

private class Backend(private val initial: Release) {
    private val releases = MutableStateFlow(mapOf("" to initial))
    val requests = MutableStateFlow<List<Requested>>(emptyList())
    var port: Int = 0
    fun url(base: String = "") = "http://127.0.0.1:$port$base"
    fun paths() = requests.value.map { it.path }
    fun stage(release: Release, base: String = "") { releases.update { it + (base to release) } }
    fun release(base: String): Release = releases.value[base] ?: initial
}

private suspend fun withBackend(initial: Release, block: suspend (Backend) -> Unit) {
    val backend = Backend(initial)
    val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        routing {
            get("/{path...}") {
                val uri = call.request.path()
                val base = uri.substringBefore(EnvironmentCliDownloadPrefix)
                val path = uri.removePrefix(base)
                val tag = call.request.headers[HttpHeaders.IfNoneMatch]
                backend.requests.update { it + Requested(path, tag, call.request.headers[HttpHeaders.AcceptEncoding]) }
                val served = backend.release(base)
                when (path) {
                    EnvironmentCliManifestPath -> {
                        if (served.manifestDelay != 0L) delay(served.manifestDelay)
                        call.response.header(HttpHeaders.ETag, served.etag)
                        when {
                            served.manifestStatus != HttpStatusCode.OK -> call.respond(served.manifestStatus)
                            tag == served.etag -> call.respond(HttpStatusCode.NotModified)
                            else -> call.respondText(Json.encodeToString(served.manifest), ContentType.Application.Json)
                        }
                    }
                    served.path -> {
                        served.encoding?.let { call.response.header(HttpHeaders.ContentEncoding, it) }
                        call.respondBytes(served.wire ?: served.bytes, ContentType.Application.OctetStream, served.coreStatus)
                    }
                    else -> call.respond(HttpStatusCode.NotFound)
                }
            }
        }
    }
    server.startSuspend()
    try {
        backend.port = server.engine.resolvedConnectors().single().port
        block(backend)
    } finally {
        withContext(NonCancellable) { server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 500) }
    }
}

private data class LaunchOutput(val pid: Int, val status: Int, val stdout: String, val stderr: String)

private class Sandbox(val home: Path) {
    val cache = LauncherCache(Path(home, ".kodex", "cache"), "kodex-core")

    suspend fun launch(vararg args: String, env: Map<String, String> = emptyMap()): LaunchOutput = memScoped {
        val out = Path(home, "${Uuid.random()}.out")
        val err = Path(home, "${Uuid.random()}.err")
        val command = """out=${'$'}1; err=${'$'}2; shift 2; exec "${'$'}@" > "${'$'}out" 2> "${'$'}err""""
        val argv = listOf("/bin/sh", "-c", command, "launcher-test", out.toString(), err.toString(), LauncherExecutable.toString()) + args
        val environment = (mapOf(
            "HOME" to home.toString(), "PATH" to "/usr/bin:/bin", "TMPDIR" to home.toString(),
            "KODEX_ALLOW_INSECURE_LOOPBACK" to "1",
        ) + env)
            .map { (key, value) -> "$key=$value" }
        val pid = alloc<IntVar>()
        val status = alloc<IntVar>()
        val result = kodex_test_spawn(pid.ptr, terminatedStrings(argv), terminatedStrings(environment))
        check(result == 0) { "posix_spawn failed: $result" }
        var reaped = false
        try {
            withTimeout(10_000) {
                while (true) {
                    val waited = waitpid(pid.value, status.ptr, WNOHANG)
                    if (waited == pid.value) {
                        reaped = true
                        break
                    }
                    check(waited == 0 || errno == EINTR) { "waitpid failed: $errno" }
                    delay(10)
                }
            }
        } finally {
            if (!reaped) {
                kill(pid.value, SIGKILL)
                waitpid(pid.value, status.ptr, 0)
            }
        }
        val code = if (status.value and 127 == 0) (status.value shr 8) and 255 else 128 + (status.value and 127)
        LaunchOutput(pid.value, code, launcherReadText(out).orEmpty(), launcherReadText(err).orEmpty())
    }
}

private fun MemScope.terminatedStrings(strings: List<String>): CPointer<CPointerVar<ByteVar>> =
    allocArray<CPointerVar<ByteVar>>(strings.size + 1).also { pointers ->
        strings.forEachIndexed { index, value -> pointers[index] = value.cstr.getPointer(this) }
        pointers[strings.size] = null
    }

private suspend fun withSandbox(block: suspend (Sandbox) -> Unit) {
    val temp = Path(checkNotNull(environmentVariable("TMPDIR")), "kodex-launcher-${Uuid.random()}")
    Fs.createDirectories(temp, mustCreate = true)
    try {
        block(Sandbox(temp))
    } finally {
        deleteTree(temp)
    }
}

private fun write(path: Path, contents: String) {
    Fs.createDirectories(checkNotNull(path.parent))
    Fs.sink(path).buffered().use { it.writeString(contents) }
}

private fun deleteTree(path: Path) {
    if (Fs.metadataOrNull(path)?.isDirectory == true) Fs.list(path).forEach(::deleteTree)
    Fs.delete(path, mustExist = false)
}
