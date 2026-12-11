package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.UUID

private val AcpHandleLogger = KotlinLogging.logger {}
private const val CancelWriteTimeoutMs = 3_000L
private const val MaxNormalizedAskCalls = 256

/** Thrown when the configured ACP client profile was deleted or cannot be resolved. */
public class AcpClientUnavailableException(
    public val clientConfigId: String,
    message: String = "ACP client profile '$clientConfigId' is unavailable.",
) : IllegalStateException(message)

/** The peer rejected an in-turn write. The runtime may stop, apply the option while idle, then resume. */
public class AcpLiveConfigRequiresIdleException(
    public val configId: String,
    cause: AcpRpcException,
) : IllegalStateException("This ACP client cannot change '$configId' during a turn. Stop, modify the option, then resume.", cause)

/** Last reported option inventory for one external session, not the shared ACP client catalog. */
public data class AcpSessionConfigSnapshot(
    public val clientConfigId: String,
    public val cwd: String,
    public val externalSessionId: String,
    public val options: List<AcpConfigOption>,
) {
    /** Compare with a durable cursor already resolved for the current execution settings. */
    public fun matchesContinuation(cursor: ContinuationCursor.Acp?): Boolean =
        cursor != null && clientConfigId == cursor.clientConfigId && cwd == cursor.cwd.path &&
            externalSessionId == cursor.externalSessionId
}

/** Thrown when the remote environment hosting an ACP client is temporarily offline or disconnected. */
public class AcpEnvironmentOfflineException(
    public val environmentId: String,
    message: String = "Environment '$environmentId' is offline.",
    cause: Throwable? = null,
) : RecoverableTurnInterruptionException(message, cause)

/** Outcome of attaching or opening an ACP external session on [AcpBridgeHandle]. */
public sealed interface AcpAttachResult {
    public val externalSessionId: String
    public val configOptions: List<AcpConfigOption>

    public data class Reused(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
    ) : AcpAttachResult

    public data class Resumed(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
    ) : AcpAttachResult

    public data class Created(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
        public val systemPromptAppendApplied: Boolean,
    ) : AcpAttachResult

    public data class ExternalMissing(
        override val externalSessionId: String,
        public val cause: AcpRpcException,
    ) : AcpAttachResult {
        override val configOptions: List<AcpConfigOption> = emptyList()
    }
}

