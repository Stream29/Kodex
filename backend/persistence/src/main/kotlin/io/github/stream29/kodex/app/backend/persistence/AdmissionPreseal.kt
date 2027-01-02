@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.auth.PresealBootstrapAnchorTracker
import io.github.stream29.kodex.auth.PresealCommitWindowCoordinator
import io.github.stream29.kodex.auth.verifyPresealNoSymlinkDirectoryChain
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val presealLogger = KotlinLogging.logger {}

private const val MaxPresealDirectiveBytes: Int = 16 * 1024
private const val MaxPresealStateBytes: Int = 16 * 1024
private const val PresealSchemaVersion: Int = 1
private val ValidPresealOpIdPattern: Regex = Regex("^[A-Za-z0-9._:/-]{1,128}$")
private val ValidSha256HexPattern: Regex = Regex("^[0-9a-f]{64}$")
private val ValidImageDigestPattern: Regex = Regex("^(sha256:)?[0-9a-fA-F]{64}$")
private val ValidSafeLabelPattern: Regex = Regex("^[A-Za-z0-9._:/ -]{1,128}$")
private val ValidSafeProjectionDirPattern: Regex = Regex("^\\.{2}[A-Za-z0-9._-]{1,128}$")

private val PresealStrictJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = false
    isLenient = false
}

/** Category of admitted work tracked by [AdmissionPresealController] for pre-seal join. */
public enum class PresealInFlightKind {
    HttpBusiness,
    HttpSseStream,
    BackgroundDispatch,
}

/**
 * Non-retryable admission rejection thrown when pre-seal has withdrawn new business admission.
 *
 * Unlike [io.github.stream29.kodex.utils.coroutines.StorageHandoff] (primary PG `KD426`),
 * this originates at the local entry owner before or during in-flight admission handoff.
 */
public class AdmissionPresealedException(
    public val operationNotStarted: Boolean = true,
) : IllegalStateException("Business admission is pre-sealed for upgrade.")

/** Authorized H3 / maintenance directive action (`HU39` §5 L50). */
@Serializable
public enum class PresealDirectiveAction {
    @SerialName("idle")
    Idle,

    @SerialName("preseal")
    Preseal,

    @SerialName("revoke")
    Revoke,
}

/**
 * Read-only ConfigMap directory-projected H3 / maintenance directive schema
 * (`--preseal-file` / `KODEX_PRESEAL_FILE`, `HU39` §5 L50).
 *
 * All core order fields are validated strictly (unknown fields are rejected fail-closed).
 */
@Serializable
public data class PresealDirectiveDocument(
    @SerialName("schema_version") public val schemaVersion: Int = PresealSchemaVersion,
    @SerialName("operation_id") public val operationId: String,
    @SerialName("plan_sha256") public val planSha256: String,
    public val generation: Long,
    public val role: String,
    public val action: PresealDirectiveAction,
    @SerialName("expected_source_version") public val expectedSourceVersion: String,
    @SerialName("image_digest") public val imageDigest: String? = null,
    @SerialName("artifact_sha256") public val artifactSha256: String? = null,
    @SerialName("target_version") public val targetVersion: String? = null,
    @SerialName("reversible_from_generation") public val reversibleFromGeneration: Long? = null,
    public val reason: String? = null,
)

/**
 * Locally persisted highest-generation withdrawal state written atomically (`fsync` + `ATOMIC_MOVE`
 * + parent directory `fsync`) on disk `emptyDir` (`--preseal-state-file` / `KODEX_PRESEAL_STATE_FILE`).
 */
@Serializable
public data class PresealDurableState(
    @SerialName("schema_version") public val schemaVersion: Int = PresealSchemaVersion,
    public val role: String,
    @SerialName("app_version") public val appVersion: String,
    @SerialName("highest_generation") public val highestGeneration: Long,
    @SerialName("operation_id") public val operationId: String,
    @SerialName("plan_sha256") public val planSha256: String,
    @SerialName("last_action") public val lastAction: PresealDirectiveAction,
    public val sealed: Boolean,
    @SerialName("image_digest") public val imageDigest: String? = null,
    @SerialName("artifact_sha256") public val artifactSha256: String? = null,
    @SerialName("target_version") public val targetVersion: String? = null,
    public val reason: String? = null,
    @SerialName("sealed_at_epoch_ms") public val sealedAtEpochMs: Long? = null,
    @SerialName("updated_at_epoch_ms") public val updatedAtEpochMs: Long,
)

/**
 * One-time trusted bootstrap anchor proving a clean first initialization (distinct from a lost or
 * wiped durable state volume on restart). Verified strictly against the directive and pinned image
 * digest, persisted into [PresealDurableState], and atomically deleted before admission opens.
 */
@Serializable
public data class PresealBootstrapAnchor(
    @SerialName("schema_version") public val schemaVersion: Int = PresealSchemaVersion,
    public val role: String,
    @SerialName("app_version") public val appVersion: String,
    public val generation: Long,
    @SerialName("operation_id") public val operationId: String,
    @SerialName("plan_sha256") public val planSha256: String,
    @SerialName("image_digest") public val imageDigest: String,
    @SerialName("artifact_sha256") public val artifactSha256: String? = null,
)

/**
 * Secret-free diagnostic and H3 observer status snapshot for one API or Admin entry owner.
 *
 * Explicitly separates:
 * - [businessAdmissionDrained]: local withdrawal persisted + close-door callbacks finished +
 *   zero tracked business/SSE/background in-flight + zero unknown external effects + no join timeout.
 * - [environmentChannelsClear]: environment call/detach counts observed cleanly (non-null) with
 *   zero pending environment calls, zero active detach settlements, and zero unknown environment
 *   cleanup/replacement effects (does NOT force valid live WebSocket settlement channels to drop to
 *   zero during pre-seal).
 */
@Serializable
public data class PresealStatusSnapshot(
    @SerialName("process_instance_id") public val processInstanceId: String,
    public val role: String,
    public val version: String,
    public val configured: Boolean = false,
    public val sealed: Boolean,
    @SerialName("fail_closed") public val failClosed: Boolean = false,
    @SerialName("state_persisted") public val statePersisted: Boolean = false,
    @SerialName("diagnostic_code") public val diagnosticCode: String? = null,
    @SerialName("operation_id") public val operationId: String? = null,
    @SerialName("plan_sha256") public val planSha256: String? = null,
    @SerialName("directive_generation") public val directiveGeneration: Long? = null,
    @SerialName("persisted_highest_generation") public val persistedHighestGeneration: Long? = null,
    @SerialName("directive_action") public val directiveAction: String? = null,
    public val reason: String? = null,
    @SerialName("target_version") public val targetVersion: String? = null,
    @SerialName("on_sealed_callbacks_completed") public val onSealedCallbacksCompleted: Boolean = false,
    @SerialName("in_flight_http") public val inFlightHttp: Int = 0,
    @SerialName("in_flight_sse") public val inFlightSse: Int = 0,
    @SerialName("in_flight_background") public val inFlightBackground: Int = 0,
    @SerialName("in_flight_total") public val inFlightTotal: Int = 0,
    @SerialName("unknown_external_effects") public val unknownExternalEffects: Int = 0,
    @SerialName("unknown_environment_effects") public val unknownEnvironmentEffects: Int = 0,
    @SerialName("join_timed_out") public val joinTimedOut: Boolean = false,
    @SerialName("business_admission_drained") public val businessAdmissionDrained: Boolean = false,
    @SerialName("live_environment_sessions") public val liveEnvironmentSessions: Int? = null,
    @SerialName("pending_environment_calls") public val pendingEnvironmentCalls: Int? = null,
    @SerialName("detaching_environment_sessions") public val detachingEnvironmentSessions: Int? = null,
    @SerialName("environment_channels_clear") public val environmentChannelsClear: Boolean = false,
    @SerialName("sealed_at_epoch_ms") public val sealedAtEpochMs: Long? = null,
    @SerialName("updated_at_epoch_ms") public val updatedAtEpochMs: Long = 0L,
)

/** One-shot in-flight admission lease released when an admitted operation exits. */
public interface PresealLease : AutoCloseable {
    public override fun close()
}

/**
 * Validates an optional pre-seal file path in server configuration:
 * - Rejects explicit blank strings, leading/trailing whitespace, control characters, backslashes,
 *   relative paths, empty segments (`//`), and `.` / `..` traversal components.
 */
public fun validatePresealFilePath(path: String?, optionName: String) {
    if (path == null) return
    require(
        path.isNotBlank() &&
            path == path.trim() &&
            path.none { it <= '\u001F' || it == '\u007F' || it in '\u0080'..'\u009F' } &&
            '\\' !in path &&
            !path.contains("//"),
    ) {
        "$optionName must be a clean absolute POSIX path without whitespace padding, control characters, or empty segments."
    }
    val parsed = try {
        Path.of(path)
    } catch (failure: Exception) {
        throw IllegalArgumentException("$optionName is not a valid filesystem path.", failure)
    }
    require(parsed.isAbsolute && parsed.fileName != null) {
        "$optionName must be an absolute file path."
    }
    val rawSegments = path.split('/').drop(1)
    require(rawSegments.isNotEmpty() && rawSegments.none { it.isEmpty() || it == "." || it == ".." }) {
        "$optionName must not contain '.' or '..' traversal segments."
    }
}

/** Validates an optional pinned image digest / artifact SHA-256 (`sha256:<64hex>` or `<64hex>`). */
public fun validatePresealImageDigest(digest: String?, optionName: String) {
    if (digest == null) return
    require(
        digest.isNotBlank() &&
            digest == digest.trim() &&
            ValidImageDigestPattern.matches(digest),
    ) {
        "$optionName must be a canonical SHA-256 digest ('sha256:<64hex>' or '<64hex>')."
    }
}

/**
 * Enforces joint configuration and read/write path isolation for pre-seal files (`P1-1`, `P2-1`):
 * - If [directivePath] is configured, BOTH [statePath] (durable disk `emptyDir`) AND [imageDigest]
 *   (trusted image/artifact identity) MUST be configured.
 * - [statePath], [statusPath], [imageDigest], or [bootstrapAnchorPath] cannot be configured without
 *   [directivePath].
 * - All configured paths must be pairwise distinct, and writable paths ([statePath], [statusPath],
 *   [bootstrapAnchorPath]) must live in directories strictly separate from the read-only
 *   [directivePath] directory.
 */
public fun validatePresealConfiguration(
    directivePath: String?,
    statePath: String?,
    statusPath: String?,
    imageDigest: String? = null,
    bootstrapAnchorPath: String? = null,
) {
    validatePresealFilePath(directivePath, "--preseal-file / KODEX_PRESEAL_FILE")
    validatePresealFilePath(statePath, "--preseal-state-file / KODEX_PRESEAL_STATE_FILE")
    validatePresealFilePath(statusPath, "--preseal-status-file / KODEX_PRESEAL_STATUS_FILE")
    validatePresealFilePath(bootstrapAnchorPath, "--preseal-bootstrap-file / KODEX_PRESEAL_BOOTSTRAP_FILE")
    validatePresealImageDigest(imageDigest, "--preseal-image-digest / KODEX_PRESEAL_IMAGE_DIGEST")

    if (directivePath != null) {
        require(statePath != null) {
            "--preseal-state-file / KODEX_PRESEAL_STATE_FILE is required whenever --preseal-file is configured."
        }
        require(imageDigest != null) {
            "--preseal-image-digest / KODEX_PRESEAL_IMAGE_DIGEST is required whenever --preseal-file is configured."
        }
    } else {
        require(statePath == null) {
            "--preseal-state-file / KODEX_PRESEAL_STATE_FILE requires --preseal-file to be configured."
        }
        require(statusPath == null) {
            "--preseal-status-file / KODEX_PRESEAL_STATUS_FILE requires --preseal-file to be configured."
        }
        require(imageDigest == null) {
            "--preseal-image-digest / KODEX_PRESEAL_IMAGE_DIGEST requires --preseal-file to be configured."
        }
        require(bootstrapAnchorPath == null) {
            "--preseal-bootstrap-file / KODEX_PRESEAL_BOOTSTRAP_FILE requires --preseal-file to be configured."
        }
        return
    }

    val d = Path.of(directivePath)
    val s = Path.of(statePath)
    val st = statusPath?.let(Path::of)
    val boot = bootstrapAnchorPath?.let(Path::of)

    require(d != s) { "Pre-seal directive file and durable state file must not be the same path." }
    require(d.parent != s.parent) {
        "Pre-seal durable state file must live in a writable directory separate from the read-only directive directory."
    }
    if (st != null) {
        require(d != st && s != st) {
            "Pre-seal status file must not alias the directive file or durable state file."
        }
        require(d.parent != st.parent) {
            "Pre-seal status file must live in a writable directory separate from the read-only directive directory."
        }
    }
    if (boot != null) {
        require(d != boot && s != boot && st != boot) {
            "Pre-seal bootstrap anchor file must not alias directive, durable state, or status files."
        }
        require(d.parent != boot.parent) {
            "Pre-seal bootstrap anchor file must live in a writable directory separate from the read-only directive directory."
        }
    }
}

