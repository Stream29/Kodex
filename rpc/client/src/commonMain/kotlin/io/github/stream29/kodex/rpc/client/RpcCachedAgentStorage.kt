package io.github.stream29.kodex.rpc.client

import io.github.reactivecircus.cache4k.Cache
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal class AgentHistoryReads(
    val getCacheNonce: suspend () -> Long,
    val getCacheNonceFlow: () -> Flow<Long>,
    val getLatestIndex: suspend () -> Int,
    val getLatestIndexFlow: () -> Flow<Int>,
    val countCommitsIn: suspend (Long, Int, Int, Set<AgentCommitType>) -> Int,
    val getFirstCommitsIn: suspend (Long, Int, Int, Set<AgentCommitType>, Int) -> List<IndexedAgentCommit>,
    val getLastCommitsIn: suspend (Long, Int, Int, Set<AgentCommitType>, Int) -> List<IndexedAgentCommit>,
    val summarizeWorkIntervals: (suspend (Long, List<WorkIntervalRange>) -> List<WorkIntervalSummary>)? = null,
)

internal suspend fun CoroutineScope.cachedAgentStorage(
    agentId: AgentId,
    reads: AgentHistoryReads,
    valueCacheSize: Int = 1_024,
    timeSource: TimeSource = TimeSource.Monotonic,
): ObservableKodexAgentStorage {
    require(valueCacheSize >= 0)
    val owner = requireNotNull(coroutineContext[Job]) { "A storage binding requires an owner Job." }
    owner.ensureActive()
    val binding = Job(owner)
    val scope = CoroutineScope(coroutineContext + binding)
    try {
        val (nonce, latest) = coroutineScope {
            val nonceDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                scope.rpcStateIn(
                    get = { binding.read(reads.getCacheNonce) },
                    getFlow = { reads.getCacheNonceFlow().untilBindingEnds(binding) },
                )
            }
            val latestDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                scope.rpcStateIn(
                    get = { binding.read(reads.getLatestIndex) },
                    getFlow = { reads.getLatestIndexFlow().untilBindingEnds(binding) },
                )
            }
            nonceDeferred.await() to latestDeferred.await()
        }
        currentCoroutineContext().ensureActive()
        binding.ensureActive()
        return scope.cachedAgentStorage(agentId, reads, nonce, latest, valueCacheSize, timeSource, null)
    } catch (failure: Throwable) {
        try {
            withContext(NonCancellable) {
                withTimeout(10.seconds) { binding.cancelAndJoin() }
            }
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
        }
        throw failure
    }
}

internal fun CoroutineScope.cachedAgentStorage(
    agentId: AgentId,
    reads: AgentHistoryReads,
    nonce: StateFlow<Long>,
    latest: StateFlow<Int>,
    valueCacheSize: Int = 1_024,
    timeSource: TimeSource = TimeSource.Monotonic,
    readEpoch: (() -> Any?)?,
    atomicHead: (() -> TimelineHead)? = null,
): ObservableKodexAgentStorage = RpcCachedAgentStorage(
    agentId, reads, coroutineContext.job, nonce, latest, valueCacheSize, timeSource, readEpoch, atomicHead,
).also { view ->
    coroutineContext.job.invokeOnCompletion { view.clearValues() }
    launch { nonce.collect { view.invalidateOldValues() } }
}

private fun <T> Flow<T>.untilBindingEnds(binding: CompletableJob): Flow<T> = onCompletion { cause ->
    when (cause) {
        null -> binding.cancel("Storage metadata stream completed.")
        is CancellationException -> binding.cancel(cause)
    }
}

/** Read operations belong to their caller but must also stop when this binding closes. */
private suspend fun <R> Job.read(block: suspend () -> R): R = coroutineScope {
    val caller = currentCoroutineContext().job
    val release = this@read.invokeOnCompletion { caller.cancel() }
    try {
        this@read.ensureActive()
        block()
    } finally {
        release.dispose()
    }
}

private data class ExactCacheKey(
    val index: Int,
    val types: Set<AgentCommitType>,
)

private val SingleCommitCategorySets: Set<Set<AgentCommitType>> = setOf(
    AgentCommitType.IndexTypes,
    AgentCommitType.WorkTypes,
    AgentCommitType.MessageCommitTypes,
    AgentCommitType.SettingsTypes,
    AgentCommitType.LlmRequestMetaTypes,
    AgentCommitType.UnstableTypes,
    AgentCommitType.AskUserTypes,
)

