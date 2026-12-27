package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpRpcException
import io.github.stream29.kodex.acp.contract.AcpSystemPromptDelivery
import io.github.stream29.kodex.acp.contract.AcpV1Bridge
import io.github.stream29.kodex.acp.contract.AcpV1SessionOpenResult
import io.github.stream29.kodex.acp.contract.AcpV1SessionUpdate
import io.github.stream29.kodex.acp.contract.isAgyCommand
import io.github.stream29.kodex.acp.contract.isExternalMissingError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.env.protocol.AcpBridgeEvent
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpStreamCreditWindowChunks
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.tool.spawnterminal.KodexInvocationIdEnvironmentVariable
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

internal const val DefaultDaemonUpdateQueueMaxItems: Int = AcpStreamCreditWindowChunks
internal const val DefaultDaemonUpdateQueueMaxBytes: Long = 4L * 1024L * 1024L

/** Bounded FIFO queue for one admitted prompt's updates; allows one oversized event when empty. */
internal class BoundedAcpUpdateQueue(
    private val maxItems: Int = DefaultDaemonUpdateQueueMaxItems,
    private val maxBytes: Long = DefaultDaemonUpdateQueueMaxBytes,
) {
    private val lock = Mutex()
    private val queue = ArrayDeque<Pair<AcpV1SessionUpdate, Long>>()
    private var queuedBytes: Long = 0L
    private var closed: Boolean = false
    private var aborted: Boolean = false
    private val spaceWakeup = Channel<Unit>(Channel.CONFLATED)
    private val itemWakeup = Channel<Unit>(Channel.CONFLATED)

    suspend fun send(update: AcpV1SessionUpdate): Boolean {
        val estimatedBytes = update.updateObject.toString().length.toLong().coerceAtLeast(1L)
        while (true) {
            currentCoroutineContext().ensureActive()
            val status = lock.withLock {
                when {
                    closed || aborted -> -1
                    queue.isEmpty() || (queue.size < maxItems && estimatedBytes <= maxBytes - queuedBytes) -> {
                        queue.addLast(update to estimatedBytes)
                        queuedBytes += estimatedBytes
                        1
                    }
                    else -> 0
                }
            }
            when (status) {
                1 -> {
                    itemWakeup.trySend(Unit)
                    return true
                }
                -1 -> return false
            }
            if (spaceWakeup.receiveCatching().isClosed) return false
        }
    }

    suspend fun nextOrNull(): AcpV1SessionUpdate? {
        while (true) {
            currentCoroutineContext().ensureActive()
            val item = lock.withLock {
                if (aborted) return@withLock null to -1
                if (queue.isNotEmpty()) {
                    val removed = queue.removeFirst()
                    queuedBytes -= removed.second
                    removed.first to 1
                } else if (closed) {
                    null to -1
                } else {
                    null to 0
                }
            }
            when (item.second) {
                1 -> {
                    spaceWakeup.trySend(Unit)
                    return item.first
                }
                -1 -> return null
            }
            if (itemWakeup.receiveCatching().isClosed) return null
        }
    }

    suspend fun pollAvailableOrNull(): AcpV1SessionUpdate? {
        val popped = lock.withLock {
            if (aborted || queue.isEmpty()) return@withLock null
            val removed = queue.removeFirst()
            queuedBytes -= removed.second
            removed.first
        }
        if (popped != null) spaceWakeup.trySend(Unit)
        return popped
    }

    suspend fun finish() {
        lock.withLock { closed = true }
        itemWakeup.trySend(Unit)
        spaceWakeup.close()
    }

    suspend fun abortAndClear() {
        lock.withLock {
            aborted = true
            closed = true
            queue.clear()
            queuedBytes = 0L
        }
        itemWakeup.close()
        spaceWakeup.close()
    }
}

/** Per-prompt active call registration guarded by [DaemonAcpOwner.gateLock]. */
internal class ActiveLocalAcpCall(
    val call: AcpCallIdentity,
    val attachmentGeneration: Long,
    val externalSessionId: String,
    val updates: BoundedAcpUpdateQueue = BoundedAcpUpdateQueue(),
) {
    var gate: AcpV1Bridge.PromptRpcGate? = null
    val cancelStatuses = mutableMapOf<Int, AcpLocalCancelStatus>()
}

/** Process identity and immutable launch inputs, never the credential-bearing environment. */
internal data class DaemonAcpBinding(
    val host: AgentCliHostKey,
    val bridgeId: String,
    val clientId: String,
    val cwd: AgentCwd,
    val command: String,
    val args: List<String>,
    val systemPromptAppend: String?,
) {
    init {
        require(host.terminalId == null && host.connectionGeneration != null && host.invocationId.isNotBlank())
        require(host.environmentId.value == cwd.environmentId && clientId.isNotBlank() && bridgeId.isNotBlank())
    }

    fun matches(
        generation: ConnectionGeneration,
        bridgeId: String,
        command: String,
        args: List<String>,
        environment: Map<String, String>,
    ): Boolean =
        host.connectionGeneration == generation && this.bridgeId == bridgeId &&
            this.command == command && this.args == args &&
            environment["KODEX_AGENT_ID"] == host.agentId.value.toString() &&
            environment[KodexInvocationIdEnvironmentVariable] == host.invocationId

    override fun toString(): String = "DaemonAcpBinding(agent=${host.agentId}, generation=${host.connectionGeneration})"
}