/**
 * Persistent, restart-safe new-business admission pre-seal owner and in-flight join tracker
 * for `0.23.10` Cloud API and Admin entry owners (`V0240M38` §4 L26, `HU39` §5 L50).
 *
 * Guarantees:
 * - Jointly verifies the read-only ConfigMap directory-projected directive and local durable
 *   highest-generation disk `emptyDir` state before opening admission at startup and on every poll.
 * - Atomically persists highest generation and withdrawal state (`fsync` temp + `ATOMIC_MOVE` +
 *   parent-directory `fsync`) before emitting receipts.
 * - Fails closed (refusing admission without auto-reopening) on missing/corrupt/lagging/conflicting
 *   directives, digest/role/version mismatches, symlink escapes, or volume I/O errors.
 * - Reopens admission ONLY on an explicit same-operation `revoke` directive with a strictly higher
 *   generation matching `reversible_from_generation`, persisted atomically before reopening.
 * - Tracks close-door callbacks, in-flight business/SSE/background leases, unknown external
 *   effects, join timeouts, and separate environment-channel settlement telemetry.
 */
public class AdmissionPresealController(
    private val role: String,
    private val appVersion: String,
    markerFilePath: String? = null,
    stateFilePath: String? = null,
    statusFilePath: String? = null,
    expectedImageDigest: String? = null,
    bootstrapAnchorFilePath: String? = null,
    private val pollInterval: Duration = DefaultPollInterval,
    private val clock: Clock = Clock.System,
    private val liveEnvironmentSessionsProvider: (() -> Int?)? = null,
    private val pendingEnvironmentCallsProvider: (() -> Int?)? = null,
    private val detachingEnvironmentSessionsProvider: (() -> Int?)? = null,
) : AutoCloseable {
    init {
        require(role.isNotBlank()) { "Pre-seal role must not be blank." }
        require(appVersion.isNotBlank()) { "Pre-seal appVersion must not be blank." }
        require(pollInterval.isPositive() && pollInterval.isFinite()) {
            "Pre-seal pollInterval must be positive and finite."
        }
        validatePresealConfiguration(
            directivePath = markerFilePath,
            statePath = stateFilePath,
            statusPath = statusFilePath,
            imageDigest = expectedImageDigest,
            bootstrapAnchorPath = bootstrapAnchorFilePath,
        )
    }

    public val processInstanceId: String = UUID.randomUUID().toString()

    private val directivePath: Path? = markerFilePath?.let(Path::of)
    private val durableStatePath: Path? = stateFilePath?.let(Path::of)
    private val statusPath: Path? = statusFilePath?.let(Path::of)
    private val bootstrapAnchorPath: Path? = bootstrapAnchorFilePath?.let(Path::of)
    private val expectedDigestNormalized: String? = expectedImageDigest?.let(::normalizeDigest)

    public val isConfigured: Boolean get() = directivePath != null

    private val lock = Any()
    private val diskEvalLock = Any()
    private val statusWriteLock = Any()

    // In configured mode, start closed until evaluateInitialMarker() verifies directive + durable state.
    private val admissionGate = PresealCommitWindowCoordinator(
        lock = lock,
        initialSealed = directivePath != null,
    )
    private val bootstrapAnchorTracker = PresealBootstrapAnchorTracker(
        onError = { failure ->
            presealLogger.error(failure) {
                "Failed to consume one-time pre-seal bootstrap anchor for role=$role."
            }
        },
    )

    private var failClosedFlag: Boolean = directivePath != null
    private var statePersistedFlag: Boolean = false
    private var diagnosticCode: String? = if (directivePath != null) "initial_verification_pending" else null

    private var persistedState: PresealDurableState? = null
    private var latestDirectiveGeneration: Long? = null
    private var latestDirectiveAction: PresealDirectiveAction? = null
    private var operationId: String? = null
    private var planSha256: String? = null
    private var targetVersion: String? = null
    private var reason: String? = null
    private var sealedAtEpochMs: Long? = null

    private var sealedEpoch: Long = 0L
    private var pendingOnSealedCallbacks: Int = 0
    private var onSealedCallbackFailed: Boolean = false
    private var onSealedCallbacksCompleted: Boolean = false

    private var inFlightHttp: Int = 0
    private var inFlightSse: Int = 0
    private var inFlightBackground: Int = 0
    private var unknownExternalEffects: Int = 0
    private var unknownEnvironmentEffects: Int = 0
    private var joinTimedOut: Boolean = false

    private var drainedDeferred: CompletableDeferred<Unit> = CompletableDeferred()
    private val onSealedListeners = ArrayList<() -> Unit>()
    private val onReopenedListeners = ArrayList<() -> Unit>()
    private val onCommitWindowDrainTimeoutListeners = ArrayList<() -> Boolean>()
    private val statusFlushTrigger = Channel<Unit>(Channel.CONFLATED)
    private var watcherJob: Job? = null
    private var statusWriterJob: Job? = null

    private var lastObservedStamp: DirectiveFileStamp? = null
    private var lastObservedStateStamp: FileStamp? = null
    private var lastWrittenEnvObservation: EnvObservation? = null
    private var initialEvaluationAttempted: Boolean = false

    /**
     * Unified business admission withdrawal state (single atomic `PresealAdmissionPhase != Open`,
     * `P1-5 D1`): all ordinary HTTP/2 streams, logins, SSE, WebSocket upgrades, and background
     * dispatches stop at the exact same instant as [withAdmissionGate] with zero transition gap.
     */
    public val isSealed: Boolean get() = admissionGate.isAdmissionClosed

    /**
     * Executes [block] under this controller's authoritative admission lock with the exact current
     * admission-closed state (`PresealAdmissionPhase != Open`), providing a single linearizable
     * mutex boundary with admission owners (e.g., WebSocket admission and SSE write-wait dispatch).
     */
    public fun <T> withAdmissionGate(block: (sealed: Boolean) -> T): T =
        admissionGate.withAdmissionGate(block)

    /**
     * Executes [block] under this controller's lock observing the finalized `sealedFlag` (used
     * exclusively by a handshake already holding an active commit window before `sealedFlag` flips).
     */
    public fun <T> withSealedStateLock(block: (sealed: Boolean) -> T): T =
        admissionGate.withSealedStateLock(block)

    /**
     * Enters a short bounded commit window if pre-seal is neither active nor pending (`P1-5`).
     * While at least one commit window is active, pre-seal transitions wait (bounded) before
     * flipping `sealedFlag` to `true`, preventing mid-commit PG/Redis/Live split-brain.
     */
    public fun tryEnterCommitWindow(): Boolean = admissionGate.tryEnterCommitWindow()

    /** Releases a previously entered commit window and wakes any waiting pre-seal transition. */
    public fun exitCommitWindow() {
        admissionGate.exitCommitWindow()
    }

    private fun drainActiveCommitWindowsBeforeSealing(): Boolean =
        admissionGate.drainActiveCommitWindowsBeforeSealing {
            if (drainedDeferred.isCompleted) {
                drainedDeferred = CompletableDeferred()
            }
        }

    /**
     * Synchronously evaluates the configured directive projection and local durable state file.
     * MUST be called before binding HTTP listeners so restarts while sealed (or with corrupt/lagging
     * volumes) never admit new business requests.
     */
    public fun evaluateInitialMarker(): PresealCheckOutcome {
        if (directivePath == null) {
            val outcome = synchronized(lock) {
                admissionGate.setSealedLocked(false)
                failClosedFlag = false
                statePersistedFlag = false
                diagnosticCode = null
                PresealCheckOutcome.Open
            }
            return outcome
        }
        return synchronized(diskEvalLock) {
            val isFirstAttempt = !initialEvaluationAttempted
            initialEvaluationAttempted = true
            refreshFromDiskSync(initial = isFirstAttempt)
        }
    }

    /**
     * Synchronously refreshes the directive projection and durable state file without re-entering
     * one-time cold-boot initialization (`initial = false`).
     */
    public fun refreshMarkerSync(): PresealCheckOutcome {
        if (directivePath == null) return PresealCheckOutcome.Open
        return refreshFromDiskSync(initial = false)
    }

    /**
     * Starts background polling of the directive projection and durable state file, plus async
     * status-file flushing. Polling uses low-cost file-stat checks and does not require pod restart
     * or L7 proxy reload.
     */
    public fun startWatcher(scope: CoroutineScope) {
        if (directivePath == null && statusPath == null) return
        synchronized(lock) {
            if (admissionGate.isClosedLocked) return
            if (statusPath != null && statusWriterJob == null) {
                statusWriterJob = scope.launch(Dispatchers.IO + CoroutineName("kodex-preseal-status-writer-$role")) {
                    for (ignored in statusFlushTrigger) {
                        writeStatusFileBestEffort()
                    }
                }
            }
            if (directivePath != null && watcherJob == null) {
                watcherJob = scope.launch(Dispatchers.IO + CoroutineName("kodex-preseal-watcher-$role")) {
                    while (isActive) {
                        kotlinx.coroutines.delay(pollInterval)
                        try {
                            refreshFromDiskSync(initial = false)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            presealLogger.error(failure) {
                                "Unexpected error while polling pre-seal state for role=$role; failing closed."
                            }
                            applyFailClosed("watcher_unexpected_error")
                        }
                    }
                }
            }
        }
        triggerStatusFlush()
    }

    /**
     * Registers a callback invoked when pre-seal closes admission (or immediately if already sealed).
     * Callbacks are tracked so [businessAdmissionDrained] and [awaitInFlightZero] cannot report
     * completion until all close-door callbacks have finished cleanly.
     */
    public fun registerOnSealed(listener: () -> Unit) {
        val (runNow, epoch) = synchronized(lock) {
            onSealedListeners.add(listener)
            if (admissionGate.isSealedFlag) {
                pendingOnSealedCallbacks++
                onSealedCallbacksCompleted = false
                true to sealedEpoch
            } else {
                false to sealedEpoch
            }
        }
        if (runNow) {
            runTrackedOnSealedCallbacks(listOf(listener), epoch)
        }
    }

    /**
     * Registers a callback invoked when an authorized same-operation higher-generation `revoke`
     * directive lifts a reversible pre-seal after durable persistence confirms the new generation.
     */
    public fun registerOnReopened(listener: () -> Unit) {
        synchronized(lock) {
            onReopenedListeners.add(listener)
        }
    }

    /**
     * Registers a callback invoked when waiting for active handshake commit windows times out,
     * strictly BEFORE transitioning `PresealPending -> Sealed` (`P1-5 D2`), so the environment host
     * can fence unsent claims, transition distributed Redis handshake locks `active:<token>` ->
     * `aborted:<token>`, and wait bounded grace before fail-closed finalizes. Returning `false`
     * indicates unconfirmed lock abort or unsettled reservations and marks unknown environment effect.
     */
    public fun registerOnCommitWindowDrainTimeout(listener: () -> Boolean) {
        synchronized(lock) {
            onCommitWindowDrainTimeoutListeners.add(listener)
        }
    }

    private val hasUnconfirmedFenceChecks: MutableList<() -> Boolean> = mutableListOf()

    /**
     * Registers a non-blocking check for process-level unconfirmed handshake fence ledgers (`P1-5 D2`).
     * Consulted on EVERY `Sealed` transition (even when `activeCommitWindows == 0`), steady-state
     * poll skipping, and every reversible `Revoke` reopen gate.
     */
    public fun registerHasUnconfirmedFencesCheck(check: () -> Boolean) {
        synchronized(lock) {
            hasUnconfirmedFenceChecks.add(check)
        }
    }

    private fun hasUnconfirmedFences(): Boolean {
        val checks = synchronized(lock) { hasUnconfirmedFenceChecks.toList() }
        for (check in checks) {
            val pending = try {
                check()
            } catch (failure: Throwable) {
                presealLogger.error(failure) {
                    "Pre-seal unconfirmed-fence check threw for role=$role; treating fence as unconfirmed."
                }
                true
            }
            if (pending) return true
        }
        return false
    }

    private fun ensureAllHandshakeFencesConfirmed(forceReconcile: Boolean): Boolean {
        if (!forceReconcile && !hasUnconfirmedFences()) return true
        val reconciled = runCommitWindowDrainTimeoutListeners()
        return reconciled && !hasUnconfirmedFences()
    }

    private fun runCommitWindowDrainTimeoutListeners(): Boolean {
        val listeners = synchronized(lock) { onCommitWindowDrainTimeoutListeners.toList() }
        var allConfirmed = true
        for (listener in listeners) {
            val confirmed = try {
                listener()
            } catch (failure: Throwable) {
                presealLogger.error(failure) {
                    "Pre-seal commit-window drain timeout listener threw for role=$role; marking unsettled."
                }
                recordUnknownEnvironmentEffect("commit_window_timeout_revoke_failed")
                false
            }
            if (!confirmed) {
                allConfirmed = false
                recordUnknownEnvironmentEffect("preseal_reserved_publish_unsettled")
            }
        }
        return allConfirmed
    }

    /**
     * Atomically checks [isSealed] (`sealedFlag || presealPending`) and registers one in-flight
     * operation lease under the same lock (`P1-5 D`). Returns `null` when admission is closed
     * (sealed, preseal-pending, fail-closed, or closed).
     */
    public fun tryEnter(kind: PresealInFlightKind): PresealLease? {
        if (!admissionGate.canEnterInFlightFast()) return null
        val lease = synchronized(lock) {
            if (!admissionGate.canEnterInFlightLocked()) return null
            when (kind) {
                PresealInFlightKind.HttpBusiness -> inFlightHttp++
                PresealInFlightKind.HttpSseStream -> inFlightSse++
                PresealInFlightKind.BackgroundDispatch -> inFlightBackground++
            }
            LeaseImpl(kind)
        }
        return lease
    }

    /**
     * Records an external side effect whose persistence or remote outcome could not be confirmed
     * (e.g., OAuth token refresh remote exchange succeeded but DB persist failed, or an already
     * accepted hook/push item could not be settled). Blocks [PresealStatusSnapshot.businessAdmissionDrained].
     */
    public fun recordUnknownExternalEffect(code: String) {
        val safeCode = sanitizeDiagnosticCode(code)
        synchronized(lock) {
            unknownExternalEffects++
            if (diagnosticCode == null) {
                diagnosticCode = safeCode
            }
            if (drainedDeferred.isCompleted) {
                drainedDeferred = CompletableDeferred()
            }
        }
        presealLogger.error {
            "Recorded unknown external effect during pre-seal role=$role code=$safeCode " +
                "processInstanceId=$processInstanceId"
        }
        triggerStatusFlush()
    }

    /**
     * Records an unconfirmed environment channel detach/cleanup or post-PG replacement failure.
     * Blocks both [PresealStatusSnapshot.environmentChannelsClear] and
     * [PresealStatusSnapshot.businessAdmissionDrained] so unknown cleanup never reports as clear.
     */
    public fun recordUnknownEnvironmentEffect(code: String) {
        val safeCode = sanitizeDiagnosticCode(code)
        synchronized(lock) {
            unknownEnvironmentEffects++
            unknownExternalEffects++
            if (diagnosticCode == null) {
                diagnosticCode = safeCode
            }
            if (drainedDeferred.isCompleted) {
                drainedDeferred = CompletableDeferred()
            }
        }
        presealLogger.error {
            "Recorded unknown environment settlement effect role=$role code=$safeCode " +
                "processInstanceId=$processInstanceId"
        }
        triggerStatusFlush()
    }

    /**
     * Notifies the pre-seal status writer that environment session, pending-call, or detach counts
     * changed so the on-disk status file reflects current `environment_channels_clear` promptly.
     */
    public fun notifyEnvironmentStateChanged() {
        triggerStatusFlush()
    }

    /**
     * Records that a bounded shutdown/pre-seal in-flight join timed out before reaching zero.
     * Prevents the status snapshot from claiming [PresealStatusSnapshot.businessAdmissionDrained].
     */
    public fun recordJoinTimeout() {
        val firstTimeout = synchronized(lock) {
            val wasTimedOut = joinTimedOut
            joinTimedOut = true
            if (diagnosticCode == null) {
                diagnosticCode = "in_flight_join_timeout"
            }
            if (drainedDeferred.isCompleted) {
                drainedDeferred = CompletableDeferred()
            }
            !wasTimedOut
        }
        if (firstTimeout) {
            presealLogger.error {
                "Pre-seal in-flight join timed out for role=$role processInstanceId=$processInstanceId"
            }
        }
        writeStatusFileBestEffort()
    }

    /**
     * Suspends until pre-seal has persisted state, completed all close-door callbacks, drained all
     * tracked in-flight leases to zero, and has zero unknown external effects (or until [timeout]
     * elapses). Returns `true` ONLY when [PresealStatusSnapshot.businessAdmissionDrained] is proven.
     */
    public suspend fun awaitInFlightZero(timeout: Duration? = null): Boolean {
        val target = synchronized(lock) {
            if (!admissionGate.isAdmissionClosed) return false
            if (canCompleteBusinessDrainLocked()) {
                drainedDeferred.complete(Unit)
                return true
            }
            drainedDeferred
        }
        val completed = if (timeout == null) {
            target.await()
            true
        } else {
            withTimeoutOrNull(timeout) { target.await() } != null
        }
        val verified = completed && synchronized(lock) { canCompleteBusinessDrainLocked() }
        writeStatusFileBestEffort()
        return verified
    }

    /** Returns a secret-free point-in-time snapshot of pre-seal and join state. */
    public fun snapshot(): PresealStatusSnapshot {
        val liveEnv = safeReadEnvCount(liveEnvironmentSessionsProvider, "liveEnvironmentSessions")
        val pendingEnv = safeReadEnvCount(pendingEnvironmentCallsProvider, "pendingEnvironmentCalls")
        val detachingEnv = safeReadEnvCount(detachingEnvironmentSessionsProvider, "detachingEnvironmentSessions")
        val nowMs = clock.now().toEpochMilliseconds()
        return synchronized(lock) {
            val total = inFlightTotalLocked()
            val drained = canCompleteBusinessDrainLocked()
            val envClear = liveEnv != null &&
                pendingEnv == 0 &&
                detachingEnv == 0 &&
                unknownEnvironmentEffects == 0 &&
                !hasUnconfirmedFences()
            PresealStatusSnapshot(
                processInstanceId = processInstanceId,
                role = role,
                version = appVersion,
                configured = directivePath != null,
                sealed = admissionGate.isSealedFlag,
                failClosed = failClosedFlag,
                statePersisted = statePersistedFlag,
                diagnosticCode = diagnosticCode,
                operationId = operationId,
                planSha256 = planSha256,
                directiveGeneration = latestDirectiveGeneration,
                persistedHighestGeneration = persistedState?.highestGeneration,
                directiveAction = latestDirectiveAction?.wireName(),
                reason = reason,
                targetVersion = targetVersion,
                onSealedCallbacksCompleted = onSealedCallbacksCompleted,
                inFlightHttp = inFlightHttp,
                inFlightSse = inFlightSse,
                inFlightBackground = inFlightBackground,
                inFlightTotal = total,
                unknownExternalEffects = unknownExternalEffects,
                unknownEnvironmentEffects = unknownEnvironmentEffects,
                joinTimedOut = joinTimedOut,
                businessAdmissionDrained = drained,
                liveEnvironmentSessions = liveEnv,
                pendingEnvironmentCalls = pendingEnv,
                detachingEnvironmentSessions = detachingEnv,
                environmentChannelsClear = envClear,
                sealedAtEpochMs = sealedAtEpochMs,
                updatedAtEpochMs = nowMs,
            )
        }
    }

    /** Forces a synchronous status-file refresh on IO dispatcher. */
    public suspend fun flushStatusNow() {
        if (statusPath == null) return
        withContext(Dispatchers.IO) { writeStatusFileBestEffort() }
    }

    public override fun close() {
        val jobs = synchronized(lock) {
            if (admissionGate.isClosedLocked) return
            admissionGate.markClosedLocked()
            statusFlushTrigger.close()
            listOfNotNull(watcherJob, statusWriterJob).also {
                watcherJob = null
                statusWriterJob = null
            }
        }
        for (job in jobs) job.cancel()
        writeStatusFileBestEffort()
    }

    private fun release(kind: PresealInFlightKind) {
        val notifyDrain: Boolean
        val sealedNow: Boolean
        synchronized(lock) {
            when (kind) {
                PresealInFlightKind.HttpBusiness -> inFlightHttp = (inFlightHttp - 1).coerceAtLeast(0)
                PresealInFlightKind.HttpSseStream -> inFlightSse = (inFlightSse - 1).coerceAtLeast(0)
                PresealInFlightKind.BackgroundDispatch -> inFlightBackground = (inFlightBackground - 1).coerceAtLeast(0)
            }
            sealedNow = admissionGate.isSealedFlag
            notifyDrain = canCompleteBusinessDrainLocked()
            if (notifyDrain) {
                drainedDeferred.complete(Unit)
            }
        }
        if (sealedNow) {
            triggerStatusFlush()
        }
    }

    private fun inFlightTotalLocked(): Int = inFlightHttp + inFlightSse + inFlightBackground

    private fun canCompleteBusinessDrainLocked(): Boolean =
        admissionGate.isSealedFlag &&
            !admissionGate.isPresealPending &&
            !admissionGate.isFailClosedPendingFence &&
            admissionGate.activeCommitWindowsLocked == 0 &&
            !hasUnconfirmedFences() &&
            !failClosedFlag &&
            statePersistedFlag &&
            onSealedCallbacksCompleted &&
            !onSealedCallbackFailed &&
            pendingOnSealedCallbacks == 0 &&
            !joinTimedOut &&
            unknownExternalEffects == 0 &&
            unknownEnvironmentEffects == 0 &&
            inFlightTotalLocked() == 0

    private fun triggerStatusFlush() {
        if (statusPath == null) return
        statusFlushTrigger.trySend(Unit)
    }

    private fun refreshFromDiskSync(initial: Boolean): PresealCheckOutcome = synchronized(diskEvalLock) {
        val dPath = directivePath ?: return PresealCheckOutcome.Open
        val sPath = durableStatePath ?: return applyFailClosed("state_path_missing")

        // Verify canonical path and file-identity isolation at runtime (catches mount-level
        // directory aliasing, state/status same-target collisions, and hardlinks).
        if (!verifyRuntimePathIsolation(dPath, sPath, statusPath, bootstrapAnchorPath)) {
            return applyFailClosed("path_isolation_violated")
        }

        // Fast stat check on steady-state polls only when neither directive nor state changed
        // and we are not in a faulted/unverified state. Still refresh status if environment
        // settlement counts moved since the last written snapshot (P2-3).
        if (!initial) {
            val dStamp = readDirectiveStamp(dPath)
            val sStamp = readWritableFileStamp(sPath)
            val anchorStillPresent = isBootstrapAnchorPresent()
            val fencesPending = hasUnconfirmedFences()
            val canSkip = synchronized(lock) {
                !failClosedFlag &&
                    !admissionGate.isFailClosedPendingFence &&
                    !fencesPending &&
                    !anchorStillPresent &&
                    dStamp != null &&
                    sStamp != null &&
                    dStamp == lastObservedStamp &&
                    sStamp == lastObservedStateStamp
            }
            if (canSkip) {
                if (statusPath != null && hasEnvironmentObservationChanged()) {
                    writeStatusFileBestEffort()
                }
                return if (admissionGate.isSealedFlag) PresealCheckOutcome.Sealed else PresealCheckOutcome.Open
            }
        }

        // 1. Read & verify local durable highest-generation state file on writable emptyDir.
        // Content and cached file stamp come from the exact same verified NOFOLLOW_LINKS FD read.
        val diskStateResult = readDurableState(sPath)
        val priorInMemoryState = synchronized(lock) { persistedState }
        val diskState: PresealDurableState?
        val diskStateStamp: FileStamp?
        when (diskStateResult) {
            is StateReadResult.Present -> {
                if (priorInMemoryState != null && diskStateResult.state.highestGeneration < priorInMemoryState.highestGeneration) {
                    presealLogger.error {
                        "Local pre-seal state generation regressed on disk (disk=${diskStateResult.state.highestGeneration}, " +
                            "memory=${priorInMemoryState.highestGeneration}) for role=$role; failing closed."
                    }
                    return applyFailClosed("state_generation_regressed")
                }
                diskState = diskStateResult.state
                diskStateStamp = diskStateResult.stamp
            }
            is StateReadResult.Missing -> {
                if (priorInMemoryState != null) {
                    presealLogger.error {
                        "Local pre-seal state file disappeared after generation ${priorInMemoryState.highestGeneration} " +
                            "was persisted for role=$role; failing closed."
                    }
                    return applyFailClosed("state_file_disappeared")
                }
                diskState = null
                diskStateStamp = null
            }
            is StateReadResult.Failure -> {
                presealLogger.error {
                    "Pre-seal durable state verification failed for role=$role code=${diskStateResult.code}; failing closed."
                }
                return applyFailClosed(diskStateResult.code)
            }
        }

        val effectivePersisted = diskState ?: priorInMemoryState

        // 2. Read & verify ConfigMap-projected directive file from a single stable NOFOLLOW_LINKS
        // open; returned stamp belongs strictly to the exact bytes parsed (eliminates ..data race).
        val directiveResult = readDirective(dPath)
        val directive: PresealDirectiveDocument
        val observedDirectiveStamp: DirectiveFileStamp
        when (directiveResult) {
            is DirectiveReadResult.Present -> {
                directive = directiveResult.document
                observedDirectiveStamp = directiveResult.stamp
            }
            is DirectiveReadResult.Failure -> {
                presealLogger.error {
                    "Pre-seal directive verification failed for role=$role code=${directiveResult.code}; failing closed."
                }
                lastObservedStamp = null
                return applyFailClosed(directiveResult.code, preservedState = effectivePersisted)
            }
        }

        lastObservedStamp = observedDirectiveStamp
        lastObservedStateStamp = diskStateStamp

        // 3. Jointly reconcile directive with persisted highest generation.
        return reconcileDirectiveWithState(
            directive = directive,
            persisted = effectivePersisted,
            statePath = sPath,
            initial = initial,
        )
    }

    private fun hasEnvironmentObservationChanged(): Boolean {
        val current = currentEnvObservation()
        return synchronized(statusWriteLock) {
            current != lastWrittenEnvObservation
        }
    }

    private fun currentEnvObservation(): EnvObservation {
        val liveEnv = safeReadEnvCount(liveEnvironmentSessionsProvider, "liveEnvironmentSessions")
        val pendingEnv = safeReadEnvCount(pendingEnvironmentCallsProvider, "pendingEnvironmentCalls")
        val detachingEnv = safeReadEnvCount(detachingEnvironmentSessionsProvider, "detachingEnvironmentSessions")
        val unknownEnv = synchronized(lock) { unknownEnvironmentEffects }
        return EnvObservation(liveEnv, pendingEnv, detachingEnv, unknownEnv)
    }

    private fun reconcileDirectiveWithState(
        directive: PresealDirectiveDocument,
        persisted: PresealDurableState?,
        statePath: Path,
        initial: Boolean,
    ): PresealCheckOutcome {
        val nowMs = clock.now().toEpochMilliseconds()
        val normalizedImageDigest = directive.imageDigest?.let(::normalizeDigest)
        val normalizedArtifactSha = directive.artifactSha256?.let(::normalizeDigest)

        if (persisted == null) {
            // Missing durable state on disk: NEVER infer open from missing state + lagging 'idle'.
            // Fresh first initialization into 'idle' requires an explicit one-time trusted bootstrap
            // anchor matching directive + pinned image digest, atomically consumed on disk before opening.
            return when (directive.action) {
                PresealDirectiveAction.Idle -> {
                    if (!initial) {
                        presealLogger.error {
                            "Durable pre-seal state missing during runtime poll for role=$role; failing closed."
                        }
                        return applyFailClosed("state_missing_uninitialized", preservedDirective = directive)
                    }
                    val anchorPath = bootstrapAnchorPath
                    if (anchorPath == null) {
                        presealLogger.error {
                            "Durable pre-seal state file is missing on startup without a trusted bootstrap anchor " +
                                "(gen=${directive.generation}, op=${directive.operationId}) for role=$role; failing closed."
                        }
                        return applyFailClosed("state_missing_uninitialized", preservedDirective = directive)
                    }
                    val anchorResult = readBootstrapAnchor(anchorPath)
                    val anchor = when (anchorResult) {
                        is BootstrapAnchorReadResult.Present -> anchorResult.anchor
                        is BootstrapAnchorReadResult.Failure -> {
                            presealLogger.error {
                                "Pre-seal bootstrap anchor verification failed (code=${anchorResult.code}) " +
                                    "for role=$role; failing closed."
                            }
                            return applyFailClosed(anchorResult.code, preservedDirective = directive)
                        }
                    }
                    val trustedDigest = expectedDigestNormalized
                        ?: return applyFailClosed("expected_image_digest_missing", preservedDirective = directive)
                    val anchorMatches = anchor.generation == directive.generation &&
                        anchor.operationId == directive.operationId &&
                        anchor.planSha256 == directive.planSha256 &&
                        anchor.imageDigest == trustedDigest &&
                        matchesTrustedDigest(normalizedImageDigest, normalizedArtifactSha, trustedDigest) &&
                        (normalizedImageDigest == null || anchor.imageDigest == normalizedImageDigest) &&
                        anchor.artifactSha256 == normalizedArtifactSha
                    if (!anchorMatches) {
                        presealLogger.error {
                            "Pre-seal bootstrap anchor does not match initial idle directive or pinned image digest " +
                                "(anchorGen=${anchor.generation}, directiveGen=${directive.generation}) for role=$role; failing closed."
                        }
                        return applyFailClosed("bootstrap_anchor_mismatch", preservedDirective = directive)
                    }
                    val stateTargetError = verifyWritableParentAndOptionalRegularFile(statePath)
                    if (stateTargetError != null) {
                        presealLogger.error {
                            "Refusing initial idle bootstrap before anchor consumption ($stateTargetError) for role=$role."
                        }
                        return applyFailClosed("state_persist_failed", preservedDirective = directive)
                    }
                    // Consume the one-time bootstrap anchor atomically (delete + parent dir fsync) BEFORE
                    // persisting sealed=false so delete/fsync failure or crash never leaves a restartable
                    // open durable state alongside an unconsumed anchor (P1-1).
                    if (!consumeBootstrapAnchorAtomically(anchorPath)) {
                        presealLogger.error {
                            "Could not atomically consume one-time pre-seal bootstrap anchor for role=$role; failing closed."
                        }
                        return applyFailClosed(
                            code = "bootstrap_anchor_consume_failed",
                            preservedDirective = directive,
                        )
                    }
                    val newState = PresealDurableState(
                        role = role,
                        appVersion = appVersion,
                        highestGeneration = directive.generation,
                        operationId = directive.operationId,
                        planSha256 = directive.planSha256,
                        lastAction = PresealDirectiveAction.Idle,
                        sealed = false,
                        imageDigest = normalizedImageDigest ?: anchor.imageDigest,
                        artifactSha256 = normalizedArtifactSha,
                        targetVersion = directive.targetVersion,
                        reason = directive.reason,
                        sealedAtEpochMs = null,
                        updatedAtEpochMs = nowMs,
                    )
                    val writtenStamp = persistDurableStateAtomic(statePath, newState)
                        ?: return applyFailClosed("state_persist_failed", preservedDirective = directive)
                    lastObservedStateStamp = writtenStamp
                    applyOpen(directive, newState)
                }
                PresealDirectiveAction.Preseal -> {
                    val stateTargetError = verifyWritableParentAndOptionalRegularFile(statePath)
                    if (stateTargetError != null) {
                        presealLogger.error {
                            "Refusing initial preseal state persistence ($stateTargetError) for role=$role."
                        }
                        return applyFailClosed("state_persist_failed", preservedDirective = directive)
                    }
                    // Consume any leftover one-time bootstrap anchor BEFORE persisting durable
                    // sealed state so anchor consumption failure never writes a restartable
                    // state that later bypasses anchor verification (P1-1).
                    if (!ensureBootstrapAnchorConsumed()) {
                        presealLogger.error {
                            "Could not consume leftover pre-seal bootstrap anchor before entering initial preseal for role=$role; failing closed."
                        }
                        return applyFailClosed(
                            code = "bootstrap_anchor_consume_failed",
                            preservedDirective = directive,
                        )
                    }
                    val newState = PresealDurableState(
                        role = role,
                        appVersion = appVersion,
                        highestGeneration = directive.generation,
                        operationId = directive.operationId,
                        planSha256 = directive.planSha256,
                        lastAction = PresealDirectiveAction.Preseal,
                        sealed = true,
                        imageDigest = normalizedImageDigest,
                        artifactSha256 = normalizedArtifactSha,
                        targetVersion = directive.targetVersion,
                        reason = directive.reason,
                        sealedAtEpochMs = nowMs,
                        updatedAtEpochMs = nowMs,
                    )
                    val writtenStamp = persistDurableStateAtomic(statePath, newState)
                        ?: return applyFailClosed("state_persist_failed", preservedDirective = directive)
                    lastObservedStateStamp = writtenStamp
                    applyAuthorizedSeal(directive, newState, initial = initial)
                }
                PresealDirectiveAction.Revoke -> {
                    presealLogger.error {
                        "Refusing to open on 'revoke' directive without local persisted state (gen=${directive.generation}, " +
                            "op=${directive.operationId}) for role=$role."
                    }
                    applyFailClosed("revoke_without_persisted_state", preservedDirective = directive)
                }
            }
        }

        // Existing persisted state present: enforce strictly monotonic generation & conflict checks.
        if (directive.generation < persisted.highestGeneration) {
            presealLogger.error {
                "Pre-seal directive projection lags local persisted highest generation " +
                    "(directiveGen=${directive.generation} < persistedGen=${persisted.highestGeneration}) " +
                    "for role=$role; failing closed."
            }
            return applyFailClosed(
                code = "directive_generation_regressed",
                preservedState = persisted,
                preservedDirective = directive,
            )
        }

        if (directive.generation == persisted.highestGeneration) {
            val consistentPersistedAction =
                (persisted.lastAction == PresealDirectiveAction.Preseal && persisted.sealed) ||
                    (persisted.lastAction != PresealDirectiveAction.Preseal && !persisted.sealed)
            val sameIdentity = consistentPersistedAction &&
                directive.operationId == persisted.operationId &&
                directive.planSha256 == persisted.planSha256 &&
                directive.action == persisted.lastAction &&
                normalizedImageDigest == persisted.imageDigest &&
                normalizedArtifactSha == persisted.artifactSha256 &&
                directive.targetVersion == persisted.targetVersion
            if (!sameIdentity) {
                presealLogger.error {
                    "Pre-seal directive conflicts with persisted state at generation ${directive.generation} " +
                        "for role=$role; failing closed."
                }
                return applyFailClosed(
                    code = "directive_conflict_at_same_generation",
                    preservedState = persisted,
                    preservedDirective = directive,
                )
            }
            return if (persisted.sealed) {
                // Never auto-clear a runtime fail-closed state at the same generation, and always
                // confirm any residual bootstrap anchor is durably consumed before entering
                // authorized seal even on cold restart (P1-1).
                val canEnterAuthorizedSeal = initial || synchronized(lock) { !failClosedFlag }
                if (!canEnterAuthorizedSeal) {
                    applyFailClosed(
                        code = "fail_closed_requires_higher_generation",
                        preservedState = persisted,
                        preservedDirective = directive,
                    )
                } else {
                    applyAuthorizedSeal(directive, persisted, initial = initial)
                }
            } else {
                // Reject opening whenever a configured one-time bootstrap anchor still exists on disk
                // (prevents restart bypass after failed anchor consumption or stale anchor reuse, P1-1).
                if (isBootstrapAnchorPresent()) {
                    presealLogger.error {
                        "One-time pre-seal bootstrap anchor still exists alongside persisted open state " +
                            "(gen=${directive.generation}, op=${directive.operationId}) for role=$role; failing closed."
                    }
                    return applyFailClosed(
                        code = "bootstrap_anchor_still_present",
                        preservedState = persisted,
                        preservedDirective = directive,
                    )
                }
                // Do not auto-clear an existing runtime fail-closed state at the same generation unless
                // this is the initial cold-boot verification completing cleanly.
                val canOpen = initial || synchronized(lock) { !failClosedFlag }
                if (!canOpen) {
                    applyFailClosed("fail_closed_requires_higher_generation", preservedState = persisted, preservedDirective = directive)
                } else {
                    applyOpen(directive, persisted)
                }
            }
        }

        // directive.generation > persisted.highestGeneration
        return when (directive.action) {
            PresealDirectiveAction.Preseal -> {
                if (!ensureBootstrapAnchorConsumed()) {
                    presealLogger.error {
                        "Could not consume residual one-time pre-seal bootstrap anchor before persisting higher-generation preseal for role=$role; failing closed."
                    }
                    return applyFailClosed(
                        code = "bootstrap_anchor_consume_failed",
                        preservedState = persisted,
                        preservedDirective = directive,
                    )
                }
                val newState = PresealDurableState(
                    role = role,
                    appVersion = appVersion,
                    highestGeneration = directive.generation,
                    operationId = directive.operationId,
                    planSha256 = directive.planSha256,
                    lastAction = PresealDirectiveAction.Preseal,
                    sealed = true,
                    imageDigest = normalizedImageDigest,
                    artifactSha256 = normalizedArtifactSha,
                    targetVersion = directive.targetVersion,
                    reason = directive.reason,
                    sealedAtEpochMs = persisted.sealedAtEpochMs ?: nowMs,
                    updatedAtEpochMs = nowMs,
                )
                val writtenStamp = persistDurableStateAtomic(statePath, newState)
                    ?: return applyFailClosed("state_persist_failed", preservedState = persisted, preservedDirective = directive)
                lastObservedStateStamp = writtenStamp
                applyAuthorizedSeal(directive, newState, initial = initial)
            }
            PresealDirectiveAction.Revoke -> {
                val trustedDigest = expectedDigestNormalized
                val directiveMatchesTrustedDigest = trustedDigest != null &&
                    matchesTrustedDigest(normalizedImageDigest, normalizedArtifactSha, trustedDigest)
                val revocable = persisted.sealed &&
                    persisted.lastAction == PresealDirectiveAction.Preseal &&
                    directive.operationId == persisted.operationId &&
                    directive.planSha256 == persisted.planSha256 &&
                    directive.reversibleFromGeneration == persisted.highestGeneration &&
                    normalizedImageDigest == persisted.imageDigest &&
                    normalizedArtifactSha == persisted.artifactSha256 &&
                    directive.targetVersion == persisted.targetVersion &&
                    directiveMatchesTrustedDigest
                if (!revocable) {
                    presealLogger.error {
                        "Rejected pre-seal revoke directive (gen=${directive.generation}, op=${directive.operationId}, " +
                            "reversibleFrom=${directive.reversibleFromGeneration}, persistedGen=${persisted.highestGeneration}, " +
                            "persistedOp=${persisted.operationId}, persistedSealed=${persisted.sealed}) for role=$role."
                    }
                    return applyFailClosed(
                        code = "revoke_not_authorized_on_reversible_side",
                        preservedState = persisted,
                        preservedDirective = directive,
                    )
                }
                if (!admissionGate.canAuthorizeRevokeReopen(hasUnconfirmedFences())) {
                    presealLogger.error {
                        "Refusing pre-seal revoke reopen while unconfirmed handshake fence is still pending " +
                            "(gen=${directive.generation}, op=${directive.operationId}) for role=$role; remaining fail-closed."
                    }
                    val fenceConfirmed = ensureAllHandshakeFencesConfirmed(forceReconcile = true)
                    return applyFailClosed(
                        code = "preseal_reserved_publish_unsettled",
                        preservedState = persisted,
                        preservedDirective = directive,
                        skipCommitWindowDrain = true,
                        fenceConfirmed = fenceConfirmed,
                    )
                }
                if (isBootstrapAnchorPresent()) {
                    presealLogger.error {
                        "Refusing pre-seal revoke reopen while one-time bootstrap anchor still exists on disk " +
                            "(gen=${directive.generation}, op=${directive.operationId}) for role=$role; failing closed."
                    }
                    return applyFailClosed(
                        code = "bootstrap_anchor_still_present",
                        preservedState = persisted,
                        preservedDirective = directive,
                    )
                }
                val newState = PresealDurableState(
                    role = role,
                    appVersion = appVersion,
                    highestGeneration = directive.generation,
                    operationId = directive.operationId,
                    planSha256 = directive.planSha256,
                    lastAction = PresealDirectiveAction.Revoke,
                    sealed = false,
                    imageDigest = normalizedImageDigest,
                    artifactSha256 = normalizedArtifactSha,
                    targetVersion = directive.targetVersion,
                    reason = directive.reason,
                    sealedAtEpochMs = null,
                    updatedAtEpochMs = nowMs,
                )
                val writtenStamp = persistDurableStateAtomic(statePath, newState)
                    ?: return applyFailClosed("state_persist_failed", preservedState = persisted, preservedDirective = directive)
                lastObservedStateStamp = writtenStamp
                applyAuthorizedReopen(directive, newState)
            }
            PresealDirectiveAction.Idle -> {
                if (persisted.sealed || admissionGate.isAdmissionClosed) {
                    presealLogger.error {
                        "Refusing 'idle' directive at generation ${directive.generation} while sealed at " +
                            "generation ${persisted.highestGeneration}; reopening requires explicit 'revoke' on reversible side."
                    }
                    return applyFailClosed(
                        code = "idle_cannot_reopen_sealed",
                        preservedState = persisted,
                        preservedDirective = directive,
                    )
                }
                if (isBootstrapAnchorPresent()) {
                    presealLogger.error {
                        "Refusing higher-generation 'idle' while one-time bootstrap anchor still exists on disk " +
                            "(gen=${directive.generation}, op=${directive.operationId}) for role=$role; failing closed."
                    }
                    return applyFailClosed(
                        code = "bootstrap_anchor_still_present",
                        preservedState = persisted,
                        preservedDirective = directive,
                    )
                }
                val newState = PresealDurableState(
                    role = role,
                    appVersion = appVersion,
                    highestGeneration = directive.generation,
                    operationId = directive.operationId,
                    planSha256 = directive.planSha256,
                    lastAction = PresealDirectiveAction.Idle,
                    sealed = false,
                    imageDigest = normalizedImageDigest,
                    artifactSha256 = normalizedArtifactSha,
                    targetVersion = directive.targetVersion,
                    reason = directive.reason,
                    sealedAtEpochMs = null,
                    updatedAtEpochMs = nowMs,
                )
                val writtenStamp = persistDurableStateAtomic(statePath, newState)
                    ?: return applyFailClosed("state_persist_failed", preservedState = persisted, preservedDirective = directive)
                lastObservedStateStamp = writtenStamp
                applyOpen(directive, newState)
            }
        }
    }

    private fun applyOpen(
        directive: PresealDirectiveDocument,
        state: PresealDurableState,
    ): PresealCheckOutcome {
        synchronized(lock) {
            admissionGate.setSealedLocked(false)
            failClosedFlag = false
            statePersistedFlag = true
            diagnosticCode = null
            persistedState = state
            latestDirectiveGeneration = directive.generation
            latestDirectiveAction = directive.action
            operationId = directive.operationId
            planSha256 = directive.planSha256
            targetVersion = directive.targetVersion
            reason = directive.reason
            sealedAtEpochMs = null
            joinTimedOut = false
        }
        writeStatusFileBestEffort()
        return PresealCheckOutcome.Open
    }

    private fun applyAuthorizedReopen(
        directive: PresealDirectiveDocument,
        state: PresealDurableState,
    ): PresealCheckOutcome {
        val listeners = synchronized(lock) {
            admissionGate.setSealedLocked(false)
            failClosedFlag = false
            statePersistedFlag = true
            diagnosticCode = null
            persistedState = state
            latestDirectiveGeneration = directive.generation
            latestDirectiveAction = directive.action
            operationId = directive.operationId
            planSha256 = directive.planSha256
            targetVersion = directive.targetVersion
            reason = directive.reason
            sealedAtEpochMs = null
            joinTimedOut = false
            onSealedCallbacksCompleted = false
            onSealedCallbackFailed = false
            drainedDeferred = CompletableDeferred()
            onReopenedListeners.toList()
        }
        for (listener in listeners) {
            try {
                listener()
            } catch (failure: Throwable) {
                presealLogger.error(failure) {
                    "Pre-seal onReopened listener threw for role=$role; failing closed."
                }
                return applyFailClosed("on_reopened_listener_failed", preservedState = state, preservedDirective = directive)
            }
        }
        presealLogger.warn {
            "Admission pre-seal REOPENED by authorized higher-generation revoke role=$role " +
                "operationId=${directive.operationId} generation=${directive.generation} " +
                "processInstanceId=$processInstanceId"
        }
        writeStatusFileBestEffort()
        return PresealCheckOutcome.Open
    }

    private fun applyAuthorizedSeal(
        directive: PresealDirectiveDocument,
        state: PresealDurableState,
        initial: Boolean,
    ): PresealCheckOutcome {
        // Every path entering confirmed authorized seal (initial preseal, same-gen re-entry,
        // or higher-gen preseal) must verify any residual one-time bootstrap anchor is durably
        // consumed first; never clear failClosedFlag while an anchor remains or is unverifiable (P1-1).
        if (!ensureBootstrapAnchorConsumed()) {
            presealLogger.error {
                "Could not consume residual one-time pre-seal bootstrap anchor before confirming seal for role=$role; failing closed."
            }
            return applyFailClosed(
                code = "bootstrap_anchor_consume_failed",
                preservedState = state,
                preservedDirective = directive,
            )
        }
        val drained = drainActiveCommitWindowsBeforeSealing()
        val wasPendingFence = admissionGate.isFailClosedPendingFence
        val mustReconcile = !drained || wasPendingFence || hasUnconfirmedFences()
        if (mustReconcile) {
            val fenceConfirmed = ensureAllHandshakeFencesConfirmed(forceReconcile = true)
            if (!drained || wasPendingFence || !fenceConfirmed) {
                presealLogger.error {
                    "Refusing clean authorized Sealed transition for role=$role (drained=$drained, " +
                        "wasPendingFence=$wasPendingFence, fenceConfirmed=$fenceConfirmed); entering fail-closed."
                }
                return applyFailClosed(
                    code = if (fenceConfirmed) "commit_window_drain_timeout" else "preseal_reserved_publish_unsettled",
                    preservedState = state,
                    preservedDirective = directive,
                    skipCommitWindowDrain = true,
                    fenceConfirmed = fenceConfirmed,
                )
            }
        }
        var concurrentFenceDetected = false
        val (shouldRunCallbacks, listeners, epoch) = synchronized(lock) {
            val stillPending = hasUnconfirmedFences() || admissionGate.activeCommitWindowsLocked > 0
            if (stillPending) {
                admissionGate.setFailClosedPendingFenceLocked()
                concurrentFenceDetected = true
                Triple(false, emptyList(), sealedEpoch)
            } else {
                val wasCleanlySealed = admissionGate.isSealedFlag && !failClosedFlag && statePersistedFlag && onSealedCallbacksCompleted
                admissionGate.setSealedLocked(true)
                failClosedFlag = false
                statePersistedFlag = true
                diagnosticCode = null
                persistedState = state
                latestDirectiveGeneration = directive.generation
                latestDirectiveAction = directive.action
                operationId = directive.operationId
                planSha256 = directive.planSha256
                targetVersion = directive.targetVersion
                reason = directive.reason
                sealedAtEpochMs = state.sealedAtEpochMs ?: sealedAtEpochMs ?: clock.now().toEpochMilliseconds()
                if (!wasCleanlySealed) {
                    sealedEpoch++
                    onSealedCallbackFailed = false
                    onSealedCallbacksCompleted = false
                    if (drainedDeferred.isCompleted) {
                        drainedDeferred = CompletableDeferred()
                    }
                    val snapshotListeners = onSealedListeners.toList()
                    pendingOnSealedCallbacks += snapshotListeners.size
                    Triple(true, snapshotListeners, sealedEpoch)
                } else {
                    Triple(false, emptyList(), sealedEpoch)
                }
            }
        }
        if (concurrentFenceDetected) {
            val fenceConfirmed = ensureAllHandshakeFencesConfirmed(forceReconcile = true)
            return applyFailClosed(
                code = "preseal_reserved_publish_unsettled",
                preservedState = state,
                preservedDirective = directive,
                skipCommitWindowDrain = true,
                fenceConfirmed = fenceConfirmed,
            )
        }
        if (shouldRunCallbacks) {
            presealLogger.warn {
                "Admission pre-seal ACTIVE role=$role initial=$initial operationId=${directive.operationId} " +
                    "generation=${directive.generation} targetVersion=${directive.targetVersion ?: "unspecified"} " +
                    "processInstanceId=$processInstanceId"
            }
            runTrackedOnSealedCallbacks(listeners, epoch)
        } else {
            writeStatusFileBestEffort()
        }
        return PresealCheckOutcome.Sealed
    }

    private fun applyFailClosed(
        code: String,
        preservedState: PresealDurableState? = null,
        preservedDirective: PresealDirectiveDocument? = null,
        skipCommitWindowDrain: Boolean = false,
        fenceConfirmed: Boolean = true,
    ): PresealCheckOutcome {
        var effectiveFenceConfirmed = fenceConfirmed
        if (!skipCommitWindowDrain) {
            val drained = drainActiveCommitWindowsBeforeSealing()
            if (!drained || admissionGate.isFailClosedPendingFence || hasUnconfirmedFences()) {
                effectiveFenceConfirmed = ensureAllHandshakeFencesConfirmed(forceReconcile = true) && effectiveFenceConfirmed
            }
        } else if (effectiveFenceConfirmed && (admissionGate.isFailClosedPendingFence || hasUnconfirmedFences())) {
            effectiveFenceConfirmed = ensureAllHandshakeFencesConfirmed(forceReconcile = true)
        }
        val (shouldRunCallbacks, listeners, epoch) = synchronized(lock) {
            val alreadyClosedOrSealed = admissionGate.isSealedFlag || admissionGate.isFailClosedPendingFence
            val finalizedSealed = admissionGate.tryFinalizeSealedLocked(
                allFencesConfirmed = effectiveFenceConfirmed && !hasUnconfirmedFences(),
            )
            val safeCode = sanitizeDiagnosticCode(
                if (!finalizedSealed) "preseal_reserved_publish_unsettled" else code,
            )
            failClosedFlag = true
            if (safeCode == "state_persist_failed" || safeCode.startsWith("state_")) {
                statePersistedFlag = false
            }
            diagnosticCode = safeCode
            if (preservedState != null) {
                persistedState = preservedState
                if (operationId == null) operationId = preservedState.operationId
                if (planSha256 == null) planSha256 = preservedState.planSha256
                if (targetVersion == null) targetVersion = preservedState.targetVersion
                if (sealedAtEpochMs == null) sealedAtEpochMs = preservedState.sealedAtEpochMs
            }
            if (preservedDirective != null) {
                latestDirectiveGeneration = preservedDirective.generation
                latestDirectiveAction = preservedDirective.action
            }
            if (sealedAtEpochMs == null) {
                sealedAtEpochMs = clock.now().toEpochMilliseconds()
            }
            // Fail-closed is never a confirmed clean drain.
            if (drainedDeferred.isCompleted) {
                drainedDeferred = CompletableDeferred()
            }
            if (!alreadyClosedOrSealed || !onSealedCallbacksCompleted) {
                sealedEpoch++
                onSealedCallbacksCompleted = false
                val snapshotListeners = onSealedListeners.toList()
                pendingOnSealedCallbacks += snapshotListeners.size
                Triple(true, snapshotListeners, sealedEpoch)
            } else {
                Triple(false, emptyList(), sealedEpoch)
            }
        }
        if (shouldRunCallbacks) {
            runTrackedOnSealedCallbacks(listeners, epoch)
        } else {
            writeStatusFileBestEffort()
        }
        return PresealCheckOutcome.FailClosed
    }

    private fun runTrackedOnSealedCallbacks(listeners: List<() -> Unit>, epoch: Long) {
        var failed = false
        for (listener in listeners) {
            try {
                listener()
            } catch (failure: Throwable) {
                failed = true
                presealLogger.error(failure) {
                    "Pre-seal onSealed listener failed for role=$role processInstanceId=$processInstanceId"
                }
            }
        }
        synchronized(lock) {
            pendingOnSealedCallbacks = (pendingOnSealedCallbacks - listeners.size).coerceAtLeast(0)
            if (failed) {
                onSealedCallbackFailed = true
                if (diagnosticCode == null) diagnosticCode = "on_sealed_callback_failed"
            }
            if (epoch == sealedEpoch && pendingOnSealedCallbacks == 0 && !onSealedCallbackFailed) {
                onSealedCallbacksCompleted = true
                if (canCompleteBusinessDrainLocked()) {
                    drainedDeferred.complete(Unit)
                }
            }
        }
        writeStatusFileBestEffort()
    }

    private fun readDirective(path: Path): DirectiveReadResult {
        // Allow one immediate retry when Kubernetes atomically rotates ..data -> ..<ts>.
        // Returned stamp ALWAYS originates from the exact same verified NOFOLLOW_LINKS FD read.
        repeat(2) { attempt ->
            val resolved = resolveControlledDirectiveFile(path)
            when (resolved) {
                is ResolvedDirectivePath.Regular -> {
                    val fileRead = try {
                        readBoundedRegularFileNoFollow(resolved.realFile, MaxPresealDirectiveBytes)
                    } catch (_: NoSuchFileException) {
                        if (attempt == 0 && resolved.viaConfigMapProjection) return@repeat
                        return DirectiveReadResult.Failure("directive_missing")
                    } catch (_: FileTooLargeException) {
                        return DirectiveReadResult.Failure("directive_too_large")
                    } catch (_: UnsafePathException) {
                        if (attempt == 0 && resolved.viaConfigMapProjection) return@repeat
                        return DirectiveReadResult.Failure("directive_path_unsafe")
                    } catch (_: IOException) {
                        return DirectiveReadResult.Failure("directive_io_error")
                    }
                    // For ConfigMap projections, verify ..data did not rotate to a newer generation
                    // while we read the old generation file; if rotated, re-read immediately so we
                    // never cache a newer projection's fingerprint with older bytes (P1-1).
                    if (resolved.viaConfigMapProjection) {
                        val rechecked = resolveControlledDirectiveFile(path)
                        if (rechecked !is ResolvedDirectivePath.Regular || rechecked.realFile != resolved.realFile) {
                            if (attempt == 0) return@repeat
                            return DirectiveReadResult.Failure("directive_rotation_unstable")
                        }
                    }
                    val boundStamp = DirectiveFileStamp(resolved.realFile, fileRead.stamp)
                    return parseAndValidateDirective(fileRead.bytes, boundStamp)
                }
                is ResolvedDirectivePath.Missing -> {
                    if (attempt == 0) return@repeat
                    return DirectiveReadResult.Failure("directive_missing")
                }
                is ResolvedDirectivePath.Unsafe -> {
                    return DirectiveReadResult.Failure(resolved.code)
                }
                is ResolvedDirectivePath.IoError -> {
                    return DirectiveReadResult.Failure("directive_io_error")
                }
            }
        }
        return DirectiveReadResult.Failure("directive_missing")
    }

    private fun parseAndValidateDirective(bytes: ByteArray, stamp: DirectiveFileStamp): DirectiveReadResult {
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return DirectiveReadResult.Failure("directive_invalid_utf8")
        }
        val doc = try {
            PresealStrictJson.decodeFromString(PresealDirectiveDocument.serializer(), text)
        } catch (_: SerializationException) {
            return DirectiveReadResult.Failure("directive_invalid_json")
        } catch (_: IllegalArgumentException) {
            return DirectiveReadResult.Failure("directive_invalid_json")
        }

        if (doc.schemaVersion != PresealSchemaVersion) {
            return DirectiveReadResult.Failure("directive_unsupported_schema")
        }
        val opId = doc.operationId.trim()
        if (opId != doc.operationId || !ValidPresealOpIdPattern.matches(opId)) {
            return DirectiveReadResult.Failure("directive_invalid_operation_id")
        }
        if (!ValidSha256HexPattern.matches(doc.planSha256)) {
            return DirectiveReadResult.Failure("directive_invalid_plan_sha256")
        }
        if (doc.generation < 0L) {
            return DirectiveReadResult.Failure("directive_invalid_generation")
        }
        if (doc.role.trim() != role) {
            return DirectiveReadResult.Failure("directive_role_mismatch")
        }
        if (doc.expectedSourceVersion.trim() != appVersion) {
            return DirectiveReadResult.Failure("directive_source_version_mismatch")
        }
        val docImageDigest = doc.imageDigest?.let { raw ->
            if (raw != raw.trim() || !ValidImageDigestPattern.matches(raw)) {
                return DirectiveReadResult.Failure("directive_invalid_image_digest")
            }
            normalizeDigest(raw)
        }
        val docArtifactSha = doc.artifactSha256?.let { raw ->
            if (raw != raw.trim() || !ValidImageDigestPattern.matches(raw)) {
                return DirectiveReadResult.Failure("directive_invalid_artifact_sha256")
            }
            normalizeDigest(raw)
        }
        val trustedDigest = expectedDigestNormalized
            ?: return DirectiveReadResult.Failure("directive_expected_digest_missing")
        if (!matchesTrustedDigest(docImageDigest, docArtifactSha, trustedDigest)) {
            return DirectiveReadResult.Failure("directive_image_digest_mismatch")
        }
        if (doc.targetVersion != null && !ValidSafeLabelPattern.matches(doc.targetVersion.trim())) {
            return DirectiveReadResult.Failure("directive_invalid_target_version")
        }
        if (doc.reason != null && !ValidSafeLabelPattern.matches(doc.reason.trim())) {
            return DirectiveReadResult.Failure("directive_invalid_reason")
        }
        if (doc.reversibleFromGeneration != null && doc.reversibleFromGeneration < 0L) {
            return DirectiveReadResult.Failure("directive_invalid_reversible_from_generation")
        }
        return DirectiveReadResult.Present(
            document = doc.copy(
                operationId = opId,
                role = role,
                expectedSourceVersion = appVersion,
                imageDigest = docImageDigest,
                artifactSha256 = docArtifactSha,
                targetVersion = doc.targetVersion?.trim(),
                reason = doc.reason?.trim(),
            ),
            stamp = stamp,
        )
    }

    private fun readDurableState(path: Path): StateReadResult {
        val verifyError = verifyWritableParentAndOptionalRegularFile(path)
        if (verifyError != null) return StateReadResult.Failure(verifyError)
        val fileRead = try {
            readBoundedRegularFileNoFollow(path, MaxPresealStateBytes)
        } catch (_: NoSuchFileException) {
            return StateReadResult.Missing
        } catch (_: FileTooLargeException) {
            return StateReadResult.Failure("state_file_too_large")
        } catch (_: UnsafePathException) {
            return StateReadResult.Failure("state_path_unsafe")
        } catch (_: IOException) {
            return StateReadResult.Failure("state_io_error")
        }
        val text = try {
            fileRead.bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return StateReadResult.Failure("state_invalid_utf8")
        }
        val parsed = try {
            PresealStrictJson.decodeFromString(PresealDurableState.serializer(), text)
        } catch (_: SerializationException) {
            return StateReadResult.Failure("state_invalid_json")
        } catch (_: IllegalArgumentException) {
            return StateReadResult.Failure("state_invalid_json")
        }
        if (parsed.schemaVersion != PresealSchemaVersion) {
            return StateReadResult.Failure("state_unsupported_schema")
        }
        if (parsed.role != role || parsed.appVersion != appVersion) {
            return StateReadResult.Failure("state_identity_mismatch")
        }
        if (parsed.highestGeneration < 0L ||
            !ValidPresealOpIdPattern.matches(parsed.operationId) ||
            !ValidSha256HexPattern.matches(parsed.planSha256)
        ) {
            return StateReadResult.Failure("state_invalid_fields")
        }
        // Strictly verify internal action <-> sealed <-> sealedAtEpochMs consistency (P1-1).
        val actionSealedConsistent = when (parsed.lastAction) {
            PresealDirectiveAction.Preseal -> parsed.sealed && parsed.sealedAtEpochMs != null
            PresealDirectiveAction.Idle, PresealDirectiveAction.Revoke -> !parsed.sealed && parsed.sealedAtEpochMs == null
        }
        if (!actionSealedConsistent) {
            return StateReadResult.Failure("state_action_sealed_mismatch")
        }
        val normImageDigest = parsed.imageDigest?.let { raw ->
            if (raw != raw.trim() || !ValidImageDigestPattern.matches(raw)) {
                return StateReadResult.Failure("state_invalid_fields")
            }
            normalizeDigest(raw)
        }
        val normArtifactSha = parsed.artifactSha256?.let { raw ->
            if (raw != raw.trim() || !ValidImageDigestPattern.matches(raw)) {
                return StateReadResult.Failure("state_invalid_fields")
            }
            normalizeDigest(raw)
        }
        val trustedDigest = expectedDigestNormalized
            ?: return StateReadResult.Failure("state_expected_digest_missing")
        if (!matchesTrustedDigest(normImageDigest, normArtifactSha, trustedDigest)) {
            return StateReadResult.Failure("state_image_digest_mismatch")
        }
        return StateReadResult.Present(
            state = parsed.copy(
                imageDigest = normImageDigest,
                artifactSha256 = normArtifactSha,
            ),
            stamp = fileRead.stamp,
        )
    }

    private fun readBootstrapAnchor(path: Path): BootstrapAnchorReadResult {
        val verifyError = verifyWritableParentAndOptionalRegularFile(path)
        if (verifyError != null) return BootstrapAnchorReadResult.Failure("bootstrap_anchor_path_unsafe")
        val fileRead = try {
            readBoundedRegularFileNoFollow(path, MaxPresealStateBytes)
        } catch (_: NoSuchFileException) {
            return BootstrapAnchorReadResult.Failure("bootstrap_anchor_missing")
        } catch (_: FileTooLargeException) {
            return BootstrapAnchorReadResult.Failure("bootstrap_anchor_too_large")
        } catch (_: UnsafePathException) {
            return BootstrapAnchorReadResult.Failure("bootstrap_anchor_path_unsafe")
        } catch (_: IOException) {
            return BootstrapAnchorReadResult.Failure("bootstrap_anchor_io_error")
        }
        val text = try {
            fileRead.bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return BootstrapAnchorReadResult.Failure("bootstrap_anchor_invalid_utf8")
        }
        val parsed = try {
            PresealStrictJson.decodeFromString(PresealBootstrapAnchor.serializer(), text)
        } catch (_: SerializationException) {
            return BootstrapAnchorReadResult.Failure("bootstrap_anchor_invalid_json")
        } catch (_: IllegalArgumentException) {
            return BootstrapAnchorReadResult.Failure("bootstrap_anchor_invalid_json")
        }
        if (parsed.schemaVersion != PresealSchemaVersion) {
            return BootstrapAnchorReadResult.Failure("bootstrap_anchor_unsupported_schema")
        }
        if (parsed.role != role || parsed.appVersion != appVersion) {
            return BootstrapAnchorReadResult.Failure("bootstrap_anchor_identity_mismatch")
        }
        if (parsed.generation < 0L ||
            !ValidPresealOpIdPattern.matches(parsed.operationId) ||
            !ValidSha256HexPattern.matches(parsed.planSha256) ||
            parsed.imageDigest != parsed.imageDigest.trim() ||
            !ValidImageDigestPattern.matches(parsed.imageDigest)
        ) {
            return BootstrapAnchorReadResult.Failure("bootstrap_anchor_invalid_fields")
        }
        val normArtifact = parsed.artifactSha256?.let { raw ->
            if (raw != raw.trim() || !ValidImageDigestPattern.matches(raw)) {
                return BootstrapAnchorReadResult.Failure("bootstrap_anchor_invalid_fields")
            }
            normalizeDigest(raw)
        }
        return BootstrapAnchorReadResult.Present(
            parsed.copy(
                imageDigest = normalizeDigest(parsed.imageDigest),
                artifactSha256 = normArtifact,
            ),
        )
    }

    private fun ensureNoBootstrapAnchorPresent(): Boolean =
        bootstrapAnchorTracker.ensureNoAnchorPresent(bootstrapAnchorPath)

    private fun ensureBootstrapAnchorConsumed(): Boolean =
        bootstrapAnchorTracker.ensureConsumed(bootstrapAnchorPath)

    private fun isBootstrapAnchorPresent(): Boolean =
        bootstrapAnchorTracker.isAnchorPresentOrPendingFsync(bootstrapAnchorPath)

    private fun consumeBootstrapAnchorAtomically(anchorPath: Path): Boolean =
        bootstrapAnchorTracker.consumeAtomically(anchorPath)

    private fun persistDurableStateAtomic(path: Path, state: PresealDurableState): FileStamp? {
        val verifyError = verifyWritableParentAndOptionalRegularFile(path)
        if (verifyError != null) {
            presealLogger.error { "Refusing durable pre-seal state write ($verifyError) for role=$role." }
            return null
        }
        val bytes = (PresealStrictJson.encodeToString(PresealDurableState.serializer(), state) + "\n")
            .encodeToByteArray()
        return try {
            writeDurableFileAtomically(path, bytes)
        } catch (failure: Exception) {
            presealLogger.error(failure) {
                "Failed to atomically persist durable pre-seal state for role=$role."
            }
            null
        }
    }

    private fun writeStatusFileBestEffort() {
        val target = statusPath ?: return
        synchronized(statusWriteLock) {
            try {
                val verifyError = verifyWritableParentAndOptionalRegularFile(target)
                if (verifyError != null) {
                    presealLogger.warn { "Skipping pre-seal status write ($verifyError) for role=$role." }
                    return
                }
                val dPath = directivePath
                val sPath = durableStatePath
                if (dPath != null && sPath != null && !verifyRuntimePathIsolation(dPath, sPath, target, bootstrapAnchorPath)) {
                    presealLogger.error {
                        "Refusing pre-seal status write due to path/file aliasing violation for role=$role."
                    }
                    return
                }
                val current = snapshot()
                val payload = (PresealStrictJson.encodeToString(PresealStatusSnapshot.serializer(), current) + "\n")
                    .encodeToByteArray()
                writeDurableFileAtomically(target, payload)
                lastWrittenEnvObservation = EnvObservation(
                    liveEnvironmentSessions = current.liveEnvironmentSessions,
                    pendingEnvironmentCalls = current.pendingEnvironmentCalls,
                    detachingEnvironmentSessions = current.detachingEnvironmentSessions,
                    unknownEnvironmentEffects = current.unknownEnvironmentEffects,
                )
            } catch (failure: Exception) {
                presealLogger.warn(failure) {
                    "Failed to update pre-seal status file for role=$role."
                }
            }
        }
    }

    private fun safeReadEnvCount(provider: (() -> Int?)?, label: String): Int? {
        if (provider == null) return null
        return try {
            provider()?.coerceAtLeast(0)
        } catch (failure: Throwable) {
            presealLogger.warn(failure) {
                "Failed to observe pre-seal environment metric '$label' for role=$role; reporting unknown (null)."
            }
            null
        }
    }

    private inner class LeaseImpl(private val kind: PresealInFlightKind) : PresealLease {
        private val released = AtomicBoolean(false)

        override fun close() {
            if (released.compareAndSet(false, true)) {
                release(kind)
            }
        }
    }

    public companion object {
        public val DefaultPollInterval: Duration = 500.milliseconds

        /** Creates a disabled no-op controller (zero file I/O, always open). */
        public fun disabled(role: String, appVersion: String): AdmissionPresealController =
            AdmissionPresealController(role = role, appVersion = appVersion)
    }
}

