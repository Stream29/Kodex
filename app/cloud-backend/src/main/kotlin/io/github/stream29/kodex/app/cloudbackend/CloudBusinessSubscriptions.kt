package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.app.backend.persistence.AdmissionPresealController
import io.github.stream29.kodex.app.backend.persistence.PresealInFlightKind
import io.github.stream29.kodex.app.backend.persistence.RedisStreamingStore
import io.github.stream29.kodex.auth.AuthRevocationScope
import io.github.stream29.kodex.auth.BusinessCredential
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.BusinessSseInFlightBytes
import io.github.stream29.kodex.backend.http.BusinessSseLimitReason
import io.github.stream29.kodex.backend.http.BusinessSseWriteTimeout
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal enum class BusinessSubscriptionEnd(val code: BusinessErrorCode) {
    Revoked(BusinessErrorCode.UNAUTHENTICATED),
    Expired(BusinessErrorCode.UNAUTHENTICATED),
    UpgradeRequired(BusinessErrorCode.UPGRADE_REQUIRED),
    RecheckUnavailable(BusinessErrorCode.UNAVAILABLE),
    RecheckTimeout(BusinessErrorCode.UNAVAILABLE),
    Stopping(BusinessErrorCode.UNAVAILABLE),
}


/** Current usage and lifetime high-water marks. Pending includes admission through the first write. */
internal data class BusinessSseCapacity(
    val pending: Int,
    val open: Int,
    val inFlightBytes: Int,
    val peakPending: Int,
    val peakOpen: Int,
    val peakTotal: Int,
    val peakInFlightBytes: Int,
)

/**
 * A registry of response readers, not a publisher. Local revocation signals exact readers; missed
 * signals are repaired by an authoritative check per active credential. No I/O runs under
 * either accounting lock; frame reservations do not contend with lease revocation.
 */
