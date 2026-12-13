package io.github.stream29.kodex.scheduler.inmemory

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.scheduler.contract.DeadLetterCursor
import io.github.stream29.kodex.scheduler.contract.DeadLetterRecord
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.FireId
import io.github.stream29.kodex.scheduler.contract.Firing
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobAdministration
import io.github.stream29.kodex.scheduler.contract.JobDeadLetters
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobKey
import io.github.stream29.kodex.scheduler.contract.JobKind
import io.github.stream29.kodex.scheduler.contract.JobRef
import io.github.stream29.kodex.scheduler.contract.JobScheduler
import io.github.stream29.kodex.scheduler.contract.JobSnapshot
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.PermanentJobFailure
import io.github.stream29.kodex.scheduler.contract.RetryPolicy
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import io.github.stream29.kodex.scheduler.contract.Version
import io.github.stream29.kodex.scheduler.contract.checkedAdd
import io.github.stream29.kodex.scheduler.contract.nextAfter
import io.github.stream29.kodex.scheduler.contract.normalizeJobInstant
import io.github.stream29.kodex.scheduler.contract.normalized
import io.github.stream29.kodex.scheduler.contract.retryAt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Instant

public actual fun inMemoryScheduler(initialTime: Instant): InMemoryScheduler = MemoryStore(initialTime)

private val log = KotlinLogging.logger {}
private const val ExpiredBatchSize = 64

private data class Address(val kind: JobKind, val key: JobKey) : Comparable<Address> {
    private val kindBytes = kind.value.encodeToByteArray()
    private val keyBytes = key.value.encodeToByteArray()

    override fun compareTo(other: Address): Int =
        Arrays.compareUnsigned(kindBytes, other.kindBytes).takeIf { it != 0 }
            ?: Arrays.compareUnsigned(keyBytes, other.keyBytes)
}

private fun ScheduleSpec.firstDue(): Instant = when (this) {
    is ScheduleSpec.OneShot -> at
    is ScheduleSpec.Cron -> first
    is ScheduleSpec.FixedDelay -> first
}

private data class Lease(val ticket: Long, val issuedAt: Instant, val until: Instant)

private data class Row(
    val address: Address,
    val version: Version,
    val spec: ScheduleSpec,
    val payload: String,
    val scheduledAt: Instant,
    val readyAt: Instant,
    val maxAttempts: Int,
    val attempt: Int = 0,
    val lastError: String? = null,
    val lease: Lease? = null,
    val dead: Boolean = false,
) {
    val id get() = FireId(address.kind, address.key, version)
    val status
        get() = when {
            dead -> JobStatus.DeadLetter
            lease != null -> JobStatus.Claimed
            else -> JobStatus.Scheduled
        }

    fun snapshot(): JobSnapshot {
        val currentSpec = when (spec) {
            is ScheduleSpec.OneShot -> spec
            is ScheduleSpec.Cron -> spec.copy(first = scheduledAt)
            is ScheduleSpec.FixedDelay -> spec.copy(first = scheduledAt)
        }
        return JobSnapshot(version, currentSpec, scheduledAt, status, attempt, lastError)
    }

    fun deadLetter() = DeadLetterRecord(id, scheduledAt, attempt, checkNotNull(lastError))

    fun failPermanently(code: String) = copy(lastError = code, lease = null, dead = true)
}

private class Handler(
    val retry: RetryPolicy,
    val prepare: suspend (Row) -> InMemoryEffect,
)

private class MemoryStore(initialTime: Instant) : InMemoryScheduler {
    private val lock = Any()
    private var time = normalizeJobInstant(initialTime)
    private var ticket = 0L
    private val rows = mutableMapOf<Address, Row>()

    // Identity rather than the clock value: undoing a clock change or finishing a worker still wakes the engine.
    private val changed = MutableStateFlow(Any())

    override fun setTime(now: Instant) {
        externallyLocked { time = normalizeJobInstant(now) }
        wake()
    }

    override fun advanceBy(duration: Duration): Instant =
        externallyLocked { checkedAdd(time, duration).also { time = it } }.also { wake() }

    override fun <R> withJobs(block: JobScheduler.() -> R): R = transact { jobs.block() }

    override fun <R> withJobAdministration(block: JobAdministration.() -> R): R = transact { administration.block() }

    override fun <R> withDeadLetters(block: JobDeadLetters.() -> R): R = transact { deadLetters.block() }

    private fun <R> transact(block: Transaction.() -> R): R {
        val (result, published) = externallyLocked {
            Transaction().use { txn -> txn.block() to txn.publish() }
        }
        if (published) wake()
        return result
    }

    private fun <R> externallyLocked(block: () -> R): R {
        check(!Thread.holdsLock(lock)) { "Use the job capabilities bound to the current transaction" }
        return synchronized(lock, block)
    }

