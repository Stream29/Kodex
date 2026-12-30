package io.github.stream29.kodex.agentstorage.cleanmodels

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PatchDispatchState
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall

/** Converts any [PendingRecord] into its matching durable failed commit, or `null` when retired without output. */
public actual fun PendingRecord.toFailedCommitOrNull(message: String): AgentCommit? =
    when (this) {
        is PendingToolCall -> toFailedToolEvent(message)
        is PendingAcpToolCall -> toFailedStableToolCall(message)
        is PendingServerToolSearch -> null
    }

/** Converts one pending local call into its matching durable failed tool event. */
public actual fun PendingToolCall.toFailedToolEvent(message: String): AgentCommit.CompletedTool =
    when (this) {
        is PendingPatch ->
            StablePatch(
                callId = callId,
                itemId = itemId,
                diff = diff,
                result = StablePatchToolExecutionResult.Failure(message),
            )

        is PendingSpawnTerminal ->
            StableSpawnTerminal(
                callId = callId,
                itemId = itemId,
                arguments = arguments,
                result = StableSpawnTerminalResult.Failure(message),
            )

        is PendingAwait ->
            StableAwait(
                callId = callId,
                itemId = itemId,
                arguments = arguments,
                result = StableAwaitEventResult.Failure(message),
            )

        is PendingSpawnTerminalAwait ->
            StableSpawnTerminal(
                callId = callId,
                itemId = itemId,
                arguments = arguments,
                result = StableSpawnTerminalResult.Failure(
                    "$message\nTerminal ${terminalId.value} may still be running in the background.",
                ),
            )

        is PendingReadMedia ->
            StableReadMedia(
                callId = callId,
                itemId = itemId,
                arguments = arguments,
                result = StableReadMediaResult.Failure(message),
            )

        is PendingInvalidToolCall ->
            StableInvalidToolCall(
                callId = callId,
                itemId = itemId,
                invocation = invocation.toStableInvocation(),
                message = message,
            )
    }

public actual fun PendingRecord.toInterruptedCommitOrNull(reason: String?): AgentCommit? =
    when (this) {
        is PendingToolCall -> toInterruptedToolEvent(reason)
        is PendingAcpToolCall -> toFailedStableToolCall(
            withDetail(
                "UNKNOWN_OUTCOME: ACP tool call interrupted; external side effects may have occurred and will not be re-dispatched.",
                reason,
            ),
        )
        is PendingServerToolSearch -> null
    }

public actual fun PendingToolCall.toInterruptedToolEvent(reason: String?): AgentCommit.CompletedTool =
    when (this) {
        is PendingPatch -> StablePatch(
            callId = callId,
            itemId = itemId,
            diff = diff,
            result = StablePatchToolExecutionResult.Failure(
                when (val state = dispatchState) {
                    PatchDispatchState.NotDispatched -> withDetail(
                        "CANCELLED_NOT_DISPATCHED: Patch cancelled before dispatch. No patch was sent.",
                        reason,
                    )
                    is PatchDispatchState.MayHaveRun -> withDetail(
                        "UNKNOWN_OUTCOME: Patch dispatch (attempt=${state.originalAttemptId}) was interrupted and may have taken effect. Do not retry automatically; inspect the files before proceeding.",
                        reason,
                    )
                    PatchDispatchState.LegacyUnknown -> withDetail(
                        "UNKNOWN_OUTCOME: Patch dispatch state is unknown (legacy record) and may have taken effect. Do not retry automatically; inspect the files before proceeding.",
                        reason,
                    )
                },
            ),
        )

        is PendingSpawnTerminal -> StableSpawnTerminal(
            callId = callId,
            itemId = itemId,
            arguments = arguments,
            result = StableSpawnTerminalResult.Failure(
                if (terminalId == null) {
                    withDetail(
                        "CANCELLED_NOT_DISPATCHED: Terminal command cancelled before dispatch. No command was sent.",
                        reason,
                    )
                } else {
                    withDetail(
                        "UNKNOWN_OUTCOME: Terminal ${terminalId.value} (ticket=$dispatchTicket) may have been dispatched and was not killed or re-dispatched.",
                        reason,
                    )
                },
            ),
        )

        is PendingSpawnTerminalAwait -> StableSpawnTerminal(
            callId = callId,
            itemId = itemId,
            arguments = arguments,
            result = StableSpawnTerminalResult.Failure(
                withDetail(
                    "INTERRUPTED: Wait for terminal ${terminalId.value} was interrupted; terminal may still be running in the background and was not killed or re-dispatched.",
                    reason,
                ),
            ),
        )

        is PendingAwait -> StableAwait(
            callId = callId,
            itemId = itemId,
            arguments = arguments,
            result = StableAwaitEventResult.Failure(
                withDetail("INTERRUPTED: Wait interrupted before completion.", reason),
            ),
        )

        is PendingReadMedia -> StableReadMedia(
            callId = callId,
            itemId = itemId,
            arguments = arguments,
            result = StableReadMediaResult.Failure(
                withDetail("CANCELLED_INTERRUPTED: Media read interrupted before completion.", reason),
            ),
        )

        is PendingInvalidToolCall -> StableInvalidToolCall(
            callId = callId,
            itemId = itemId,
            invocation = invocation.toStableInvocation(),
            message = message,
        )
    }

private fun withDetail(base: String, reason: String?): String {
    val detail = reason?.trim()?.takeIf { it.isNotEmpty() } ?: return base
    return "$base ($detail)"
}

private fun PendingInvalidToolInvocation.toStableInvocation(): InvalidToolInvocation =
    when (this) {
        is PendingInvalidToolInvocation.Function ->
            InvalidToolInvocation.Function(
                name = name,
                namespace = namespace,
                arguments = arguments,
            )

        is PendingInvalidToolInvocation.Custom ->
            InvalidToolInvocation.Custom(
                name = name,
                namespace = namespace,
                input = input,
            )
    }
