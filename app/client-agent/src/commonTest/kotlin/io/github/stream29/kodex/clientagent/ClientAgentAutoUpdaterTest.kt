package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentCliCore
import io.github.stream29.kodex.env.protocol.EnvironmentCliLauncher
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Headers
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientAgentAutoUpdaterTest {

    @Test
    fun distinguishesQuietManifestStatusesAndReportsSafeFailureDetails(): Unit = runBlocking {
        val cacheDir = createTempTestDirectory("daemon-update-diagnostics")
        val secret = "fixture-launcher-secret"
        val diagnostics = mutableListOf<String>()
        var responseIndex = 0
        try {
            HttpClient(MockEngine {
                when (++responseIndex) {
                    1 -> respond("", HttpStatusCode.NotModified)
                    2 -> respond("", HttpStatusCode.NotFound)
                    3 -> respond("proxy unavailable", HttpStatusCode.ServiceUnavailable)
                    4 -> respond("a".repeat(65_537))
                    5 -> respond("""{"schema_version":{}}""")
                    6 -> throw IllegalStateException("DNS lookup failed for example.test")
                    else -> respond(autoUpdateTestManifest(TestNextSha256))
                }
            }).use { http ->
                val updater = assertNotNull(ClientAgentAutoUpdater.create(
                    "https://example.test", http, autoUpdateTestEnv(cacheDir)::get,
                    runLauncher = { LauncherUpdateResult(2, "", "permission denied: /fixture/core\nAPI_KEY=$secret") },
                    reportFailure = { diagnostics += it },
                ))
                repeat(2) { assertFalse(updater.checkAndStageUpgrade()) }
                assertTrue(diagnostics.isEmpty())
                repeat(5) { assertFalse(updater.checkAndStageUpgrade()) }
            }
            assertEquals(5, diagnostics.size, diagnostics.toString())
            for ((index, expected) in listOf("503", "65536-byte", "offset", "DNS lookup failed", "permission denied").withIndex()) {
                assertTrue(expected in diagnostics[index], diagnostics[index])
            }
            assertTrue("exited 2" in diagnostics.last())
            assertTrue(diagnostics.none { secret in it })
        } finally {
            deleteRecursively(cacheDir)
        }
    }
    @Test
    fun requiresLauncherIdentityAndHonorsOptOut() {
        HttpClient(MockEngine { error("A disabled updater must not query the manifest") }).use { http ->
            val env = autoUpdateTestEnv(Path("."))
            fun create(values: Map<String, String>) = ClientAgentAutoUpdater.create(
                "https://example.test", http, values::get,
            )

            assertNotNull(create(env))
            assertNull(create(env + ("KODEX_NO_AUTO_UPDATE" to "1")))
            assertNull(create(env - "KODEX_LAUNCHER_BIN"))
            assertNull(create(env + ("KODEX_LAUNCHER_BIN" to " \t")))
            assertNull(create(env - "KODEX_CORE_SHA256"))
            for (invalid in listOf("a".repeat(63), "A".repeat(64), "g".repeat(64), "$TestCurrentSha256 ")) {
                assertNull(create(env + ("KODEX_CORE_SHA256" to invalid)))
            }
        }
    }

    @Test
    fun forcedCheckBypassesEtagAndConcurrentChecksShareOneLauncherInvocation() = runBlocking {
        withTimeout(10_000L) {
            val cacheDir = createTempTestDirectory("daemon-single-flight")
            val commands = mutableListOf<ProcessCommand>()
            val requests = mutableListOf<Headers>()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            try {
                HttpClient(MockEngine { request ->
                    assertEquals("https://example.test/prefix/downloads/cli/manifest.json", request.url.toString())
                    assertNull(request.headers[HttpHeaders.Authorization])
                    requests += request.headers
                    val sha = if (requests.size == 1) TestCurrentSha256 else TestNextSha256
                    respond(autoUpdateTestManifest(sha), headers = headersOf(HttpHeaders.ETag, "\"manifest\""))
                }).use { http ->
                    val updater = assertNotNull(ClientAgentAutoUpdater.create(
                        " wss://Example.test:443/prefix/agent/v1/connect/ ", http, autoUpdateTestEnv(cacheDir)::get,
                        runLauncher = { command ->
                            commands += command
                            started.complete(Unit)
                            release.await()
                            LauncherUpdateResult(0, "1.2.3 $TestNextSha256\n")
                        },
                    ))
                    assertFalse(updater.checkAndStageUpgrade())

                    val emergency = async { updater.checkAndStageUpgrade(force = true) }
                    started.await()
                    val periodic = async(start = CoroutineStart.UNDISPATCHED) { updater.checkAndStageUpgrade() }
                    assertFalse(periodic.isCompleted)
                    release.complete(Unit)
                    assertTrue(emergency.await())
                    assertTrue(periodic.await())

                    assertEquals(listOf(null, null), requests.map { it[HttpHeaders.IfNoneMatch] })
                    assertEquals("no-cache", requests.last()[HttpHeaders.CacheControl])
                    val command = commands.single()
                    assertEquals("fake launcher", command.executable)
                    assertEquals(listOf("launcher", "update", "--backend-url", "https://example.test/prefix"), command.arguments)
                    assertEquals(
                        mapOf(
                            "KODEX_LAUNCHER_FORCE_UPDATE" to "",
                            "KODEX_LAUNCHER_RETRIED" to "",
                            "KODEX_LAUNCHER_RETRY_BACKEND_URL" to "",
                        ),
                        command.environment,
                    )
                }
            } finally {
                deleteRecursively(cacheDir)
            }
        }
    }

    @Test
    fun cooldownSurvivesRestartAndExpiresForTheSameTarget() = runBlocking {
        withTimeout(10_000L) {
            val cacheDir = createTempTestDirectory("daemon-cooldown")
            var now = 1_000_000L
            var attempts = 0
            var publishedSha = TestNextSha256
            try {
                HttpClient(MockEngine { respond(autoUpdateTestManifest(publishedSha)) }).use { http ->
                    fun newUpdater(currentSha: String = TestCurrentSha256) = assertNotNull(ClientAgentAutoUpdater.create(
                        "https://example.test", http,
                        (autoUpdateTestEnv(cacheDir) + ("KODEX_CORE_SHA256" to currentSha))::get,
                        nowEpochMillis = { now },
                        runLauncher = {
                            attempts++
                            LauncherUpdateResult(0, "1.2.3 $publishedSha")
                        },
                    ))

                    assertTrue(newUpdater().checkAndStageUpgrade())
                    val guard = Path(cacheDir, "daemon-auto-update-guard.json")
                    assertTrue(SystemCoroutineFileSystem.exists(guard))

                    now += 599_999L
                    assertFalse(newUpdater(TestNextSha256).checkAndStageUpgrade())
                    assertFalse(newUpdater().checkAndStageUpgrade(force = true))
                    assertEquals(1, attempts)

                    now++
                    assertTrue(newUpdater().checkAndStageUpgrade())
                    assertEquals(2, attempts)

                    publishedSha = "c".repeat(64)
                    assertTrue(newUpdater().checkAndStageUpgrade())
                    assertEquals(3, attempts)
                }
            } finally {
                deleteRecursively(cacheDir)
            }
        }
    }

    @Test
    fun cancelledAttemptClearsGuardForImmediateRetry() = runBlocking {
        withTimeout(10_000L) {
            val cacheDir = createTempTestDirectory("daemon-cancelled-guard")
            val started = CompletableDeferred<Unit>()
            var attempts = 0
            try {
                HttpClient(MockEngine { respond(autoUpdateTestManifest(TestNextSha256)) }).use { http ->
                    val first = assertNotNull(ClientAgentAutoUpdater.create(
                        "https://example.test", http, autoUpdateTestEnv(cacheDir)::get,
                        nowEpochMillis = { 1_000_000L },
                        runLauncher = {
                            attempts++
                            started.complete(Unit)
                            awaitCancellation()
                        },
                    ))
                    val job = async { first.checkAndStageUpgrade(force = true) }
                    started.await()
                    val guard = Path(cacheDir, "daemon-auto-update-guard.json")
                    assertTrue(SystemCoroutineFileSystem.exists(guard))

                    job.cancel(CancellationException("shutdown"))
                    runCatching { job.await() }
                    assertFalse(SystemCoroutineFileSystem.exists(guard), "Cancelled in-flight guard must be cleared")

                    val restarted = assertNotNull(ClientAgentAutoUpdater.create(
                        "https://example.test", http, autoUpdateTestEnv(cacheDir)::get,
                        nowEpochMillis = { 1_000_001L },
                        runLauncher = {
                            attempts++
                            LauncherUpdateResult(0, "1.2.3 $TestNextSha256")
                        },
                    ))
                    assertTrue(restarted.checkAndStageUpgrade(force = true))
                    assertEquals(2, attempts)
                }
            } finally {
                deleteRecursively(cacheDir)
            }
        }
    }

    @Test
    fun ungracefullyInterruptedGuardUsesShortBackoffInsteadOfTenMinuteLockout() = runBlocking {
        withTimeout(10_000L) {
            val cacheDir = createTempTestDirectory("daemon-sigkill-guard")
            val started = CompletableDeferred<Unit>()
            var now = 2_000_000L
            var attempts = 0
            try {
                HttpClient(MockEngine { respond(autoUpdateTestManifest(TestNextSha256)) }).use { http ->
                    // Simulate SIGKILL: capture the in-flight (completed=false) guard contents before cancelling.
                    val guard = Path(cacheDir, "daemon-auto-update-guard.json")
                    var inFlightGuardJson = ""
                    val killed = assertNotNull(ClientAgentAutoUpdater.create(
                        "https://example.test", http, autoUpdateTestEnv(cacheDir)::get,
                        nowEpochMillis = { now },
                        runLauncher = {
                            attempts++
                            inFlightGuardJson = SystemCoroutineFileSystem.readString(guard)
                            started.complete(Unit)
                            awaitCancellation()
                        },
                    ))
                    val job = async { killed.checkAndStageUpgrade() }
                    started.await()
                    job.cancel(CancellationException("simulate-kill"))
                    runCatching { job.await() }
                    // Restore the in-flight guard as if SIGKILL prevented cleanup.
                    SystemCoroutineFileSystem.writeString(guard, inFlightGuardJson)

                    fun nextUpdater() = assertNotNull(ClientAgentAutoUpdater.create(
                        "https://example.test", http, autoUpdateTestEnv(cacheDir)::get,
                        nowEpochMillis = { now },
                        runLauncher = {
                            attempts++
                            LauncherUpdateResult(0, "1.2.3 $TestNextSha256")
                        },
                    ))

                    now += 14_999L
                    assertFalse(nextUpdater().checkAndStageUpgrade(force = true))
                    assertEquals(1, attempts)

                    now += 1L
                    assertTrue(nextUpdater().checkAndStageUpgrade(force = true))
                    assertEquals(2, attempts)

                    // Once completed=true, the full 10-minute cooldown applies again.
                    now += 599_999L
                    assertFalse(nextUpdater().checkAndStageUpgrade(force = true))
                    assertEquals(2, attempts)
                }
            } finally {
                deleteRecursively(cacheDir)
            }
        }
    }

    @Test
    fun rejectsUnverifiedLauncherOutputWithoutStaging() = runBlocking {
        val results = listOf(
            LauncherUpdateResult(2, "1.2.3 $TestNextSha256"),
            LauncherUpdateResult(0, "1.2.3 $TestCurrentSha256"),
            LauncherUpdateResult(0, "1.2.3 ${"c".repeat(64)}"),
            LauncherUpdateResult(0, "1.2.3 ${TestNextSha256.uppercase()}"),
            LauncherUpdateResult(0, TestNextSha256),
            LauncherUpdateResult(0, "1.2.3 $TestNextSha256\nextra"),
        )
        for (result in results) {
            val cacheDir = createTempTestDirectory("daemon-bad-launcher-output")
            try {
                HttpClient(MockEngine { respond(autoUpdateTestManifest(TestNextSha256)) }).use { http ->
                    val updater = assertNotNull(ClientAgentAutoUpdater.create(
                        "https://example.test", http, autoUpdateTestEnv(cacheDir)::get, runLauncher = { result },
                    ))
                    assertFalse(updater.checkAndStageUpgrade(), "Unexpected success for $result")
                }
            } finally {
                deleteRecursively(cacheDir)
            }
        }
    }
}

internal val TestCurrentSha256 = "a".repeat(64)
internal val TestNextSha256 = "b".repeat(64)

internal fun autoUpdateTestEnv(cacheDir: Path): Map<String, String> = mapOf(
    "KODEX_AUTH_CONFIG" to Path(cacheDir, "unused-auth.yml").toString(),
    "KODEX_CACHE_DIR" to cacheDir.toString(),
    "KODEX_CORE_SHA256" to TestCurrentSha256,
    "KODEX_LAUNCHER_BIN" to "fake launcher",
)

internal fun autoUpdateTestManifest(sha256: String): String = Json.encodeToString(
    EnvironmentCliManifest(
        schemaVersion = EnvironmentCliManifestSchemaVersion,
        version = "1.2.3",
        businessProtocol = "1",
        targets = mapOf(checkNotNull(currentLauncherTarget()) to EnvironmentCliTarget(
            core = EnvironmentCliCore("unused-core-path", sha256, 1L, false),
            launcher = EnvironmentCliLauncher("unused-launcher-path", sha256),
        )),
    ),
)
