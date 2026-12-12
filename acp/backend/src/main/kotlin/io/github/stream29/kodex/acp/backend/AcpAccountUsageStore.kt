@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpAccountUsageSnapshot
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState.Available
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState.Failed
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState.Idle
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState.Loading
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState.Unavailable
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason.EnvironmentOffline
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason.NotAuthenticated
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason.UnsupportedCliVersion
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpUsageEligibility
import io.github.stream29.kodex.acp.contract.canRefresh
import io.github.stream29.kodex.acp.contract.classifyAcpUsageEligibility
import io.github.stream29.kodex.acp.contract.isStaticallyUnsupported
import io.github.stream29.kodex.acp.contract.snapshotOrNull
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration

public class AcpClientNotFoundException(public val clientId: String) :
    NoSuchElementException("ACP client profile '$clientId' was not found.")

/** Lazily allocated usage projections, owned by the backend rather than any request. */
public class AcpAccountUsageStore(
    owner: CoroutineScope,
    private val getClientConfig: suspend (String) -> AcpClientConfig?,
    private val environments: AcpEnvironmentUsagePort,
    private val clock: Clock = Clock.System,
) {
    private val lifetime = SupervisorJob(owner.coroutineContext[Job])
    private val scope = CoroutineScope(owner.coroutineContext + lifetime)
    // Serialize existence checks with eviction; an earlier DB read cannot recreate a removed slot.
    private val catalog = Mutex()
    private val slots = mutableMapOf<String, Slot>()

    init {
        scope.launch {
            environments.observeEnvironments().collect {
                val existing = catalog.withLock { slots.values.toList() }
                existing.forEach { slot ->
                    synchronized(slot) { slot.reconcileAvailability() }
                }
            }
        }
    }

    public suspend fun getUsage(clientId: String): AcpAccountUsageState = withSlot(clientId) { slot, state ->
        slot.reconcileAvailability()
        slot.state.value ?: state
    }

    public suspend fun getUsageFlow(clientId: String): Flow<AcpAccountUsageState> =
        withSlot(clientId) { slot, _ ->
            slot.reconcileAvailability()
            slot.state.transformWhile { state ->
                if (state != null) emit(state)
                state != null
            }
        }

    public suspend fun refreshUsage(clientId: String, maxAge: Duration?): AcpAccountUsageState {
        require(maxAge == null || maxAge >= Duration.ZERO) { "maxAge must be non-negative." }
        val (state, probe) = withSlot(clientId) { slot, _ ->
            slot.reconcileAvailability()
            val current = checkNotNull(slot.state.value)
            val inFlight = slot.inFlight ?: if (shouldStart(current, maxAge)) slot.startProbe(current) else null
            current to inFlight
        }
        probe?.job?.start()
        return probe?.result?.await() ?: state
    }

    /** Store deletion and slot retirement share the same fence as existence checks. */
    public suspend fun deleteAndEvict(clientId: String, delete: suspend () -> Boolean): Boolean = catalog.withLock {
        delete().also { if (it) slots.remove(clientId)?.retire() }
    }

    public suspend fun close(): Unit = catalog.withLock {
        slots.values.forEach { it.retire() }
        slots.clear()
        lifetime.cancel()
    }

    private suspend fun <T> withSlot(
        clientId: String,
        action: (Slot, AcpAccountUsageState) -> T,
    ): T = catalog.withLock {
        check(lifetime.isActive) { "ACP account usage store is closed." }
        val client = getClientConfig(clientId) ?: throw AcpClientNotFoundException(clientId)
        val slot = slots.getOrPut(clientId) { Slot(client, initialState(client)) }
        synchronized(slot) { action(slot, checkNotNull(slot.state.value)) }
    }

    private fun initialState(client: AcpClientConfig): AcpAccountUsageState =
        when (val eligibility = classifyAcpUsageEligibility(client.command, client.args)) {
            is AcpUsageEligibility.Unsupported -> Unavailable(eligibility.reason)
            AcpUsageEligibility.SupportedAgyCli ->
                if (environments.isOnline(client.environmentId)) Idle else Unavailable(EnvironmentOffline)
        }

    private fun shouldStart(state: AcpAccountUsageState, maxAge: Duration?): Boolean =
        if (maxAge == null) state.canRefresh()
        else state == Idle || (state is Available && state.snapshot.isStaleAt(clock.now(), maxAge))

    private fun Slot.reconcileAvailability() {
        val current = state.value ?: return
        if (current.isStaticallyUnsupported() || inFlight != null) return
        val offline = current is Unavailable && current.reason == EnvironmentOffline
        if (environments.isOnline(client.environmentId)) {
            if (offline) state.value = current.snapshotOrNull()?.let(::Available) ?: Idle
        } else if (!offline) {
            state.value = Unavailable(EnvironmentOffline, previous = current.snapshotOrNull())
        }
    }

    private fun Slot.startProbe(current: AcpAccountUsageState): Probe {
        val previous = current.snapshotOrNull()
        val result = CompletableDeferred<AcpAccountUsageState>()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val refresh = try {
                probe(client, previous)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ProbeOutcome(Failed(usageDiagnostic(formatMcpDiagnostic(failure)), previous))
            }
            synchronized(this@startProbe) {
                // The probe handle and live slot, not just the client ID, fence late results.
                if (state.value != null && inFlight?.result === result) {
                    val next = if (environments.isOnline(client.environmentId)) {
                        if (refresh.disconnected) Failed(
                            "Environment disconnected during usage refresh.\n${(refresh.state as Unavailable).message}",
                            previous,
                        ) else refresh.state
                    } else {
                        Unavailable(
                            EnvironmentOffline,
                            (refresh.state as? Unavailable)?.takeIf { refresh.disconnected }?.message,
                            refresh.state.snapshotOrNull(),
                        )
                    }
                    inFlight = null
                    state.value = next
                    result.complete(next)
                }
            }
        }
        job.invokeOnCompletion { failure ->
            if (failure != null) result.completeExceptionally(failure)
        }
        return Probe(job, result).also {
            inFlight = it
            state.value = Loading(previous)
        }
    }

    private suspend fun probe(client: AcpClientConfig, previous: AcpAccountUsageSnapshot?): ProbeOutcome =
        when (val output = environments.runExecutable(client.environmentId, client.command, listOf("usage", "--json"), 20_000L)) {
            is AcpShellExecutionResult.Completed -> ProbeOutcome(when (
                val parsed = parseAgyUsageShellOutput(output.result, client.command, clock.now())
            ) {
                is AgyUsageParseOutcome.Parsed -> Available(parsed.snapshot)
                is AgyUsageParseOutcome.NotAuthenticated -> Unavailable(NotAuthenticated, parsed.message)
                is AgyUsageParseOutcome.UnsupportedCliVersion -> Unavailable(UnsupportedCliVersion, parsed.message)
                is AgyUsageParseOutcome.Failed -> Failed(parsed.message, previous)
            })
            is AcpShellExecutionResult.EnvironmentOffline -> ProbeOutcome(
                Unavailable(EnvironmentOffline, usageDiagnostic(output.diagnostic), previous), disconnected = true,
            )
            is AcpShellExecutionResult.Failed -> ProbeOutcome(Failed(usageDiagnostic(output.diagnostic), previous))
        }

    private class Slot(val client: AcpClientConfig, initial: AcpAccountUsageState) {
        val state = MutableStateFlow<AcpAccountUsageState?>(initial)
        var inFlight: Probe? = null

        fun retire() = synchronized(this) {
            state.value = null
            inFlight?.let {
                it.result.cancel(CancellationException("Usage slot for ACP client '${client.id}' was removed."))
                it.job.cancel()
            }
            inFlight = null
        }
    }

    private data class Probe(val job: Job, val result: CompletableDeferred<AcpAccountUsageState>)
    private data class ProbeOutcome(val state: AcpAccountUsageState, val disconnected: Boolean = false)
}
