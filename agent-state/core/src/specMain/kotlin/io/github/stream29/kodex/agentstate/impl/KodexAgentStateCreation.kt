package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import kotlin.time.Clock

/**
 * Loads a state-layer implementation from [storage] as a child of this scope.
 *
 * Construction is suspend because storage reads may be asynchronous. The
 * initial phase is reconstructed from persisted history rather than assumed
 * from the newest global index, which may belong to another timeline.
 *
 * [contextSettings] is observed for every normal Responses request. This state
 * resolves the complete context prefix internally; the prefix is never
 * persisted or included in remote compaction input.
 *
 * Client, storage, and any caller-supplied [turnStore] are borrowed. When
 * [turnStore] is `null`, an owned in-memory store is created and closed when
 * the state scope completes. Suspending operations execute in the caller's
 * coroutine; cancelling the created child scope does not close borrowed
 * resources or promise cancellation/rollback of unrelated caller jobs.
 *
 * @throws kotlinx.coroutines.CancellationException when loading is cancelled.
 * Storage read failures propagate after cancelling the newly created scope.
 */
public expect suspend fun CoroutineScope.KodexAgentState(
    client: OpenAiClient,
    storage: MutableKodexAgentStorage,
    contextSettings: StateFlow<AgentContextSettings>,
    clock: Clock = Clock.System,
    turnStore: TurnStore? = null,
    remoteContextProvider: (suspend (agentId: AgentId, cwd: Path) -> List<RemoteContextDocument>?)? = null,
): KodexAgentState
