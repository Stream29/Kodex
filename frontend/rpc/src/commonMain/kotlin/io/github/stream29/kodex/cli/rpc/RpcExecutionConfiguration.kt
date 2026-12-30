package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.app.runtimeconfiguration.configurationRejectionMessage
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCommandSettlement
import io.github.stream29.kodex.frontend.component.agent.contract.AgentTimelineControlRejected
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.SwitchResult
import io.github.stream29.kodex.rpc.models.SwitchResultQuery
import io.github.stream29.kodex.rpc.models.SwitchResultStatus
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val SwitchResultInitialPollDelay: Duration = 250.milliseconds
private val SwitchResultMaxPollDelay: Duration = 4.seconds
private val SwitchResultBusyMinPollDelay: Duration = 2.seconds

internal fun ReconfigureAgentExecutionRequest.executionIntent(): ExecutionConfigurationIntent.Target =
    executionTarget(targetCwd, targetProviderConfig)

internal fun executionTarget(cwd: AgentCwd?, config: LlmConfig): ExecutionConfigurationIntent.Target =
    ExecutionConfigurationIntent.Target(cwd?.let(::ExecutionWorkspace), config)

internal suspend fun BuiltInSessionCore.switchExecution(
    agentId: AgentId,
    intent: ExecutionConfigurationIntent,
    expectedRevertClock: RevertClock,
    resume: Boolean?,
): ReconfigureAgentExecutionResult = try {
    var issuedCommandId: String? = null
    var queriedAfterLeftQueue = false
    var queriedAfterHeadAdvance = false
    var pollDelay = SwitchResultInitialPollDelay
    val clock = TimeSource.Monotonic
    var nextPollAt = clock.markNow() + SwitchResultInitialPollDelay
    observeCommand<ReconfigureAgentExecutionResult>({ commandId, before ->
        if (before.revertClock != expectedRevertClock) throw RevertClockMismatchException(expectedRevertClock, before.revertClock)
        issuedCommandId = commandId
        runtime.switchLlm(agentId, TurnControlRequests.SwitchLlm(commandId, expectedRevertClock, intent, resume))
    }) { obs ->
        if (obs.head.revertClock != obs.before.revertClock) {
            return@observeCommand AgentCommandSettlement.Unknown
        }
        val commandId = checkNotNull(issuedCommandId) { "Switch command ID was not captured before observation." }
        val query = SwitchResultQuery(commandId, obs.before.revertClock)
        while (subscriptions.head.value.revertClock == query.revertClock) {
            val leftQueueNow = obs.leftQueue && !queriedAfterLeftQueue
            val headAdvancedNow = obs.head.headIndex > obs.before.headIndex && !queriedAfterHeadAdvance
            val wait = when {
                leftQueueNow -> {
                    queriedAfterLeftQueue = true
                    if (obs.head.headIndex > obs.before.headIndex) queriedAfterHeadAdvance = true
                    pollDelay = SwitchResultInitialPollDelay
                    Duration.ZERO
                }
                headAdvancedNow -> {
                    queriedAfterHeadAdvance = true
                    pollDelay = SwitchResultInitialPollDelay
                    Duration.ZERO
                }
                else -> -nextPollAt.elapsedNow()
            }
            if (wait.isPositive()) {
                delay(wait)
            }
            currentCoroutineContext().ensureActive()
            if (subscriptions.head.value.revertClock != obs.before.revertClock) {
                return@observeCommand AgentCommandSettlement.Unknown
            }
            val currentDelay = pollDelay
            nextPollAt = clock.markNow() + currentDelay
            val result = try {
                runtime.switchResult(agentId, query)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (!failure.isRetryableRpcRead()) throw failure
                val retryDelay = if (failure.businessErrorCode == BusinessErrorCode.BUSY) {
                    maxOf(currentDelay, SwitchResultBusyMinPollDelay)
                } else {
                    currentDelay
                }
                nextPollAt = clock.markNow() + retryDelay
                pollDelay = (retryDelay * 2).coerceAtMost(SwitchResultMaxPollDelay)
                continue
            }
            currentCoroutineContext().ensureActive()
            if (subscriptions.head.value.revertClock != obs.before.revertClock) {
                return@observeCommand AgentCommandSettlement.Unknown
            }
            val settled = result.toReconfigureResultOrNull(query)
            if (settled != null) {
                return@observeCommand AgentCommandSettlement.Settled(settled)
            }
            nextPollAt = clock.markNow() + currentDelay
            pollDelay = (currentDelay * 2).coerceAtMost(SwitchResultMaxPollDelay)
        }
        AgentCommandSettlement.Unknown
    }
} catch (mismatch: RevertClockMismatchException) {
    ReconfigureAgentExecutionResult.Rejected(
        ReconfigureAgentExecutionRejection.BaselineMismatch,
        mismatch.message,
    )
} catch (rejection: AgentTimelineControlRejected) {
    rejectionResult(
        commandId = rejection.error.commandId,
        code = rejection.error.code,
        message = rejection.error.message,
        cause = rejection,
    )
}

