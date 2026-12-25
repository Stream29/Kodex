package io.github.stream29.kodex.tool.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.openai.ToolSpec

/**
 * Resolved remote target for one tool dispatch.
 *
 * @property environmentId Stable ID of the concrete target environment.
 * @property workingDirectory Effective working directory on that environment.
 * @property channelIdentity Remote tools pass their owning `EnvironmentChannel` for identity comparison.
 * @property platform OS platform used for cross-environment path validation, when applicable.
 */
public data class ToolDispatchTarget(
    public val environmentId: String,
    public val workingDirectory: String,
    public val channelIdentity: Any,
    public val platform: String? = null,
)

/**
 * Outcome of one dispatch attempt.
 *
 * [offlineBeforeDispatch] is true only when the structured failure is
 * `FailedNotDispatched(EnvironmentOffline)` and the attempt's resource scope has fully exited.
 * Every other outcome, including decoding failures, is false.
 */
public data class ToolDispatchResult(
    public val completion: AgentCommit.CompletedTool,
    public val offlineBeforeDispatch: Boolean = false,
)

/**
 * Turn-scoped permit that owns bounded environment-availability waiting and at most one safe
 * redispatch. Tools delegate orchestration to the permit and never wait or retry themselves.
 */
public fun interface ToolDispatchPermit {
    public suspend fun dispatch(
        target: ToolDispatchTarget,
        revalidate: suspend () -> Boolean,
        failure: (String) -> AgentCommit.CompletedTool,
        attempt: suspend (expectedGeneration: Long?) -> ToolDispatchResult,
    ): AgentCommit.CompletedTool
}

/**
 * Non-generic executable tool contract used by the agent loop.
 *
 * The public boundary uses durable clean models. Implementations own their
 * close behavior because handlers may hold resources.
 */
public interface Tool : AutoCloseable {
    public val spec: ToolSpec

    /**
     * Executes [pending] and returns its sole canonical completion.
     *
     * Domain-expected recoverable failures return a matching failed completion;
     * unexpected exceptions propagate to the runtime caller for contextual
     * logging and conversion, while coroutine cancellation propagates unchanged.
     *
     * When [permit] is null, handlers perform a single dispatch without an expected generation.
     */
    public suspend fun handle(
        pending: PendingToolCall,
        permit: ToolDispatchPermit? = null,
    ): AgentCommit.CompletedTool
}

/**
 * Creates a resource-free [Tool] that accepts one concrete pending clean-event
 * shape. [select] keeps the downcast at the contract boundary so tool business
 * logic receives its typed pending model directly and receives the caller's
 * [ToolDispatchPermit] unchanged.
 */
public expect fun <Pending : PendingToolCall> typedTool(
    spec: ToolSpec,
    select: (PendingToolCall) -> Pending?,
    handler: suspend (Pending, ToolDispatchPermit?) -> AgentCommit.CompletedTool,
): Tool