internal class CloudBusinessSubscriptions(
    private val owner: CoroutineScope,
    config: CloudBackendServerConfig,
    private val clock: Clock = Clock.System,
    private val frameBudget: Int = BusinessSseInFlightBytes,
    private val preseal: AdmissionPresealController? = null,
) {
    private val perCredential = config.sseMaxPerCredential
    private val perInstance = config.sseMaxPerInstance
    private val lock = Any()
    private val frameLock = Any()
    // A role change can leave an old reader draining while a new one authenticates with the same key.
    private data class ReaderKey(val user: UserContext, val credential: BusinessCredentialKey)
    private val groups = mutableMapOf<ReaderKey, Group>()
    private var inFlightBytes = 0
    private var pending = 0
    private var open = 0
    private var peakPending = 0
    private var peakOpen = 0
    private var peakTotal = 0
    private var peakInFlightBytes = 0
    private var presealed = false
    private var draining = false
    private var stopping = false
    private val drainStarted = CompletableDeferred<Unit>()
    private val activeWriteWaits = mutableSetOf<CompletableDeferred<Unit>>()

    fun snapshot(): BusinessSseCapacity = synchronized(lock) {
        synchronized(frameLock) {
            BusinessSseCapacity(pending, open, inFlightBytes, peakPending, peakOpen, peakTotal, peakInFlightBytes)
        }
    }

    private class Group(val credential: BusinessCredential) {
        val leases = mutableSetOf<Lease>()
        var registeredThrough = 0L // guarded by the registry lock
        val check = Mutex()
        var verifiedThrough = 0L // guarded by check
        var expiry: Job? = null
    }

    private fun <T> withPresealGate(block: (externalSealed: Boolean) -> T): T {
        val controller = preseal
        return if (controller != null) {
            controller.withAdmissionGate { externalSealed -> synchronized(lock) { block(externalSealed) } }
        } else {
            synchronized(lock) { block(false) }
        }
    }

    internal inner class Lease(
        private val credential: BusinessCredential,
        val isWriteWait: Boolean = false,
    ) {
        val ended = CompletableDeferred<BusinessSubscriptionStopped>()
        val draining: Deferred<Unit> get() = drainStarted
        val isDraining: Boolean get() = drainStarted.isCompleted
        val presealWaitCancel = CompletableDeferred<Unit>()
        internal var writeWaitPhase: WriteWaitPhase = WriteWaitPhase.Pending
        private var opened = false

        /**
         * Gates command-nonce admission BEFORE HTTP 200 keepalive (`Pending -> NonceAdmitted`).
         * Does NOT promote to [WriteWaitPhase.Executing]; if pre-seal fires before the cold-flow
         * reader actually enters business execution, [tryBeginWriteWaitExecution] still rejects it.
         */
        fun tryBeginWriteWaitNonceAdmission(): WriteWaitAdmission = withPresealGate { externalSealed ->
            when {
                ended.isCompleted -> WriteWaitAdmission.Stopped
                stopping || isDraining -> WriteWaitAdmission.Draining
                presealed || externalSealed -> WriteWaitAdmission.Presealed
                writeWaitPhase != WriteWaitPhase.Pending -> WriteWaitAdmission.Stopped
                else -> {
                    writeWaitPhase = WriteWaitPhase.NonceAdmitted
                    WriteWaitAdmission.Admitted
                }
            }
        }

        /**
         * Atomic first-execution linearization point called inside the cold-flow reader immediately
         * before invoking `execute()` (`NonceAdmitted -> Executing`, `P1-6`).
         * Holds [AdmissionPresealController.withAdmissionGate] and the subscription lock together so
         * first dispatch and pre-seal are strictly mutually exclusive.
         */
        fun tryBeginWriteWaitExecution(): WriteWaitAdmission = withPresealGate { externalSealed ->
            when {
                ended.isCompleted -> WriteWaitAdmission.Stopped
                stopping || isDraining -> WriteWaitAdmission.Draining
                presealed || externalSealed -> WriteWaitAdmission.Presealed
                writeWaitPhase != WriteWaitPhase.NonceAdmitted -> WriteWaitAdmission.Stopped
                else -> {
                    writeWaitPhase = WriteWaitPhase.Executing
                    WriteWaitAdmission.Admitted
                }
            }
        }

        fun markWriteWaitTerminalReady() {
            synchronized(lock) {
                if (writeWaitPhase == WriteWaitPhase.Executing) {
                    writeWaitPhase = WriteWaitPhase.TerminalReady
                }
            }
        }

        fun firstFrameWritten() = synchronized(lock) {
            check(!opened)
            opened = true
            pending--
            open++
            peakOpen = maxOf(peakOpen, open)
        }

        // Called exactly once, while removing this lease under the registry lock.
        fun releaseCapacity() {
            if (opened) open-- else pending--
        }

        suspend fun ensureActive() {
            // A delayed timer or an in-flight database check must not extend the known expiry.
            if (credential.expiresAt?.let { clock.now() >= it } == true) {
                ended.complete(BusinessSubscriptionStopped(BusinessSubscriptionEnd.Expired))
            }
            if (ended.isCompleted) throw ended.await()
        }

        suspend fun <T> whileValid(block: suspend () -> T): T = supervisorScope {
            ensureActive()
            val work = async(start = CoroutineStart.LAZY) {
                ensureActive()
                block()
            }
            try {
                select {
                    ended.onAwait { throw it }
                    work.onAwait { it }
                }
            } finally {
                work.cancel()
            }
        }
    }

    suspend fun <T> registered(
        user: UserContext,
        credential: BusinessCredential,
        wait: Duration,
        writeWait: Boolean = false,
        use: suspend (Lease) -> T,
    ): T {
        val key = ReaderKey(user, credential.key)
        val lease = Lease(credential, isWriteWait = writeWait)
        val presealEffect = if (writeWait) BusinessEffect.NotApplied else null
        val presealLease = preseal?.let { controller ->
            controller.tryEnter(PresealInFlightKind.HttpSseStream)
                ?: throw BusinessRejected(BusinessErrorCode.UPGRADE_REQUIRED, presealEffect)
        }
        val writeWaitDone = if (writeWait) CompletableDeferred<Unit>() else null
        val registration: Long
        val group = try {
            synchronized(lock) {
                if (presealed) throw BusinessRejected(BusinessErrorCode.UPGRADE_REQUIRED, presealEffect)
                if (stopping || draining) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                // Role changes split verification groups, not the credential's capacity allowance.
                val limit = when {
                    pending + open >= perInstance -> BusinessSseLimitReason.InstanceFull
                    pending + open >= perCredential && groups.values.sumOf {
                        if (it.credential.key == credential.key) it.leases.size else 0
                    } >= perCredential -> BusinessSseLimitReason.CredentialFull
                    else -> null
                }
                if (limit != null) throw BusinessRejected(BusinessErrorCode.BUSY, BusinessEffect.NotApplied, limit)
                val existing = groups[key]
                val group = existing ?: Group(credential).also { groups[key] = it }
                group.leases.add(lease)
                if (writeWaitDone != null) activeWriteWaits.add(writeWaitDone)
                registration = ++group.registeredThrough
                pending++
                peakPending = maxOf(peakPending, pending)
                peakTotal = maxOf(peakTotal, pending + open)
                if (existing == null) {
                    credential.expiresAt?.let { expiry ->
                        group.expiry = owner.launch {
                            while (clock.now() < expiry) delay(expiry - clock.now())
                            endGroup(group, BusinessSubscriptionEnd.Expired)
                        }
                    }
                }
                group
            }
        } catch (failure: Throwable) {
            presealLease?.close()
            throw failure
        }
        try {
            // Crucially, the revocation target exists *before* this authoritative read. Even a
            // successful read racing with an explicit revocation cannot clear an ended lease.
            if (withTimeoutOrNull(wait) { lease.whileValid { reverify(group, registration) } } == null) {
                throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
            }
            lease.ensureActive()
            return use(lease)
        } finally {
            synchronized(lock) {
                if (writeWaitDone != null) activeWriteWaits.remove(writeWaitDone)
                if (group.leases.remove(lease)) lease.releaseCapacity()
                if (group.leases.isEmpty()) {
                    groups.remove(key, group)
                    group.expiry?.cancel()
                }
            }
            writeWaitDone?.complete(Unit)
            presealLease?.close()
        }
    }

    fun revokeBrowser(sessionId: String) {
        val key = BusinessCredentialKey.Browser(sha256Hex(sessionId))
        endMatching { it.key == key }
    }

    fun revokeDevice(tokenId: String) = endMatching { it.parentDeviceId == tokenId }

    fun revokeAgentCli(ids: Set<String>) = endMatching { (it.key as? BusinessCredentialKey.AgentCli)?.credentialId in ids }

    private fun endMatching(predicate: (BusinessCredential) -> Boolean) {
        synchronized(lock) {
            groups.values.filter { predicate(it.credential) }.forEach {
                endGroup(it, BusinessSubscriptionEnd.Revoked)
            }
        }
    }

    private fun endGroup(group: Group, reason: BusinessSubscriptionEnd, cause: Throwable? = null) {
        synchronized(lock) { group.leases.forEach { it.ended.complete(BusinessSubscriptionStopped(reason, cause)) } }
    }

    /**
     * Pre-seal subscriptions (`P1-6`):
     * - Rejects all new SSE admissions immediately.
     * - Ends all read-only SSE streams with non-retryable [BusinessSubscriptionEnd.UpgradeRequired].
     * - For write-waits (`isWriteWait == true`):
     *   - [WriteWaitPhase.Pending] (not yet admitted/executed): stops immediately with
     *     `operationNotStarted = true` so post-seal first dispatch cannot occur.
     *   - [WriteWaitPhase.Executing]: signals [Lease.presealWaitCancel] independently of normal drain
     *     so active waits (such as A79 synchronous Ask) cancel, complete withdrawal cleanup, and emit
     *     their true terminal outcome before releasing the pre-seal lease.
     *   - [WriteWaitPhase.TerminalReady]: lets the already-ready terminal frame finish writing.
     */
    fun preseal() {
        synchronized(lock) {
            presealed = true
            groups.values.forEach { group ->
                group.leases.forEach { lease ->
                    if (!lease.isWriteWait) {
                        lease.ended.complete(BusinessSubscriptionStopped(BusinessSubscriptionEnd.UpgradeRequired))
                    } else {
                        when (lease.writeWaitPhase) {
                            WriteWaitPhase.Pending,
                            WriteWaitPhase.NonceAdmitted,
                            -> lease.ended.complete(
                                BusinessSubscriptionStopped(
                                    BusinessSubscriptionEnd.UpgradeRequired,
                                    operationNotStarted = true,
                                ),
                            )
                            WriteWaitPhase.Executing -> lease.presealWaitCancel.complete(Unit)
                            WriteWaitPhase.TerminalReady -> Unit
                        }
                    }
                }
            }
        }
    }

    /** Re-opens SSE subscription admission after an authorized reversible pre-seal revoke. */
    fun reopenPreseal() {
        synchronized(lock) {
            if (!draining && !stopping) {
                presealed = false
            }
        }
    }

    /**
     * Drain in-flight write-waits before stopping all subscriptions: reject new admissions first,
     * let already-ready or in-flight terminal frames finish within [writeTimeout] while their lease
     * remains valid, let unready waits cancel and complete cleanup, then stop remaining leases.
     */
    suspend fun drain(writeTimeout: Duration = BusinessSseWriteTimeout) {
        val pending = synchronized(lock) {
            draining = true
            drainStarted.complete(Unit)
            activeWriteWaits.toList()
        }
        try {
            if (pending.isNotEmpty()) {
                withTimeoutOrNull(writeTimeout) {
                    pending.forEach { it.await() }
                }
            }
        } finally {
            stop()
        }
    }

    fun stop() {
        synchronized(lock) {
            draining = true
            stopping = true
            drainStarted.complete(Unit)
            groups.values.forEach { endGroup(it, BusinessSubscriptionEnd.Stopping) }
        }
    }

    suspend fun reverifyUser(userId: UserId) = reverifyMatching { it.user.userId == userId }

    suspend fun reverifyActive(scope: AuthRevocationScope = AuthRevocationScope.All) = reverifyMatching { key ->
        when (scope) {
            AuthRevocationScope.All -> true
            AuthRevocationScope.AgentCli -> key.credential is BusinessCredentialKey.AgentCli
        }
    }

    private suspend fun reverifyMatching(matches: (ReaderKey) -> Boolean) = coroutineScope {
        val snapshot = synchronized(lock) { groups.mapNotNull { (key, group) -> if (matches(key)) group else null } }
        // Bound simultaneous storage work; one lookup per group, not per reader.
        for (batch in snapshot.chunked(8)) {
            batch.map { async { reverify(it) } }.awaitAll()
        }
    }

    private suspend fun reverify(group: Group, registration: Long? = null) {
        group.check.withLock {
            // Periodic checks always read. A successful read only covers leases registered
            // before it began; arrivals during I/O share the next check instead.
            if (registration != null && registration <= group.verifiedThrough) return
            val through = synchronized(lock) {
                if (group.leases.none { !it.ended.isCompleted }) return
                group.registeredThrough
            }
            val expiry = group.credential.expiresAt
            if (expiry != null && clock.now() >= expiry) {
                endGroup(group, BusinessSubscriptionEnd.Expired)
                return
            }
            val active = try {
                withTimeoutOrNull(2.seconds) { group.credential.verify() }
            } catch (failure: CancellationException) {
                throw failure
            } catch (handoff: StorageHandoff) {
                endGroup(group, BusinessSubscriptionEnd.UpgradeRequired, handoff)
                return
            } catch (failure: Exception) {
                endGroup(group, BusinessSubscriptionEnd.RecheckUnavailable, failure)
                return
            }
            when (active) {
                false -> endGroup(group, BusinessSubscriptionEnd.Revoked)
                null -> endGroup(group, BusinessSubscriptionEnd.RecheckTimeout,
                    IllegalStateException("Subscription credential verification timed out after 2s."))
                true -> group.verifiedThrough = through
            }
        }
    }

    /** Non-suspending quota admission; no one waits on a different client's write. */
    fun reserveFrame(size: Int): AutoCloseable {
        synchronized(frameLock) {
            if (size > frameBudget - inFlightBytes) {
                throw BusinessRejected(BusinessErrorCode.BUSY, sseLimit = BusinessSseLimitReason.FrameBudget)
            }
            inFlightBytes += size
            peakInFlightBytes = maxOf(peakInFlightBytes, inFlightBytes)
        }
        val released = AtomicBoolean()
        return AutoCloseable {
            if (released.compareAndSet(false, true)) synchronized(frameLock) { inFlightBytes -= size }
        }
    }
}