private fun SwitchResult.toReconfigureResultOrNull(
    query: SwitchResultQuery,
): ReconfigureAgentExecutionResult? {
    val routeId = StatelessAgentRoutes.switchResult.id
    if (commandId != query.commandId) {
        throw BusinessCallException(BusinessCallFailure.Unconfirmed, routeId, "Returned a different command ID")
    }
    if (revertClock != query.revertClock) {
        throw BusinessCallException(BusinessCallFailure.Unconfirmed, routeId, "Returned a different revert clock")
    }
    return when (status) {
        SwitchResultStatus.Unknown -> null
        SwitchResultStatus.Applied -> {
            val index = settingsIndex
            val effective = settings
            if (index == null || index <= 0L || effective == null || rejectionCode != null) {
                throw BusinessCallException(
                    BusinessCallFailure.Unconfirmed,
                    routeId,
                    "Applied switch result is missing settings evidence or carries a rejection code.",
                )
            }
            ReconfigureAgentExecutionResult.Updated(
                commitIndex = index,
                workspace = effective.cwd,
                runner = effective.runner,
                compacted = compacted,
                blocked = blocked,
            )
        }
        SwitchResultStatus.Unchanged -> {
            val index = settingsIndex
            if (rejectionCode != null || compacted || (index != null && index <= 0L)) {
                throw BusinessCallException(
                    BusinessCallFailure.Unconfirmed,
                    routeId,
                    "Unchanged switch result carries invalid status fields.",
                )
            }
            ReconfigureAgentExecutionResult.Unchanged(
                commitIndex = index,
                workspace = settings?.cwd,
                runner = settings?.runner,
                blocked = blocked,
            )
        }
        SwitchResultStatus.Rejected -> {
            val code = rejectionCode
            if (code.isNullOrBlank() || '\u0000' in code || blocked || compacted) {
                throw BusinessCallException(
                    BusinessCallFailure.Unconfirmed,
                    routeId,
                    "Rejected switch result carries invalid status fields.",
                )
            }
            rejectionResult(query.commandId, code)
        }
    }
}

private fun rejectionResult(
    commandId: String,
    code: String,
    message: String = "",
    cause: Throwable? = null,
): ReconfigureAgentExecutionResult.Rejected {
    val detail = "${configurationRejectionMessage(code, message)} (Command $commandId)"
    val reason = when (code) {
        "FrontierChanged" -> ReconfigureAgentExecutionRejection.BaselineMismatch
        "TargetUnavailable" -> throw IllegalStateException(detail, cause)
        else -> ReconfigureAgentExecutionRejection.entries.firstOrNull {
            it.name.equals(code, ignoreCase = true)
        } ?: throw IllegalStateException(detail, cause)
    }
    return ReconfigureAgentExecutionResult.Rejected(reason, detail)
}
