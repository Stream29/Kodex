@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.NormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writePrivateStringAtomically
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.random.Random
import kotlin.time.Clock

internal expect fun currentLauncherTarget(): String?

internal class ClientAgentAutoUpdater private constructor(
    private val backend: NormalizedBackendEndpoint,
    private val http: HttpClient,
    private val target: String,
    private val currentSha256: String,
    private val launcherBin: String,
    private val cacheDir: Path,
    private val nowEpochMillis: () -> Long,
    private val runLauncher: suspend (ProcessCommand) -> LauncherUpdateResult,
    private val pollDelayMillis: () -> Long,
    private val reconnectJitterMillis: () -> Long,
) {
    private val mutex = Mutex()
    private var etag: String? = null
    private var staged = false
    private val backendOriginHash = SHA256().digest(backend.origin.encodeToByteArray()).toHexString()
    private val guardPath = Path(cacheDir, "daemon-auto-update-guard.json")

    suspend fun checkBeforeReconnect(): Boolean {
        delay(reconnectJitterMillis())
        return checkAndStageUpgrade()
    }

    suspend fun awaitOnlineUpgrade() {
        do {
            delay(pollDelayMillis())
        } while (!checkAndStageUpgrade())
    }

    suspend fun checkAndStageUpgrade(force: Boolean = false): Boolean = mutex.withLock {
        if (staged) return@withLock true
        val reply = fetchManifest(force) ?: return@withLock false
        val sha256 = reply.manifest.targets[target]?.core?.sha256
        if (sha256 == null || sha256 == currentSha256) {
            etag = reply.etag
            return@withLock false
        }
        // A failed or cooled-down candidate must be reconsidered even if the manifest doesn't change.
        etag = null
        if (!Sha256.matches(sha256) || !recordAttempt(sha256)) return@withLock false

        val result = try {
            withTimeoutOrNull(LauncherTimeoutMillis) {
                runLauncher(
                    ProcessCommand(
                        executable = launcherBin,
                        arguments = listOf("launcher", "update", "--backend-url", backend.httpBaseUrl),
                        // ProcessClient overlays the inherited environment; empty values disable these flags.
                        environment = mapOf(
                            "KODEX_LAUNCHER_FORCE_UPDATE" to "",
                            "KODEX_LAUNCHER_RETRIED" to "",
                            "KODEX_LAUNCHER_RETRY_BACKEND_URL" to "",
                        ),
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            UpdateLogger.warn { "Could not run launcher update; keeping the current core" }
            return@withLock false
        }
        when {
            result == null -> UpdateLogger.warn { "Launcher update timed out; keeping the current core" }
            result.exitCode != 0 ->
                UpdateLogger.warn { "Launcher update exited ${result.exitCode}; keeping the current core" }
            LauncherOutput.matchEntire(result.stdout.trim())?.groupValues?.get(1) != sha256 ->
                UpdateLogger.warn { "Launcher update did not report the expected SHA-256; keeping the current core" }
            else -> {
                staged = true
                UpdateLogger.info { "Launcher staged core $sha256; draining for automatic restart" }
            }
        }
        staged
    }

    private suspend fun fetchManifest(force: Boolean): ManifestReply? = try {
        withTimeoutOrNull(ManifestTimeoutMillis) {
            http.prepareGet("${backend.httpBaseUrl}$EnvironmentCliManifestPath") {
                expectSuccess = false
                header(HttpHeaders.Accept, "application/json")
                if (force) {
                    header(HttpHeaders.CacheControl, "no-cache")
                } else {
                    etag?.let { header(HttpHeaders.IfNoneMatch, it) }
                }
            }.execute { response ->
                if (response.status != HttpStatusCode.OK) return@execute null // Includes 304 and dev-backend 404.
                val bytes = response.bodyAsChannel().readRemaining(MaxManifestBytes + 1).readByteArray()
                if (bytes.size > MaxManifestBytes) return@execute null
                val manifest = ManifestJson.decodeFromString<EnvironmentCliManifest>(bytes.decodeToString())
                if (manifest.schemaVersion != EnvironmentCliManifestSchemaVersion) return@execute null
                ManifestReply(manifest, response.headers[HttpHeaders.ETag]?.takeIf(ManifestTag::matches))
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A backend may still be down during a reconnect; the WebSocket loop owns connection diagnostics.
        null
    }

    private suspend fun recordAttempt(sha256: String): Boolean {
        val fs = SystemCoroutineFileSystem
        return try {
            val previous = if (fs.exists(guardPath)) {
                Json.decodeFromString<UpgradeAttempt>(fs.readString(guardPath))
            } else null
            val now = nowEpochMillis()
            if (previous?.backendOriginHash == backendOriginHash && previous.targetSha256 == sha256 &&
                now - previous.attemptedAtEpochMs in 0 until CooldownMillis
            ) {
                UpdateLogger.warn { "Skipping daemon auto-update to $sha256: already attempted within 10 minutes" }
                return false
            }
            // Publish before starting the launcher, and retain on success until expiry in case of rollback.
            fs.createDirectories(cacheDir)
            fs.writePrivateStringAtomically(guardPath, Json.encodeToString(UpgradeAttempt(backendOriginHash, sha256, now)))
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            UpdateLogger.warn { "Could not maintain the daemon auto-update cooldown guard; keeping the current core" }
            false
        }
    }

    companion object {
        fun create(
            backendUrl: String,
            http: HttpClient,
            env: (String) -> String?,
            nowEpochMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
            runLauncher: suspend (ProcessCommand) -> LauncherUpdateResult = ::runLauncherUpdate,
            pollDelayMillis: () -> Long = { Random.nextLong(270_000L, 330_001L) },
            reconnectJitterMillis: () -> Long = { Random.nextLong(0L, 2_001L) },
        ): ClientAgentAutoUpdater? {
            if (env("KODEX_NO_AUTO_UPDATE") == "1") return null
            val launcherBin = env("KODEX_LAUNCHER_BIN")?.takeIf(String::isNotBlank) ?: return null
            val currentSha256 = env("KODEX_CORE_SHA256")?.takeIf(Sha256::matches) ?: return null
            val target = currentLauncherTarget() ?: return null
            val cacheDir = env("KODEX_CACHE_DIR")?.trim()?.takeIf(String::isNotEmpty)?.let(::Path)
                ?: userHomeDirectory()?.let { Path(it, ".kodex", "cache") }
                ?: return null
            val backend = parseNormalizedBackendEndpoint(backendUrl, stripAgentConnectSuffix = true)
            return ClientAgentAutoUpdater(
                backend, http, target, currentSha256, launcherBin, cacheDir, nowEpochMillis, runLauncher,
                pollDelayMillis, reconnectJitterMillis,
            )
        }
    }
}

private data class ManifestReply(val manifest: EnvironmentCliManifest, val etag: String?)

@Serializable
private data class UpgradeAttempt(val backendOriginHash: String, val targetSha256: String, val attemptedAtEpochMs: Long)

internal data class LauncherUpdateResult(val exitCode: Int, val stdout: String)

internal suspend fun runLauncherUpdate(command: ProcessCommand): LauncherUpdateResult = coroutineScope {
    ProcessClient().use { client ->
        val process = client.start(command)
        try {
            process.stdin.close()
            // The launcher writes progress to stderr. Drain it concurrently without retaining its contents.
            val stderr = launch {
                val discard = Buffer()
                while (process.stderr.readAtMostTo(discard, 4096) != -1L) discard.clear()
            }
            val stdout = Buffer()
            while (process.stdout.readAtMostTo(stdout, 1024) != -1L) {
                check(stdout.size <= 1024) { "Unexpected launcher output size" }
            }
            val exitCode = process.exitCode.await()
            stderr.join()
            LauncherUpdateResult(exitCode, stdout.readByteArray().decodeToString())
        } finally {
            process.closeAndJoin()
        }
    }
}

private val UpdateLogger = KotlinLogging.logger {}
private val ManifestJson = Json { ignoreUnknownKeys = true }
private val ManifestTag = Regex("""(?:W/)?"[!#-~]*"""")
private val Sha256 = Regex("[0-9a-f]{64}")
private val LauncherOutput = Regex("""[0-9A-Za-z][0-9A-Za-z._-]{0,63}[ \t]+([0-9a-f]{64})""")
private const val MaxManifestBytes = 64L * 1024
private const val ManifestTimeoutMillis = 5_000L
private const val LauncherTimeoutMillis = 120_000L
private const val CooldownMillis = 10 * 60_000L
