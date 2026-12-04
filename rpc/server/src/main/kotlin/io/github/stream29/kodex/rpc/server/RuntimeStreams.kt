package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.ShellSessionState
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.NoMatchException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random

/** Direct in-memory projection of a resident [KodexAgentSession] (state, shells, and captured Output flow). */
internal class RuntimeStreams(
    private val session: KodexAgentSession,
    private val scope: CoroutineScope,
    private val agentId: AgentId = session.storage.agentId ?: AgentId(0),
    private val activeTextSinkProvider: () -> ActiveTextSink? = { null },
) {
    private val stateLock = Mutex()
    private val shellsLock = Mutex()
    private val snapshotLock = Any()
    private val stateValue = MutableStateFlow<AgentStateValue?>(null)
    private val snapshotValue = MutableStateFlow<AgentStateSnapshot?>(null)
    private val shellsValue = MutableStateFlow<Map<Int, ShellSessionState>?>(null)
    private var activeOutput: Output? = null
    private var activeProjector: ActiveTextOutputProjector? = null
    private var retainedOutput: Output? = null
    private var lastNonce: Long? = null
    private var snapshotGeneration = 0L
    private val ownerEpoch: Long = Random.nextLong()
    private val usedNonces = HashSet<Long>()
    private val sessionJob get() = session.coroutineContext.job

    suspend fun observeRuntime(): Unit = coroutineScope {
        launch {
            session.runtime.state.collect {
                stateLock.withLock { if (sessionJob.isActive) publishState() }
            }
        }
        launch {
            observeShells().collect {
                shellsLock.withLock { if (sessionJob.isActive) publishShells() }
            }
        }
    }

    suspend fun getState(): AgentStateValue = whileActive(stateLock) {
        publishState()
        checkNotNull(stateValue.value)
    }

    fun stateFlow(): Flow<AgentStateValue> = flow {
        whileActive(stateLock) { publishState() }
        emitAll(stateValue.filterNotNull())
    }.distinctUntilChanged()

    suspend fun getStateSnapshot(): AgentStateSnapshot = whileActive(stateLock) {
        publishState()
        checkNotNull(snapshotValue.value)
    }

    fun stateSnapshotFlow(): Flow<AgentStateSnapshot> = flow {
        whileActive(stateLock) { publishState() }
        emitAll(snapshotValue.filterNotNull())
    }.distinctUntilChanged()

    suspend fun getShells(): Map<Int, ShellSessionState> = whileActive(shellsLock) {
        publishShells()
        checkNotNull(shellsValue.value)
    }

    fun shellsFlow(): Flow<Map<Int, ShellSessionState>> = flow {
        whileActive(shellsLock) { publishShells() }
        emitAll(shellsValue.filterNotNull())
    }.distinctUntilChanged()

    suspend fun currentOutput(): Long? = whileActive(stateLock) {
        publishState()
        activeOutput?.nonce
    }

    fun outputFlow(nonce: Long): Flow<ResponsesStreamEvent> = flow {
        val output = whileActive(stateLock) {
            publishState()
            activeOutput?.takeIf { it.nonce == nonce }
                ?: retainedOutput?.takeIf { it.nonce == nonce }
                ?: throw NoMatchException()
        }
        emitAll(output.read())
    }

    private suspend inline fun <T> whileActive(lock: Mutex, block: () -> T): T =
        lock.withLock {
            currentCoroutineContext().ensureActive()
            if (!sessionJob.isActive) throw AgentNotActive()
            val value = block()
            currentCoroutineContext().ensureActive()
            if (!sessionJob.isActive) throw AgentNotActive()
            value
        }

    private suspend fun publishState() {
        val value = session.runtime.state.value
        val source = value.outputEvents()
        withContext(NonCancellable) {
            if (source == null) {
                activeProjector?.close()
                activeProjector = null
                activeOutput?.let { current ->
                    current.finish()
                    // Keep the completed buffer for readers already draining it.
                    retainedOutput = current
                }
                activeOutput = null
                synchronized(snapshotLock) {
                    snapshotGeneration++
                    val nonOutput = value.toNonOutputSnapshot()
                    if (snapshotValue.value != nonOutput) {
                        snapshotValue.value = nonOutput
                    }
                }
            } else if (activeOutput?.source !== source) {
                activeProjector?.close()
                activeProjector = null
                activeOutput?.finish()
                retainedOutput?.closeSubscribers()
                retainedOutput = null
                val nonce = generateSequence { Random.nextLong() }.first { it != lastNonce && it !in usedNonces }
                lastNonce = nonce
                if (usedNonces.size >= 4096) usedNonces.clear()
                usedNonces.add(nonce)
                activeOutput = Output(nonce, source, scope)
                val gen: Long
                synchronized(snapshotLock) {
                    snapshotGeneration++
                    gen = snapshotGeneration
                    snapshotValue.value = value.initialActiveSnapshot(nonce)
                }
                activeProjector = ActiveTextOutputProjector(
                    agentId = agentId,
                    nonce = nonce,
                    ownerEpoch = ownerEpoch,
                    kindState = value,
                    source = source,
                    sinkProvider = activeTextSinkProvider,
                    scope = scope,
                ) { updated ->
                    synchronized(snapshotLock) {
                        if (snapshotGeneration == gen && snapshotValue.value != updated) {
                            snapshotValue.value = updated
                        }
                    }
                }
            }
            val next = activeOutput?.let { value.toOutputRpcState(it.nonce) } ?: value.toNonOutputRpcState()
            if (stateValue.value != next) {
                stateValue.value = next
            }
        }
    }

    private fun publishShells() {
        val next = session.runtime.unifiedExecToolClient.activeSessions.value.mapValues { (_, process) ->
            process.toShellSessionState()
        }
        if (next != shellsValue.value) {
            shellsValue.value = next
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeShells(): Flow<Unit> =
        session.runtime.unifiedExecToolClient.activeSessions.flatMapLatest { sessions ->
            if (sessions.isEmpty()) flowOf(Unit)
            else combine(sessions.values.map { it.exitCode }) { Unit }
        }

    suspend fun close() {
        stateLock.withLock {
            activeProjector?.close()
            activeProjector = null
            synchronized(snapshotLock) { snapshotGeneration++ }
            activeOutput?.stopWriterAndClose()
            activeOutput = null
            retainedOutput?.closeSubscribers()
            retainedOutput = null
        }
    }

    private class Output(
        val nonce: Long,
        val source: SharedFlow<ResponsesStreamEvent>,
        scope: CoroutineScope,
    ) {
        private val lock = Mutex()
        private val buffer = ArrayList<ResponsesStreamEvent>()
        private val subscribers = mutableListOf<Channel<ResponsesStreamEvent>>()
        private var written = 0
        private var index: Long? = null
        private var completed = false
        private val writer: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            source.takeWhile { event ->
                write(event)
                !completed
            }.collect()
        }

        private suspend fun write(event: ResponsesStreamEvent) = withContext(NonCancellable) {
            lock.withLock {
                if (completed) return@withLock
                buffer.add(event)
                written++
                val iterator = subscribers.iterator()
                while (iterator.hasNext()) {
                    val ch = iterator.next()
                    if (ch.trySend(event).isClosed) iterator.remove()
                }
                if (event is ResponsesStreamEvent.OutputItemAdded) index = event.outputIndex
                if (event is ResponsesStreamEvent.OutputItemDone && event.outputIndex == index) {
                    completeLocked()
                }
            }
        }

        private fun completeLocked() {
            if (!completed) {
                completed = true
                for (ch in subscribers) ch.close()
                subscribers.clear()
            }
        }

        fun read(): Flow<ResponsesStreamEvent> = flow {
            val channel = Channel<ResponsesStreamEvent>(capacity = Channel.UNLIMITED)
            val (snapshot, isDone) = lock.withLock {
                val copy = buffer.toList()
                if (!completed) {
                    subscribers.add(channel)
                }
                copy to completed
            }
            try {
                for (event in snapshot) emit(event)
                if (!isDone) {
                    for (event in channel) emit(event)
                }
            } finally {
                lock.withLock { subscribers.remove(channel) }
                channel.close()
            }
        }

        suspend fun finish() {
            writer.cancelAndJoin()
            if (completed) return
            // State may advance before the writer sees the final frame. The source replays the
            // whole item, so drain only the suffix the writer did not capture.
            for (event in source.replayCache.drop(written)) {
                if (completed) break
                write(event)
            }
            lock.withLock { completeLocked() }
        }

        suspend fun stopWriterAndClose() {
            writer.cancelAndJoin()
            closeSubscribers()
        }

        suspend fun closeSubscribers() {
            lock.withLock { completeLocked() }
        }
    }
}

private fun UnifiedExecProcessSession.toShellSessionState(): ShellSessionState =
    ShellSessionState(arguments = arguments, registrationNonce = registrationNonce, exitCode = exitCode.value)

private fun KodexAgentStateValue.outputEvents(): SharedFlow<ResponsesStreamEvent>? = when (this) {
    is KodexAgentStateValue.RequestResponse.Message -> events
    is KodexAgentStateValue.RequestResponse.AgentMessage -> events
    is KodexAgentStateValue.RequestResponse.Reasoning -> events
    is KodexAgentStateValue.RequestResponse.ToolCall -> events
    is KodexAgentStateValue.RequestResponse.Unknown -> events
    else -> null
}

private fun KodexAgentStateValue.toOutputRpcState(nonce: Long): AgentStateValue = when (this) {
    is KodexAgentStateValue.RequestResponse.Message -> AgentStateValue.RequestResponse.Message(nonce)
    is KodexAgentStateValue.RequestResponse.AgentMessage -> AgentStateValue.RequestResponse.AgentMessage(nonce)
    is KodexAgentStateValue.RequestResponse.Reasoning -> AgentStateValue.RequestResponse.Reasoning(nonce)
    is KodexAgentStateValue.RequestResponse.ToolCall -> AgentStateValue.RequestResponse.ToolCall(nonce)
    is KodexAgentStateValue.RequestResponse.Unknown -> AgentStateValue.RequestResponse.Unknown(nonce)
    else -> error("Expected an output stream state, got $this")
}

private fun KodexAgentStateValue.toNonOutputRpcState(): AgentStateValue = when (this) {
    KodexAgentStateValue.Empty -> AgentStateValue.Empty
    KodexAgentStateValue.UserMessage -> AgentStateValue.UserMessage
    KodexAgentStateValue.AssistantMessage -> AgentStateValue.AssistantMessage
    KodexAgentStateValue.ToolCompleted -> AgentStateValue.ToolCompleted
    KodexAgentStateValue.ExternalWrite -> AgentStateValue.ExternalWrite
    KodexAgentStateValue.Compacting -> AgentStateValue.Compacting
    is KodexAgentStateValue.ToolPending -> AgentStateValue.ToolPending(events)
    KodexAgentStateValue.RequestResponse.Started -> AgentStateValue.RequestResponse.Started
    else -> error("Expected a non-output state, got $this")
}