private class RpcCachedAgentStorage(
    override val agentId: AgentId,
    private val reads: AgentHistoryReads,
    private val binding: Job,
    override val cacheNonce: StateFlow<Long>,
    override val latestIndexFlow: StateFlow<Int>,
    valueCacheSize: Int,
    timeSource: TimeSource,
    private val readEpoch: (() -> Any?)?,
    private val atomicHead: (() -> TimelineHead)?,
) : ObservableKodexAgentStorage {
    private val mutex = Mutex()
    private var valuesNonce: Long? = null
    private val values = Cache.Builder<ExactCacheKey, List<IndexedAgentCommit>>()
        .maximumCacheSize(valueCacheSize.toLong())
        .expireAfterAccess(60.seconds)
        .timeSource(timeSource)
        .build()

    fun clearValues() {
        values.invalidateAll()
    }

    suspend fun invalidateOldValues() {
        mutex.withLock {
            binding.ensureActive()
            val nonce = cacheNonce.value
            if (valuesNonce != nonce) {
                clearValues()
                valuesNonce = nonce
            }
        }
    }

    override suspend fun latestIndex(): Int = cached { latestIndexFlow.value }

    override suspend fun cacheNonce(): Long = cached { it }

    override suspend fun currentHead(): TimelineHead = cached { atomicHead?.invoke() ?: TimelineHead(RevertClock(it), latestIndexFlow.value) }

    override suspend fun currentMainTrackFrontier(): MainTrackFrontier =
        throw UnsupportedOperationException("The frontend history cache does not own the durable turn clock")

    override suspend fun countCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        expectedRevertClock: RevertClock?,
    ): Int {
        val epoch = readableEpoch()
        val nonce = cached(expectedEpoch = epoch) { requireClock(expectedRevertClock, it); it }
        val result = remote {
            reads.countCommitsIn(nonce, range.first, range.last, types)
        }
        return cached(nonce, epoch) { result }
    }

    override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        val epoch = readableEpoch()
        val exactKey = ExactCacheKey(range.first, types).takeIf { range.first == range.last && limit > 0 }
        val (nonce, hit) = cached(expectedEpoch = epoch) {
            requireClock(expectedRevertClock, it)
            it to exactKey?.let(values::get)
        }
        if (hit != null) return hit
        val result = remote {
            reads.getFirstCommitsIn(nonce, range.first, range.last, types, limit)
        }
        return cached(nonce, epoch) {
            cacheResult(result, types, limit)
            result
        }
    }

    override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        val epoch = readableEpoch()
        val exactKey = ExactCacheKey(range.first, types).takeIf { range.first == range.last && limit > 0 }
        val (nonce, hit) = cached(expectedEpoch = epoch) {
            requireClock(expectedRevertClock, it)
            it to exactKey?.let(values::get)
        }
        if (hit != null) return hit
        val result = remote {
            reads.getLastCommitsIn(nonce, range.first, range.last, types, limit)
        }
        return cached(nonce, epoch) {
            cacheResult(result, types, limit)
            result
        }
    }

    override suspend fun summarizeWorkIntervals(
        ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary> {
        val batchRead = reads.summarizeWorkIntervals
            ?: return super.summarizeWorkIntervals(ranges)
        if (ranges.isEmpty()) return emptyList()
        val epoch = readableEpoch()
        val nonce = cached { it }
        val result = remote { batchRead(nonce, ranges) }
        return cached(nonce, epoch) { result }
    }

    private fun cacheResult(
        result: List<IndexedAgentCommit>,
        types: Set<AgentCommitType>,
        limit: Int,
    ) {
        if (limit == Int.MAX_VALUE || types in SingleCommitCategorySets) {
            result.groupBy { it.index }.forEach { (index, commits) ->
                values.put(ExactCacheKey(index, types), commits)
            }
        }
    }

    private fun requireClock(expected: RevertClock?, nonce: Long) {
        if (expected != null && expected.value != nonce) throw RevertClockMismatchException(expected, RevertClock(nonce))
    }

    private suspend fun <R> remote(block: suspend () -> R): R = try {
        binding.read(block)
    } catch (failure: Throwable) {
        if (failure is AgentNotFound) {
            binding.cancel(CancellationException("The Agent no longer exists.", failure))
        }
        throw failure
    }

    /** Only local cache operations are serialized, never the RPC or backend storage. */
    private fun readableEpoch(): Any? {
        binding.ensureActive()
        return readEpoch?.let { it() ?: throw CacheNonceMismatch() }
    }

    private suspend fun <R> cached(
        expectedNonce: Long? = null, expectedEpoch: Any? = null, action: (Long) -> R,
    ): R =
        mutex.withLock {
            ensureActive()
            if (expectedEpoch != null && expectedEpoch !== readEpoch?.invoke()) throw CacheNonceMismatch()
            val nonce = cacheNonce.value
            if (valuesNonce != nonce) {
                clearValues()
                valuesNonce = nonce
            }
            if (expectedNonce != null && expectedNonce != nonce) throw CacheNonceMismatch()
            val result = action(nonce)
            // Also cover cancellation/metadata publication racing with the synchronous cache call.
            ensureActive()
            if (cacheNonce.value != nonce || (expectedEpoch != null && expectedEpoch !== readEpoch?.invoke())) {
                clearValues()
                throw CacheNonceMismatch()
            }
            result
        }

    private suspend fun ensureActive() {
        if (!binding.isActive) clearValues()
        binding.ensureActive()
        currentCoroutineContext().ensureActive()
    }
}
