@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.NormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writePrivateStringAtomically
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessSession
import io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256
import kotlin.random.Random
import kotlin.time.Clock

internal expect fun currentLauncherTarget(): String?

internal class ClientAgentAutoUpdater private constructor(
    private val backend: NormalizedBackendEndpoint,
    private val allowInsecureLoopback: Boolean,
    private val http: HttpClient,
    private val target: String,
    private val currentSha256: String,
    private val launcherBin: String,
    private val cacheDir: Path,
    private val legacyGuardPaths: List<Path>,
    private val nowEpochMillis: () -> Long,
    private val runLauncher: suspend (ProcessCommand) -> LauncherUpdateResult,
    private val pollDelayMillis: () -> Long,
    private val reconnectJitterMillis: () -> Long,
    private val reportFailure: (String) -> Unit,
) {
    private val mutex = Mutex()
    private var etag: String? = null
    private var staged = false
    private val backendKeyPrefix = SHA256().digest(backend.httpBaseUrl.encodeToByteArray()).toHexString().take(16)
    private val legacyBackendOriginHash = SHA256().digest(backend.origin.encodeToByteArray()).toHexString()
    private val guardPath = Path(cacheDir, "daemon-auto-update-guard-$backendKeyPrefix.json")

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
        if (!Sha256.matches(sha256)) {
            reportFailure("CLI manifest target '$target' has an invalid core SHA-256")
            return@withLock false
        }
        val attemptTimestamp = recordAttempt(sha256) ?: return@withLock false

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
                            AllowInsecureLoopbackEnvironmentVariable to if (allowInsecureLoopback) "1" else "",
                        ),
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                clearInterruptedAttempt(sha256, attemptTimestamp)
            }
            throw cancelled
        } catch (failure: Exception) {
            markAttemptCompleted(sha256, attemptTimestamp)
            reportFailure("Could not run launcher update '$launcherBin'; keeping the current core: ${failure.safeClientAgentCause()}")
            return@withLock false
        }
        markAttemptCompleted(sha256, attemptTimestamp)
        when {
            result == null -> reportFailure("Launcher update timed out after ${LauncherTimeoutMillis}ms; keeping the current core")
            result.exitCode != 0 ->
                reportFailure("Launcher update exited ${result.exitCode}; keeping the current core${result.diagnosticOutput()}")
            LauncherOutput.matchEntire(result.stdout.trim())?.groupValues?.get(1) != sha256 ->
                reportFailure("Launcher update did not report SHA-256 $sha256; keeping the current core${result.diagnosticOutput()}")
            else -> {
                staged = true
                UpdateLogger.info { "Launcher staged core $sha256; draining for automatic restart" }
            }
        }
        staged
    }

    private suspend fun fetchManifest(force: Boolean): ManifestReply? {
        val endpoint = "${backend.httpBaseUrl}$EnvironmentCliManifestPath"
        return try {
            val result = withTimeoutOrNull(ManifestTimeoutMillis) {
                http.prepareGet(endpoint) {
                    expectSuccess = false
                    header(HttpHeaders.Accept, "application/json")
                    if (force) {
                        header(HttpHeaders.CacheControl, "no-cache")
                    } else {
                        etag?.let { header(HttpHeaders.IfNoneMatch, it) }
                    }
                }.execute { response ->
                    when (response.status) {
                        HttpStatusCode.NotModified, HttpStatusCode.NotFound -> return@execute null
                        HttpStatusCode.OK -> Unit
                        else -> error("unexpected HTTP status ${response.status.value}")
                    }
                    val channel = response.bodyAsChannel()
                    val bytes = try {
                        channel.readBuffer(MaxManifestBytes + 1).readByteArray()
                    } finally {
                        channel.cancel(null)
                    }
                    check(bytes.size <= MaxManifestBytes) { "manifest exceeds the $MaxManifestBytes-byte limit" }
                    val manifest = ManifestJson.decodeFromString<EnvironmentCliManifest>(
                        bytes.decodeToString(throwOnInvalidSequence = true),
                    )
                    check(manifest.schemaVersion == EnvironmentCliManifestSchemaVersion) {
                        "unsupported manifest schema ${manifest.schemaVersion} (expected $EnvironmentCliManifestSchemaVersion)"
                    }
                    ManifestReply(manifest, response.headers[HttpHeaders.ETag]?.takeIf(ManifestTag::matches))
                }.let { TimedManifestResult(it) }
            }
            if (result == null) reportFailure("CLI manifest request to $endpoint timed out after ${ManifestTimeoutMillis}ms")
            result?.reply
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val cause = if (failure is SerializationException) safeClientAgentJsonCause(
                failure, diagnosticFieldNames(EnvironmentCliManifest.serializer().descriptor),
            ) else failure
            reportFailure("CLI manifest request to $endpoint failed: ${cause.safeClientAgentCause()}")
            null
        }
    }

    private suspend fun recordAttempt(sha256: String): Long? {
        val fs = SystemCoroutineFileSystem
        val now = nowEpochMillis()
        when (val read = readCurrentGuard()) {
            is GuardReadResult.Present -> {
                val previous = read.attempt
                val cooldown = if (!previous.completed) InterruptedCooldownMillis else CooldownMillis
                if (previous.backendUrl == backend.httpBaseUrl &&
                    previous.targetSha256 == sha256 &&
                    now - previous.attemptedAtEpochMs in 0 until cooldown
                ) {
                    val label = if (previous.completed) "10 minutes" else "${InterruptedCooldownMillis / 1000} seconds (interrupted)"
                    UpdateLogger.warn { "Skipping daemon auto-update to $sha256: already attempted within $label" }
                    return null
                }
            }
            is GuardReadResult.Corrupt -> {
                reportFailure(
                    "Auto-update cooldown guard $guardPath is corrupt and will be replaced: ${read.cause.safeClientAgentCause()}",
                )
            }
            is GuardReadResult.IoFailure -> {
                reportFailure("Could not read auto-update cooldown guard $guardPath: ${read.cause.safeClientAgentCause()}")
                return null
            }
            GuardReadResult.Missing -> {
                if (isBlockedByLegacyGuard(sha256, now)) return null
            }
        }
        return try {
            // Mark in-flight before starting the launcher; completed=true is persisted once runLauncher returns
            // (retaining full 10-minute rollback/failure protection without locking out SIGTERM/SIGKILL restarts).
            fs.createDirectories(cacheDir)
            fs.writePrivateStringAtomically(
                guardPath,
                GuardJson.encodeToString(UpgradeAttempt(backend.httpBaseUrl, sha256, now, completed = false)),
            )
            now
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reportFailure("Could not maintain auto-update cooldown guard $guardPath: ${failure.safeClientAgentCause()}")
            null
        }
    }

    private suspend fun isBlockedByLegacyGuard(sha256: String, now: Long): Boolean {
        for (legacyPath in legacyGuardPaths) {
            when (val read = readLegacyGuard(legacyPath)) {
                GuardReadResult.Missing -> Unit
                is GuardReadResult.Present -> {
                    val legacy = read.attempt
                    val cooldown = if (!legacy.completed) InterruptedCooldownMillis else CooldownMillis
                    if (legacy.backendOriginHash == legacyBackendOriginHash &&
                        legacy.targetSha256 == sha256 &&
                        now - legacy.attemptedAtEpochMs in 0 until cooldown
                    ) {
                        val label = if (legacy.completed) "10 minutes" else "${InterruptedCooldownMillis / 1000} seconds (interrupted)"
                        UpdateLogger.warn {
                            "Skipping daemon auto-update to $sha256: already attempted within $label (inherited from legacy guard $legacyPath)"
                        }
                        return true
                    }
                }
                is GuardReadResult.Corrupt -> {
                    reportFailure(
                        "Ignoring corrupt legacy auto-update cooldown guard $legacyPath: ${read.cause.safeClientAgentCause()}",
                    )
                }
                is GuardReadResult.IoFailure -> {
                    reportFailure(
                        "Ignoring unreadable legacy auto-update cooldown guard $legacyPath: ${read.cause.safeClientAgentCause()}",
                    )
                }
            }
        }
        return false
    }

    private suspend fun markAttemptCompleted(sha256: String, attemptedAtEpochMs: Long) {
        val fs = SystemCoroutineFileSystem
        try {
            fs.createDirectories(cacheDir)
            fs.writePrivateStringAtomically(
                guardPath,
                GuardJson.encodeToString(UpgradeAttempt(backend.httpBaseUrl, sha256, attemptedAtEpochMs, completed = true)),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reportFailure("Could not finalize auto-update cooldown guard $guardPath: ${failure.safeClientAgentCause()}")
        }
    }

    private suspend fun clearInterruptedAttempt(sha256: String, attemptedAtEpochMs: Long) {
        val fs = SystemCoroutineFileSystem
        try {
            val read = readCurrentGuard()
            if (read is GuardReadResult.Present) {
                val existing = read.attempt
                if (existing.backendUrl == backend.httpBaseUrl &&
                    existing.targetSha256 == sha256 &&
                    existing.attemptedAtEpochMs == attemptedAtEpochMs &&
                    !existing.completed
                ) {
                    fs.delete(guardPath, mustExist = false)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Best-effort cleanup on cancellation; incomplete guards expire quickly via InterruptedCooldownMillis.
        }
    }

    private suspend fun readCurrentGuard(): GuardReadResult<UpgradeAttempt> = readGuardFile(
        path = guardPath,
        decode = { GuardJson.decodeFromString<UpgradeAttempt>(it) },
        validate = { it.backendUrl.isNotBlank() && Sha256.matches(it.targetSha256) },
        diagnosticFields = UpgradeAttemptFields,
    )

    private suspend fun readLegacyGuard(path: Path): GuardReadResult<LegacyUpgradeAttempt> = readGuardFile(
        path = path,
        decode = { GuardJson.decodeFromString<LegacyUpgradeAttempt>(it) },
        validate = { Sha256.matches(it.backendOriginHash) && Sha256.matches(it.targetSha256) },
        diagnosticFields = LegacyUpgradeAttemptFields,
    )

    private suspend fun <T> readGuardFile(
        path: Path,
        decode: (String) -> T,
        validate: (T) -> Boolean,
        diagnosticFields: Set<String>,
    ): GuardReadResult<T> {
        val rawBytes = try {
            withContext(Dispatchers.IO) {
                val source = openHostRegular(path) ?: return@withContext null
                try {
                    val buffer = Buffer()
                    while (buffer.size <= MaxGuardBytes) {
                        val read = source.readAtMostTo(buffer, MaxGuardBytes + 1 - buffer.size)
                        if (read == -1L) break
                    }
                    buffer.readByteArray()
                } finally {
                    source.close()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ClientAgentToolException) {
            return GuardReadResult.IoFailure(failure)
        } catch (failure: IOException) {
            return GuardReadResult.IoFailure(failure)
        } ?: return GuardReadResult.Missing

        if (rawBytes.size > MaxGuardBytes) {
            return GuardReadResult.Corrupt(IllegalArgumentException("guard file exceeds $MaxGuardBytes-byte limit"))
        }
        val text = try {
            rawBytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return GuardReadResult.Corrupt(IllegalArgumentException("guard file is not valid UTF-8"))
        }
        val decoded = try {
            decode(text)
        } catch (failure: SerializationException) {
            return GuardReadResult.Corrupt(safeClientAgentJsonCause(failure, diagnosticFields))
        }
        if (!validate(decoded)) {
            return GuardReadResult.Corrupt(IllegalArgumentException("guard record contains invalid fields"))
        }
        return GuardReadResult.Present(decoded)
    }

    companion object {
        fun create(
            backendUrl: String,
            http: HttpClient,
            env: (String) -> String?,
            allowInsecureLoopback: Boolean = false,
            nowEpochMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
            runLauncher: suspend (ProcessCommand) -> LauncherUpdateResult = ::runLauncherUpdate,
            pollDelayMillis: () -> Long = { Random.nextLong(270_000L, 330_001L) },
            reconnectJitterMillis: () -> Long = { Random.nextLong(0L, 2_001L) },
            reportFailure: (String) -> Unit = { message -> UpdateLogger.warn { message } },
            osPlatform: OsPlatform = currentOsPlatform(),
            homeDirectory: () -> Path? = ::userHomeDirectory,
        ): ClientAgentAutoUpdater? {
            if (env("KODEX_NO_AUTO_UPDATE") == "1") return null
            val launcherBin = env("KODEX_LAUNCHER_BIN")?.takeIf(String::isNotBlank) ?: return null
            val currentSha256 = env("KODEX_CORE_SHA256")?.takeIf(Sha256::matches) ?: return null
            val target = currentLauncherTarget() ?: return null
            val explicitCacheDir = env("KODEX_CACHE_DIR")?.trim()?.takeIf(String::isNotEmpty)
            val homeDir = homeDirectory()
            val cacheDir = explicitCacheDir?.let(::Path)
                ?: (if (osPlatform == OsPlatform.Windows) {
                    env("LOCALAPPDATA")?.trim()?.takeIf(String::isNotEmpty)?.let { Path(it, "kodex", "cache") }
                } else null)
                ?: homeDir?.let { Path(it, ".kodex", "cache") }
                ?: return null
            val legacyGuardPaths = buildList {
                add(Path(cacheDir, LegacyGuardFileName))
                if (explicitCacheDir == null && osPlatform == OsPlatform.Windows && homeDir != null) {
                    add(Path(homeDir, ".kodex", "cache", LegacyGuardFileName))
                }
            }.distinct()
            val backend = validateBackendEndpoint(backendUrl, allowInsecureLoopback, stripAgentConnectSuffix = true)
            val effectiveAllowInsecureLoopback = allowInsecureLoopback && !backend.isSecure
            return ClientAgentAutoUpdater(
                backend = backend,
                allowInsecureLoopback = effectiveAllowInsecureLoopback,
                http = http,
                target = target,
                currentSha256 = currentSha256,
                launcherBin = launcherBin,
                cacheDir = cacheDir,
                legacyGuardPaths = legacyGuardPaths,
                nowEpochMillis = nowEpochMillis,
                runLauncher = runLauncher,
                pollDelayMillis = pollDelayMillis,
                reconnectJitterMillis = reconnectJitterMillis,
                reportFailure = reportFailure,
            )
        }
    }
}

private sealed interface GuardReadResult<out T> {
    data object Missing : GuardReadResult<Nothing>
    data class Present<T>(val attempt: T) : GuardReadResult<T>
    data class Corrupt(val cause: Throwable) : GuardReadResult<Nothing>
    data class IoFailure(val cause: Throwable) : GuardReadResult<Nothing>
}

private data class ManifestReply(val manifest: EnvironmentCliManifest, val etag: String?)
private data class TimedManifestResult(val reply: ManifestReply?)

@Serializable
private data class UpgradeAttempt(
    val backendUrl: String,
    val targetSha256: String,
    val attemptedAtEpochMs: Long,
    val completed: Boolean = true,
)

@Serializable
private data class LegacyUpgradeAttempt(
    val backendOriginHash: String,
    val targetSha256: String,
    val attemptedAtEpochMs: Long,
    val completed: Boolean = true,
)

internal data class LauncherUpdateResult(val exitCode: Int, val stdout: String, val stderr: String = "") {
    fun diagnosticOutput(): String = listOf("stderr" to stderr, "stdout" to stdout)
        .filter { (_, output) -> output.isNotBlank() }
        .joinToString("") { (stream, output) ->
            "; $stream tail: ${output.redactClientAgentCredentials().takeLast(LauncherDiagnosticBytes.toInt()).trim()}"
        }

    override fun toString(): String = "LauncherUpdateResult(exitCode=$exitCode${diagnosticOutput()})"
}

@OptIn(NativeProcessAdapterApi::class)
internal suspend fun runLauncherUpdate(command: ProcessCommand): LauncherUpdateResult = coroutineScope {
    ProcessClient().use { client ->
        val process = client.start(command)
        try {
            process.stdin.close()
            val stderrTail = Buffer()
            val stderr = launch {
                while (process.stderr.readAtMostTo(stderrTail, LauncherDiagnosticBytes) != -1L) {
                    if (stderrTail.size > LauncherDiagnosticBytes) stderrTail.skip(stderrTail.size - LauncherDiagnosticBytes)
                }
            }
            val stdout = Buffer()
            while (process.stdout.readAtMostTo(stdout, 1024) != -1L) {
                check(stdout.size <= 1024) {
                    "Launcher stdout exceeded 1024 bytes; stdout tail: " +
                        stdout.readByteArray().decodeToString().redactClientAgentCredentials().takeLast(1024)
                }
            }
            val exitCode = process.exitCode.await()
            stderr.join()
            if (process is NativeManagedProcessSession) {
                val callerJob = currentCoroutineContext()[Job]
                process.requestNaturalRelease { callerJob?.isActive != false }
                // Wait for natural sealing/reap before finally calls closeAndJoin() (which claims Terminate).
                process.awaitRelease().getOrThrow()
                process.checkDeliverable()?.let {
                    throw it.reason ?: IllegalStateException("Launcher update terminated before release.")
                }
            }
            LauncherUpdateResult(exitCode, stdout.readByteArray().decodeToString(), stderrTail.readByteArray().decodeToString())
        } finally {
            process.closeAndJoin()
        }
    }
}

private val UpdateLogger = KotlinLogging.logger {}
@OptIn(ExperimentalSerializationApi::class)
private val ManifestJson = Json {
    ignoreUnknownKeys = true
    exceptionsWithDebugInfo = false
}
@OptIn(ExperimentalSerializationApi::class)
private val GuardJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    exceptionsWithDebugInfo = false
}
private val UpgradeAttemptFields by lazy { diagnosticFieldNames(UpgradeAttempt.serializer().descriptor) }
private val LegacyUpgradeAttemptFields by lazy { diagnosticFieldNames(LegacyUpgradeAttempt.serializer().descriptor) }
private val ManifestTag = Regex("""(?:W/)?"[!#-~]*"""")
private val Sha256 = Regex("[0-9a-f]{64}")
private val LauncherOutput = Regex("""[0-9A-Za-z][0-9A-Za-z._-]{0,63}[ \t]+([0-9a-f]{64})""")
private const val LegacyGuardFileName = "daemon-auto-update-guard.json"
private const val MaxGuardBytes = 16L * 1024
private const val MaxManifestBytes = 64L * 1024
private const val ManifestTimeoutMillis = 5_000L
private const val LauncherTimeoutMillis = 120_000L
private const val LauncherDiagnosticBytes = 4096L
private const val CooldownMillis = 10 * 60_000L
private const val InterruptedCooldownMillis = 15_000L