    private fun wake() {
        changed.value = Any()
    }

    private fun nextTicket(): Long {
        ticket = Math.incrementExact(ticket)
        return ticket
    }

    private inner class Transaction : AutoCloseable {
        private val owner = Thread.currentThread()
        private var open = true
        private val pending = mutableMapOf<Address, Row?>()

        private fun checkScope() {
            check(Thread.currentThread() === owner && open) { "Job capabilities used outside their transaction" }
        }

        fun get(address: Address): Row? =
            if (address in pending) pending[address] else rows[address]

        fun put(address: Address, row: Row?) {
            pending[address] = row
        }

        fun publish(): Boolean {
            for ((key, row) in pending) {
                if (row == null) rows.remove(key) else rows[key] = row
            }
            return pending.isNotEmpty()
        }

        override fun close() {
            open = false
        }

        val jobs: JobScheduler = object : JobScheduler {
            override val now: Instant
                get() {
                    checkScope()
                    return time
                }

            override fun <P : Any> inspect(ref: JobRef<P>): JobSnapshot? {
                checkScope()
                return get(Address(ref.definition.kind, ref.key))?.snapshot()
            }

            override fun <P : Any> inspectAll(def: JobDefinition<P>, keys: Set<JobKey>): Map<JobKey, JobSnapshot> {
                checkScope()
                return buildMap {
                    for (key in keys) this@Transaction.get(Address(def.kind, key))?.let { put(key, it.snapshot()) }
                }
            }

            override fun <P : Any> upsert(def: JobDefinition<P>, payload: P, spec: ScheduleSpec, guard: Guard): Mutation {
                checkScope()
                val address = Address(def.kind, def.key(payload))
                val old = get(address)
                val matches = when (guard) {
                    Guard.Missing -> old == null
                    is Guard.At -> old?.version == guard.version
                }
                if (!matches || old?.dead == true) return Mutation.Conflict
                return writeRevision(address, old, def, payload, spec)
            }

            override fun <P : Any> cancel(ref: JobRef<P>, expected: Version): Mutation =
                this@Transaction.cancel(Address(ref.definition.kind, ref.key), expected)

            override fun <P : Any> cancelIfPresent(ref: JobRef<P>): Mutation =
                this@Transaction.cancel(Address(ref.definition.kind, ref.key), expected = null)
        }

        private fun cancel(address: Address, expected: Version?): Mutation {
            checkScope()
            val row = get(address) ?: return Mutation.Absent
            if (expected != null && row.version != expected) return Mutation.Conflict
            put(address, null)
            return Mutation.Written(row.version)
        }

        val administration: JobAdministration = object : JobAdministration {
            override fun <P : Any> redrive(ref: JobRef<P>, expected: Version): Mutation {
                checkScope()
                val address = Address(ref.definition.kind, ref.key)
                val old = get(address) ?: return Mutation.Absent
                if (!old.dead || old.version != expected) return Mutation.Conflict
                put(address, old.copy(readyAt = maxOf(old.scheduledAt, time), attempt = 0, dead = false))
                return Mutation.Written(old.version)
            }

            override fun <P : Any> replaceDeadLetter(
                ref: JobRef<P>,
                expected: Version,
                payload: P,
                spec: ScheduleSpec,
            ): Mutation {
                checkScope()
                val address = Address(ref.definition.kind, ref.key)
                val old = get(address) ?: return Mutation.Absent
                if (!old.dead || old.version != expected) return Mutation.Conflict
                require(ref.definition.key(payload) == ref.key) { "Replacement payload must have the dead-letter key" }
                return writeRevision(address, old, ref.definition, payload, spec)
            }
        }

        private fun <P : Any> writeRevision(
            address: Address,
            old: Row?,
            def: JobDefinition<P>,
            payload: P,
            spec: ScheduleSpec,
        ): Mutation {
            val normalized = spec.normalized()
            val encoded = def.codec.encode(payload)
            val due = normalized.firstDue()
            val version = Version(nextTicket(), old?.version?.fireSeq ?: 1)
            put(address, Row(address, version, normalized, encoded, due, due, def.retry.attempts))
            return Mutation.Written(version)
        }

        val deadLetters: JobDeadLetters = object : JobDeadLetters {
            override fun scan(kind: JobKind?, after: DeadLetterCursor?, limit: Int): List<DeadLetterRecord> {
                checkScope()
                require(limit > 0) { "Dead-letter scan limit must be positive" }
                val cursor = after?.let { Address(it.kind, it.key) }
                return rows.values.asSequence().filter { it.address !in pending }
                    .plus(pending.values.asSequence().filterNotNull())
                    .filter { it.dead && (kind == null || it.address.kind == kind) && (cursor == null || it.address > cursor) }
                    .sortedBy(Row::address)
                    .take(limit)
                    .map(Row::deadLetter)
                    .toList()
            }
        }
    }

