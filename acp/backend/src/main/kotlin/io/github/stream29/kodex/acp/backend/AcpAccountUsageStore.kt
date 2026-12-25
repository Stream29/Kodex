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
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration

private const val StoreClosedMessage = "ACP account usage store is closed."

public class AcpClientNotFoundException(public val clientId: String) :
    NoSuchElementException("ACP client profile '$clientId' was not found.")

/** Coordinates persistent ACP client profile writes with in-memory usage slot eviction. */
public interface AcpClientConfigUsageCoordinator {
    public suspend fun upsertAndEvict(write: suspend () -> AcpClientConfig): AcpClientConfig
    public suspend fun deleteAndEvict(clientId: String, delete: suspend () -> Boolean): Boolean
}

/** Lazily allocated usage projections, owned by the backend rather than any request. */
public class AcpAccountUsageStore(
    owner: CoroutineScope,
    private val bindClientConfig: suspend (UserContext, String) -> AcpClientConfig?,
    private val environments: AcpEnvironmentUsagePort,
    private val clock: Clock = Clock.System,
) : AcpClientConfigUsageCoordinator {
    private val lifetime = SupervisorJob(owner.coroutineContext[Job])
    private val scope = CoroutineScope(owner.coroutineContext + lifetime)
    // Lock order is strictly catalog.withLock -> synchronized(slot); never acquire in reverse.
    private val catalog = Mutex()
    private val slots = mutableMapOf<String, Slot>()

    init {
        scope.launch {
            // This store-wide observer has no caller. Only clear stale disconnect diagnostics;
            // request and probe decisions still use the caller's live environment view.
            environments.observeEnvironments().collect { descriptors ->
                val online = descriptors.mapNotNullTo(mutableSetOf()) { if (it.online) it.environmentId else null }
                catalog.withLock {
                    if (!lifetime.isActive) return@withLock
                    slots.values.forEach { slot ->
                        synchronized(slot) {
                            if (!slot.retired && slot.inFlight == null && slot.client.environmentId in online) {
                                slot.offlineMessage = null
                            }
                        }
                    }
                }
            }
        }
    }

    public suspend fun getUsage(caller: UserContext, clientId: String): AcpAccountUsageState {
        val (state, probe) = withSlot(caller, clientId) { slot ->
            slot.reconcileAvailability() to slot.inFlight
        }
        return if (probe == null) state else awaitProbe(caller, clientId, probe)
    }

    public suspend fun refreshUsage(caller: UserContext, clientId: String, maxAge: Duration?): AcpAccountUsageState {
        require(maxAge == null || maxAge >= Duration.ZERO) { "maxAge must be non-negative." }
        val (state, probe) = withSlot(caller, clientId) { slot ->
            val current = slot.reconcileAvailability()
            val inFlight = slot.inFlight ?: if (shouldStart(current, maxAge)) slot.startProbe(caller) else null
            current to inFlight
        }
        return if (probe == null) state else awaitProbe(caller, clientId, probe)
    }

    private suspend fun awaitProbe(caller: UserContext, clientId: String, probe: Probe): AcpAccountUsageState {
        probe.job.start()
        return try {
            probe.result.await()
        } catch (retired: SlotRetiredCancellationException) {
            currentCoroutineContext().ensureActive()
            when (retired.reason) {
                SlotRetirementReason.Replaced -> getUsage(caller, clientId)
                SlotRetirementReason.Deleted -> throw AcpClientNotFoundException(clientId)
                SlotRetirementReason.Closed -> throw IllegalStateException(StoreClosedMessage)
            }
        }
    }

    /** Store upsert and launch-key slot retirement share the same fence as existence checks and probe publication. */
    override suspend fun upsertAndEvict(write: suspend () -> AcpClientConfig): AcpClientConfig {
        currentCoroutineContext().ensureActive()
        return catalog.withLock {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                val saved = write()
                evictIfStaleLocked(saved.id, saved)
                saved
            }
        }
    }

    /** Store deletion and slot retirement share the same fence as existence checks. */
    override suspend fun deleteAndEvict(clientId: String, delete: suspend () -> Boolean): Boolean {
        currentCoroutineContext().ensureActive()
        return catalog.withLock {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                delete().also { deleted ->
                    if (deleted) {
                        slots.remove(clientId)?.retire(SlotRetirementReason.Deleted)
                    }
                }
            }
        }
    }

    public suspend fun close(): Unit = catalog.withLock {
        slots.values.forEach { it.retire(SlotRetirementReason.Closed) }
        slots.clear()
        lifetime.cancel()
    }

    private suspend fun <T> withSlot(
        caller: UserContext,
        clientId: String,
        action: (Slot) -> T,
    ): T = catalog.withLock {
        check(lifetime.isActive) { StoreClosedMessage }
        val client = bindClientConfig(caller, clientId)?.takeIf { it.owner?.canWriteBy(caller) == true }
            ?: throw AcpClientNotFoundException(clientId)
        val existing = evictIfStaleLocked(clientId, client)
        val slot = existing ?: Slot(client, initialSettledState(client)).also { slots[clientId] = it }
        synchronized(slot) { action(slot) }
    }

    private fun evictIfStaleLocked(clientId: String, current: AcpClientConfig?): Slot? {
        val existing = slots[clientId] ?: return null
        return when {
            current == null -> {
                slots.remove(clientId)
                existing.retire(SlotRetirementReason.Deleted)
                null
            }
            existing.client.owner != current.owner || existing.launchKey != current.launchKey() -> {
                slots.remove(clientId)
                existing.retire(SlotRetirementReason.Replaced)
                null
            }
            else -> existing
        }
    }

    private fun initialSettledState(client: AcpClientConfig): AcpAccountUsageState =
        when (val eligibility = classifyAcpUsageEligibility(client.command, client.args)) {
            is AcpUsageEligibility.Unsupported -> Unavailable(eligibility.reason)
            AcpUsageEligibility.SupportedAgyCli -> Idle
        }

    private fun shouldStart(state: AcpAccountUsageState, maxAge: Duration?): Boolean =
        if (maxAge == null) state.canRefresh()
        else state == Idle || (state is Available && state.snapshot.isStaleAt(clock.now(), maxAge))

    private fun Slot.reconcileAvailability(): AcpAccountUsageState {
        val online = environments.isOnline(client.environmentId)
        if (online && inFlight == null) offlineMessage = null
        return projectState(online)
    }

    private fun Slot.startProbe(caller: UserContext): Probe {
        val previous = settled.snapshotOrNull()
        val result = CompletableDeferred<AcpAccountUsageState>()
        val slot = this
        val job = scope.launch(userContextElement(caller), start = CoroutineStart.LAZY) {
            val refresh = try {
                probe(slot.client, previous)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ProbeOutcome.Settled(Failed(usageDiagnostic(formatMcpDiagnostic(failure)), previous))
            }
            catalog.withLock {
                if (!lifetime.isActive || slots[slot.client.id] !== slot) return@withLock
                val activeBeforeRead = synchronized(slot) {
                    !slot.retired && slot.inFlight?.result === result
                }
                if (!activeBeforeRead) return@withLock
                val latest = try {
                    bindClientConfig(caller, slot.client.id)?.takeIf { it.owner?.canWriteBy(caller) == true }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    synchronized(slot) {
                        if (lifetime.isActive && slots[slot.client.id] === slot && !slot.retired && slot.inFlight?.result === result) {
                            val failed = Failed(usageDiagnostic(formatMcpDiagnostic(failure)), previous)
                            slot.settled = failed
                            slot.offlineMessage = null
                            slot.inFlight = null
                            result.complete(failed)
                        }
                    }
                    return@withLock
                }
                if (!lifetime.isActive || evictIfStaleLocked(slot.client.id, latest) !== slot) return@withLock
                synchronized(slot) {
                    // The catalog fence, slot identity, launch key, and probe handle all guard publication.
                    if (lifetime.isActive && slots[slot.client.id] === slot && !slot.retired && slot.inFlight?.result === result) {
                        val online = environments.isOnline(slot.client.environmentId)
                        val next = when (refresh) {
                            is ProbeOutcome.Settled -> {
                                slot.settled = refresh.state
                                slot.offlineMessage = null
                                slot.inFlight = null
                                slot.projectState(online)
                            }
                            is ProbeOutcome.Disconnected -> {
                                if (online) {
                                    val failed = Failed(
                                        "Environment disconnected during usage refresh.\n${refresh.diagnostic}",
                                        previous,
                                    )
                                    slot.settled = failed
                                    slot.offlineMessage = null
                                    slot.inFlight = null
                                    failed
                                } else {
                                    slot.offlineMessage = refresh.diagnostic
                                    slot.inFlight = null
                                    slot.projectState(false)
                                }
                            }
                        }
                        result.complete(next)
                    }
                }
            }
        }
        job.invokeOnCompletion { failure ->
            if (failure != null) result.completeExceptionally(failure)
        }
        offlineMessage = null
        return Probe(job, result).also { inFlight = it }
    }

    private suspend fun probe(client: AcpClientConfig, previous: AcpAccountUsageSnapshot?): ProbeOutcome =
        when (val output = environments.runExecutable(client.environmentId, client.command, listOf("usage", "--json"), 20_000L)) {
            is AcpShellExecutionResult.Completed -> ProbeOutcome.Settled(
                when (val parsed = parseAgyUsageShellOutput(output.result, client.command, clock.now())) {
                    is AgyUsageParseOutcome.Parsed -> Available(parsed.snapshot)
                    is AgyUsageParseOutcome.NotAuthenticated -> Unavailable(NotAuthenticated, parsed.message)
                    is AgyUsageParseOutcome.UnsupportedCliVersion -> Unavailable(UnsupportedCliVersion, parsed.message)
                    is AgyUsageParseOutcome.Failed -> Failed(parsed.message, previous)
                },
            )
            is AcpShellExecutionResult.EnvironmentOffline -> ProbeOutcome.Disconnected(usageDiagnostic(output.diagnostic))
            is AcpShellExecutionResult.Failed -> ProbeOutcome.Settled(Failed(usageDiagnostic(output.diagnostic), previous))
        }

    private enum class SlotRetirementReason {
        Replaced,
        Deleted,
        Closed,
    }

    private class SlotRetiredCancellationException(
        val reason: SlotRetirementReason,
        message: String,
    ) : CancellationException(message)

    private class Slot(val client: AcpClientConfig, initialSettled: AcpAccountUsageState) {
        val launchKey: AcpLaunchKey = client.launchKey()
        var retired: Boolean = false
        var settled: AcpAccountUsageState = initialSettled
        var offlineMessage: String? = null
        var inFlight: Probe? = null

        fun projectState(online: Boolean): AcpAccountUsageState = when {
            settled.isStaticallyUnsupported() -> settled
            inFlight != null -> Loading(settled.snapshotOrNull())
            online -> settled
            else -> Unavailable(EnvironmentOffline, offlineMessage, settled.snapshotOrNull())
        }

        fun retire(reason: SlotRetirementReason) = synchronized(this) {
            retired = true
            inFlight?.let {
                val cause = when (reason) {
                    SlotRetirementReason.Replaced -> SlotRetiredCancellationException(
                        reason,
                        "Usage slot for ACP client '${client.id}' was replaced.",
                    )
                    SlotRetirementReason.Deleted -> SlotRetiredCancellationException(
                        reason,
                        "Usage slot for ACP client '${client.id}' was removed.",
                    )
                    SlotRetirementReason.Closed -> SlotRetiredCancellationException(
                        reason,
                        StoreClosedMessage,
                    )
                }
                it.result.cancel(cause)
                it.job.cancel(cause)
            }
            inFlight = null
        }
    }

    private data class Probe(val job: Job, val result: CompletableDeferred<AcpAccountUsageState>)

    private sealed interface ProbeOutcome {
        data class Settled(val state: AcpAccountUsageState) : ProbeOutcome
        data class Disconnected(val diagnostic: String) : ProbeOutcome
    }
}
