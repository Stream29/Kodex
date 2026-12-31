@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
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
import kotlinx.coroutines.ensureActive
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
import kotlin.time.TimeSource

internal expect fun currentLauncherTarget(): String?

internal enum class DaemonUpdateTrigger(val wireValue: String) {
    BeforeReconnect("before_reconnect"),
    ProtocolRejected("protocol_rejected"),
    Online("online"),
}

internal fun formatUnavailableDaemonUpdateSummary(
    trigger: DaemonUpdateTrigger,
    rejectCode: String? = null,
): String = buildString {
    append("daemon_update trigger=").append(trigger.wireValue)
    if (rejectCode != null) append(" rejectCode=").append(rejectCode)
    append(" manifest=skipped target=skipped guard=skipped remainingMs=0 ")
    append("launcher=skipped stage=unavailable result=not_staged exitClass=skipped")
}

private class DaemonUpdateSummary(
    val trigger: DaemonUpdateTrigger,
    val rejectCode: String?,
) {
    var manifest: String = "skipped"
    var httpStatus: Int? = null
    var target: String = "skipped"
    var guard: String = "skipped"
    var remainingMs: Long = 0L
    var launcher: String = "skipped"
    var launcherMs: Long? = null
    var receiptMatch: String? = null
    var cacheEvidence: String = "skipped"
    var stage: String = "init"
    var result: String = "not_staged"
    var exitClass: String = "skipped"

    fun format(): String = buildString {
        append("daemon_update trigger=").append(trigger.wireValue)
        if (rejectCode != null) append(" rejectCode=").append(rejectCode)
        append(" updaterEnabled=true manifest=").append(manifest)
        httpStatus?.let { append(" httpStatus=").append(it) }
        append(" target=").append(target)
        append(" guard=").append(guard)
        append(" remainingMs=").append(remainingMs)
        append(" launcher=").append(launcher)
        launcherMs?.let { append(" launcherMs=").append(it) }
        receiptMatch?.let { append(" receiptMatch=").append(it) }
        append(" cacheEvidence=").append(cacheEvidence)
        append(" stage=").append(stage)
        append(" result=").append(result)
        append(" exitClass=").append(exitClass)
    }
}

private sealed interface ManifestFetchOutcome {
    data class Success(val reply: ManifestReply) : ManifestFetchOutcome
    data object NotModified : ManifestFetchOutcome
    data object NotFound : ManifestFetchOutcome
    data class UnexpectedStatus(val statusCode: Int) : ManifestFetchOutcome
    data object TooLarge : ManifestFetchOutcome
    data object UnsupportedSchema : ManifestFetchOutcome
    data object BadJson : ManifestFetchOutcome
    data object TimedOut : ManifestFetchOutcome
    data object TransportError : ManifestFetchOutcome
}

private sealed interface GuardAttemptOutcome {
    data class Recorded(val attemptedAtEpochMs: Long) : GuardAttemptOutcome
    data class Cooldown(val guardKind: String, val remainingMs: Long) : GuardAttemptOutcome
    data object IoFailure : GuardAttemptOutcome
    data object WriteFailure : GuardAttemptOutcome
}