    override fun engine(options: EngineOptions, configure: InMemoryHandlers.() -> Unit): SchedulerEngine {
        val bindings = mutableMapOf<JobKind, Handler>()
        object : InMemoryHandlers {
            override fun <P : Any> bind(def: JobDefinition<P>, prepare: suspend (Firing<P>) -> InMemoryEffect) {
                check(def.kind !in bindings) { "Duplicate scheduler binding for ${def.kind.value}" }
                bindings[def.kind] = Handler(def.retry) { row ->
                    val payload = try {
                        def.codec.decode(row.payload)
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        throw PermanentJobFailure("INVALID_PAYLOAD")
                    } catch (_: Exception) {
                        throw PermanentJobFailure("INVALID_PAYLOAD")
                    }
                    prepare(Firing(row.id, row.scheduledAt, payload))
                }
            }
        }.configure()
        return MemoryEngine(options.capacity, options.lease, options.heartbeat, bindings.toMap())
    }

    private class LostLease : RuntimeException()
    private class LostPreparationLease : CancellationException("In-memory scheduler lease lost")
    private class HandlerCancellation(cause: CancellationException) : RuntimeException(cause)

    private fun Row?.owns(claim: Row): Boolean {
        val row = this ?: return false
        val lease = row.lease ?: return false
        return row.version == claim.version && lease.ticket == claim.lease?.ticket && lease.until > time
    }

    private data class Poll(val claims: List<Row>, val exhausted: List<Row>)

    private fun poll(slots: Int, expiredFirst: Boolean, lease: Duration): Poll =
        synchronized(lock) {
            val expired = rows.values.filter { it.lease != null && it.lease.until <= time }
                .sortedWith(compareBy({ it.lease?.until }, Row::address))
            val exhausted = expired.asSequence().filter { it.attempt >= it.maxAttempts }
                .take(ExpiredBatchSize).map { it.failPermanently("LEASE_EXPIRED_UNKNOWN") }.toList()
            val until = if (slots > 0) checkedTimeOrNull(time, lease) else null
            val candidates = if (until == null) emptyList() else {
                val reclaim = expired.asSequence().filter { it.attempt < it.maxAttempts }
                val scheduled = rows.values.asSequence()
                    .filter { it.status == JobStatus.Scheduled && it.readyAt <= time && it.attempt < it.maxAttempts }
                    .sortedWith(compareBy(Row::readyAt, Row::address))
                if (expiredFirst) (reclaim + scheduled).take(slots).toList()
                else (scheduled + reclaim).take(slots).toList()
            }
            val claims = candidates.map { row ->
                row.copy(lease = Lease(nextTicket(), time, checkNotNull(until)), attempt = row.attempt + 1)
            }
            for (row in exhausted + claims) rows[row.address] = row
            Poll(claims, exhausted)
        }.also { if (it.exhausted.isNotEmpty() || it.claims.isNotEmpty()) wake() }

    private fun renew(claim: Row, lease: Duration): Boolean {
        var extended = false
        val owned = synchronized(lock) {
            val row = rows[claim.address] ?: return@synchronized false
            if (!row.owns(claim)) return@synchronized false
            val current = checkNotNull(row.lease)
            val next = maxOf(current.until, checkedTimeOrNull(time, lease) ?: return@synchronized false)
            if (next > current.until) {
                rows[row.address] = row.copy(lease = current.copy(until = next))
                extended = true
            }
            true
        }
        if (extended) wake()
        return owned
    }

    private fun complete(claim: Row, effect: InMemoryEffect, checkActive: () -> Unit) {
        try {
            transact {
                checkActive()
                // Unlike the SQL engine, the in-memory transaction already holds the job lock;
                // we can skip effects for obsolete claims and still check staged writes afterward.
                if (!get(claim.address).owns(claim)) throw LostLease()
                try {
                    with(effect) { jobs.commit(time) }
                } catch (cancelled: CancellationException) {
                    checkActive()
                    throw HandlerCancellation(cancelled)
                }
                checkActive()
                if (!get(claim.address).owns(claim)) throw LostLease()
                val next = try {
                    claim.spec.nextAfter(claim.scheduledAt, time)
                } catch (_: IllegalArgumentException) {
                    throw PermanentJobFailure("INVALID_NEXT_TRIGGER")
                }
                val nextRow = next?.let {
                    val seq = try {
                        Math.incrementExact(claim.version.fireSeq)
                    } catch (_: ArithmeticException) {
                        throw PermanentJobFailure("GENERATION_EXHAUSTED")
                    }
                    claim.copy(
                        version = claim.version.copy(fireSeq = seq),
                        scheduledAt = it,
                        readyAt = it,
                        attempt = 0,
                        lastError = null,
                        lease = null,
                    )
                }
                put(claim.address, nextRow)
                checkActive()
            }
        } catch (_: LostLease) {
            // A replaced or expired claim has no authority to commit its staged writes.
        }
    }