public enum class PresealCheckOutcome {
    Open,
    Sealed,
    FailClosed,
}

private data class EnvObservation(
    val liveEnvironmentSessions: Int?,
    val pendingEnvironmentCalls: Int?,
    val detachingEnvironmentSessions: Int?,
    val unknownEnvironmentEffects: Int,
)

private data class FileStamp(
    val lastModifiedMillis: Long,
    val size: Long,
    val fileKey: Any?,
)

private class RegularFileRead(
    val bytes: ByteArray,
    val stamp: FileStamp,
)

private data class DirectiveFileStamp(
    val resolvedRealPath: Path,
    val stamp: FileStamp,
)

private sealed interface ResolvedDirectivePath {
    data class Regular(val realFile: Path, val viaConfigMapProjection: Boolean) : ResolvedDirectivePath
    data object Missing : ResolvedDirectivePath
    data class Unsafe(val code: String) : ResolvedDirectivePath
    data object IoError : ResolvedDirectivePath
}

private sealed interface DirectiveReadResult {
    data class Present(val document: PresealDirectiveDocument, val stamp: DirectiveFileStamp) : DirectiveReadResult
    data class Failure(val code: String) : DirectiveReadResult
}

private sealed interface StateReadResult {
    data class Present(val state: PresealDurableState, val stamp: FileStamp) : StateReadResult
    data object Missing : StateReadResult
    data class Failure(val code: String) : StateReadResult
}

