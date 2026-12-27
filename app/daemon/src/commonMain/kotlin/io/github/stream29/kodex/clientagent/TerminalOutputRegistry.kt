package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.shellclient.InteractiveStdout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val OutputRetention = 120.seconds
private const val MaxSealedOutputs = 1024
private const val MaxSealedBytes = 64 * 1024 * 1024
private const val MaxSnapshotBytes = 262_144u
private const val FollowBytes = 16_384u

/** One per executor. Neither the process table nor the HTTP exit receipt owns these bytes. */
@OptIn(ExperimentalAtomicApi::class)
internal class TerminalOutputRegistry(ownerScope: CoroutineScope) : AutoCloseable {
    private data class Slot(val environmentId: EnvironmentId, val ref: EnvironmentTerminalRef)
    private inner class Registration(
        val slot: Slot, val ticket: String, val output: InteractiveStdout,
    ) : (InteractiveStdout.Seal) -> Unit {
        val observed = AtomicReference<InteractiveStdout.Seal?>(null)
        private val detached = MutableStateFlow(false)

        override fun invoke(seal: InteractiveStdout.Seal) {
            observed.store(seal)
            account(this, seal)
        }

        fun detach() {
            output.removeSealHandler(this)
            detached.value = true
        }

        suspend fun awaitChange(total: ULong) {
            withTimeoutOrNull(2.seconds) {
                // The byte lock can expose a newer total than the notification flow. Ignore older signals.
                combine(output.totalByteCount, output.seal, detached) { count, seal, removed ->
                    count > total || seal != null || removed
                }.first { it }
            }
        }
    }

    private class Entry(val registration: Registration, val charge: Charge?)
    private class Charge(val slot: Slot, val seal: InteractiveStdout.Seal) {
        fun remaining(): Duration = OutputRetention - seal.sealedAt.elapsedNow()
    }

    // Publish the index and all evictions together. No lock spans the shell callback or a read.
    private class Index(
        val entries: Map<Slot, Entry> = emptyMap(),
        val oldestFirst: List<Charge> = emptyList(),
    ) {
        fun replace(slot: Slot, registration: Registration, seal: InteractiveStdout.Seal?): Index {
            val next = entries.toMutableMap()
            val charge = seal?.let { Charge(slot, it) }
            next[slot] = Entry(registration, charge)
            if (charge == null && entries[slot]?.charge == null) return Index(next, oldestFirst)
            val charges = oldestFirst.filterNotTo(mutableListOf()) { it.slot == slot }
            if (charge != null) {
                // A short process can seal before handoff; concurrent callbacks can arrive out of order.
                val position = charges.indexOfLast { it.seal.sealedAt <= charge.seal.sealedAt } + 1
                charges.add(position, charge)
            }
            return Index(next, charges).trim()
        }

        fun trim(): Index {
            var bytes = oldestFirst.sumOf { it.seal.retainedByteCount }
            var start = 0
            while (start < oldestFirst.size) {
                val oldest = oldestFirst[start]
                if (oldestFirst.size - start <= MaxSealedOutputs && bytes <= MaxSealedBytes &&
                    oldest.remaining().isPositive()
                ) break
                bytes -= oldest.seal.retainedByteCount
                start++
            }
            if (start == 0) return this
            val next = entries.toMutableMap()
            for (i in 0 until start) next.remove(oldestFirst[i].slot)
            return Index(next, oldestFirst.drop(start))
        }
    }

    private val index = AtomicReference<Index?>(Index())
    private val wake = Channel<Unit>(Channel.CONFLATED)

    init {
        ownerScope.launch {
            while (true) {
                val wait = reap() ?: break
                if (withTimeoutOrNull(wait) { wake.receiveCatching().isClosed } == true) break
            }
        }.invokeOnCompletion { close() }
    }