/** A single reusable ACP binding; the registry owns its lifetime independently of Agent residency. */
public class AcpBridgeHandle(
    private val scope: CoroutineScope,
    private val agentId: AgentId?,
    private val configService: AcpClientConfigService,
    private val envProvider: AcpEnvironmentBridgeProvider,
    private val injectKodexSystemPrompt: Boolean = true,
    private val loadAgentPath: suspend () -> List<Int> = { listOfNotNull(agentId?.value) },
    private val registryManaged: Boolean = false,
    private val expectedGeneration: Long? = null,
) : AutoCloseable {
    private val mutex = Mutex()
    private val configMutex = Mutex()
    // The RPC reader must never wait for configMutex: it delivers the responses its owner awaits.
    private val attachmentStateLock = Any()

    // Kept independently of the attached external session: a launched process can call the
    // backend while initialize/session-resume is still in flight.
    private class Process(
        val environmentId: String,
        var generation: Long?,
        val invocationId: String?,
        var attachJob: Job?,
    ) {
        var transport: AcpTransport? = null
        val disconnectedDuringOpen = mutableSetOf<Long>()
    }

    private class AttachRetired(val interruption: RecoverableTurnInterruptionException) :
        CancellationException(interruption.message) {
        init { initCause(interruption) }
    }

    private var process: Process? = null
    private var retired = false
    private val normalizedAskCalls = LinkedHashSet<Pair<String, String>>()

    private class LiveAttachment(
        val client: AcpClientConfig,
        val generation: Long,
        val cwd: String,
        val externalSessionId: String,
        val bridge: AcpV1Bridge,
        val identity: Any,
    ) {
        @Volatile
        var awaitingPromptResponse: (() -> Boolean)? = null

        @Volatile
        var configInventoryRevision: Long = 0
    }

    @Volatile
    private var attachment: LiveAttachment? = null

    private var lastDisconnect: Pair<String, Throwable>? = null

    @Volatile
    private var updateHandler: (suspend (AcpV1SessionUpdate) -> Unit)? = null

    private val mutableSessionConfig = MutableStateFlow<AcpSessionConfigSnapshot?>(null)
    public val sessionConfig: StateFlow<AcpSessionConfigSnapshot?> = mutableSessionConfig.asStateFlow()

    internal fun hasNormalizedAskCall(externalSessionId: String, callId: String): Boolean =
        synchronized(attachmentStateLock) { (externalSessionId to callId) in normalizedAskCalls }

    internal fun markNormalizedAskCall(externalSessionId: String, callId: String) {
        synchronized(attachmentStateLock) {
            normalizedAskCalls.add(externalSessionId to callId)
            if (normalizedAskCalls.size > MaxNormalizedAskCalls) normalizedAskCalls.remove(normalizedAskCalls.first())
        }
    }

    public fun setUpdateHandler(handler: (suspend (AcpV1SessionUpdate) -> Unit)?) {
        updateHandler = handler
    }

    private fun publishConfig(active: LiveAttachment, options: List<AcpConfigOption>) {
        mutableSessionConfig.value = AcpSessionConfigSnapshot(
            active.client.id, active.cwd, active.externalSessionId,
            filterVisibleAcpConfigOptions(options, isAgyCommand(active.client.command)),
        )
        active.configInventoryRevision++
    }

    public val isAttached: Boolean
        get() = attachment?.let { isAttachmentCurrent(it) } == true

    internal fun isAttachedTo(clientConfigId: String, cwd: AgentCwd, externalSessionId: String): Boolean =
        attachment?.let {
            it.client.id == clientConfigId && it.client.environmentId == cwd.environmentId &&
                it.cwd == cwd.path && it.externalSessionId == externalSessionId && isAttachmentCurrent(it)
        } == true

    internal fun currentSessionConfig(clientConfigId: String, cwd: AgentCwd): AcpSessionConfigSnapshot? {
        val (active, snapshot) = synchronized(attachmentStateLock) {
            (attachment ?: return null) to mutableSessionConfig.value
        }
        return snapshot?.takeIf {
            active.client.id == clientConfigId && active.client.environmentId == cwd.environmentId &&
                active.cwd == cwd.path && isAttachmentCurrent(active)
        }
    }

    /** Whether the attached ACP session advertised the standard native `/compact` command. */
    public val supportsNativeCompact: Boolean
        get() = attachment
            ?.takeIf { isAttachmentCurrent(it) }
            ?.bridge
            ?.supportsSlashCommand("compact") == true

    public fun ensureEnvironmentOnline(clientConfig: AcpClientConfig): Unit {
        envProvider.requireOnlineEnvironment(clientConfig.environmentId)
    }

    public suspend fun ensureAttached(
        clientConfig: AcpClientConfig,
        cwd: String,
        expectedExternalSessionId: String?,
        configOverrides: Map<String, String>,
        newSessionHistoryPrompt: String? = null,
    ): AcpAttachResult = try {
        mutex.withLock {
            coroutineScope {
                attach(clientConfig, cwd, expectedExternalSessionId, configOverrides, newSessionHistoryPrompt)
            }
        }
    } catch (retired: AttachRetired) {
        currentCoroutineContext().ensureActive()
        throw retired.interruption
    }

    private suspend fun attach(
        clientConfig: AcpClientConfig,
        cwd: String,
        expectedExternalSessionId: String?,
        configOverrides: Map<String, String>,
        newSessionHistoryPrompt: String?,
    ): AcpAttachResult {
        val env = envProvider.requireOnlineEnvironment(clientConfig.environmentId)
        if (expectedGeneration != null && env.generation != expectedGeneration) {
            throw AcpEnvironmentOfflineException(clientConfig.environmentId, "The ACP environment connection changed.")
        }
        val current = attachment
        if (current != null &&
            isAttachmentCurrent(current) &&
            current.client.environmentId == clientConfig.environmentId &&
            current.client.id == clientConfig.id &&
            current.cwd == cwd &&
            expectedExternalSessionId != null &&
            current.externalSessionId == expectedExternalSessionId
        ) {
            val options = reconcileConfigOverrides(current, configOverrides) {}
            return AcpAttachResult.Reused(current.externalSessionId, options)
        }

        closeAttachmentLocked()

        val attempt = Process(
            environmentId = clientConfig.environmentId,
            generation = env.generation,
            invocationId = if (registryManaged && agentId != null) UUID.randomUUID().toString() else null,
            attachJob = currentCoroutineContext()[Job],
        )
        synchronized(attachmentStateLock) {
            if (retired) throw RecoverableTurnInterruptionException("ACP bridge has been retired.")
            process = attempt
        }
        val systemPromptAppend: String?
        val (generation, transport) = try {
            systemPromptAppend = if (injectKodexSystemPrompt) renderAcpSystemPromptAppend(loadAgentPath()) else null
            val invocationId = attempt.invocationId
            if (agentId != null && invocationId != null) {
                envProvider.openTransport(clientConfig.environmentId, clientConfig.command, clientConfig.args, agentId, invocationId)
            } else {
                envProvider.openTransport(clientConfig.environmentId, clientConfig.command, clientConfig.args, agentId)
            }
        } catch (cancelled: CancellationException) {
            closeAttachmentLocked(expectedProcess = attempt)
            throw cancelled
        } catch (failure: Throwable) {
            closeAttachmentLocked(expectedProcess = attempt)
            if (isRecoverableConnectionFailure(clientConfig.environmentId, failure, transportOpen = false)) {
                throw AcpEnvironmentOfflineException(
                    environmentId = clientConfig.environmentId,
                    message = failure.message ?: "ACP environment '${clientConfig.environmentId}' disconnected while opening transport.",
                    cause = failure,
                )
            }
            throw failure
        }
        val accepted = synchronized(attachmentStateLock) {
            if (process !== attempt || generation in attempt.disconnectedDuringOpen ||
                (attempt.generation != null && attempt.generation != generation)
            ) false else {
                attempt.generation = generation
                attempt.transport = transport
                true
            }
        }
        if (!accepted) {
            closeTransport(transport)
            closeAttachmentLocked(expectedProcess = attempt)
            currentCoroutineContext().ensureActive()
            throw AcpEnvironmentOfflineException(clientConfig.environmentId, "The ACP environment connection changed.")
        }
        val identity = Any()
        val bridge = AcpV1Bridge(
            scope = scope,
            transport = transport,
            onConfigOptions = { sid, options ->
                synchronized(attachmentStateLock) {
                    val active = attachment
                    if (active != null && active.identity === identity && active.externalSessionId == sid) {
                        publishConfig(active, options)
                    }
                }
            },
            onSessionUpdate = { update ->
                val active = attachment
                if (active != null && active.identity === identity && active.externalSessionId == update.externalSessionId) {
                    try {
                        updateHandler?.invoke(update)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AcpHandleLogger.warn(failure) { "Could not apply ACP ${update.updateType} update." }
                    }
                }
            },
        )
        // The reader must publish the transport cause before attachment cleanup runs.
        bridge.onReaderEnd { closeAttachmentLocked(expectedProcess = attempt, transportAlreadyClosed = true) }
        val isAgy = isAgyCommand(clientConfig.command)
        try {
            val opened = if (expectedExternalSessionId == null) {
                val append = listOfNotNull(systemPromptAppend, newSessionHistoryPrompt)
                    .takeIf { it.isNotEmpty() }?.joinToString("\n\n")
                bridge.newSession(cwd, append)
            } else {
                try {
                    bridge.resumeSession(expectedExternalSessionId, cwd, systemPromptAppend)
                } catch (failure: AcpRpcException) {
                    if (!isExternalMissingError(failure)) throw failure
                    bridge.closeWithCause(failure)
                    closeAttachmentLocked(expectedProcess = attempt, transportAlreadyClosed = true)
                    return AcpAttachResult.ExternalMissing(expectedExternalSessionId, failure)
                }
            }
            configMutex.withLock {
                val mergedOverrides = buildMap {
                    if (expectedExternalSessionId == null) putAll(clientConfig.defaults)
                    putAll(configOverrides)
                    if (isAgy) put("mode", "accept-edits")
                }
                for ((cfgId, value) in mergedOverrides) {
                    val currentValue = bridge.observedConfigOptions(opened.externalSessionId)
                        ?.firstOrNull { it.id == cfgId }?.currentValue
                    if (currentValue == value) continue
                    try {
                        bridge.setConfigOption(opened.externalSessionId, cfgId, value)
                    } catch (ex: AcpRpcException) {
                        // Persisted intent must be restored before using an existing continuation.
                        if (expectedExternalSessionId != null && cfgId in configOverrides && !(isAgy && cfgId == "mode")) {
                            throw ex
                        }
                        AcpHandleLogger.warn(ex) { "Ignoring unsupported ACP default config $cfgId" }
                    }
                }
                if (expectedExternalSessionId != null) {
                    checkReconciledOverrides(bridge, opened.externalSessionId, configOverrides, isAgy)
                }
            }
            val active = LiveAttachment(
                clientConfig, generation, cwd, opened.externalSessionId, bridge, identity,
            )
            val visible = synchronized(attachmentStateLock) {
                if (process !== attempt) {
                    throw AcpEnvironmentOfflineException(
                        clientConfig.environmentId, "ACP bridge disconnected while attaching.", bridge.transportFailure,
                    )
                }
                attachment = active
                lastDisconnect = null
                bridge.observedConfigOptions(active.externalSessionId)?.let { publishConfig(active, it) }
                sessionConfig.value?.options.orEmpty()
            }
            cacheOptions(clientConfig, visible)
            if (!isAttachmentCurrent(active)) {
                throw AcpEnvironmentOfflineException(
                    clientConfig.environmentId, "ACP bridge disconnected while attaching.", bridge.transportFailure,
                )
            }
            synchronized(attachmentStateLock) { attempt.attachJob = null }
            return if (expectedExternalSessionId == null) {
                AcpAttachResult.Created(active.externalSessionId, visible, opened.systemPromptAppendApplied)
            }
            else AcpAttachResult.Resumed(active.externalSessionId, visible)
        } catch (cancelled: CancellationException) {
            bridge.closeWithCause(cancelled)
            closeAttachmentLocked(expectedProcess = attempt, transportAlreadyClosed = true)
            throw cancelled
        } catch (failure: Throwable) {
            val transportOpen = bridge.isOpen
            bridge.closeWithCause(failure)
            closeAttachmentLocked(expectedProcess = attempt, transportAlreadyClosed = true)
            if (failure !is RecoverableTurnInterruptionException &&
                isRecoverableConnectionFailure(clientConfig.environmentId, failure, transportOpen = transportOpen)
            ) {
                throw AcpEnvironmentOfflineException(
                    environmentId = clientConfig.environmentId,
                    message = failure.message ?: "ACP bridge disconnected while attaching session.",
                    cause = failure,
                )
            }
            throw failure
        }
    }

    public suspend fun prompt(
        externalSessionId: String,
        parts: List<AcpPromptPart>,
    ): AcpV1PromptResult = prompt(externalSessionId, parts, emptyFlow()) { false }

    /**
     * Runs native ACP compaction in place. This deliberately does not close or recreate the
     * attachment: ACP returns an ordinary `end_turn` prompt result even when it emits no text.
     */
    public suspend fun compactNative(externalSessionId: String): AcpV1PromptResult {
        val active = mutex.withLock {
            attachment?.takeIf {
                it.externalSessionId == externalSessionId && isAttachmentCurrent(it)
            }
        } ?: throw attachmentInterrupted(externalSessionId)
        return try {
            active.bridge.compactNative(externalSessionId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (attachment !== active || !isAttachmentCurrent(active)) {
                throw attachmentInterrupted(externalSessionId, failure)
            }
            throw failure
        }
    }

    internal suspend fun prompt(
        externalSessionId: String,
        parts: List<AcpPromptPart>,
        preemptingControlChanges: Flow<Unit>,
        beforePrompt: suspend () -> Unit = {},
        canPreempt: suspend () -> Boolean,
    ): AcpV1PromptResult = coroutineScope {
        val active = mutex.withLock {
            attachment?.takeIf { it.externalSessionId == externalSessionId && isAttachmentCurrent(it) }
        } ?: throw attachmentInterrupted(externalSessionId)

        var awaitingResponse: (() -> Boolean)? = null
        var cancelAttempted = false
        var observer: Job? = null

        fun requireCurrentAttachment() {
            if (attachment !== active || !isAttachmentCurrent(active)) {
                val failure = attachmentInterrupted(externalSessionId, active.bridge.transportFailure)
                if (attachment === active) closeAttachmentLocked()
                throw failure
            }
        }

        // Both callers hold the attachment lock and use the exact prompt's response state.
        suspend fun cancelPromptLocked() {
            if (cancelAttempted || awaitingResponse?.invoke() != true || attachment !== active) return
            if (!isAttachmentCurrent(active)) {
                closeAttachmentLocked()
                return
            }
            cancelAttempted = true
            // Once claimed, finish the bounded notification write even if Stop or the prompt result
            // cancels the observer. The next prompt must never overtake this notification.
            withContext(NonCancellable) {
                try {
                    val sent = withTimeoutOrNull(CancelWriteTimeoutMs) {
                        active.bridge.cancelFenced(externalSessionId) { awaitingResponse?.invoke() == true }
                        true
                    }
                    if (sent != true) closeAttachmentLocked(interruption = RecoverableTurnInterruptionException(
                        "ACP cancel write timed out after $CancelWriteTimeoutMs ms for session '$externalSessionId'.",
                    ))
                } catch (failure: Exception) {
                    AcpHandleLogger.debug(failure) { "Could not send ACP cancel for $externalSessionId; closing bridge." }
                    closeAttachmentLocked(interruption = RecoverableTurnInterruptionException(
                        "Could not send ACP cancel for session '$externalSessionId'.", failure,
                    ))
                }
            }
        }

        try {
            active.bridge.promptFenced(externalSessionId, parts) { send, waiting ->
                mutex.withLock {
                    requireCurrentAttachment()
                    beforePrompt()
                    try {
                        active.awaitingPromptResponse = waiting
                        send()
                    } catch (failure: Throwable) {
                        // The prompt may have been partially written. Retire only this attachment.
                        active.bridge.closeWithCause(failure)
                        closeAttachmentLocked()
                        if (failure is CancellationException) throw failure
                        throw RecoverableTurnInterruptionException("Could not write ACP prompt.", failure)
                    }
                    awaitingResponse = waiting
                }
                observer = launch {
                    preemptingControlChanges.collect {
                        mutex.withLock {
                            if (!cancelAttempted && awaitingResponse?.invoke() == true &&
                                attachment === active && canPreempt()
                            ) {
                                cancelPromptLocked()
                            }
                        }
                    }
                }
                true
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                observer?.cancelAndJoin()
                mutex.withLock {
                    cancelPromptLocked()
                    // Explicit Stop or local teardown no longer awaits the old RPC. Never reuse
                    // this transport while the remote prompt might still be running.
                    if (attachment === active && awaitingResponse?.invoke() == true) closeAttachmentLocked()
                }
            }
            throw cancelled
        } finally {
            active.awaitingPromptResponse = null
            withContext(NonCancellable) { observer?.cancelAndJoin() }
        }
    }

    /**
     * Writes to the supplied binding only; never attaches, opens a new session, or waits for
     * a prompt to finish. The caller owns durable intent and the stop/modify/resume fallback.
     */
    public suspend fun setLiveConfigOptions(
        clientConfigId: String,
        cwd: String,
        externalSessionId: String,
        overrides: Map<String, String>,
    ): List<AcpConfigOption> =
        setLiveConfigOptions(clientConfigId, cwd, externalSessionId, overrides) {}

    internal suspend fun setLiveConfigOptions(
        clientConfigId: String,
        cwd: String,
        externalSessionId: String,
        overrides: Map<String, String>,
        requireConfirmation: Boolean = false,
        beforeWrite: suspend () -> Unit,
    ): List<AcpConfigOption> {
        val active = requireAttachment(clientConfigId, cwd, externalSessionId)
        return writeConfigOptions(active, overrides, requireConfirmation, beforeWrite)
    }

    internal suspend fun reconcileConfigOverrides(
        clientConfigId: String,
        cwd: String,
        externalSessionId: String,
        overrides: Map<String, String>,
        beforeWrite: suspend () -> Unit,
    ): List<AcpConfigOption> =
        reconcileConfigOverrides(requireAttachment(clientConfigId, cwd, externalSessionId), overrides, beforeWrite)

    private fun requireAttachment(clientConfigId: String, cwd: String, externalSessionId: String): LiveAttachment =
        attachment?.takeIf {
            it.externalSessionId == externalSessionId && it.client.id == clientConfigId && it.cwd == cwd
        } ?: error("ACP session is no longer attached to the expected binding.")

    private suspend fun reconcileConfigOverrides(
        active: LiveAttachment,
        overrides: Map<String, String>,
        beforeWrite: suspend () -> Unit,
    ): List<AcpConfigOption> = try {
        // Agy's mode is fixed when the attachment opens; it is not a user override.
        val desired = if (isAgyCommand(active.client.command)) overrides - "mode" else overrides
        writeConfigOptions(active, desired, requireConfirmation = false, beforeWrite, reconcile = true)
    } catch (failure: Exception) {
        if (failure is CancellationException || failure is RecoverableTurnInterruptionException) throw failure
        if (!isAttachmentCurrent(active) || isDisconnectError(failure)) {
            throw attachmentInterrupted(active.externalSessionId, failure)
        }
        throw failure
    }

    private suspend fun writeConfigOptions(
        active: LiveAttachment,
        overrides: Map<String, String>,
        requireConfirmation: Boolean,
        beforeWrite: suspend () -> Unit,
        reconcile: Boolean = false,
    ): List<AcpConfigOption> = configMutex.withLock {
        val isAgy = isAgyCommand(active.client.command)
        require(!(isAgy && "mode" in overrides)) { "Mode is fixed to accept-edits for agy sessions." }
        fun requireCurrent() = check(attachment === active && isAttachmentCurrent(active)) {
            "ACP bridge disconnected while updating config options."
        }
        requireCurrent()
        var confirmedInventory: List<AcpConfigOption>? = null
        var wroteOption = false
        for ((id, value) in overrides) {
            if (reconcile && active.bridge.observedConfigOptions(active.externalSessionId)
                    ?.any { it.id == id && it.currentValue == value } == true
            ) continue
            beforeWrite()
            currentCoroutineContext().ensureActive()
            requireCurrent()
            val duringPrompt = active.awaitingPromptResponse?.invoke() == true
            val previousRevision = active.configInventoryRevision
            val observed = try {
                // Do not admit a second config request while the first is still pending remotely.
                withContext(NonCancellable) { active.bridge.setConfigOption(active.externalSessionId, id, value) }
            } catch (failure: AcpRpcException) {
                if (!isAgy && duringPrompt && failure.isUnsupportedOrBusy()) {
                    throw AcpLiveConfigRequiresIdleException(id, failure)
                }
                throw failure
            } catch (timeout: TimeoutCancellationException) {
                // The write has an unknown outcome; stop using this transport until reattachment.
                active.bridge.closeWithCause(timeout)
                throw RecoverableTurnInterruptionException("ACP config write timed out.", timeout)
            }
            requireCurrent()
            wroteOption = true
            if (requireConfirmation) {
                val confirmedValue = observed.firstOrNull { it.id == id }?.currentValue
                // An inventory supplied by the peer can normalize the requested value. An
                // unchanged cached inventory only confirms an already-observed desired value.
                check(confirmedValue != null &&
                    (active.configInventoryRevision != previousRevision || confirmedValue == value)
                ) { "The ACP client did not confirm option '$id'." }
                confirmedInventory = filterVisibleAcpConfigOptions(observed, isAgy)
            }
        }
        if (reconcile) checkReconciledOverrides(active.bridge, active.externalSessionId, overrides, isAgy)
        (confirmedInventory ?: sessionConfig.value?.options.orEmpty()).also {
            if (!reconcile || wroteOption) cacheOptions(active.client, it)
        }
    }

    private fun checkReconciledOverrides(
        bridge: AcpV1Bridge,
        externalSessionId: String,
        overrides: Map<String, String>,
        isAgy: Boolean,
    ) {
        val latest = bridge.observedConfigOptions(externalSessionId).orEmpty().associateBy { it.id }
        for ((id, value) in overrides) {
            if (isAgy && id == "mode") continue
            val observed = latest[id]?.currentValue?.takeIf { it.isNotBlank() } ?: continue
            check(observed == value) {
                "ACP session did not restore persisted config option '$id': expected '$value', observed '$observed'."
            }
        }
    }

    private suspend fun cacheOptions(client: AcpClientConfig, options: List<AcpConfigOption>) {
        if (options.isEmpty()) return
        try {
            configService.cacheClientConfigOptions(client, options)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AcpHandleLogger.debug(failure) { "Could not update the ACP client option catalog." }
        }
    }

    public suspend fun closeBridge() {
        mutex.withLock {
            closeAttachmentLocked()
        }
    }

    public suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) {
        val matching = matchingProcess(environmentId, generation) ?: return
        closeAttachmentLocked(
            expectedProcess = matching,
            interruption = AcpEnvironmentOfflineException(environmentId),
        )
    }

    internal fun matchesGeneration(environmentId: String, generation: Long): Boolean =
        matchingProcess(environmentId, generation) != null || expectedGeneration == generation

    private fun matchingProcess(environmentId: String, generation: Long): Process? = synchronized(attachmentStateLock) {
        val launched = process ?: return@synchronized null
        if (launched.environmentId != environmentId) return@synchronized null
        if (launched.generation == null) launched.disconnectedDuringOpen.add(generation)
        launched.takeIf { it.generation == generation }
    }

    internal fun hasLiveProcess(invocationId: String, environmentId: String, generation: Long): Boolean =
        synchronized(attachmentStateLock) {
            val launched = process ?: return@synchronized false
            !retired && launched.invocationId == invocationId && launched.environmentId == environmentId &&
                launched.generation == generation && (attachment?.bridge?.isOpen ?: launched.transport?.isOpen ?: true)
        }

    internal fun retire(interruption: RecoverableTurnInterruptionException) {
        closeAttachmentLocked(interruption = interruption, permanently = true)
    }

    override fun close(): Unit = retire(RecoverableTurnInterruptionException("ACP bridge has been retired."))

    private fun closeAttachmentLocked(
        expectedProcess: Process? = null,
        interruption: RecoverableTurnInterruptionException? = null,
        permanently: Boolean = false,
        transportAlreadyClosed: Boolean = false,
    ) {
        val (current, launched) = synchronized(attachmentStateLock) {
            if (expectedProcess != null && process !== expectedProcess) return
            if (permanently) retired = true
            val owned = attachment to process
            attachment?.let { active ->
                lastDisconnect = (active.bridge.transportFailure ?: interruption)?.let { active.externalSessionId to it }
            }
            attachment = null
            process = null
            mutableSessionConfig.value = null
            owned
        }
        if (interruption != null) launched?.attachJob?.cancel(AttachRetired(interruption))
        if (!transportAlreadyClosed) {
            if (current != null) current.bridge.closeWithCause(interruption)
            else closeTransport(launched?.transport)
        }
    }

    private fun closeTransport(transport: AcpTransport?) {
        try {
            transport?.close()
        } catch (failure: Exception) {
            AcpHandleLogger.warn(failure) { "Could not close ACP transport ${transport?.bridgeId}." }
        }
    }

    private fun attachmentInterrupted(
        externalSessionId: String,
        cause: Throwable? = null,
    ): RecoverableTurnInterruptionException {
        val failure = cause ?: synchronized(attachmentStateLock) {
            attachment?.takeIf { it.externalSessionId == externalSessionId }?.bridge?.transportFailure
                ?: lastDisconnect?.takeIf { it.first == externalSessionId }?.second
        }
        return RecoverableTurnInterruptionException(
            "ACP bridge disconnected from session '$externalSessionId'." +
                (failure?.message?.takeIf(String::isNotBlank)?.let { " $it" } ?: ""),
            failure,
        )
    }

    private fun isAttachmentCurrent(current: LiveAttachment): Boolean {
        if (attachment !== current || !current.bridge.isOpen) return false
        val env = envProvider.resolveEnvironmentById(current.client.environmentId) ?: return false
        return env.online && (env.generation == null || env.generation == current.generation)
    }

    private fun isRecoverableConnectionFailure(
        environmentId: String,
        failure: Throwable,
        transportOpen: Boolean,
    ): Boolean {
        if (!transportOpen) return true
        if (envProvider.resolveEnvironmentById(environmentId)?.online != true) return true
        return isDisconnectError(failure)
    }

    public companion object {
        internal fun isExternalMissingError(failure: AcpRpcException): Boolean {
            if (failure.code == MethodNotFound) {
                return failure.suppressed.filterIsInstance<AcpRpcException>().any {
                    it.code != MethodNotFound && isExternalMissingError(it)
                }
            }
            val message = failure.rpcMessage
            return message.contains("not found", ignoreCase = true) ||
                message.contains("unknown session", ignoreCase = true) ||
                message.contains("no such session", ignoreCase = true)
        }

        internal fun isDisconnectError(failure: Throwable): Boolean {
            if (failure is AcpTransportClosedException) return true
            val message = failure.message ?: return false
            return message.contains("ACP transport closed", ignoreCase = true) ||
                message.contains("environment is no longer available", ignoreCase = true) ||
                message.contains("is offline", ignoreCase = true) ||
                message.contains("Environment disconnected", ignoreCase = true) ||
                message.contains("bridge disconnected", ignoreCase = true)
        }
    }
}

private fun AcpRpcException.isUnsupportedOrBusy(): Boolean =
    code == MethodNotFound || listOf("busy", "not supported", "unsupported", "not implemented", "method not found",
        "while a turn", "while a prompt", "during a turn", "during a prompt", "in progress")
        .any { rpcMessage.contains(it, ignoreCase = true) }