private sealed interface BootstrapAnchorReadResult {
    data class Present(val anchor: PresealBootstrapAnchor) : BootstrapAnchorReadResult
    data class Failure(val code: String) : BootstrapAnchorReadResult
}

private class FileTooLargeException : IOException("Pre-seal file exceeded size limit.")
private class UnsafePathException(val code: String) : IOException("Pre-seal path rejected: $code")

private fun matchesTrustedDigest(
    imageDigest: String?,
    artifactSha256: String?,
    expectedDigest: String,
): Boolean {
    if (imageDigest != null) return imageDigest == expectedDigest
    return artifactSha256 != null && artifactSha256 == expectedDigest
}

private fun PresealDirectiveAction.wireName(): String = when (this) {
    PresealDirectiveAction.Idle -> "idle"
    PresealDirectiveAction.Preseal -> "preseal"
    PresealDirectiveAction.Revoke -> "revoke"
}

private fun normalizeDigest(raw: String): String {
    val trimmed = raw.trim().lowercase()
    return if (trimmed.startsWith("sha256:")) trimmed else "sha256:$trimmed"
}

private fun sanitizeDiagnosticCode(code: String): String =
    code.trim().take(64).map { ch ->
        if (ch.isLetterOrDigit() || ch == '_' || ch == '-') ch else '_'
    }.joinToString("").ifEmpty { "unknown_error" }