/** Local outcomes only. No result here grants a wire send or permits automatic replacement. */
internal sealed interface DaemonAcpAcquisition {
    data object Busy : DaemonAcpAcquisition
    data object Stale : DaemonAcpAcquisition
    data object NeedsProcess : DaemonAcpAcquisition
    data object ExternalMissing : DaemonAcpAcquisition
    data object EmptyAgyCatalog : DaemonAcpAcquisition
    enum class Origin { Created, Restored, Reused }

    /** Identity, not value equality, fences release after a subsequent acquisition of the same E. */
    class Lease(
        val binding: DaemonAcpBinding,
        val attachmentGeneration: Long,
        val session: AcpV1SessionOpenResult,
        val configRev: Long,
        val nativeCompact: Boolean,
        val origin: Origin,
        val pendingPrefix: List<String>,
    ) : DaemonAcpAcquisition
}

/** One slot from reservation through confirmed retirement. Host mutex owns all transitions. */
internal class DaemonAcpOwner(
    val binding: DaemonAcpBinding,
    val expiresAt: TimeSource.Monotonic.ValueTimeMark,
    private val restoreId: String?,
) {
    val ready = CompletableDeferred<Unit>()
    var protocol: AcpV1Bridge? = null
    var retiring = false
        private set
    var retireOnRelease = false
    var idle: Job? = null
    var lease: DaemonAcpAcquisition.Lease? = null
    private var attached: AcpV1SessionOpenResult? = null
    private var pendingPrefix = emptyList<String>()
    private var attachmentGeneration = 0L

    fun matchesAttachment(generation: Long): Boolean = attachmentGeneration == generation

    fun matchesIdentity(call: AcpCallIdentity): Boolean =
        call.matchesProcess(binding.host, binding.bridgeId) &&
            binding.clientId == call.clientId && binding.cwd.path == call.cwd

    // The single reader never awaits an event consumer. Before a prompt is admitted,
    // replayed session updates are metadata only; the protocol already tracks commands.
    private val observations = SynchronizedObject()
    val gateLock: SynchronizedObject get() = observations
    val configMutex: Mutex = Mutex()
    private var sessionId = restoreId
    private var config: AcpBridgeEvent.Config? = null
    private var compact: Pair<String, Boolean>? = null
    private var activeCall: ActiveLocalAcpCall? = null

    fun observe(event: AcpBridgeEvent.Config) = synchronized(observations) {
        if (!retiring && (sessionId == null || sessionId == event.externalSessionId) &&
            event.generation == binding.host.connectionGeneration && event.bridgeId == binding.bridgeId
        ) {
            config = event
        }
    }

    fun observeCompact(id: String, supported: Boolean) = synchronized(observations) {
        if (!retiring && (sessionId == null || sessionId == id)) compact = id to supported
    }

    suspend fun observeUpdate(update: AcpV1SessionUpdate) {
        val targetQueue = synchronized(observations) {
            val current = activeCall ?: return@synchronized null
            val gate = current.gate ?: return@synchronized null
            if (retiring || current.externalSessionId != update.externalSessionId || !gate.acceptsUpdates()) {
                null
            } else {
                current.updates
            }
        } ?: return
        targetQueue.send(update)
    }

    fun installActiveCall(call: ActiveLocalAcpCall): Boolean = synchronized(observations) {
        if (retiring || activeCall != null) return@synchronized false
        activeCall = call
        true
    }

    fun clearActiveCall(call: ActiveLocalAcpCall) = synchronized(observations) {
        if (activeCall === call) activeCall = null
    }

    fun currentConfigOptions(): List<AcpConfigOption> = synchronized(observations) {
        config?.takeIf { it.externalSessionId == sessionId }?.options
            ?: attached?.configOptions.orEmpty()
    }

    fun latestConfigRev(): Long = synchronized(observations) {
        config?.takeIf { it.externalSessionId == sessionId }?.configRev ?: 0L
    }

    fun currentNativeCompact(): Boolean = synchronized(observations) {
        compact?.takeIf { it.first == sessionId }?.second == true
    }

    fun isAgyEmptyCatalog(): Boolean {
        if (!isAgyCommand(binding.command)) return false
        val models = currentConfigOptions().lastOrNull { it.id == "model" }?.options.orEmpty()
        return models.none { it.value.isNotBlank() }
    }

    fun pendingPrefixSnapshot(): List<String> = pendingPrefix

    fun consumePrefixIfMatches(snapshot: List<String>) {
        if (!retiring && snapshot.isNotEmpty() && pendingPrefix === snapshot) {
            pendingPrefix = emptyList()
        }
    }

    fun rearmCompactPrefixIfNeeded() {
        val append = binding.systemPromptAppend ?: return
        val current = attached ?: return
        if (!retiring && current.systemPromptDelivery == AcpSystemPromptDelivery.FallbackRequired) {
            if (pendingPrefix.firstOrNull() != append) {
                pendingPrefix = listOf(append) + pendingPrefix.filterNot { it == append }
            }
        }
    }

    /** Also used on pre-Ready failures. No callback, join or downstream I/O under the host lock. */
    fun retire() {
        synchronized(observations) {
            retiring = true
            config = null
            compact = null
            activeCall = null
        }
        idle?.cancel()
        idle = null
        lease = null
        attached = null
        pendingPrefix = emptyList()
        protocol = null
    }

    /** Called outside the lock, only for the single cold reservation. The caller owns the total budget. */
    suspend fun attach(bridge: AcpV1Bridge, history: String?): AcpV1SessionOpenResult? {
        val stage = if (isAgyCommand(binding.command)) 20.seconds else 30.seconds
        withTimeout(stage) { bridge.ensureInitialized() }
        return withTimeout(stage) {
            if (restoreId == null) {
                val append = binding.systemPromptAppend?.let { listOfNotNull(it, history).joinToString("\n\n") }
                bridge.newSession(binding.cwd.path, append)
            } else resume(bridge, restoreId)
        }
    }

    suspend fun resume(bridge: AcpV1Bridge, externalId: String): AcpV1SessionOpenResult? = try {
        bridge.resumeSession(externalId, binding.cwd.path, binding.systemPromptAppend)
    } catch (failure: AcpRpcException) {
        if (!failure.isExternalMissingError()) throw failure
        null
    }

    fun publish(
        opened: AcpV1SessionOpenResult,
        generation: Long,
        history: String?,
        expectedId: String? = restoreId,
    ): DaemonAcpAcquisition {
        check(attached == null && !retiring)
        check(expectedId == null || expectedId == opened.externalSessionId)
        synchronized(observations) { sessionId = opened.externalSessionId }
        attachmentGeneration = generation
        pendingPrefix = when (opened.systemPromptDelivery) {
            // Only session/new includes history in its append. Resume never consumes first-prompt history.
            AcpSystemPromptDelivery.Applied -> if (expectedId == null) emptyList() else listOfNotNull(history)
            AcpSystemPromptDelivery.Disabled -> listOfNotNull(history)
            AcpSystemPromptDelivery.FallbackRequired -> listOfNotNull(binding.systemPromptAppend, history)
        }
        val origin = if (expectedId == null) DaemonAcpAcquisition.Origin.Created else DaemonAcpAcquisition.Origin.Restored
        // A failed catalog check must not expose an attachment before the host's finally runs.
        return occupy(opened, origin).also { if (it is DaemonAcpAcquisition.Lease) attached = opened }
    }

    /** EmptyAgyCatalog reserves the existing process until the host publishes a resume or retires it. */
    fun reuse(externalId: String, generation: Long): DaemonAcpAcquisition {
        val current = attached ?: return DaemonAcpAcquisition.Busy
        if (generation != attachmentGeneration || externalId != current.externalSessionId) return DaemonAcpAcquisition.Stale
        if (lease != null) return DaemonAcpAcquisition.Busy
        val result = occupy(current, DaemonAcpAcquisition.Origin.Reused)
        if (result === DaemonAcpAcquisition.EmptyAgyCatalog) {
            idle?.cancel()
            idle = null
            attached = null
            // Resume renegotiates the system append. Preserve any unsent first-prompt history separately.
            if (current.systemPromptDelivery == AcpSystemPromptDelivery.FallbackRequired &&
                binding.systemPromptAppend != null
            ) pendingPrefix = pendingPrefix.drop(1)
        }
        return result
    }

    fun publishResume(
        externalId: String,
        previousGeneration: Long,
        opened: AcpV1SessionOpenResult?,
        nextGeneration: Long,
    ): DaemonAcpAcquisition {
        if (attached != null || lease != null || previousGeneration != attachmentGeneration ||
            synchronized(observations) { sessionId != externalId }
        ) return DaemonAcpAcquisition.Stale
        if (opened == null) return DaemonAcpAcquisition.ExternalMissing
        if (opened.externalSessionId != externalId) return DaemonAcpAcquisition.Stale
        return publish(opened, nextGeneration, pendingPrefix.singleOrNull(), externalId)
    }

    private fun occupy(current: AcpV1SessionOpenResult, origin: DaemonAcpAcquisition.Origin): DaemonAcpAcquisition {
        val (observed, nativeCompact) = synchronized(observations) {
            config?.takeIf { it.externalSessionId == current.externalSessionId } to
                (compact?.takeIf { it.first == current.externalSessionId }?.second == true)
        }
        val options = observed?.options ?: current.configOptions
        if (isAgyCommand(binding.command)) {
            val models = options.lastOrNull { it.id == "model" }?.options.orEmpty()
            if (models.none { it.value.isNotBlank() }) return DaemonAcpAcquisition.EmptyAgyCatalog
        }
        idle?.cancel()
        idle = null
        return DaemonAcpAcquisition.Lease(
            binding, attachmentGeneration, current.copy(configOptions = options), observed?.configRev ?: 0L,
            nativeCompact, origin, pendingPrefix,
        ).also { lease = it }
    }
}