    private fun fail(claim: Row, retry: RetryPolicy?, failure: Exception, fallback: String) {
        val failed = synchronized(lock) {
            val row = rows[claim.address] ?: return
            if (!row.owns(claim)) return
            var code = when (failure) {
                is PermanentJobFailure -> failure.code.takeIf {
                    it.length in 1..64 && it[0] in 'A'..'Z' && it.all { c -> c in 'A'..'Z' || c in '0'..'9' || c == '_' }
                } ?: "PERMANENT_JOB_FAILURE"
                else -> fallback
            }
            val retryAt = if (failure is PermanentJobFailure || row.attempt >= row.maxAttempts || retry == null) null
            else validTimeOrNull { retry.retryAt(row.scheduledAt, time, row.attempt) }
                .also { if (it == null) code = "INVALID_RETRY_TIME" }
            val next = if (retryAt == null) row.failPermanently(code)
            else row.copy(readyAt = retryAt, lastError = code, lease = null)
            rows[row.address] = next
            next
        }
        wake()
        if (failed.dead) failed.reportDeadLetter()
    }

    private fun checkedTimeOrNull(at: Instant, delay: Duration): Instant? = validTimeOrNull { checkedAdd(at, delay) }

    private inline fun validTimeOrNull(block: () -> Instant): Instant? = try {
        block()
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: ArithmeticException) {
        null
    }

    private fun Row.reportDeadLetter() {
        log.warn { "Scheduler dead letter kind=${address.kind.value} revision=${version.revision} fireSeq=${version.fireSeq} code=$lastError" }
    }

    private inner class MemoryEngine(
        private val capacity: Int,
        private val lease: Duration,
        private val heartbeat: Duration,
        private val handlers: Map<JobKind, Handler>,
    ) : SchedulerEngine {
        private val running = AtomicBoolean()

        override suspend fun run() {
            check(running.compareAndSet(false, true)) { "This scheduler is already running" }
            try {
                coroutineScope {
                    // Only this coroutine changes the active-worker set.
                    val workers = mutableListOf<Job>()
                    var expiredFirst = true
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val stamp = changed.value
                        workers.removeAll { it.isCompleted }
                        val poll = poll(capacity - workers.size, expiredFirst, lease)
                        if (poll.claims.isNotEmpty()) expiredFirst = !expiredFirst
                        poll.exhausted.forEach { it.reportDeadLetter() }
                        for (claim in poll.claims) {
                            val worker = launch {
                                val binding = handlers[claim.address.kind]
                                if (binding == null) {
                                    fail(claim, null, PermanentJobFailure("UNBOUND_JOB_KIND"), "UNBOUND_JOB_KIND")
                                } else work(claim, binding)
                            }
                            worker.invokeOnCompletion { wake() }
                            workers += worker
                        }
                        changed.first { it !== stamp }
                    }
                }
            } finally {
                running.set(false)
            }
        }

        private suspend fun prepareWithHeartbeat(claim: Row, handler: Handler): InMemoryEffect = coroutineScope {
            val working = this
            val pulse = launch {
                var next = checkedTimeOrNull(checkNotNull(claim.lease).issuedAt, heartbeat)
                while (true) {
                    val stamp = changed.value
                    val current = synchronized(lock) { time to rows[claim.address].owns(claim) }
                    if (!current.second) {
                        working.cancel(LostPreparationLease())
                        return@launch
                    }
                    if (next != null && current.first >= next) {
                        if (!renew(claim, lease)) {
                            working.cancel(LostPreparationLease())
                            return@launch
                        }
                        next = checkedTimeOrNull(current.first, heartbeat)
                    }
                    changed.first { it !== stamp }
                }
            }
            try {
                handler.prepare(claim)
            } catch (cancelled: CancellationException) {
                // A handler timeout need not cancel the worker or invalidate its lease.
                currentCoroutineContext().ensureActive()
                throw HandlerCancellation(cancelled)
            } finally {
                pulse.cancelAndJoin()
            }
        }

        private suspend fun work(claim: Row, handler: Handler) {
            var fallback = "PREPARE_FAILED"
            try {
                val effect = prepareWithHeartbeat(claim, handler)
                fallback = "EFFECT_FAILED"
                val context = currentCoroutineContext()
                complete(claim, effect, context::ensureActive)
            } catch (_: LostPreparationLease) {
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                fail(claim, handler.retry, failure, fallback)
            }
        }
    }
}