private fun verifyNoSymlinkDirectoryChain(directory: Path): Boolean =
    verifyPresealNoSymlinkDirectoryChain(directory)

/**
 * Verifies that [target]'s parent directory chain already exists without symlinks and that
 * [target], if present, is a non-symlink regular file. Never calls `createDirectories`.
 */
private fun verifyWritableParentAndOptionalRegularFile(target: Path): String? {
    val parent = target.parent ?: return "writable_parent_missing"
    if (!verifyNoSymlinkDirectoryChain(parent)) {
        return "writable_dir_unsafe_or_missing"
    }
    val attrs = try {
        Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return null
    } catch (_: IOException) {
        return "state_io_error"
    }
    if (attrs.isSymbolicLink || !attrs.isRegularFile) {
        return "writable_target_not_regular_file"
    }
    return null
}

/**
 * Resolves the read-only directive path under strict boundary rules:
 * - Every ancestor up to and including [directivePath].parent must be a real non-symlink directory.
 * - Accepts either a regular non-symlink file directly inside that directory, OR Kubernetes
 *   ConfigMap atomic directory projection (`<file> -> ..data/<file>`, `..data -> ..<ts>`, and a
 *   real non-symlink regular file inside `..<ts>`).
 * - Rejects ALL arbitrary or external symlinks, traversal links, directories, FIFOs, and devices.
 */
