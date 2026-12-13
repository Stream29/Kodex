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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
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

        is PendingPlanUpdate ->
            StablePlanUpdate(
                callId = callId,
                itemId = itemId,
                arguments = arguments,
                result = StablePlanUpdateResult.Failure(message),
            )

        is PendingInvalidToolCall ->
            StableInvalidToolCall(
                callId = callId,
                itemId = itemId,
                invocation = invocation.toStableInvocation(),
                message = message,
            )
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