    /** Called only for a successful spawn handoff, with its original dispatch ticket. */
    fun register(
        environmentId: EnvironmentId, ref: EnvironmentTerminalRef, dispatchTicket: String, output: InteractiveStdout,
    ) {
        require(dispatchTicket.isNotBlank())
        val slot = Slot(environmentId, ref)
        val registration = Registration(slot, dispatchTicket, output)
        // Arm before publication. Either the callback sees the registration or the registering
        // thread sees this seal after its CAS. Both can help without charging twice.
        output.onSeal(registration)
        var installed = false
        try {
            while (true) {
                val before = checkNotNull(index.load()) { "Terminal output registry is closed" }
                val previous = before.entries[slot]?.registration
                check(previous?.ticket != dispatchTicket) { "Duplicate terminal output registration" }
                val seal = registration.observed.load()
                if (!index.compareAndSet(before, before.replace(slot, registration, seal))) continue
                installed = true
                previous?.detach()
                if (seal == null) registration.observed.load()?.let { account(registration, it) }
                wake.trySend(Unit)
                return
            }
        } finally {
            // Until the CAS succeeds, close() cannot see this attachment in the index.
            if (!installed) registration.detach()
        }
    }

    private fun account(registration: Registration, seal: InteractiveStdout.Seal) {
        val slot = registration.slot
        while (true) {
            val before = index.load() ?: return
            val entry = before.entries[slot] ?: return
            if (entry.registration !== registration || entry.charge != null) return
            if (index.compareAndSet(before, before.replace(slot, registration, seal))) {
                wake.trySend(Unit)
                return
            }
        }
    }

    /** @return Null for missing local output. A present snapshot with a null slice is out of range. */
    suspend fun snapshot(
        environmentId: EnvironmentId, ref: EnvironmentTerminalRef, dispatchTicket: String, offset: ULong, limit: UInt,
    ): InteractiveStdout.Snapshot? = read(
        Slot(environmentId, ref), dispatchTicket, offset, minOf(limit, MaxSnapshotBytes), null,
    )

    /**
     * One non-consuming follow frame. Resume with this reader's nextOffset and totalByteCount.
     * @param observedTotal Null on the first pull, which never waits.
     * @return Null for missing local output; a null slice means the offset is out of range.
     * @throws IllegalArgumentException If the previous total is inconsistent with a valid cursor.
     */
    suspend fun follow(
        environmentId: EnvironmentId, ref: EnvironmentTerminalRef, dispatchTicket: String, offset: ULong,
        observedTotal: ULong? = null,
    ): InteractiveStdout.Snapshot? = read(Slot(environmentId, ref), dispatchTicket, offset, FollowBytes, observedTotal)

    /**
     * @param observedTotal Null for an immediate read.
     * @return Null if this exact registration is absent, replaced or no longer retained.
     */
    private suspend fun read(
        slot: Slot, dispatchTicket: String, offset: ULong, limit: UInt, observedTotal: ULong?,
    ): InteractiveStdout.Snapshot? {
        currentCoroutineContext().ensureActive()
        val entry = index.load()?.entries?.get(slot) ?: return null
        if (entry.registration.ticket != dispatchTicket || entry.charge?.remaining()?.isPositive() == false) return null
        val registration = entry.registration
        var result = registration.output.snapshot(offset, limit)
        // An incomplete UTF-8 suffix can leave the cursor behind the observed total without any progress.
        if (observedTotal != null && result.totalByteCount == observedTotal && result.seal == null &&
            result.slice?.nextOffset == offset
        ) {
            registration.awaitChange(observedTotal)
            if (index.load()?.entries?.get(slot)?.registration !== registration) return null
            result = registration.output.snapshot(offset, limit)
        }
        currentCoroutineContext().ensureActive()
        result.seal?.let { seal ->
            // A read can race the short interval between freezing and the lock-external handoff.
            if (entry.charge == null) account(registration, seal)
            if (seal.sealedAt.elapsedNow() >= OutputRetention) return null
        }
        if (index.load()?.entries?.get(slot)?.registration !== registration) return null
        if (result.slice != null && observedTotal != null) {
            require(offset <= observedTotal && observedTotal <= result.totalByteCount) { "Inconsistent terminal output cursor" }
        }
        return result
    }

    private fun reap(): Duration? {
        while (true) {
            val before = index.load() ?: return null
            val oldest = before.oldestFirst.firstOrNull() ?: return Duration.INFINITE
            val remaining = oldest.remaining()
            if (remaining.isPositive()) return remaining
            index.compareAndSet(before, before.trim())
        }
    }

    override fun close() {
        val before = index.exchange(null) ?: return
        wake.close()
        for (entry in before.entries.values) {
            if (entry.charge == null) entry.registration.detach()
        }
    }
}
