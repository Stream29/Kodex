package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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

private val AcpHandleLogger = KotlinLogging.logger {}
private const val CancelWriteTimeoutMs = 3_000L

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
)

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
    ) : AcpAttachResult

    public data object ExternalMissing : AcpAttachResult {
        override val externalSessionId: String = ""
        override val configOptions: List<AcpConfigOption> = emptyList()
    }
}

/**
 * 1:1 session-scoped ACP bridge handle attached to a single resident `KodexAgentSession` /
 * `AgentRuntime`.
 *
 * Lifecycle follows `SessionResidencyTable` eviction, `reconfigureAgentExecution`, `compact()`,
 * and remote environment daemon disconnect notifications.
 */
public class AcpBridgeHandle(
    private val scope: CoroutineScope,
    private val agentId: AgentId?,
    private val configService: AcpClientConfigService,
    private val envProvider: AcpEnvironmentBridgeProvider,
    private val injectKodexSystemPrompt: Boolean = true,
    private val loadAgentPath: suspend () -> List<Int> = { listOfNotNull(agentId?.value) },
) : AutoCloseable {
    private val mutex = Mutex()
    private val configMutex = Mutex()
    // The RPC reader must never wait for configMutex: it delivers the responses its owner awaits.
    private val attachmentStateLock = Any()

    private class LiveAttachment(
        val client: AcpClientConfig,
        val generation: Long,
        val cwd: String,
        val externalSessionId: String,
        val bridge: AcpV1Bridge,
        val identity: Any,
        var historyPrompt: String?,
    ) {
        @Volatile
        var awaitingPromptResponse: (() -> Boolean)? = null
    }

    @Volatile
    private var attachment: LiveAttachment? = null

    @Volatile
    private var updateHandler: (suspend (AcpV1SessionUpdate) -> Unit)? = null

    private val mutableSessionConfig = MutableStateFlow<AcpSessionConfigSnapshot?>(null)
    public val sessionConfig: StateFlow<AcpSessionConfigSnapshot?> = mutableSessionConfig.asStateFlow()

    public fun setUpdateHandler(handler: (suspend (AcpV1SessionUpdate) -> Unit)?) {
        updateHandler = handler
    }

    private fun publishConfig(active: LiveAttachment, options: List<AcpConfigOption>) {
        mutableSessionConfig.value = AcpSessionConfigSnapshot(
            active.client.id, active.cwd, active.externalSessionId,
            filterVisibleAcpConfigOptions(options, isAgyCommand(active.client.command)),
        )
    }

    public val isAttached: Boolean
        get() = attachment?.let { isAttachmentCurrent(it) } == true

    /** Whether the attached ACP session advertised the standard native `/compact` command. */
    public val supportsNativeCompact: Boolean
        get() = attachment
            ?.takeIf { isAttachmentCurrent(it) }
            ?.bridge
            ?.supportsSlashCommand("compact") == true

    public fun ensureEnvironmentOnline(clientConfig: AcpClientConfig) {
        val env = envProvider.resolveEnvironmentById(clientConfig.environmentId)
        if (env?.online != true) {
            throw AcpEnvironmentOfflineException(
                environmentId = clientConfig.environmentId,
                message = "Environment '${env?.displayName ?: clientConfig.environmentId}' is offline.",
            )
        }
    }

    public suspend fun ensureAttached(
        clientConfig: AcpClientConfig,
        cwd: String,
        expectedExternalSessionId: String?,
        configOverrides: Map<String, String>,
        newSessionHistoryPrompt: String? = null,
    ): AcpAttachResult = mutex.withLock {
        ensureEnvironmentOnline(clientConfig)
        val current = attachment
        if (current != null &&
            isAttachmentCurrent(current) &&
            current.client.environmentId == clientConfig.environmentId &&
            current.client.id == clientConfig.id &&
            current.cwd == cwd &&
            expectedExternalSessionId != null &&
            current.externalSessionId == expectedExternalSessionId
        ) {
            return@withLock AcpAttachResult.Reused(current.externalSessionId, sessionConfig.value?.options.orEmpty())
        }

        closeAttachmentLocked()

        val systemPromptAppend = if (injectKodexSystemPrompt) renderAcpSystemPromptAppend(loadAgentPath()) else null
        val (generation, transport) = try {
            envProvider.openTransport(
                environmentId = clientConfig.environmentId,
                command = clientConfig.command,
                args = clientConfig.args,
                agentId = agentId,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (isRecoverableConnectionFailure(clientConfig.environmentId, failure, transportOpen = false)) {
                throw AcpEnvironmentOfflineException(
                    environmentId = clientConfig.environmentId,
                    message = failure.message ?: "ACP environment '${clientConfig.environmentId}' disconnected while opening transport.",
                    cause = failure,
                )
            }
            throw failure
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
        val isAgy = isAgyCommand(clientConfig.command)
        try {
            val opened = if (expectedExternalSessionId == null) {
                val append = listOfNotNull(systemPromptAppend, newSessionHistoryPrompt)
                    .takeIf { it.isNotEmpty() }?.joinToString("\n\n")
                bridge.newSession(cwd, append)
            } else {
                try {
                    bridge.resumeSession(expectedExternalSessionId, cwd, systemPromptAppend)
                } catch (ex: Exception) {
                    if (ex !is CancellationException && isExternalMissingError(ex)) {
                        bridge.close()
                        return@withLock AcpAttachResult.ExternalMissing
                    }
                    throw ex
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
                    val latest = bridge.observedConfigOptions(opened.externalSessionId).orEmpty().associateBy { it.id }
                    for ((id, value) in configOverrides) {
                        if (isAgy && id == "mode") continue
                        val observed = latest[id]?.currentValue?.takeIf { it.isNotBlank() } ?: continue
                        check(observed == value) { "ACP session did not restore persisted config option '$id'." }
                    }
                }
            }
            val active = LiveAttachment(
                clientConfig, generation, cwd, opened.externalSessionId, bridge, identity,
                newSessionHistoryPrompt.takeIf { expectedExternalSessionId == null && !opened.systemPromptAppendApplied },
            )
            val visible = synchronized(attachmentStateLock) {
                attachment = active
                bridge.observedConfigOptions(active.externalSessionId)?.let { publishConfig(active, it) }
                sessionConfig.value?.options.orEmpty()
            }
            cacheOptions(clientConfig, visible)
            if (expectedExternalSessionId == null) AcpAttachResult.Created(active.externalSessionId, visible)
            else AcpAttachResult.Resumed(active.externalSessionId, visible)
        } catch (cancelled: CancellationException) {
            if (attachment?.identity === identity) closeAttachmentLocked()
            runCatching { bridge.close() }
            throw cancelled
        } catch (failure: Throwable) {
            val transportOpen = transport.isOpen
            if (attachment?.identity === identity) closeAttachmentLocked()
            runCatching { bridge.close() }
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
        } ?: throw RecoverableTurnInterruptionException(
            "ACP bridge is not attached to session '$externalSessionId'.",
        )
        return try {
            active.bridge.compactNative(externalSessionId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (attachment !== active || !isAttachmentCurrent(active)) {
                throw RecoverableTurnInterruptionException(
                    "ACP bridge disconnected from session '$externalSessionId'.",
                    failure,
                )
            }
            throw failure
        }
    }

    internal suspend fun prompt(
        externalSessionId: String,
        parts: List<AcpPromptPart>,
        steerChanges: Flow<Unit>,
        beforePrompt: suspend () -> Unit = {},
        canCancelForSteer: suspend () -> Boolean,
    ): AcpV1PromptResult = coroutineScope {
        val active = mutex.withLock {
            attachment?.takeIf { it.externalSessionId == externalSessionId && isAttachmentCurrent(it) }
        } ?: throw RecoverableTurnInterruptionException("ACP bridge is not attached to session '$externalSessionId'.")

        var awaitingResponse: (() -> Boolean)? = null
        var cancelAttempted = false
        var observer: Job? = null

        fun requireCurrentAttachment() {
            if (attachment !== active || !isAttachmentCurrent(active)) {
                if (attachment === active) closeAttachmentLocked()
                throw RecoverableTurnInterruptionException("ACP bridge disconnected from session '$externalSessionId'.")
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
                    if (sent != true) closeAttachmentLocked()
                } catch (failure: Exception) {
                    AcpHandleLogger.debug(failure) { "Could not send ACP cancel for $externalSessionId; closing bridge." }
                    closeAttachmentLocked()
                }
            }
        }

        try {
            val promptParts = listOfNotNull(active.historyPrompt?.let(AcpPromptPart::Text)) + parts
            active.bridge.promptFenced(externalSessionId, promptParts) { send, waiting ->
                mutex.withLock {
                    requireCurrentAttachment()
                    beforePrompt()
                    try {
                        active.awaitingPromptResponse = waiting
                        send()
                        active.historyPrompt = null
                    } catch (failure: Throwable) {
                        // The prompt may have been partially written. Retire only this attachment.
                        closeAttachmentLocked()
                        if (failure is CancellationException) throw failure
                        throw RecoverableTurnInterruptionException("Could not write ACP prompt.", failure)
                    }
                    awaitingResponse = waiting
                }
                observer = launch {
                    steerChanges.collect {
                        mutex.withLock {
                            if (!cancelAttempted && awaitingResponse?.invoke() == true &&
                                attachment === active && canCancelForSteer()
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

    public suspend fun setConfigOption(
        clientConfig: AcpClientConfig,
        cwd: String,
        externalSessionId: String?,
        configOverrides: Map<String, String>,
        configId: String,
        value: String,
    ): Pair<String, List<AcpConfigOption>> =
        setConfigOption(clientConfig, cwd, externalSessionId, configOverrides, configId, value) {}

    internal suspend fun setConfigOption(
        clientConfig: AcpClientConfig,
        cwd: String,
        externalSessionId: String?,
        configOverrides: Map<String, String>,
        configId: String,
        value: String,
        beforeWrite: suspend () -> Unit,
    ): Pair<String, List<AcpConfigOption>> {
        val isAgy = isAgyCommand(clientConfig.command)
        require(!(isAgy && configId == "mode")) { "Mode is fixed to accept-edits for agy sessions." }
        val attached = ensureAttached(clientConfig, cwd, externalSessionId, configOverrides)
        val resolvedExternalId = when (attached) {
            is AcpAttachResult.ExternalMissing -> {
                val created = ensureAttached(clientConfig, cwd, null, configOverrides)
                check(created is AcpAttachResult.Created) { "Expected fresh ACP session creation." }
                created.externalSessionId
            }
            else -> attached.externalSessionId
        }
        val active = attachment?.takeIf {
            it.externalSessionId == resolvedExternalId && it.client.id == clientConfig.id && it.cwd == cwd
        } ?: error("ACP bridge disconnected while updating config option.")
        return resolvedExternalId to writeConfigOptions(active, mapOf(configId to value), beforeWrite)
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
    ): List<AcpConfigOption> {
        val active = attachment?.takeIf {
            it.externalSessionId == externalSessionId && it.client.id == clientConfigId && it.cwd == cwd
        } ?: error("ACP session is no longer attached to the expected binding.")
        return writeConfigOptions(active, overrides) {}
    }

    private suspend fun writeConfigOptions(
        active: LiveAttachment,
        overrides: Map<String, String>,
        beforeWrite: suspend () -> Unit,
    ): List<AcpConfigOption> = configMutex.withLock {
        val isAgy = isAgyCommand(active.client.command)
        require(!(isAgy && "mode" in overrides)) { "Mode is fixed to accept-edits for agy sessions." }
        fun requireCurrent() = check(attachment === active && isAttachmentCurrent(active)) {
            "ACP bridge disconnected while updating config options."
        }
        requireCurrent()
        for ((id, value) in overrides) {
            beforeWrite()
            currentCoroutineContext().ensureActive()
            requireCurrent()
            val duringPrompt = active.awaitingPromptResponse?.invoke() == true
            try {
                // Do not admit a second config request while the first is still pending remotely.
                withContext(NonCancellable) { active.bridge.setConfigOption(active.externalSessionId, id, value) }
            } catch (failure: AcpRpcException) {
                if (!isAgy && duringPrompt && failure.isUnsupportedOrBusy()) {
                    throw AcpLiveConfigRequiresIdleException(id, failure)
                }
                throw failure
            } catch (timeout: TimeoutCancellationException) {
                // The write has an unknown outcome; stop using this transport until reattachment.
                active.bridge.close()
                throw RecoverableTurnInterruptionException("ACP config write timed out.", timeout)
            }
            requireCurrent()
        }
        sessionConfig.value?.options.orEmpty().also { cacheOptions(active.client, it) }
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
        mutex.withLock {
            val current = attachment ?: return@withLock
            if (current.client.environmentId == environmentId && current.generation == generation) {
                closeAttachmentLocked()
            }
        }
    }

    override fun close(): Unit = closeAttachmentLocked()

    private fun closeAttachmentLocked() {
        val current = synchronized(attachmentStateLock) {
            attachment.also {
                attachment = null
                mutableSessionConfig.value = null
            }
        }
        runCatching { current?.bridge?.close() }
    }

    private fun isAttachmentCurrent(current: LiveAttachment): Boolean {
        if (!current.bridge.isOpen) return false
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
        internal fun isExternalMissingError(failure: Throwable): Boolean {
            val message = failure.message ?: return false
            return message.contains("not found", ignoreCase = true) ||
                message.contains("unknown session", ignoreCase = true) ||
                message.contains("no such session", ignoreCase = true)
        }

        internal fun isDisconnectError(failure: Throwable): Boolean {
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
    code == "-32601" || listOf("busy", "not supported", "unsupported", "not implemented", "method not found",
        "while a turn", "while a prompt", "during a turn", "during a prompt", "in progress")
        .any { message.contains(it, ignoreCase = true) }
