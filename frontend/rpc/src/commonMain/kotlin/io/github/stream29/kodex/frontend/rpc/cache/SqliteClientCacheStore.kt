package io.github.stream29.kodex.frontend.rpc.cache

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.utils.sqlite.SqlStatement
import io.github.stream29.kodex.utils.sqlite.SqlValue
import io.github.stream29.kodex.utils.sqlite.SqliteDatabase
import io.github.stream29.kodex.utils.sqlite.SqliteDurability
import io.github.stream29.kodex.utils.sqlite.SqliteOpenConfig
import io.github.stream29.kodex.utils.sqlite.openSqliteDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val MaxPendingReads: Int = 8
private const val MaxPendingWriteChannelItems: Int = 256
private const val MaxPendingQuarantineChannelItems: Int = 64
private const val MaxCoalescedPendingWrites: Int = ClientCacheBudget.MaxEntries
private const val MaxMutationsPerTransaction: Int = 16

private val CacheLogger = KotlinLogging.logger {}

public actual fun openClientCacheStore(
    config: ClientCacheOpenConfig,
    parentScope: CoroutineScope?,
): ClientCacheStore = createSqliteClientCacheStore(
    config = config,
    databaseFactory = ::openSqliteDatabase,
    parentScope = parentScope,
    nowMillis = { Clock.System.now().toEpochMilliseconds() },
    generateEpoch = { Uuid.random().toString() },
)

internal fun createSqliteClientCacheStore(
    config: ClientCacheOpenConfig,
    databaseFactory: (SqliteOpenConfig) -> SqliteDatabase,
    parentScope: CoroutineScope? = null,
    nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    generateEpoch: () -> String = { Uuid.random().toString() },
): ClientCacheStore = SqliteClientCacheStore(
    config = config,
    sqliteConfig = toSqliteOpenConfig(config),
    databaseFactory = databaseFactory,
    parentScope = parentScope,
    nowMillis = nowMillis,
    generateEpoch = generateEpoch,
)

private sealed interface StoreRuntimeState {
    data object Opening : StoreRuntimeState
    data object Ready : StoreRuntimeState
    data class Disabled(val reason: String) : StoreRuntimeState
    data object Closing : StoreRuntimeState
    data object Closed : StoreRuntimeState
}

private sealed interface BindingLifecycleState {
    data object Pending : BindingLifecycleState
    data class Bound(val epoch: String) : BindingLifecycleState
    data object EpochMismatched : BindingLifecycleState
    data object Detached : BindingLifecycleState
    data object Revoked : BindingLifecycleState
}

private sealed interface ControlCommand {
    data class BindEpoch(val binding: BoundAccountImpl) : ControlCommand
    data class ClearAccount(
        val scope: ClientCacheAccountScope,
        val scopeKey: String,
        val reply: CompletableDeferred<ClientCacheClearOutcome>,
    ) : ControlCommand
    data class ClearAll(
        val reply: CompletableDeferred<ClientCacheClearOutcome>,
    ) : ControlCommand
    data object Close : ControlCommand
}

private sealed interface ReadCommand {
    val binding: BoundAccountImpl
    val boundEpoch: String
    val agentId: AgentId

    fun isReplyActive(): Boolean
    fun completeBypassed(status: HistoryCacheLookupStatus)

    data class Older(
        override val binding: BoundAccountImpl,
        override val boundEpoch: String,
        override val agentId: AgentId,
        val revertClock: RevertClock,
        val beforeInclusive: Long,
        val limit: Int,
        val reply: CompletableDeferred<HistoryOlderCacheLookup>,
    ) : ReadCommand {
        override fun isReplyActive(): Boolean = reply.isActive
        override fun completeBypassed(status: HistoryCacheLookupStatus) {
            reply.complete(HistoryOlderCacheLookup.bypassed(status))
        }
    }

    data class ContextAxis(
        override val binding: BoundAccountImpl,
        override val boundEpoch: String,
        override val agentId: AgentId,
        val meterId: String,
        val reply: CompletableDeferred<ContextAxisCacheLookup>,
    ) : ReadCommand {
        override fun isReplyActive(): Boolean = reply.isActive
        override fun completeBypassed(status: HistoryCacheLookupStatus) {
            reply.complete(ContextAxisCacheLookup.bypassed(status.toContextAxisLookupStatus()))
        }
    }
}

private sealed interface PendingMutationKey {
    val scopeKey: String
    val businessProtocol: String
    val projectionKind: String
    val formatVersion: Int
    val agentId: AgentId
    val recordKey: String

    data class HistoryEntry(
        override val scopeKey: String,
        override val businessProtocol: String,
        override val projectionKind: String,
        override val formatVersion: Int,
        override val agentId: AgentId,
        val revertClock: RevertClock,
        override val recordKey: String,
    ) : PendingMutationKey

    data class ContextAxisLatest(
        override val scopeKey: String,
        override val businessProtocol: String,
        override val agentId: AgentId,
        override val recordKey: String,
    ) : PendingMutationKey {
        override val projectionKind: String
            get() = ContextAxisManifestProjectionKind
        override val formatVersion: Int
            get() = ContextAxisManifestFormatVersion
    }

    data class ContextAxisExactVersion(
        override val scopeKey: String,
        override val businessProtocol: String,
        override val agentId: AgentId,
        val revertClock: RevertClock,
        override val recordKey: String,
        val headIndex: Long,
    ) : PendingMutationKey {
        override val projectionKind: String
            get() = ContextAxisManifestProjectionKind
        override val formatVersion: Int
            get() = ContextAxisManifestFormatVersion

        fun toLatestSlotKey(): ContextAxisLatest = ContextAxisLatest(
            scopeKey = scopeKey,
            businessProtocol = businessProtocol,
            agentId = agentId,
            recordKey = recordKey,
        )
    }
}

private sealed interface PendingMutation {
    val seq: Long
    val binding: BoundAccountImpl
    val boundEpoch: String

    data class Upsert(
        override val seq: Long,
        override val binding: BoundAccountImpl,
        override val boundEpoch: String,
        val revertClock: RevertClock,
        val entry: EncodedCacheEntry,
    ) : PendingMutation

    data class Delete(
        override val seq: Long,
        override val binding: BoundAccountImpl,
        override val boundEpoch: String,
    ) : PendingMutation
}

private data class QueuedMutationCommand(
    val key: PendingMutationKey,
    val mutation: PendingMutation,
)

