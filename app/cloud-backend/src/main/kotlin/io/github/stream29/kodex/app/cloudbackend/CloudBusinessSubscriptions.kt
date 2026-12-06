package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSseInFlightBytes
import io.github.stream29.kodex.backend.http.BusinessSseMaxPerCredential
import io.github.stream29.kodex.backend.http.BusinessSseMaxPerInstance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal enum class BusinessSubscriptionEnd(val code: BusinessErrorCode) {
    Revoked(BusinessErrorCode.UNAUTHENTICATED),
    Expired(BusinessErrorCode.UNAUTHENTICATED),
    RecheckUnavailable(BusinessErrorCode.UNAVAILABLE),
    Stopping(BusinessErrorCode.UNAVAILABLE),
}

/**
 * A registry of response readers, not a publisher. Local revocation signals exact readers; missed
 * signals are repaired by an authoritative check per active credential. No body/handler takes
 * this lock, and no I/O runs under it.
 */
internal class CloudBusinessSubscriptions(
    private val owner: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val perCredential: Int = BusinessSseMaxPerCredential,
    private val perInstance: Int = BusinessSseMaxPerInstance,
    private val frameBudget: Int = BusinessSseInFlightBytes,
) {
    private val lock = Any()
    private val groups = mutableMapOf<BusinessCredentialKey, Group>()
    private val inFlightBytes = AtomicInteger()
    private var count = 0
    private var stopping = false

    private class Group(val credential: BusinessCredential) {
        val leases = mutableSetOf<Lease>()
        val check = Mutex()
        var expiry: Job? = null
    }

    internal class Lease(private val credential: BusinessCredential, private val clock: Clock) {
        val ended = CompletableDeferred<BusinessSubscriptionEnd>()

        suspend fun ensureActive() {
            // A delayed timer or an in-flight database check must not extend the known expiry.
            if (credential.expiresAt?.let { clock.now() >= it } == true) ended.complete(BusinessSubscriptionEnd.Expired)
            if (ended.isCompleted) throw BusinessSubscriptionStopped(ended.await())
        }

        suspend fun <T> whileValid(block: suspend () -> T): T = supervisorScope {
            ensureActive()
            val work = async(start = CoroutineStart.LAZY) {
                ensureActive()
                block()
            }
            try {
                select {
                    ended.onAwait { throw BusinessSubscriptionStopped(it) }
                    work.onAwait { it }
                }
            } finally {
                work.cancel()
            }
        }
    }

    suspend fun <T> registered(credential: BusinessCredential, wait: Duration, use: suspend (Lease) -> T): T {
        val lease = Lease(credential, clock)
        val group = synchronized(lock) {
            if (stopping) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
            val existing = groups[credential.key]
            if (count >= perInstance || (existing?.leases?.size ?: 0) >= perCredential) {
                rejectBusiness(BusinessErrorCode.BUSY)
            }
            val group = existing ?: Group(credential).also { groups[credential.key] = it }
            group.leases.add(lease)
            count++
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
        try {
            // Crucially, the revocation target exists *before* this authoritative read. Even a
            // successful read racing with an explicit revocation cannot clear an ended lease.
            if (withTimeoutOrNull(wait) { lease.whileValid { reverify(group) }; true } != true) {
                throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
            }
            return use(lease)
        } finally {
            synchronized(lock) {
                if (group.leases.remove(lease)) count--
                if (group.leases.isEmpty()) {
                    groups.remove(credential.key, group)
                    group.expiry?.cancel()
                }
            }
        }
    }

    fun revokeBrowser(sessionId: String) {
        val key = BusinessCredentialKey.Browser(sha256Hex(sessionId))
        endMatching { it.key == key }
    }

    fun revokeDevice(tokenId: String) = endMatching { it.parentDeviceId == tokenId }

    fun revokeAgentCli(ids: Set<String>) = endMatching { (it.key as? BusinessCredentialKey.AgentCli)?.credentialId in ids }
    fun revokeAcpCli(id: String) = endMatching { it.key == BusinessCredentialKey.AcpCli(id) }

    private fun endMatching(predicate: (BusinessCredential) -> Boolean) {
        synchronized(lock) {
            groups.values.filter { predicate(it.credential) }.forEach {
                endGroup(it, BusinessSubscriptionEnd.Revoked)
            }
        }
    }

    private fun endGroup(group: Group, reason: BusinessSubscriptionEnd) {
        synchronized(lock) { group.leases.forEach { it.ended.complete(reason) } }
    }

    fun stop() {
        synchronized(lock) {
            stopping = true
            groups.values.forEach { endGroup(it, BusinessSubscriptionEnd.Stopping) }
        }
    }

    suspend fun reverifyActive(browserOnly: Boolean = false) = coroutineScope {
        val snapshot = synchronized(lock) {
            groups.values.filter { !browserOnly || it.credential.key is BusinessCredentialKey.Browser }
        }
        // Bound simultaneous storage work; one lookup per group, not per reader.
        for (batch in snapshot.chunked(8)) {
            batch.map { async { reverify(it) } }.awaitAll()
        }
    }

    private suspend fun reverify(group: Group) {
        group.check.withLock {
            if (synchronized(lock) { group.leases.none { !it.ended.isCompleted } }) return
            val expiry = group.credential.expiresAt
            if (expiry != null && clock.now() >= expiry) {
                endGroup(group, BusinessSubscriptionEnd.Expired)
                return
            }
            val active = try {
                withTimeoutOrNull(2.seconds) { group.credential.verify() }
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                null
            }
            when (active) {
                false -> endGroup(group, BusinessSubscriptionEnd.Revoked)
                null -> endGroup(group, BusinessSubscriptionEnd.RecheckUnavailable)
                true -> Unit
            }
        }
    }

    /** Non-suspending quota admission; no one waits on a different client's write. */
    fun reserveFrame(size: Int): AutoCloseable {
        while (true) {
            val used = inFlightBytes.get()
            if (size > frameBudget - used) throw BusinessRejected(BusinessErrorCode.BUSY)
            if (inFlightBytes.compareAndSet(used, used + size)) break
        }
        val released = AtomicBoolean()
        return AutoCloseable {
            if (released.compareAndSet(false, true)) inFlightBytes.addAndGet(-size)
        }
    }
}

internal class BusinessSubscriptionStopped(val reason: BusinessSubscriptionEnd) : Exception()