internal class ClientAgentAutoUpdater private constructor(
    private val backend: NormalizedBackendEndpoint,
    private val allowInsecureLoopback: Boolean,
    private val http: HttpClient,
    private val target: String,
    private val currentSha256: String,
    private val launcherBin: String,
    /** Null for launchers without the one-shot Native target and for embedded callers. */
    private val pairedLaunch: ClientAgentNativeLaunchInput?,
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
    // A usable mapping is enough to drain, but does not confirm this instance published it.
    private var readyToDrain = false
    private val backendKeyPrefix = SHA256().digest(backend.httpBaseUrl.encodeToByteArray()).toHexString().take(16)
    private val legacyBackendOriginHash = SHA256().digest(backend.origin.encodeToByteArray()).toHexString()
    private val guardPath = Path(cacheDir, "daemon-auto-update-guard-$backendKeyPrefix.json")

    suspend fun checkBeforeReconnect(
        onSummary: ((String) -> Unit)? = null,
    ): Boolean {
        delay(reconnectJitterMillis())
        return checkAndStageUpgrade(
            force = false,
            trigger = DaemonUpdateTrigger.BeforeReconnect,
            onSummary = onSummary,
        )
    }

    suspend fun awaitOnlineUpgrade(
        onSummary: ((String) -> Unit)? = null,
    ) {
        do {
            delay(pollDelayMillis())
        } while (
            !checkAndStageUpgrade(
                force = false,
                trigger = DaemonUpdateTrigger.Online,
                onSummary = onSummary,
            )
        )
    }

    suspend fun checkAndStageUpgrade(
        force: Boolean = false,
        trigger: DaemonUpdateTrigger = if (force) DaemonUpdateTrigger.ProtocolRejected else DaemonUpdateTrigger.BeforeReconnect,
        rejectCode: String? = null,
        onSummary: ((String) -> Unit)? = null,
    ): Boolean = mutex.withLock {
        val summary = DaemonUpdateSummary(trigger, rejectCode)
        val emitSummary: (String) -> Unit = onSummary ?: { line -> UpdateLogger.info { line } }
        try {
            if (readyToDrain) {
                summary.stage = "already_ready"
                summary.result = "drain_ready"
                return@withLock true
            }
            summary.stage = "manifest"
            val reply = when (val fetched = fetchManifest(force)) {
                is ManifestFetchOutcome.Success -> {
                    summary.manifest = "ok"
                    summary.httpStatus = 200
                    fetched.reply
                }
                ManifestFetchOutcome.NotModified -> {
                    summary.manifest = "not_modified"
                    summary.httpStatus = 304
                    return@withLock false
                }
                ManifestFetchOutcome.NotFound -> {
                    summary.manifest = "not_found"
                    summary.httpStatus = 404
                    return@withLock false
                }
                is ManifestFetchOutcome.UnexpectedStatus -> {
                    summary.manifest = "http_status"
                    summary.httpStatus = fetched.statusCode
                    return@withLock false
                }
                ManifestFetchOutcome.TooLarge -> {
                    summary.manifest = "too_large"
                    summary.httpStatus = 200
                    return@withLock false
                }
                ManifestFetchOutcome.UnsupportedSchema -> {
                    summary.manifest = "bad_schema"
                    summary.httpStatus = 200
                    return@withLock false
                }
                ManifestFetchOutcome.BadJson -> {
                    summary.manifest = "bad_json"
                    summary.httpStatus = 200
                    return@withLock false
                }
                ManifestFetchOutcome.TimedOut -> {
                    summary.manifest = "timeout"
                    return@withLock false
                }
                ManifestFetchOutcome.TransportError -> {
                    summary.manifest = "transport_error"
                    return@withLock false
                }
            }
            summary.stage = "target"
            val manifest = reply.manifest
            val core = manifest.targets[target]?.core
            if (core == null) {
                summary.target = "missing"
                etag = reply.etag
                return@withLock false
            }
            val sha256 = core.sha256
            if (sha256 == currentSha256) {
                summary.target = "same"
                etag = reply.etag
                return@withLock false
            }
            // A failed or cooled-down candidate must be reconsidered even if the manifest doesn't change.
            etag = null
            if (!Sha256.matches(sha256)) {
                summary.target = "invalid_sha"
                reportFailure("CLI manifest target '$target' has an invalid core SHA-256")
                return@withLock false
            }
            val expectedPath = "$EnvironmentCliDownloadPrefix/kodex-core-${manifest.version}-$target" +
                if (target == "windows-x64") ".exe" else ""
            if (!ReleaseVersion.matches(manifest.version) || ".." in manifest.version ||
                !ReleaseVersion.matches(manifest.businessProtocol) || core.path != expectedPath ||
                core.size !in 1..MaxCoreBytes
            ) {
                summary.target = "invalid_metadata"
                return@withLock false
            }
            summary.target = "different"
            suspend fun checkPublishedCache(): Boolean {
                val launch = pairedLaunch ?: return false
                if (launch.failedCoreSha256 == sha256) {
                    summary.cacheEvidence = "failed_windows_core"
                    return false
                }
                currentCoroutineContext().ensureActive()
                summary.stage = "cache_lookup"
                val evidence = try {
                    withTimeoutOrNull(CacheLookupTimeoutMillis) {
                        runLauncher(launcherCommand(listOf(
                            "launcher", "--daemon-cached-v1", backend.httpBaseUrl, target,
                            manifest.version, manifest.businessProtocol, core.path, core.size.toString(), sha256,
                        )))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    summary.cacheEvidence = "unknown"
                    return false
                }
                currentCoroutineContext().ensureActive()
                summary.cacheEvidence = when {
                    evidence == null -> "timeout"
                    evidence.exitCode != 0 -> "not_confirmed"
                    !evidence.matches(sha256) -> "invalid_receipt"
                    else -> "available"
                }
                if (summary.cacheEvidence != "available") return false
                summary.result = "cache_available"
                readyToDrain = true
                return true
            }
            summary.stage = "guard"
            val attemptTimestamp = when (val attempt = recordAttempt(sha256)) {
                is GuardAttemptOutcome.Recorded -> {
                    summary.guard = "recorded"
                    summary.remainingMs = 0L
                    attempt.attemptedAtEpochMs
                }
                is GuardAttemptOutcome.Cooldown -> {
                    summary.guard = attempt.guardKind
                    summary.remainingMs = attempt.remainingMs
                    return@withLock checkPublishedCache()
                }
                GuardAttemptOutcome.IoFailure -> {
                    summary.guard = "read_io_error"
                    return@withLock false
                }
                GuardAttemptOutcome.WriteFailure -> {
                    summary.guard = "write_error"
                    return@withLock false
                }
            }

            summary.stage = "launcher"
            val launcherStart = TimeSource.Monotonic.markNow()
            val result = try {
                withTimeoutOrNull(LauncherTimeoutMillis) {
                    runLauncher(launcherCommand(listOf(
                        "launcher", "update", "--backend-url", backend.httpBaseUrl + AgentConnectWebSocketPath,
                    )))
                }
            } catch (cancelled: CancellationException) {
                summary.launcherMs = launcherStart.elapsedNow().inWholeMilliseconds
                summary.launcher = "cancelled"
                summary.receiptMatch = "unknown"
                summary.exitClass = "unknown"
                summary.result = "cancelled"
                withContext(NonCancellable) {
                    clearInterruptedAttempt(sha256, attemptTimestamp)
                }
                throw cancelled
            } catch (_: Exception) {
                summary.launcherMs = launcherStart.elapsedNow().inWholeMilliseconds
                summary.launcher = "outcome_unknown"
                summary.receiptMatch = "unknown"
                summary.exitClass = "unknown"
                summary.result = "not_staged"
                markAttemptCompleted(sha256, attemptTimestamp)
                reportFailure("Launcher update outcome unknown; publication was not confirmed.")
                return@withLock checkPublishedCache()
            }
            summary.launcherMs = launcherStart.elapsedNow().inWholeMilliseconds
            markAttemptCompleted(sha256, attemptTimestamp)
            when {
                result == null -> {
                    summary.launcher = "timed_out"
                    summary.receiptMatch = "unknown"
                    summary.exitClass = "timeout"
                    summary.result = "not_staged"
                    reportFailure("Launcher update timed out after ${LauncherTimeoutMillis}ms; publication was not confirmed.")
                }
                result.exitCode != 0 -> {
                    summary.launcher = "exited_nonzero"
                    summary.receiptMatch = "unknown"
                    summary.exitClass = "nonzero"
                    summary.result = "not_staged"
                    reportFailure("Launcher update exited ${result.exitCode}; publication was not confirmed.")
                }
                !result.matches(sha256) -> {
                    summary.launcher = "receipt_mismatch"
                    summary.receiptMatch = "false"
                    summary.exitClass = "success"
                    summary.result = "not_staged"
                    reportFailure("Launcher update receipt did not match the requested core.")
                }
                else -> {
                    currentCoroutineContext().ensureActive()
                    readyToDrain = true
                    summary.launcher = "staged"
                    summary.receiptMatch = "true"
                    summary.exitClass = "success"
                    summary.stage = "completed"
                    summary.result = "staged"
                    UpdateLogger.info { "Launcher staged core $sha256; draining for automatic restart" }
                }
            }
            readyToDrain || checkPublishedCache()
        } catch (cancelled: CancellationException) {
            summary.result = "cancelled"
            throw cancelled
        } finally {
            emitSummary(summary.format())
            if (summary.result != "cancelled" && summary.target == "different" && !readyToDrain) {
                emitSummary(
                    "Daemon update not confirmed. Check 'kodex daemon status --config <path>', " +
                        "the service definition and 'kodex environment list' for the original environment.",
                )
            }
        }
    }

    private fun launcherCommand(arguments: List<String>): ProcessCommand = ProcessCommand(
        executable = launcherBin,
        arguments = arguments,
        environment = mapOf(
            "KODEX_LAUNCHER_FORCE_UPDATE" to "",
            "KODEX_LAUNCHER_RETRIED" to "",
            "KODEX_LAUNCHER_RETRY_BACKEND_URL" to "",
            AllowInsecureLoopbackEnvironmentVariable to if (allowInsecureLoopback) "1" else "",
        ),
    )

    private suspend fun fetchManifest(force: Boolean): ManifestFetchOutcome {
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
                        HttpStatusCode.NotModified -> return@execute ManifestFetchOutcome.NotModified
                        HttpStatusCode.NotFound -> return@execute ManifestFetchOutcome.NotFound
                        HttpStatusCode.OK -> Unit
                        else -> {
                            reportFailure("CLI manifest request to $endpoint failed: unexpected HTTP status ${response.status.value}")
                            return@execute ManifestFetchOutcome.UnexpectedStatus(response.status.value)
                        }
                    }
                    val channel = response.bodyAsChannel()
                    val bytes = try {
                        channel.readBuffer(MaxManifestBytes + 1).readByteArray()
                    } finally {
                        channel.cancel(null)
                    }
                    if (bytes.size > MaxManifestBytes) {
                        reportFailure("CLI manifest request to $endpoint failed: manifest exceeds the $MaxManifestBytes-byte limit")
                        return@execute ManifestFetchOutcome.TooLarge
                    }
                    val manifest = try {
                        ManifestJson.decodeFromString<EnvironmentCliManifest>(
                            bytes.decodeToString(throwOnInvalidSequence = true),
                        )
                    } catch (failure: SerializationException) {
                        val cause = safeClientAgentJsonCause(
                            failure, diagnosticFieldNames(EnvironmentCliManifest.serializer().descriptor),
                        )
                        reportFailure("CLI manifest request to $endpoint failed: ${cause.safeClientAgentCause()}")
                        return@execute ManifestFetchOutcome.BadJson
                    } catch (failure: CharacterCodingException) {
                        reportFailure("CLI manifest request to $endpoint failed: ${failure.safeClientAgentCause()}")
                        return@execute ManifestFetchOutcome.BadJson
                    }
                    if (manifest.schemaVersion != EnvironmentCliManifestSchemaVersion) {
                        reportFailure(
                            "CLI manifest request to $endpoint failed: unsupported manifest schema " +
                                "${manifest.schemaVersion} (expected $EnvironmentCliManifestSchemaVersion)",
                        )
                        return@execute ManifestFetchOutcome.UnsupportedSchema
                    }
                    ManifestFetchOutcome.Success(
                        ManifestReply(manifest, response.headers[HttpHeaders.ETag]?.takeIf(ManifestTag::matches)),
                    )
                }
            }
            if (result == null) {
                reportFailure("CLI manifest request to $endpoint timed out after ${ManifestTimeoutMillis}ms")
                ManifestFetchOutcome.TimedOut
            } else {
                result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val cause = if (failure is SerializationException) safeClientAgentJsonCause(
                failure, diagnosticFieldNames(EnvironmentCliManifest.serializer().descriptor),
            ) else failure
            reportFailure("CLI manifest request to $endpoint failed: ${cause.safeClientAgentCause()}")
            ManifestFetchOutcome.TransportError
        }
    }

    private suspend fun recordAttempt(sha256: String): GuardAttemptOutcome {
        val fs = SystemCoroutineFileSystem
        val now = nowEpochMillis()
        when (val read = readCurrentGuard()) {
            is GuardReadResult.Present -> {
                val previous = read.attempt
                val cooldown = if (!previous.completed) InterruptedCooldownMillis else CooldownMillis
                val elapsed = now - previous.attemptedAtEpochMs
                if (previous.backendUrl == backend.httpBaseUrl &&
                    previous.targetSha256 == sha256 &&
                    elapsed in 0 until cooldown
                ) {
                    val label = if (previous.completed) "10 minutes" else "${InterruptedCooldownMillis / 1000} seconds (interrupted)"
                    UpdateLogger.warn { "Skipping daemon auto-update to $sha256: already attempted within $label" }
                    return GuardAttemptOutcome.Cooldown(
                        guardKind = if (previous.completed) "completed_cooldown" else "interrupted_cooldown",
                        remainingMs = (cooldown - elapsed).coerceAtLeast(0L),
                    )
                }
            }
            is GuardReadResult.Corrupt -> {
                reportFailure(
                    "Auto-update cooldown guard $guardPath is corrupt and will be replaced: ${read.cause.safeClientAgentCause()}",
                )
            }
            is GuardReadResult.IoFailure -> {
                reportFailure("Could not read auto-update cooldown guard $guardPath: ${read.cause.safeClientAgentCause()}")
                return GuardAttemptOutcome.IoFailure
            }
            GuardReadResult.Missing -> {
                isBlockedByLegacyGuard(sha256, now)?.let { return it }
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
            GuardAttemptOutcome.Recorded(now)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            reportFailure("Could not maintain auto-update cooldown guard $guardPath: ${failure.safeClientAgentCause()}")
            GuardAttemptOutcome.WriteFailure
        }
    }

    private suspend fun isBlockedByLegacyGuard(sha256: String, now: Long): GuardAttemptOutcome.Cooldown? {
        for (legacyPath in legacyGuardPaths) {
            when (val read = readLegacyGuard(legacyPath)) {
                GuardReadResult.Missing -> Unit
                is GuardReadResult.Present -> {
                    val legacy = read.attempt
                    val cooldown = if (!legacy.completed) InterruptedCooldownMillis else CooldownMillis
                    val elapsed = now - legacy.attemptedAtEpochMs
                    if (legacy.backendOriginHash == legacyBackendOriginHash &&
                        legacy.targetSha256 == sha256 &&
                        elapsed in 0 until cooldown
                    ) {
                        val label = if (legacy.completed) "10 minutes" else "${InterruptedCooldownMillis / 1000} seconds (interrupted)"
                        UpdateLogger.warn {
                            "Skipping daemon auto-update to $sha256: already attempted within $label (inherited from legacy guard $legacyPath)"
                        }
                        return GuardAttemptOutcome.Cooldown(
                            guardKind = if (legacy.completed) "legacy_completed_cooldown" else "legacy_interrupted_cooldown",
                            remainingMs = (cooldown - elapsed).coerceAtLeast(0L),
                        )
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
        return null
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
        /**
         * Only embedded callers still use the ambient environment.
         * @param env Returns null for missing variables.
         * @param homeDirectory Returns null when the home directory is unavailable.
         * @return Null for an opted-out or unmanaged process.
         */
        fun librarySource(
            env: (String) -> String?,
            osPlatform: OsPlatform = currentOsPlatform(),
            homeDirectory: () -> Path? = ::userHomeDirectory,
        ): DaemonUpdateSource? {
            if (env("KODEX_NO_AUTO_UPDATE") == "1") return null
            return DaemonUpdateSource(
                env("KODEX_LAUNCHER_BIN")?.takeIf(String::isNotBlank) ?: return null,
                env("KODEX_CORE_SHA256")?.takeIf(Sha256::matches) ?: return null,
                currentLauncherTarget() ?: return null,
                DaemonCache.resolve(env, osPlatform, homeDirectory) ?: return null,
            )
        }

        /**
         * @param env Returns null for missing variables; consulted only by the default library source.
         * @param source The admitted launcher, or null to disable automatic updates.
         * @return Null only if no source was supplied or resolved.
         */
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
            source: DaemonUpdateSource? = librarySource(env),
        ): ClientAgentAutoUpdater? {
            if (source == null) return null
            val backend = validateBackendEndpoint(backendUrl, allowInsecureLoopback, stripAgentConnectSuffix = true)
            val effectiveAllowInsecureLoopback = allowInsecureLoopback && !backend.isSecure
            return ClientAgentAutoUpdater(
                backend = backend,
                allowInsecureLoopback = effectiveAllowInsecureLoopback,
                http = http,
                target = source.target,
                currentSha256 = source.sha256,
                launcherBin = source.launcher,
                pairedLaunch = source.pairedLaunch,
                cacheDir = source.cache.root,
                legacyGuardPaths = source.cache.legacyGuards,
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

internal class LauncherUpdateResult(val exitCode: Int, private val stdout: String) {
    fun matches(sha256: String): Boolean =
        exitCode == 0 && LauncherOutput.matchEntire(stdout)?.groupValues?.get(1) == sha256
}

@OptIn(NativeProcessAdapterApi::class)
internal suspend fun runLauncherUpdate(command: ProcessCommand): LauncherUpdateResult = coroutineScope {
    ProcessClient().use { client ->
        val process = client.start(command)
        try {
            process.stdin.close()
            val stderr = launch {
                val discard = Buffer()
                while (process.stderr.readAtMostTo(discard, 4096L) != -1L) discard.skip(discard.size)
            }
            val stdout = Buffer()
            while (process.stdout.readAtMostTo(stdout, 1024) != -1L) {
                check(stdout.size <= 1024) { "Launcher receipt exceeded 1024 bytes." }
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
            LauncherUpdateResult(exitCode, stdout.readByteArray().decodeToString(throwOnInvalidSequence = true))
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
internal val Sha256 = Regex("[0-9a-f]{64}")
private val ReleaseVersion = Regex("[0-9A-Za-z][0-9A-Za-z._-]{0,63}")
private val LauncherOutput = Regex("""${ReleaseVersion.pattern} ([0-9a-f]{64})(?:\r?\n)?""")
internal const val LegacyGuardFileName = "daemon-auto-update-guard.json"
private const val MaxGuardBytes = 16L * 1024
private const val MaxManifestBytes = 64L * 1024
private const val MaxCoreBytes = 256L * 1024 * 1024
private const val ManifestTimeoutMillis = 5_000L
private const val LauncherTimeoutMillis = 120_000L
private const val CacheLookupTimeoutMillis = 5_000L
private const val CooldownMillis = 10 * 60_000L
private const val InterruptedCooldownMillis = 15_000L