private class SqliteClientCacheStore(
    private val config: ClientCacheOpenConfig,
    private val sqliteConfig: SqliteOpenConfig,
    private val databaseFactory: (SqliteOpenConfig) -> SqliteDatabase,
    parentScope: CoroutineScope?,
    private val nowMillis: () -> Long,
    private val generateEpoch: () -> String,
) : ClientCacheStore {
    private val effectiveMaxEntryBytes: Long =
        minOf(ClientCacheBudget.MaxEntryBytes, config.maxTotalPayloadBytes)

    private val storeState = MutableStateFlow<StoreRuntimeState>(StoreRuntimeState.Opening)
    private val activeBindings = MutableStateFlow<Map<String, List<BoundAccountImpl>>>(emptyMap())
    private val closeOutcome = MutableStateFlow<CompletableDeferred<Result<Unit>>?>(null)
    private val mutationSequence = MutableStateFlow(0L)
    private val channelsClosed = MutableStateFlow(false)

    private val controlChannel = Channel<ControlCommand>(capacity = Channel.UNLIMITED)
    private val readChannel = Channel<ReadCommand>(capacity = MaxPendingReads)
    private val quarantineChannel = Channel<QueuedMutationCommand>(capacity = MaxPendingQuarantineChannelItems)
    private val writeChannel = Channel<QueuedMutationCommand>(capacity = MaxPendingWriteChannelItems)
    private val wakeChannel = Channel<Unit>(capacity = Channel.CONFLATED)

    private val actorJob = SupervisorJob(parentScope?.coroutineContext?.get(Job))
    private val actorScope = CoroutineScope(
        (parentScope?.coroutineContext ?: Dispatchers.Default) + actorJob,
    )
    private val actorStopped = CompletableDeferred<Unit>()

    // Owned exclusively by the single-flight actor coroutine (except final shutdown fallback).
    private var database: SqliteDatabase? = null
    private var databaseClosed: Boolean = false
    private var databaseCloseFailure: Throwable? = null

    private val pendingClears = ArrayDeque<ControlCommand>()
    private val pendingBinds = ArrayDeque<BoundAccountImpl>()
    private val pendingReads = ArrayDeque<ReadCommand>()
    private val pendingQuarantines = LinkedHashMap<PendingMutationKey, PendingMutation.Delete>()
    private val pendingUpserts = LinkedHashMap<PendingMutationKey, PendingMutation.Upsert>()
    private var closeRequested: Boolean = false

    init {
        val job = actorScope.launch {
            runActorLoop()
        }
        job.invokeOnCompletion {
            finalizeOnStop()
        }
    }

    override fun bindAccount(
        scope: ClientCacheAccountScope,
        businessProtocol: String,
        initialRole: TenantRole?,
    ): BoundClientCacheAccount {
        require(businessProtocol.isNotBlank() && businessProtocol.none { ch -> ch.isWhitespace() || ch.isISOControl() }) {
            "Invalid businessProtocol for client cache binding."
        }
        val scopeKey = scope.canonicalScopeKey()
        val binding = BoundAccountImpl(
            store = this,
            scope = scope,
            scopeKey = scopeKey,
            businessProtocol = businessProtocol,
            initialRole = initialRole,
        )
        when (storeState.value) {
            StoreRuntimeState.Closing, StoreRuntimeState.Closed, is StoreRuntimeState.Disabled -> {
                binding.markDetached()
                return binding
            }
            StoreRuntimeState.Opening, StoreRuntimeState.Ready -> Unit
        }
        registerBinding(binding)
        if (storeState.value == StoreRuntimeState.Closing || storeState.value == StoreRuntimeState.Closed) {
            binding.markDetached()
            unregisterBinding(binding)
            return binding
        }
        enqueueControl(ControlCommand.BindEpoch(binding))
        return binding
    }

    override suspend fun clearAccount(scope: ClientCacheAccountScope): ClientCacheClearOutcome {
        val scopeKey = scope.canonicalScopeKey()
        revokeRegisteredBindings(scopeKey)
        when (val state = storeState.value) {
            StoreRuntimeState.Closing, StoreRuntimeState.Closed ->
                return ClientCacheClearOutcome.Unconfirmed("Client cache store is closed.")
            is StoreRuntimeState.Disabled ->
                return ClientCacheClearOutcome.Unconfirmed(state.reason)
            StoreRuntimeState.Opening, StoreRuntimeState.Ready -> Unit
        }
        val reply = CompletableDeferred<ClientCacheClearOutcome>()
        if (!enqueueControl(ControlCommand.ClearAccount(scope, scopeKey, reply))) {
            return ClientCacheClearOutcome.Unconfirmed("Client cache store is closed.")
        }
        return reply.await()
    }

    override suspend fun clearAll(): ClientCacheClearOutcome {
        revokeAllRegisteredBindings()
        when (val state = storeState.value) {
            StoreRuntimeState.Closing, StoreRuntimeState.Closed ->
                return ClientCacheClearOutcome.Unconfirmed("Client cache store is closed.")
            is StoreRuntimeState.Disabled ->
                return ClientCacheClearOutcome.Unconfirmed(state.reason)
            StoreRuntimeState.Opening, StoreRuntimeState.Ready -> Unit
        }
        val reply = CompletableDeferred<ClientCacheClearOutcome>()
        if (!enqueueControl(ControlCommand.ClearAll(reply))) {
            return ClientCacheClearOutcome.Unconfirmed("Client cache store is closed.")
        }
        return reply.await()
    }

    override suspend fun closeAsync() {
        val existing = closeOutcome.value
        if (existing != null) {
            withContext(NonCancellable) { existing.await() }.getOrThrow()
            return
        }
        val candidate = CompletableDeferred<Result<Unit>>()
        if (!closeOutcome.compareAndSet(expect = null, update = candidate)) {
            val winner = checkNotNull(closeOutcome.value)
            withContext(NonCancellable) { winner.await() }.getOrThrow()
            return
        }
        storeState.update { if (it == StoreRuntimeState.Closed) it else StoreRuntimeState.Closing }
        detachAllRegisteredBindings()
        enqueueControl(ControlCommand.Close)

        val outcome = withContext(NonCancellable) {
            actorStopped.await()
            val remainingDb = database
            var failure = databaseCloseFailure
            if (remainingDb != null && !databaseClosed) {
                databaseClosed = true
                database = null
                try {
                    remainingDb.closeAsync()
                } catch (closeError: Throwable) {
                    if (failure == null) failure = closeError
                    else if (failure !== closeError) failure.addSuppressed(closeError)
                }
            }
            actorJob.cancel()
            if (failure != null) Result.failure(failure) else Result.success(Unit)
        }
        candidate.complete(outcome)
        outcome.getOrThrow()
    }

    internal suspend fun loadOlderCandidates(
        binding: BoundAccountImpl,
        agentId: AgentId,
        revertClock: RevertClock,
        beforeInclusive: Long,
        limit: Int,
        timeoutMillis: Long,
    ): HistoryOlderCacheLookup {
        if (beforeInclusive <= 0L) {
            return HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedInvalidQuery)
        }
        val clampedLimit = limit.coerceIn(1, ClientCacheBudget.MaxHistoryOlderCandidates)
        val clampedTimeout = timeoutMillis.coerceIn(1L, ClientCacheBudget.ForegroundReadTimeoutMillis)

        when (storeState.value) {
            StoreRuntimeState.Opening ->
                return HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedNotReady)
            is StoreRuntimeState.Disabled ->
                return HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedUnavailable)
            StoreRuntimeState.Closing, StoreRuntimeState.Closed ->
                return HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedRevoked)
            StoreRuntimeState.Ready -> Unit
        }

        val boundEpoch = when (val bState = binding.lifecycle.value) {
            BindingLifecycleState.Pending -> {
                enqueueControl(ControlCommand.BindEpoch(binding))
                return HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedNotReady)
            }
            is BindingLifecycleState.Bound -> bState.epoch
            BindingLifecycleState.EpochMismatched,
            BindingLifecycleState.Detached,
            BindingLifecycleState.Revoked,
            -> return HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedRevoked)
        }

        val reply = CompletableDeferred<HistoryOlderCacheLookup>()
        val command = ReadCommand.Older(
            binding = binding,
            boundEpoch = boundEpoch,
            agentId = agentId,
            revertClock = revertClock,
            beforeInclusive = beforeInclusive,
            limit = clampedLimit,
            reply = reply,
        )
        if (!readChannel.trySend(command).isSuccess) {
            return HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedUnavailable)
        }
        wakeChannel.trySend(Unit)

        val result = withTimeoutOrNull(clampedTimeout) {
            reply.await()
        }
        if (result == null) {
            reply.cancel()
            return HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedTimeout)
        }
        return result
    }

    internal suspend fun loadLatestContextAxisCandidate(
        binding: BoundAccountImpl,
        agentId: AgentId,
        meterId: String,
        timeoutMillis: Long,
    ): ContextAxisCacheLookup {
        if (!CachedContextAxisManifest.isValidMeterId(meterId)) {
            return ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedInvalidQuery)
        }
        val clampedTimeout = timeoutMillis.coerceIn(1L, ClientCacheBudget.ForegroundReadTimeoutMillis)

        when (storeState.value) {
            StoreRuntimeState.Opening ->
                return ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedNotReady)
            is StoreRuntimeState.Disabled ->
                return ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedUnavailable)
            StoreRuntimeState.Closing, StoreRuntimeState.Closed ->
                return ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedRevoked)
            StoreRuntimeState.Ready -> Unit
        }

        val boundEpoch = when (val bState = binding.lifecycle.value) {
            BindingLifecycleState.Pending -> {
                enqueueControl(ControlCommand.BindEpoch(binding))
                return ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedNotReady)
            }
            is BindingLifecycleState.Bound -> bState.epoch
            BindingLifecycleState.EpochMismatched,
            BindingLifecycleState.Detached,
            BindingLifecycleState.Revoked,
            -> return ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedRevoked)
        }

        val reply = CompletableDeferred<ContextAxisCacheLookup>()
        val command = ReadCommand.ContextAxis(
            binding = binding,
            boundEpoch = boundEpoch,
            agentId = agentId,
            meterId = meterId,
            reply = reply,
        )
        if (!readChannel.trySend(command).isSuccess) {
            return ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedUnavailable)
        }
        wakeChannel.trySend(Unit)

        val result = withTimeoutOrNull(clampedTimeout) {
            reply.await()
        }
        if (result == null) {
            reply.cancel()
            return ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedTimeout)
        }
        return result
    }

    internal fun submitComputedSummaries(
        binding: BoundAccountImpl,
        epochToken: ClientCacheEpochToken?,
        agentId: AgentId,
        revertClock: RevertClock,
        summaries: Collection<CachedHistoryWorkGroupSummary>,
    ) {
        if (epochToken == null || summaries.isEmpty()) return
        if (storeState.value != StoreRuntimeState.Ready) return
        if (!binding.isEpochTokenCurrent(epochToken)) return

        val deduplicated = LinkedHashMap<HistoryPosition, CachedHistoryWorkGroupSummary>()
        for (summary in summaries) {
            deduplicated[summary.anchorPosition] = summary
            if (deduplicated.size >= config.maxEntries) break
        }
        var enqueuedAny = false
        for (summary in deduplicated.values) {
            val encoded = HistorySummaryCacheCodec.encode(
                scopeKey = binding.scopeKey,
                businessProtocol = binding.businessProtocol,
                agentId = agentId,
                revertClock = revertClock,
                value = summary,
                maxEntryBytes = effectiveMaxEntryBytes,
            ) ?: continue
            val key = PendingMutationKey.HistoryEntry(
                scopeKey = binding.scopeKey,
                businessProtocol = binding.businessProtocol,
                projectionKind = encoded.projectionKind,
                formatVersion = encoded.formatVersion,
                agentId = agentId,
                revertClock = revertClock,
                recordKey = encoded.recordKey,
            )
            val command = QueuedMutationCommand(
                key = key,
                mutation = PendingMutation.Upsert(
                    seq = nextMutationSeq(),
                    binding = binding,
                    boundEpoch = epochToken.epoch,
                    revertClock = revertClock,
                    entry = encoded,
                ),
            )
            if (writeChannel.trySend(command).isSuccess) {
                enqueuedAny = true
            }
        }
        if (enqueuedAny) {
            wakeChannel.trySend(Unit)
        }
    }

    internal fun submitAcceptedContextAxisManifest(
        binding: BoundAccountImpl,
        epochToken: ClientCacheEpochToken?,
        agentId: AgentId,
        manifest: CachedContextAxisManifest,
    ) {
        if (epochToken == null) return
        if (storeState.value != StoreRuntimeState.Ready) return
        if (!binding.isEpochTokenCurrent(epochToken)) return

        val encoded = ContextAxisCacheCodec.encode(
            scopeKey = binding.scopeKey,
            businessProtocol = binding.businessProtocol,
            agentId = agentId,
            revertClock = manifest.head.revertClock,
            value = manifest,
            maxEntryBytes = effectiveMaxEntryBytes,
        ) ?: return
        val key = PendingMutationKey.ContextAxisLatest(
            scopeKey = binding.scopeKey,
            businessProtocol = binding.businessProtocol,
            agentId = agentId,
            recordKey = encoded.recordKey,
        )
        val command = QueuedMutationCommand(
            key = key,
            mutation = PendingMutation.Upsert(
                seq = nextMutationSeq(),
                binding = binding,
                boundEpoch = epochToken.epoch,
                revertClock = manifest.head.revertClock,
                entry = encoded,
            ),
        )
        if (writeChannel.trySend(command).isSuccess) {
            wakeChannel.trySend(Unit)
        }
    }

    internal fun revokeCandidates(
        binding: BoundAccountImpl,
        agentId: AgentId,
        revertClock: RevertClock,
        anchors: Collection<HistoryPosition>,
        epochToken: ClientCacheEpochToken?,
    ) {
        if (anchors.isEmpty()) return
        if (storeState.value != StoreRuntimeState.Ready) return
        val boundEpoch = if (epochToken != null) {
            if (!binding.isEpochTokenCurrent(epochToken)) return
            epochToken.epoch
        } else {
            val state = binding.lifecycle.value as? BindingLifecycleState.Bound ?: return
            state.epoch
        }
        var enqueuedAny = false
        for (anchor in anchors.distinct()) {
            val recordKey = HistorySummaryCacheCodec.recordKeyFor(anchor)
            val key = PendingMutationKey.HistoryEntry(
                scopeKey = binding.scopeKey,
                businessProtocol = binding.businessProtocol,
                projectionKind = HistoryWorkGroupProjectionKind,
                formatVersion = HistoryWorkGroupFormatVersion,
                agentId = agentId,
                revertClock = revertClock,
                recordKey = recordKey,
            )
            val command = QueuedMutationCommand(
                key = key,
                mutation = PendingMutation.Delete(
                    seq = nextMutationSeq(),
                    binding = binding,
                    boundEpoch = boundEpoch,
                ),
            )
            if (quarantineChannel.trySend(command).isSuccess) {
                enqueuedAny = true
            }
        }
        if (enqueuedAny) {
            wakeChannel.trySend(Unit)
        }
    }

    internal fun removeExactContextAxisVersion(
        binding: BoundAccountImpl,
        agentId: AgentId,
        meterId: String,
        head: TimelineHead,
        epochToken: ClientCacheEpochToken?,
    ) {
        if (head.headIndex <= 0L || !CachedContextAxisManifest.isValidMeterId(meterId)) return
        if (storeState.value != StoreRuntimeState.Ready) return
        val boundEpoch = if (epochToken != null) {
            if (!binding.isEpochTokenCurrent(epochToken)) return
            epochToken.epoch
        } else {
            val state = binding.lifecycle.value as? BindingLifecycleState.Bound ?: return
            state.epoch
        }
        val key = PendingMutationKey.ContextAxisExactVersion(
            scopeKey = binding.scopeKey,
            businessProtocol = binding.businessProtocol,
            agentId = agentId,
            revertClock = head.revertClock,
            recordKey = ContextAxisCacheCodec.recordKeyFor(meterId),
            headIndex = head.headIndex,
        )
        val command = QueuedMutationCommand(
            key = key,
            mutation = PendingMutation.Delete(
                seq = nextMutationSeq(),
                binding = binding,
                boundEpoch = boundEpoch,
            ),
        )
        if (quarantineChannel.trySend(command).isSuccess) {
            wakeChannel.trySend(Unit)
        }
    }

    internal fun isBindingActiveInStore(binding: BoundAccountImpl, epochToken: ClientCacheEpochToken): Boolean {
        if (epochToken.bindingRef !== binding) return false
        if (storeState.value != StoreRuntimeState.Ready) return false
        val state = binding.lifecycle.value as? BindingLifecycleState.Bound ?: return false
        return state.epoch == epochToken.epoch &&
            binding.scopeKey == epochToken.scopeKey &&
            binding.businessProtocol == epochToken.businessProtocol
    }

    internal fun detachBinding(binding: BoundAccountImpl) {
        binding.markDetached()
        unregisterBinding(binding)
    }

    private fun registerBinding(binding: BoundAccountImpl) {
        activeBindings.update { current ->
            val list = current[binding.scopeKey].orEmpty() + binding
            current + (binding.scopeKey to list)
        }
    }

    private fun unregisterBinding(binding: BoundAccountImpl) {
        activeBindings.update { current ->
            val existing = current[binding.scopeKey] ?: return@update current
            val filtered = existing.filter { it !== binding }
            if (filtered.isEmpty()) current - binding.scopeKey
            else current + (binding.scopeKey to filtered)
        }
    }

    private fun revokeRegisteredBindings(scopeKey: String) {
        var removed: List<BoundAccountImpl> = emptyList()
        activeBindings.update { current ->
            removed = current[scopeKey].orEmpty()
            current - scopeKey
        }
        for (binding in removed) {
            binding.markRevoked()
        }
    }

    private fun revokeAllRegisteredBindings() {
        var all: List<BoundAccountImpl> = emptyList()
        activeBindings.update { current ->
            all = current.values.flatten()
            emptyMap()
        }
        for (binding in all) {
            binding.markRevoked()
        }
    }

    private fun detachAllRegisteredBindings() {
        var all: List<BoundAccountImpl> = emptyList()
        activeBindings.update { current ->
            all = current.values.flatten()
            emptyMap()
        }
        for (binding in all) {
            binding.markDetached()
        }
    }

    private fun nextMutationSeq(): Long = mutationSequence.updateAndGet { it + 1L }

    private fun enqueueControl(command: ControlCommand): Boolean {
        val sent = controlChannel.trySend(command).isSuccess
        if (sent) {
            wakeChannel.trySend(Unit)
        }
        return sent
    }

    private suspend fun runActorLoop() {
        try {
            drainAllChannels()
            if (closeRequested || storeState.value == StoreRuntimeState.Closing) {
                return
            }
            ensureDatabaseReady()
            while (true) {
                drainAllChannels()
                if (closeRequested) break
                val didWork = executeNextPriorityStep()
                if (!didWork) {
                    wakeChannel.receive()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            CacheLogger.warn(failure) { "Client cache actor terminated unexpectedly; bypassing cache." }
            disableStore(failure.message ?: "Client cache actor failed.")
        } finally {
            withContext(NonCancellable) {
                closeChannelsAndDrainPending()
                closeDatabaseIfNeeded()
                storeState.value = StoreRuntimeState.Closed
                detachAllRegisteredBindings()
                actorStopped.complete(Unit)
            }
        }
    }

    private suspend fun ensureDatabaseReady() {
        if (storeState.value != StoreRuntimeState.Opening) return
        var opened: SqliteDatabase? = null
        try {
            opened = databaseFactory(sqliteConfig)
            database = opened
            opened.exec(listOf(SqlStatement.Query(ReadinessProbeSql)), transactional = false)
            storeState.compareAndSet(expect = StoreRuntimeState.Opening, update = StoreRuntimeState.Ready)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            CacheLogger.warn(failure) { "Client cache SQLite open failed; entering bypass mode." }
            disableStore(failure.message ?: "Failed to open client cache database.")
            if (opened != null) {
                withContext(NonCancellable) {
                    try {
                        opened.closeAsync()
                    } catch (_: Throwable) {
                    }
                }
                if (database === opened) {
                    database = null
                    databaseClosed = true
                }
            }
        }
    }

    private fun drainAllChannels() {
        while (true) {
            val cmd = controlChannel.tryReceive().getOrNull() ?: break
            when (cmd) {
                ControlCommand.Close -> closeRequested = true
                is ControlCommand.BindEpoch -> {
                    if (pendingBinds.none { it === cmd.binding }) {
                        pendingBinds.addLast(cmd.binding)
                    }
                }
                is ControlCommand.ClearAccount -> {
                    purgeQueuedWorkForScope(cmd.scopeKey)
                    pendingClears.addLast(cmd)
                }
                is ControlCommand.ClearAll -> {
                    purgeAllQueuedBestEffortWork()
                    pendingClears.addLast(cmd)
                }
            }
        }
        while (true) {
            val read = readChannel.tryReceive().getOrNull() ?: break
            if (closeRequested || !read.isReplyActive()) continue
            if (read.binding.lifecycle.value !is BindingLifecycleState.Bound) {
                read.completeBypassed(HistoryCacheLookupStatus.BypassedRevoked)
                continue
            }
            if (pendingReads.size >= MaxPendingReads) {
                read.completeBypassed(HistoryCacheLookupStatus.BypassedUnavailable)
            } else {
                pendingReads.addLast(read)
            }
        }
        while (true) {
            val quarantine = quarantineChannel.tryReceive().getOrNull() ?: break
            if (closeRequested) continue
            val delete = quarantine.mutation as? PendingMutation.Delete ?: continue
            mergeQueuedDelete(quarantine.key, delete)
        }
        while (true) {
            val write = writeChannel.tryReceive().getOrNull() ?: break
            if (closeRequested) continue
            val upsert = write.mutation as? PendingMutation.Upsert ?: continue
            mergeQueuedUpsert(write.key, upsert)
        }
    }

    private fun mergeQueuedDelete(key: PendingMutationKey, delete: PendingMutation.Delete) {
        when (key) {
            is PendingMutationKey.HistoryEntry -> {
                val existingUpsert = pendingUpserts[key]
                if (existingUpsert != null) {
                    if (existingUpsert.seq > delete.seq) return
                    pendingUpserts.remove(key)
                }
            }
            is PendingMutationKey.ContextAxisExactVersion -> {
                val latestKey = key.toLatestSlotKey()
                val existingUpsert = pendingUpserts[latestKey]
                if (
                    existingUpsert != null &&
                    existingUpsert.revertClock == key.revertClock &&
                    existingUpsert.entry.anchorCommitIndex == key.headIndex
                ) {
                    if (existingUpsert.seq > delete.seq) return
                    pendingUpserts.remove(latestKey)
                }
            }
            is PendingMutationKey.ContextAxisLatest -> return
        }
        val existingDelete = pendingQuarantines[key]
        if (existingDelete != null) {
            if (delete.seq >= existingDelete.seq) {
                pendingQuarantines[key] = delete
            }
        } else if (pendingQuarantines.size < MaxCoalescedPendingWrites) {
            pendingQuarantines[key] = delete
        }
    }

    private fun mergeQueuedUpsert(key: PendingMutationKey, upsert: PendingMutation.Upsert) {
        when (key) {
            is PendingMutationKey.HistoryEntry -> {
                val existingDelete = pendingQuarantines[key]
                if (existingDelete != null) {
                    if (existingDelete.seq > upsert.seq) return
                    pendingQuarantines.remove(key)
                }
                val existingUpsert = pendingUpserts[key]
                if (existingUpsert != null) {
                    if (upsert.seq >= existingUpsert.seq) {
                        pendingUpserts[key] = upsert
                    }
                } else if (pendingUpserts.size < MaxCoalescedPendingWrites) {
                    pendingUpserts[key] = upsert
                }
            }
            is PendingMutationKey.ContextAxisLatest -> {
                val exactDeleteKey = PendingMutationKey.ContextAxisExactVersion(
                    scopeKey = key.scopeKey,
                    businessProtocol = key.businessProtocol,
                    agentId = key.agentId,
                    revertClock = upsert.revertClock,
                    recordKey = key.recordKey,
                    headIndex = upsert.entry.anchorCommitIndex,
                )
                val existingExactDelete = pendingQuarantines[exactDeleteKey]
                if (existingExactDelete != null && existingExactDelete.seq > upsert.seq) {
                    return
                }
                val existingUpsert = pendingUpserts[key]
                if (existingUpsert != null) {
                    val order = compareClockAndHead(
                        leftClock = upsert.revertClock,
                        leftHead = upsert.entry.anchorCommitIndex,
                        rightClock = existingUpsert.revertClock,
                        rightHead = existingUpsert.entry.anchorCommitIndex,
                    )
                    if (order > 0 || (order == 0 && upsert.seq >= existingUpsert.seq)) {
                        pendingUpserts[key] = upsert
                    }
                } else if (pendingUpserts.size < MaxCoalescedPendingWrites) {
                    pendingUpserts[key] = upsert
                }
            }
            is PendingMutationKey.ContextAxisExactVersion -> return
        }
    }

    private suspend fun executeNextPriorityStep(): Boolean {
        if (pendingClears.isNotEmpty()) {
            val clear = pendingClears.removeFirst()
            when (clear) {
                is ControlCommand.ClearAccount -> executeClearAccount(clear)
                is ControlCommand.ClearAll -> executeClearAll(clear)
                else -> Unit
            }
            return true
        }
        while (pendingReads.isNotEmpty()) {
            val read = pendingReads.removeFirst()
            if (!read.isReplyActive()) continue
            when (read) {
                is ReadCommand.Older -> executeReadOlder(read)
                is ReadCommand.ContextAxis -> executeReadContextAxis(read)
            }
            return true
        }
        while (pendingBinds.isNotEmpty()) {
            val binding = pendingBinds.removeFirst()
            if (binding.lifecycle.value != BindingLifecycleState.Pending) continue
            executeBindEpoch(binding)
            return true
        }
        if (pendingQuarantines.isNotEmpty() || pendingUpserts.isNotEmpty()) {
            executeNextMutationBatch()
            return true
        }
        return false
    }

    private suspend fun executeBindEpoch(binding: BoundAccountImpl) {
        val db = activeReadyDatabase() ?: return
        if (binding.lifecycle.value != BindingLifecycleState.Pending) return
        val candidateEpoch = generateEpoch()
        val now = nowMillis().coerceAtLeast(0L)
        val statements = listOf(
            SqlStatement.Execute(
                InsertScopeEpochIfAbsentSql,
                listOf(
                    SqlValue.Text(binding.scopeKey),
                    SqlValue.Text(binding.scope.backendAddress),
                    SqlValue.Text(binding.scope.backendInstanceId),
                    SqlValue.Text(binding.scope.tenantId.value),
                    SqlValue.Text(binding.scope.userId.value),
                    SqlValue.Text(candidateEpoch),
                    SqlValue.Int64(now),
                ),
            ),
            SqlStatement.Query(ReadScopeEpochSql, listOf(SqlValue.Text(binding.scopeKey))),
        )
        try {
            val batch = db.exec(statements, transactional = true)
            val epoch = batch.results.getOrNull(1)?.singleOrNull()?.getTextOrNull(0)
            if (epoch.isNullOrBlank()) {
                CacheLogger.warn { "Client cache epoch query returned empty result; bypassing binding." }
                return
            }
            binding.tryInstallEpoch(epoch)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            handleRuntimeSqliteFailure("bind account epoch", failure)
        }
    }

    private suspend fun executeClearAccount(command: ControlCommand.ClearAccount) {
        purgeQueuedWorkForScope(command.scopeKey)
        val db = activeReadyDatabase()
        if (db == null) {
            val reason = (storeState.value as? StoreRuntimeState.Disabled)?.reason
                ?: "Client cache database is unavailable."
            command.reply.complete(ClientCacheClearOutcome.Unconfirmed(reason))
            return
        }
        val rotatedEpoch = generateEpoch()
        val now = nowMillis().coerceAtLeast(0L)
        val statements = listOf(
            SqlStatement.Execute(
                RotateScopeEpochSql,
                listOf(
                    SqlValue.Text(command.scopeKey),
                    SqlValue.Text(command.scope.backendAddress),
                    SqlValue.Text(command.scope.backendInstanceId),
                    SqlValue.Text(command.scope.tenantId.value),
                    SqlValue.Text(command.scope.userId.value),
                    SqlValue.Text(rotatedEpoch),
                    SqlValue.Int64(now),
                ),
            ),
            SqlStatement.Execute(DeleteScopeEntriesSql, listOf(SqlValue.Text(command.scopeKey))),
        )
        val outcome = try {
            val batch = db.exec(statements, transactional = true)
            val durability = batch.durability.toCacheDurability()
            if (durability == ClientCacheDurability.Persistent) {
                runBestEffortIncrementalVacuum(db)
            }
            ClientCacheClearOutcome.Cleared(durability)
        } catch (cancelled: CancellationException) {
            command.reply.complete(ClientCacheClearOutcome.Unconfirmed("Client cache clear was cancelled."))
            throw cancelled
        } catch (failure: Throwable) {
            handleRuntimeSqliteFailure("clear account cache", failure)
            ClientCacheClearOutcome.Unconfirmed(failure.message ?: "Client cache clear failed.")
        }
        command.reply.complete(outcome)
    }

    private suspend fun executeClearAll(command: ControlCommand.ClearAll) {
        purgeAllQueuedBestEffortWork()
        val db = activeReadyDatabase()
        if (db == null) {
            val reason = (storeState.value as? StoreRuntimeState.Disabled)?.reason
                ?: "Client cache database is unavailable."
            command.reply.complete(ClientCacheClearOutcome.Unconfirmed(reason))
            return
        }
        val rotationSalt = generateEpoch()
        val now = nowMillis().coerceAtLeast(0L)
        val statements = listOf(
            SqlStatement.Execute(
                RotateAllScopeEpochsSql,
                listOf(SqlValue.Text(rotationSalt), SqlValue.Int64(now)),
            ),
            SqlStatement.Execute(DeleteAllEntriesSql),
        )
        val outcome = try {
            val batch = db.exec(statements, transactional = true)
            val durability = batch.durability.toCacheDurability()
            if (durability == ClientCacheDurability.Persistent) {
                runBestEffortIncrementalVacuum(db)
            }
            ClientCacheClearOutcome.Cleared(durability)
        } catch (cancelled: CancellationException) {
            command.reply.complete(ClientCacheClearOutcome.Unconfirmed("Client cache clear-all was cancelled."))
            throw cancelled
        } catch (failure: Throwable) {
            handleRuntimeSqliteFailure("clear all client cache", failure)
            ClientCacheClearOutcome.Unconfirmed(failure.message ?: "Client cache clear-all failed.")
        }
        command.reply.complete(outcome)
    }

    private suspend fun executeReadOlder(command: ReadCommand.Older) {
        val db = activeReadyDatabase()
        if (db == null) {
            command.reply.complete(HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedUnavailable))
            return
        }
        val currentBindingState = command.binding.lifecycle.value as? BindingLifecycleState.Bound
        if (currentBindingState == null || currentBindingState.epoch != command.boundEpoch) {
            command.reply.complete(HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedRevoked))
            return
        }

        val now = nowMillis().coerceAtLeast(0L)
        val statements = listOf(
            SqlStatement.Query(ReadScopeEpochSql, listOf(SqlValue.Text(command.binding.scopeKey))),
            SqlStatement.Query(
                SelectOlderHistoryEntriesSql,
                listOf(
                    SqlValue.Text(command.binding.scopeKey),
                    SqlValue.Text(command.boundEpoch),
                    SqlValue.Text(command.binding.businessProtocol),
                    SqlValue.Text(HistoryWorkGroupProjectionKind),
                    SqlValue.Int64(HistoryWorkGroupFormatVersion.toLong()),
                    SqlValue.Int64(command.agentId.value.toLong()),
                    SqlValue.Int64(command.revertClock.value),
                    SqlValue.Int64(command.beforeInclusive),
                    SqlValue.Int64(now),
                    SqlValue.Int64(command.limit.toLong()),
                ),
            ),
        )

        try {
            val batch = db.exec(statements, transactional = false)
            val storedEpoch = batch.results.getOrNull(0)?.singleOrNull()?.getTextOrNull(0)
            if (storedEpoch != command.boundEpoch) {
                markEpochMismatchedForScopeEpoch(command.binding.scopeKey, command.boundEpoch, command.binding)
                command.reply.complete(HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedRevoked))
                return
            }

            // Re-check local lifecycle in case clear/revoke/detach occurred during the read.
            val postState = command.binding.lifecycle.value as? BindingLifecycleState.Bound
            if (postState == null || postState.epoch != command.boundEpoch) {
                command.reply.complete(HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedRevoked))
                return
            }

            val rows = batch.results.getOrNull(1).orEmpty()
            val validCandidates = mutableListOf<CachedHistoryWorkGroupSummary>()
            val seenAnchors = mutableSetOf<HistoryPosition>()
            for (row in rows) {
                when (
                    val decoded = HistorySummaryCacheCodec.decodeRow(
                        row = row,
                        scopeKey = command.binding.scopeKey,
                        businessProtocol = command.binding.businessProtocol,
                        agentId = command.agentId,
                        revertClock = command.revertClock,
                        beforeInclusive = command.beforeInclusive,
                        maxEntryBytes = effectiveMaxEntryBytes,
                    )
                ) {
                    is HistoryRowDecodeResult.Valid -> {
                        if (seenAnchors.add(decoded.summary.anchorPosition)) {
                            validCandidates.add(decoded.summary)
                        }
                    }
                    is HistoryRowDecodeResult.Corrupted -> {
                        val corruptKey = decoded.recordKey
                        if (corruptKey != null) {
                            scheduleInternalQuarantine(
                                binding = command.binding,
                                boundEpoch = command.boundEpoch,
                                agentId = command.agentId,
                                revertClock = command.revertClock,
                                recordKey = corruptKey,
                            )
                        }
                    }
                }
            }
            val token = ClientCacheEpochToken(
                bindingRef = command.binding,
                scopeKey = command.binding.scopeKey,
                businessProtocol = command.binding.businessProtocol,
                epoch = command.boundEpoch,
            )
            command.reply.complete(
                HistoryOlderCacheLookup(
                    status = HistoryCacheLookupStatus.Ready,
                    epochToken = token,
                    candidates = validCandidates,
                ),
            )
        } catch (cancelled: CancellationException) {
            command.reply.complete(HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedUnavailable))
            throw cancelled
        } catch (failure: Throwable) {
            handleRuntimeSqliteFailure("read older history cache", failure)
            command.reply.complete(HistoryOlderCacheLookup.bypassed(HistoryCacheLookupStatus.BypassedUnavailable))
        }
    }

    private suspend fun executeReadContextAxis(command: ReadCommand.ContextAxis) {
        val db = activeReadyDatabase()
        if (db == null) {
            command.reply.complete(ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedUnavailable))
            return
        }
        val currentBindingState = command.binding.lifecycle.value as? BindingLifecycleState.Bound
        if (currentBindingState == null || currentBindingState.epoch != command.boundEpoch) {
            command.reply.complete(ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedRevoked))
            return
        }

        val now = nowMillis().coerceAtLeast(0L)
        val recordKey = ContextAxisCacheCodec.recordKeyFor(command.meterId)
        val statements = listOf(
            SqlStatement.Query(ReadScopeEpochSql, listOf(SqlValue.Text(command.binding.scopeKey))),
            SqlStatement.Query(
                SelectLatestContextAxisEntrySql,
                listOf(
                    SqlValue.Text(command.binding.scopeKey),
                    SqlValue.Text(command.boundEpoch),
                    SqlValue.Text(command.binding.businessProtocol),
                    SqlValue.Text(ContextAxisManifestProjectionKind),
                    SqlValue.Int64(ContextAxisManifestFormatVersion.toLong()),
                    SqlValue.Int64(command.agentId.value.toLong()),
                    SqlValue.Text(recordKey),
                    SqlValue.Int64(now),
                ),
            ),
        )

        try {
            val batch = db.exec(statements, transactional = false)
            val storedEpoch = batch.results.getOrNull(0)?.singleOrNull()?.getTextOrNull(0)
            if (storedEpoch != command.boundEpoch) {
                markEpochMismatchedForScopeEpoch(command.binding.scopeKey, command.boundEpoch, command.binding)
                command.reply.complete(ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedRevoked))
                return
            }

            val postState = command.binding.lifecycle.value as? BindingLifecycleState.Bound
            if (postState == null || postState.epoch != command.boundEpoch) {
                command.reply.complete(ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedRevoked))
                return
            }

            val row = batch.results.getOrNull(1)?.firstOrNull()
            var candidate: CachedContextAxisManifest? = null
            var quarantinedCorruptEntry = false
            if (row != null) {
                when (
                    val decoded = ContextAxisCacheCodec.decodeRow(
                        row = row,
                        scopeKey = command.binding.scopeKey,
                        businessProtocol = command.binding.businessProtocol,
                        agentId = command.agentId,
                        expectedMeterId = command.meterId,
                        maxEntryBytes = effectiveMaxEntryBytes,
                    )
                ) {
                    is ContextAxisRowDecodeResult.Valid -> {
                        candidate = decoded.manifest
                    }
                    is ContextAxisRowDecodeResult.Corrupted -> {
                        quarantinedCorruptEntry = true
                        val corruptClock = decoded.revertClock
                        if (corruptClock != null) {
                            scheduleInternalContextAxisQuarantine(
                                binding = command.binding,
                                boundEpoch = command.boundEpoch,
                                agentId = command.agentId,
                                recordKey = recordKey,
                                revertClock = corruptClock,
                                headIndex = decoded.headIndex,
                            )
                        }
                    }
                }
            }

            val token = ClientCacheEpochToken(
                bindingRef = command.binding,
                scopeKey = command.binding.scopeKey,
                businessProtocol = command.binding.businessProtocol,
                epoch = command.boundEpoch,
            )
            command.reply.complete(
                ContextAxisCacheLookup(
                    status = ContextAxisCacheLookupStatus.Ready,
                    epochToken = token,
                    candidate = candidate,
                    quarantinedCorruptEntry = quarantinedCorruptEntry,
                ),
            )
        } catch (cancelled: CancellationException) {
            command.reply.complete(ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedUnavailable))
            throw cancelled
        } catch (failure: Throwable) {
            handleRuntimeSqliteFailure("read context axis cache", failure)
            command.reply.complete(ContextAxisCacheLookup.bypassed(ContextAxisCacheLookupStatus.BypassedUnavailable))
        }
    }

    private suspend fun executeNextMutationBatch() {
        val db = activeReadyDatabase()
        if (db == null) {
            pendingQuarantines.clear()
            pendingUpserts.clear()
            return
        }

        val firstTarget = popFirstLiveMutation() ?: return
        val targetScopeKey = firstTarget.first.scopeKey
        val targetEpoch = firstTarget.second.boundEpoch
        val affectedBindings = mutableSetOf(firstTarget.second.binding)

        val deletes = mutableListOf<PendingMutationKey>()
        val upserts = mutableListOf<Pair<PendingMutationKey, PendingMutation.Upsert>>()
        fun accept(key: PendingMutationKey, mutation: PendingMutation) {
            affectedBindings.add(mutation.binding)
            when (mutation) {
                is PendingMutation.Delete -> deletes.add(key)
                is PendingMutation.Upsert -> upserts.add(key to mutation)
            }
        }
        accept(firstTarget.first, firstTarget.second)

        var collected = 1
        val quarantineIterator = pendingQuarantines.entries.iterator()
        while (collected < MaxMutationsPerTransaction && quarantineIterator.hasNext()) {
            val (key, value) = quarantineIterator.next()
            if (!isMutationStillLive(value)) {
                quarantineIterator.remove()
                continue
            }
            if (key.scopeKey == targetScopeKey && value.boundEpoch == targetEpoch) {
                quarantineIterator.remove()
                accept(key, value)
                collected++
            }
        }
        val upsertIterator = pendingUpserts.entries.iterator()
        while (collected < MaxMutationsPerTransaction && upsertIterator.hasNext()) {
            val (key, value) = upsertIterator.next()
            if (!isMutationStillLive(value)) {
                upsertIterator.remove()
                continue
            }
            if (key.scopeKey == targetScopeKey && value.boundEpoch == targetEpoch) {
                upsertIterator.remove()
                accept(key, value)
                collected++
            }
        }

        val now = nowMillis().coerceIn(0L, Long.MAX_VALUE - config.entryTtlMillis)
        val expiresAt = now + config.entryTtlMillis
        val statements = buildList {
            add(SqlStatement.Query(ReadScopeEpochSql, listOf(SqlValue.Text(targetScopeKey))))
            add(
                SqlStatement.Execute(
                    DeleteExpiredEntriesIfEpochMatchesSql,
                    listOf(SqlValue.Int64(now), SqlValue.Text(targetScopeKey), SqlValue.Text(targetEpoch)),
                ),
            )
            for (key in deletes) {
                when (key) {
                    is PendingMutationKey.HistoryEntry -> add(
                        SqlStatement.Execute(
                            DeleteSingleEntryIfEpochMatchesSql,
                            listOf(
                                SqlValue.Text(key.scopeKey),
                                SqlValue.Text(key.businessProtocol),
                                SqlValue.Text(key.projectionKind),
                                SqlValue.Int64(key.formatVersion.toLong()),
                                SqlValue.Int64(key.agentId.value.toLong()),
                                SqlValue.Int64(key.revertClock.value),
                                SqlValue.Text(key.recordKey),
                                SqlValue.Text(targetScopeKey),
                                SqlValue.Text(targetEpoch),
                            ),
                        ),
                    )
                    is PendingMutationKey.ContextAxisExactVersion -> add(
                        SqlStatement.Execute(
                            DeleteExactContextAxisEntryIfEpochMatchesSql,
                            listOf(
                                SqlValue.Text(key.scopeKey),
                                SqlValue.Text(key.businessProtocol),
                                SqlValue.Text(key.projectionKind),
                                SqlValue.Int64(key.formatVersion.toLong()),
                                SqlValue.Int64(key.agentId.value.toLong()),
                                SqlValue.Int64(key.revertClock.value),
                                SqlValue.Text(key.recordKey),
                                SqlValue.Int64(key.headIndex),
                                SqlValue.Text(targetScopeKey),
                                SqlValue.Text(targetEpoch),
                            ),
                        ),
                    )
                    is PendingMutationKey.ContextAxisLatest -> Unit
                }
            }
            for ((key, upsert) in upserts) {
                val entry = upsert.entry
                when (key) {
                    is PendingMutationKey.HistoryEntry -> add(
                        SqlStatement.Execute(
                            UpsertHistoryEntryIfEpochMatchesSql,
                            listOf(
                                SqlValue.Text(key.scopeKey),
                                SqlValue.Text(key.businessProtocol),
                                SqlValue.Text(key.projectionKind),
                                SqlValue.Int64(key.formatVersion.toLong()),
                                SqlValue.Int64(key.agentId.value.toLong()),
                                SqlValue.Int64(key.revertClock.value),
                                SqlValue.Text(key.recordKey),
                                SqlValue.Int64(entry.anchorCommitIndex),
                                SqlValue.Int64(entry.anchorPartIndex.toLong()),
                                SqlValue.Int64(now),
                                SqlValue.Int64(expiresAt),
                                SqlValue.Int64(entry.logicalBytes),
                                SqlValue.Text(entry.valuePayload),
                                SqlValue.Text(entry.checksum),
                                SqlValue.Text(targetEpoch),
                            ),
                        ),
                    )
                    is PendingMutationKey.ContextAxisLatest -> {
                        add(
                            SqlStatement.Execute(
                                DeleteSupersededContextAxisEntriesIfEpochMatchesSql,
                                listOf(
                                    SqlValue.Text(key.scopeKey),
                                    SqlValue.Text(key.businessProtocol),
                                    SqlValue.Text(key.projectionKind),
                                    SqlValue.Int64(key.formatVersion.toLong()),
                                    SqlValue.Int64(key.agentId.value.toLong()),
                                    SqlValue.Text(key.recordKey),
                                    SqlValue.Int64(upsert.revertClock.value),
                                    SqlValue.Int64(upsert.revertClock.value),
                                    SqlValue.Int64(entry.anchorCommitIndex),
                                    SqlValue.Text(targetScopeKey),
                                    SqlValue.Text(targetEpoch),
                                    SqlValue.Text(key.scopeKey),
                                    SqlValue.Text(key.businessProtocol),
                                    SqlValue.Text(key.projectionKind),
                                    SqlValue.Int64(key.formatVersion.toLong()),
                                    SqlValue.Int64(key.agentId.value.toLong()),
                                    SqlValue.Text(key.recordKey),
                                    SqlValue.Int64(upsert.revertClock.value),
                                    SqlValue.Int64(upsert.revertClock.value),
                                    SqlValue.Int64(entry.anchorCommitIndex),
                                ),
                            ),
                        )
                        add(
                            SqlStatement.Execute(
                                UpsertContextAxisEntryMonotonicIfEpochMatchesSql,
                                listOf(
                                    SqlValue.Text(key.scopeKey),
                                    SqlValue.Text(key.businessProtocol),
                                    SqlValue.Text(key.projectionKind),
                                    SqlValue.Int64(key.formatVersion.toLong()),
                                    SqlValue.Int64(key.agentId.value.toLong()),
                                    SqlValue.Int64(upsert.revertClock.value),
                                    SqlValue.Text(key.recordKey),
                                    SqlValue.Int64(entry.anchorCommitIndex),
                                    SqlValue.Int64(entry.anchorPartIndex.toLong()),
                                    SqlValue.Int64(now),
                                    SqlValue.Int64(expiresAt),
                                    SqlValue.Int64(entry.logicalBytes),
                                    SqlValue.Text(entry.valuePayload),
                                    SqlValue.Text(entry.checksum),
                                    SqlValue.Text(targetEpoch),
                                ),
                            ),
                        )
                    }
                    is PendingMutationKey.ContextAxisExactVersion -> Unit
                }
            }
            if (upserts.isNotEmpty()) {
                add(
                    SqlStatement.Execute(
                        EvictOldestBeyondBudgetIfEpochMatchesSql,
                        listOf(
                            SqlValue.Int64(config.maxEntries.toLong()),
                            SqlValue.Int64(config.maxTotalPayloadBytes),
                            SqlValue.Text(targetScopeKey),
                            SqlValue.Text(targetEpoch),
                        ),
                    ),
                )
            }
        }

        try {
            val batch = db.exec(statements, transactional = true)
            val storedEpoch = batch.results.firstOrNull()?.singleOrNull()?.getTextOrNull(0)
            if (storedEpoch != targetEpoch) {
                for (binding in affectedBindings) {
                    markEpochMismatchedForScopeEpoch(targetScopeKey, targetEpoch, binding)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            handleRuntimeSqliteFailure("write client cache batch", failure)
        }
    }

    private fun popFirstLiveMutation(): Pair<PendingMutationKey, PendingMutation>? {
        val qIt = pendingQuarantines.entries.iterator()
        while (qIt.hasNext()) {
            val (key, value) = qIt.next()
            qIt.remove()
            if (isMutationStillLive(value)) return key to value
        }
        val uIt = pendingUpserts.entries.iterator()
        while (uIt.hasNext()) {
            val (key, value) = uIt.next()
            uIt.remove()
            if (isMutationStillLive(value)) return key to value
        }
        return null
    }

    private fun isMutationStillLive(mutation: PendingMutation): Boolean {
        val state = mutation.binding.lifecycle.value as? BindingLifecycleState.Bound ?: return false
        return state.epoch == mutation.boundEpoch
    }

    private fun scheduleInternalQuarantine(
        binding: BoundAccountImpl,
        boundEpoch: String,
        agentId: AgentId,
        revertClock: RevertClock,
        recordKey: String,
    ) {
        val key = PendingMutationKey.HistoryEntry(
            scopeKey = binding.scopeKey,
            businessProtocol = binding.businessProtocol,
            projectionKind = HistoryWorkGroupProjectionKind,
            formatVersion = HistoryWorkGroupFormatVersion,
            agentId = agentId,
            revertClock = revertClock,
            recordKey = recordKey,
        )
        mergeQueuedDelete(
            key,
            PendingMutation.Delete(
                seq = nextMutationSeq(),
                binding = binding,
                boundEpoch = boundEpoch,
            ),
        )
    }

    private fun scheduleInternalContextAxisQuarantine(
        binding: BoundAccountImpl,
        boundEpoch: String,
        agentId: AgentId,
        recordKey: String,
        revertClock: RevertClock,
        headIndex: Long?,
    ) {
        val key: PendingMutationKey = if (headIndex != null && headIndex > 0L) {
            PendingMutationKey.ContextAxisExactVersion(
                scopeKey = binding.scopeKey,
                businessProtocol = binding.businessProtocol,
                agentId = agentId,
                revertClock = revertClock,
                recordKey = recordKey,
                headIndex = headIndex,
            )
        } else {
            PendingMutationKey.HistoryEntry(
                scopeKey = binding.scopeKey,
                businessProtocol = binding.businessProtocol,
                projectionKind = ContextAxisManifestProjectionKind,
                formatVersion = ContextAxisManifestFormatVersion,
                agentId = agentId,
                revertClock = revertClock,
                recordKey = recordKey,
            )
        }
        mergeQueuedDelete(
            key,
            PendingMutation.Delete(
                seq = nextMutationSeq(),
                binding = binding,
                boundEpoch = boundEpoch,
            ),
        )
    }

    private fun markEpochMismatchedForScopeEpoch(
        scopeKey: String,
        staleEpoch: String,
        primaryBinding: BoundAccountImpl,
    ) {
        val candidates = (activeBindings.value[scopeKey].orEmpty() + primaryBinding).distinct()
        for (binding in candidates) {
            val state = binding.lifecycle.value as? BindingLifecycleState.Bound
            if (binding === primaryBinding || state?.epoch == staleEpoch) {
                binding.markEpochMismatched()
                unregisterBinding(binding)
                purgeQueuedWorkForBinding(binding)
            }
        }
    }

    private fun purgeQueuedWorkForScope(scopeKey: String) {
        pendingQuarantines.entries.removeAll { it.key.scopeKey == scopeKey }
        pendingUpserts.entries.removeAll { it.key.scopeKey == scopeKey }
        val keptBinds = ArrayDeque<BoundAccountImpl>()
        while (pendingBinds.isNotEmpty()) {
            val bind = pendingBinds.removeFirst()
            if (bind.scopeKey != scopeKey) keptBinds.addLast(bind)
        }
        pendingBinds.addAll(keptBinds)
        val keptReads = ArrayDeque<ReadCommand>()
        while (pendingReads.isNotEmpty()) {
            val read = pendingReads.removeFirst()
            if (read.binding.scopeKey == scopeKey) {
                read.completeBypassed(HistoryCacheLookupStatus.BypassedRevoked)
            } else {
                keptReads.addLast(read)
            }
        }
        pendingReads.addAll(keptReads)
    }

    private fun purgeQueuedWorkForBinding(binding: BoundAccountImpl) {
        pendingQuarantines.entries.removeAll { it.value.binding === binding }
        pendingUpserts.entries.removeAll { it.value.binding === binding }
        val keptReads = ArrayDeque<ReadCommand>()
        while (pendingReads.isNotEmpty()) {
            val read = pendingReads.removeFirst()
            if (read.binding === binding) {
                read.completeBypassed(HistoryCacheLookupStatus.BypassedRevoked)
            } else {
                keptReads.addLast(read)
            }
        }
        pendingReads.addAll(keptReads)
    }

    private fun purgeAllQueuedBestEffortWork() {
        pendingQuarantines.clear()
        pendingUpserts.clear()
        pendingBinds.clear()
        while (pendingReads.isNotEmpty()) {
            pendingReads.removeFirst().completeBypassed(HistoryCacheLookupStatus.BypassedRevoked)
        }
    }

    private fun activeReadyDatabase(): SqliteDatabase? {
        if (storeState.value != StoreRuntimeState.Ready) return null
        return database
    }

    private fun handleRuntimeSqliteFailure(operation: String, failure: Throwable) {
        CacheLogger.warn(failure) { "Client cache $operation failed; bypassing." }
        if (isStrictDisableFailure(failure, sqliteConfig.recovery)) {
            disableStore(failure.message ?: "Client cache database corruption detected.")
        }
    }

    private fun disableStore(reason: String) {
        val current = storeState.value
        if (current == StoreRuntimeState.Closing || current == StoreRuntimeState.Closed) return
        storeState.value = StoreRuntimeState.Disabled(reason)
        pendingQuarantines.clear()
        pendingUpserts.clear()
        pendingBinds.clear()
        while (pendingReads.isNotEmpty()) {
            pendingReads.removeFirst().completeBypassed(HistoryCacheLookupStatus.BypassedUnavailable)
        }
    }

    private suspend fun runBestEffortIncrementalVacuum(db: SqliteDatabase) {
        try {
            db.exec(listOf(SqlStatement.Execute(IncrementalVacuumStepSql)), transactional = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            CacheLogger.warn(failure) { "Client cache incremental_vacuum failed; ignoring." }
        }
    }

    private suspend fun closeDatabaseIfNeeded() {
        val activeDb = database ?: return
        if (databaseClosed) return
        databaseClosed = true
        database = null
        try {
            activeDb.closeAsync()
        } catch (failure: Throwable) {
            databaseCloseFailure = failure
        }
    }

    private fun closeChannelsAndDrainPending() {
        if (!channelsClosed.compareAndSet(expect = false, update = true)) return
        controlChannel.close()
        readChannel.close()
        quarantineChannel.close()
        writeChannel.close()
        wakeChannel.close()

        while (true) {
            val cmd = controlChannel.tryReceive().getOrNull() ?: break
            when (cmd) {
                is ControlCommand.ClearAccount ->
                    cmd.reply.complete(ClientCacheClearOutcome.Unconfirmed("Client cache store closed before clear executed."))
                is ControlCommand.ClearAll ->
                    cmd.reply.complete(ClientCacheClearOutcome.Unconfirmed("Client cache store closed before clear executed."))
                is ControlCommand.BindEpoch, ControlCommand.Close -> Unit
            }
        }
        while (pendingClears.isNotEmpty()) {
            when (val cmd = pendingClears.removeFirst()) {
                is ControlCommand.ClearAccount ->
                    cmd.reply.complete(ClientCacheClearOutcome.Unconfirmed("Client cache store closed before clear executed."))
                is ControlCommand.ClearAll ->
                    cmd.reply.complete(ClientCacheClearOutcome.Unconfirmed("Client cache store closed before clear executed."))
                else -> Unit
            }
        }
        while (true) {
            val read = readChannel.tryReceive().getOrNull() ?: break
            read.completeBypassed(HistoryCacheLookupStatus.BypassedRevoked)
        }
        while (pendingReads.isNotEmpty()) {
            pendingReads.removeFirst().completeBypassed(HistoryCacheLookupStatus.BypassedRevoked)
        }
        pendingBinds.clear()
        pendingQuarantines.clear()
        pendingUpserts.clear()
        while (quarantineChannel.tryReceive().isSuccess) {
        }
        while (writeChannel.tryReceive().isSuccess) {
        }
    }

    private fun finalizeOnStop() {
        closeChannelsAndDrainPending()
        storeState.value = StoreRuntimeState.Closed
        detachAllRegisteredBindings()
        actorStopped.complete(Unit)
    }
}

private class BoundAccountImpl(
    private val store: SqliteClientCacheStore,
    override val scope: ClientCacheAccountScope,
    val scopeKey: String,
    override val businessProtocol: String,
    override val initialRole: TenantRole?,
) : BoundClientCacheAccount {
    val lifecycle = MutableStateFlow<BindingLifecycleState>(BindingLifecycleState.Pending)

    override val history: HistorySummaryCachePort = object : HistorySummaryCachePort {
        override fun isEpochTokenCurrent(epochToken: ClientCacheEpochToken): Boolean =
            this@BoundAccountImpl.isEpochTokenCurrent(epochToken)

        override suspend fun loadOlderCandidates(
            agentId: AgentId,
            revertClock: RevertClock,
            beforeInclusive: Long,
            limit: Int,
            timeoutMillis: Long,
        ): HistoryOlderCacheLookup = store.loadOlderCandidates(
            binding = this@BoundAccountImpl,
            agentId = agentId,
            revertClock = revertClock,
            beforeInclusive = beforeInclusive,
            limit = limit,
            timeoutMillis = timeoutMillis,
        )

        override fun submitComputedSummaries(
            epochToken: ClientCacheEpochToken?,
            agentId: AgentId,
            revertClock: RevertClock,
            summaries: Collection<CachedHistoryWorkGroupSummary>,
        ) {
            store.submitComputedSummaries(
                binding = this@BoundAccountImpl,
                epochToken = epochToken,
                agentId = agentId,
                revertClock = revertClock,
                summaries = summaries,
            )
        }

        override fun revokeCandidates(
            agentId: AgentId,
            revertClock: RevertClock,
            anchors: Collection<HistoryPosition>,
            epochToken: ClientCacheEpochToken?,
        ) {
            store.revokeCandidates(
                binding = this@BoundAccountImpl,
                agentId = agentId,
                revertClock = revertClock,
                anchors = anchors,
                epochToken = epochToken,
            )
        }
    }

    override val contextAxis: ContextAxisCachePort = object : ContextAxisCachePort {
        override fun isEpochTokenCurrent(epochToken: ClientCacheEpochToken): Boolean =
            this@BoundAccountImpl.isEpochTokenCurrent(epochToken)

        override suspend fun loadLatestCandidate(
            agentId: AgentId,
            meterId: String,
            timeoutMillis: Long,
        ): ContextAxisCacheLookup = store.loadLatestContextAxisCandidate(
            binding = this@BoundAccountImpl,
            agentId = agentId,
            meterId = meterId,
            timeoutMillis = timeoutMillis,
        )

        override fun submitAcceptedManifest(
            epochToken: ClientCacheEpochToken?,
            agentId: AgentId,
            manifest: CachedContextAxisManifest,
        ) {
            store.submitAcceptedContextAxisManifest(
                binding = this@BoundAccountImpl,
                epochToken = epochToken,
                agentId = agentId,
                manifest = manifest,
            )
        }

        override fun removeExactVersion(
            agentId: AgentId,
            meterId: String,
            head: TimelineHead,
            epochToken: ClientCacheEpochToken?,
        ) {
            store.removeExactContextAxisVersion(
                binding = this@BoundAccountImpl,
                agentId = agentId,
                meterId = meterId,
                head = head,
                epochToken = epochToken,
            )
        }
    }

    override fun isEpochTokenCurrent(epochToken: ClientCacheEpochToken): Boolean =
        store.isBindingActiveInStore(this, epochToken)

    override fun detach() {
        store.detachBinding(this)
    }

    override suspend fun revoke(): ClientCacheClearOutcome {
        markRevoked()
        return store.clearAccount(scope)
    }

    override suspend fun revokeIfRoleChanged(observedRole: TenantRole): ClientCacheClearOutcome? {
        val boundRole = initialRole ?: return null
        if (observedRole == boundRole) return null
        return revoke()
    }

    fun tryInstallEpoch(epoch: String): Boolean =
        lifecycle.compareAndSet(BindingLifecycleState.Pending, BindingLifecycleState.Bound(epoch))

    fun markEpochMismatched() {
        lifecycle.update { current ->
            when (current) {
                BindingLifecycleState.Revoked, BindingLifecycleState.Detached -> current
                BindingLifecycleState.Pending, is BindingLifecycleState.Bound, BindingLifecycleState.EpochMismatched ->
                    BindingLifecycleState.EpochMismatched
            }
        }
    }

    fun markDetached() {
        lifecycle.update { current ->
            if (current == BindingLifecycleState.Revoked) current else BindingLifecycleState.Detached
        }
    }

    fun markRevoked() {
        lifecycle.value = BindingLifecycleState.Revoked
    }
}

private fun SqliteDurability.toCacheDurability(): ClientCacheDurability = when (this) {
    SqliteDurability.Persistent -> ClientCacheDurability.Persistent
    SqliteDurability.InMemory -> ClientCacheDurability.InMemory
}

private fun HistoryCacheLookupStatus.toContextAxisLookupStatus(): ContextAxisCacheLookupStatus = when (this) {
    HistoryCacheLookupStatus.Ready -> ContextAxisCacheLookupStatus.Ready
    HistoryCacheLookupStatus.BypassedNotReady -> ContextAxisCacheLookupStatus.BypassedNotReady
    HistoryCacheLookupStatus.BypassedTimeout -> ContextAxisCacheLookupStatus.BypassedTimeout
    HistoryCacheLookupStatus.BypassedRevoked -> ContextAxisCacheLookupStatus.BypassedRevoked
    HistoryCacheLookupStatus.BypassedUnavailable -> ContextAxisCacheLookupStatus.BypassedUnavailable
    HistoryCacheLookupStatus.BypassedInvalidQuery -> ContextAxisCacheLookupStatus.BypassedInvalidQuery
}

private fun compareClockAndHead(
    leftClock: RevertClock,
    leftHead: Long,
    rightClock: RevertClock,
    rightHead: Long,
): Int {
    leftClock.value.compareTo(rightClock.value).let { if (it != 0) return it }
    return leftHead.compareTo(rightHead)
}