private fun resolveControlledDirectiveFile(directivePath: Path): ResolvedDirectivePath {
    val mountDir = directivePath.parent ?: return ResolvedDirectivePath.Unsafe("directive_parent_missing")
    if (!verifyNoSymlinkDirectoryChain(mountDir)) {
        return ResolvedDirectivePath.Unsafe("directive_dir_unsafe_or_missing")
    }
    val fileName = directivePath.fileName?.toString()
        ?: return ResolvedDirectivePath.Unsafe("directive_filename_missing")
    val directAttrs = try {
        Files.readAttributes(directivePath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return ResolvedDirectivePath.Missing
    } catch (_: IOException) {
        return ResolvedDirectivePath.IoError
    }

    if (!directAttrs.isSymbolicLink) {
        return if (directAttrs.isRegularFile) {
            ResolvedDirectivePath.Regular(directivePath, viaConfigMapProjection = false)
        } else {
            ResolvedDirectivePath.Unsafe("directive_not_regular_file")
        }
    }

    // Controlled Kubernetes ConfigMap projection resolution ONLY:
    // <mountDir>/<fileName> -> ..data/<fileName>
    // <mountDir>/..data -> ..<timestamp>
    // <mountDir>/..<timestamp>/<fileName> (real regular file)
    val leafLinkTarget = try {
        Files.readSymbolicLink(directivePath)
    } catch (_: NoSuchFileException) {
        return ResolvedDirectivePath.Missing
    } catch (_: IOException) {
        return ResolvedDirectivePath.IoError
    }
    val expectedLeafTarget = Path.of("..data", fileName)
    if (leafLinkTarget.isAbsolute || leafLinkTarget != expectedLeafTarget) {
        return ResolvedDirectivePath.Unsafe("directive_symlink_outside_projection")
    }

    val dotData = mountDir.resolve("..data")
    val dotDataAttrs = try {
        Files.readAttributes(dotData, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return ResolvedDirectivePath.Missing
    } catch (_: IOException) {
        return ResolvedDirectivePath.IoError
    }
    if (!dotDataAttrs.isSymbolicLink) {
        return ResolvedDirectivePath.Unsafe("directive_projection_dotdata_not_symlink")
    }
    val genDirTarget = try {
        Files.readSymbolicLink(dotData)
    } catch (_: NoSuchFileException) {
        return ResolvedDirectivePath.Missing
    } catch (_: IOException) {
        return ResolvedDirectivePath.IoError
    }
    val genDirName = genDirTarget.toString()
    if (genDirTarget.isAbsolute ||
        genDirTarget.nameCount != 1 ||
        genDirName == "." ||
        genDirName == ".." ||
        '/' in genDirName ||
        '\\' in genDirName ||
        !ValidSafeProjectionDirPattern.matches(genDirName)
    ) {
        return ResolvedDirectivePath.Unsafe("directive_projection_target_unsafe")
    }

    val genDir = mountDir.resolve(genDirName)
    val genDirAttrs = try {
        Files.readAttributes(genDir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return ResolvedDirectivePath.Missing
    } catch (_: IOException) {
        return ResolvedDirectivePath.IoError
    }
    if (genDirAttrs.isSymbolicLink || !genDirAttrs.isDirectory || genDir.parent != mountDir) {
        return ResolvedDirectivePath.Unsafe("directive_projection_dir_unsafe")
    }

    val leafFile = genDir.resolve(fileName)
    val leafAttrs = try {
        Files.readAttributes(leafFile, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return ResolvedDirectivePath.Missing
    } catch (_: IOException) {
        return ResolvedDirectivePath.IoError
    }
    if (leafAttrs.isSymbolicLink || !leafAttrs.isRegularFile || leafFile.parent != genDir) {
        return ResolvedDirectivePath.Unsafe("directive_projection_leaf_unsafe")
    }

    val canonicalMount = try {
        mountDir.toRealPath(LinkOption.NOFOLLOW_LINKS)
    } catch (_: IOException) {
        return ResolvedDirectivePath.IoError
    }
    val canonicalLeaf = try {
        leafFile.toRealPath(LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return ResolvedDirectivePath.Missing
    } catch (_: IOException) {
        return ResolvedDirectivePath.IoError
    }
    if (!canonicalLeaf.startsWith(canonicalMount)) {
        return ResolvedDirectivePath.Unsafe("directive_projection_escape")
    }
    return ResolvedDirectivePath.Regular(canonicalLeaf, viaConfigMapProjection = true)
}

private data class TargetFileIdentity(
    val realParent: Path,
    val parentFileKey: Any?,
    val fileName: String,
    val fileKey: Any?,
    val resolvedFileKey: Any? = null,
)

private fun inspectTargetIdentity(path: Path, isDirective: Boolean): TargetFileIdentity? {
    val parent = path.parent ?: return null
    val fileName = path.fileName?.toString() ?: return null
    if (!verifyNoSymlinkDirectoryChain(parent)) return null
    val parentAttrs = try {
        Files.readAttributes(parent, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: IOException) {
        return null
    }
    if (parentAttrs.isSymbolicLink || !parentAttrs.isDirectory) return null
    val realParent = try {
        parent.toRealPath(LinkOption.NOFOLLOW_LINKS)
    } catch (_: IOException) {
        return null
    }
    val fileAttrs = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    } catch (_: IOException) {
        return null
    }
    if (fileAttrs != null && !isDirective && (fileAttrs.isSymbolicLink || !fileAttrs.isRegularFile)) {
        return null
    }
    val resolvedFileKey = if (isDirective) {
        when (val resolved = resolveControlledDirectiveFile(path)) {
            is ResolvedDirectivePath.Regular -> try {
                Files.readAttributes(resolved.realFile, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
            } catch (_: IOException) {
                null
            }
            else -> null
        }
    } else {
        null
    }
    return TargetFileIdentity(
        realParent = realParent,
        parentFileKey = parentAttrs.fileKey(),
        fileName = fileName,
        fileKey = fileAttrs?.fileKey(),
        resolvedFileKey = resolvedFileKey,
    )
}

private fun sameDirectory(a: TargetFileIdentity, b: TargetFileIdentity): Boolean =
    a.realParent == b.realParent || (a.parentFileKey != null && b.parentFileKey != null && a.parentFileKey == b.parentFileKey)

private fun aliasesSameTarget(a: TargetFileIdentity, b: TargetFileIdentity): Boolean {
    if (sameDirectory(a, b) && a.fileName == b.fileName) return true
    if (a.fileKey != null && b.fileKey != null && a.fileKey == b.fileKey) return true
    if (a.resolvedFileKey != null && b.fileKey != null && a.resolvedFileKey == b.fileKey) return true
    if (b.resolvedFileKey != null && a.fileKey != null && b.resolvedFileKey == a.fileKey) return true
    return false
}

/**
 * Verifies real directory and file identity isolation across directive, durable state, status, and
 * optional bootstrap anchor paths (`P2-1`):
 * - Directive directory MUST NOT share real directory identity with any writable target directory.
 * - No two configured targets (especially `state` vs `status`) may alias the same real directory +
 *   filename or the same underlying file identity (`fileKey`), preventing bind-mount alias or
 *   hardlink overwrites.
 */
private fun verifyRuntimePathIsolation(
    directivePath: Path,
    statePath: Path,
    statusPath: Path?,
    bootstrapAnchorPath: Path? = null,
): Boolean {
    val directiveId = inspectTargetIdentity(directivePath, isDirective = true) ?: return false
    val stateId = inspectTargetIdentity(statePath, isDirective = false) ?: return false
    if (sameDirectory(directiveId, stateId) || aliasesSameTarget(directiveId, stateId)) return false

    val writableIds = mutableListOf(stateId)
    if (statusPath != null) {
        val statusId = inspectTargetIdentity(statusPath, isDirective = false) ?: return false
        if (sameDirectory(directiveId, statusId) || aliasesSameTarget(directiveId, statusId)) return false
        writableIds.add(statusId)
    }
    if (bootstrapAnchorPath != null) {
        val bootId = inspectTargetIdentity(bootstrapAnchorPath, isDirective = false) ?: return false
        if (sameDirectory(directiveId, bootId) || aliasesSameTarget(directiveId, bootId)) return false
        writableIds.add(bootId)
    }
    for (i in writableIds.indices) {
        for (j in i + 1 until writableIds.size) {
            if (aliasesSameTarget(writableIds[i], writableIds[j])) return false
        }
    }
    return true
}

private fun readDirectiveStamp(directivePath: Path): DirectiveFileStamp? {
    val resolved = resolveControlledDirectiveFile(directivePath) as? ResolvedDirectivePath.Regular ?: return null
    val stamp = readWritableFileStamp(resolved.realFile) ?: return null
    return DirectiveFileStamp(resolved.realFile, stamp)
}

private fun readWritableFileStamp(path: Path): FileStamp? = try {
    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (attrs.isSymbolicLink || !attrs.isRegularFile) {
        null
    } else {
        FileStamp(attrs.lastModifiedTime().toMillis(), attrs.size(), attrs.fileKey())
    }
} catch (_: IOException) {
    null
}

/**
 * Reads a bounded regular file without following symlinks (`LinkOption.NOFOLLOW_LINKS` passed
 * directly to `FileChannel.open`) and verifies stable file identity (`fileKey`, mtime, size)
 * before opening and while the descriptor remains open (`P1-1`, `P2-1`).
 */
private fun readBoundedRegularFileNoFollow(path: Path, maxBytes: Int): RegularFileRead {
    val attrsBefore = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (attrsBefore.isSymbolicLink || !attrsBefore.isRegularFile) {
        throw UnsafePathException("not_regular_file")
    }
    if (attrsBefore.size() > maxBytes.toLong()) {
        throw FileTooLargeException()
    }
    val output = java.io.ByteArrayOutputStream(attrsBefore.size().toInt().coerceIn(0, maxBytes))
    val attrsAfter: BasicFileAttributes
    var total = 0
    FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
        if (channel.size() > maxBytes.toLong()) {
            throw FileTooLargeException()
        }
        val buffer = ByteBuffer.allocate(4096)
        while (true) {
            buffer.clear()
            val read = channel.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) throw FileTooLargeException()
            output.write(buffer.array(), 0, read)
        }
        // Re-stat while the FD is still open so the inode cannot be recycled underneath us.
        attrsAfter = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }
    if (attrsAfter.isSymbolicLink || !attrsAfter.isRegularFile) {
        throw UnsafePathException("file_changed_during_read")
    }
    val beforeKey = attrsBefore.fileKey()
    val afterKey = attrsAfter.fileKey()
    if ((beforeKey != null || afterKey != null) && beforeKey != afterKey) {
        throw UnsafePathException("file_identity_changed_during_read")
    }
    if (attrsAfter.lastModifiedTime() != attrsBefore.lastModifiedTime() ||
        attrsAfter.size() != attrsBefore.size() ||
        total.toLong() != attrsAfter.size()
    ) {
        throw UnsafePathException("file_changed_during_read")
    }
    return RegularFileRead(
        bytes = output.toByteArray(),
        stamp = FileStamp(attrsAfter.lastModifiedTime().toMillis(), attrsAfter.size(), afterKey),
    )
}

/**
 * Writes [bytes] durably and atomically without separate temp-create / path-reopen TOCTOU (`P2-1`):
 * 1. Atomically create and open a new temp file via `FileChannel.open(CREATE_NEW, WRITE, NOFOLLOW_LINKS)`.
 * 2. Write full buffer through that same open FD, `force(true)`, and capture stable attributes.
 * 3. Verify target (if present) is non-symlink regular file, then mandatory `ATOMIC_MOVE` into [target].
 * 4. `fsync` the parent directory (opened with `NOFOLLOW_LINKS`) so the rename is durable across restarts.
 */
private fun writeDurableFileAtomically(target: Path, bytes: ByteArray): FileStamp {
    val parent = requireNotNull(target.parent) { "Target path must have a parent directory." }
    val temp = parent.resolve(".kodex-preseal-${UUID.randomUUID()}.tmp")
    var moved = false
    val writtenAttrs: BasicFileAttributes
    try {
        val openOptions = setOf(
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
        val channel = try {
            FileChannel.open(
                temp,
                openOptions,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
        } catch (_: UnsupportedOperationException) {
            FileChannel.open(temp, openOptions)
        }
        channel.use { ch ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) {
                ch.write(buf)
            }
            ch.force(true)
            writtenAttrs = Files.readAttributes(temp, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (writtenAttrs.isSymbolicLink || !writtenAttrs.isRegularFile || writtenAttrs.size() != bytes.size.toLong()) {
                throw UnsafePathException("temp_file_identity_invalid")
            }
        }
        val existingTarget = try {
            Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        }
        if (existingTarget != null && (existingTarget.isSymbolicLink || !existingTarget.isRegularFile)) {
            throw UnsafePathException("writable_target_not_regular_file")
        }
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        moved = true
        FileChannel.open(parent, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { dirChannel ->
            dirChannel.force(true)
        }
        return FileStamp(writtenAttrs.lastModifiedTime().toMillis(), writtenAttrs.size(), writtenAttrs.fileKey())
    } finally {
        if (!moved) {
            runCatching { Files.deleteIfExists(temp) }
        }
    }
}