internal enum class WriteWaitPhase {
    Pending,
    NonceAdmitted,
    Executing,
    TerminalReady,
}

internal enum class WriteWaitAdmission {
    Admitted,
    Presealed,
    Draining,
    Stopped,
}

internal class BusinessSubscriptionStopped(
    val reason: BusinessSubscriptionEnd,
    cause: Throwable? = null,
    val operationNotStarted: Boolean = false,
) : Exception(when (reason) {
    BusinessSubscriptionEnd.Revoked -> "Subscription credential was revoked."
    BusinessSubscriptionEnd.Expired -> "Subscription credential expired."
    BusinessSubscriptionEnd.UpgradeRequired -> "Upgrade required."
    BusinessSubscriptionEnd.RecheckUnavailable,
    BusinessSubscriptionEnd.RecheckTimeout -> "Subscription credential could not be reverified."
    BusinessSubscriptionEnd.Stopping -> "Backend is shutting down."
}, cause)

/**
 * Install the session-kernel streams through the same typed registry as the independent streams.
 * The stateless service owns the durable Head and TurnStore reads; its content source is
 * [RedisStreamingStore.follow]. T20 installs this adapter when it cuts over the route registry.
 */
internal fun CloudBusinessRoutes.registerStatelessAgentSubscriptions(business: AgentControlOperations) {
    agentStream(StatelessAgentRoutes.headChanges) { p, _ -> business.observeHead(p.agentId) }
    agentStream(StatelessAgentRoutes.turnState) { p, _ -> business.observeTurnState(p.agentId) }
    agentStream(StatelessAgentRoutes.controlsSnapshot) { p, _ -> business.observeControlsSnapshot(p.agentId) }
    agentStream(StatelessAgentRoutes.streamingContent) { p, cursor -> business.observeStreamingContent(p.agentId, cursor) }
}
