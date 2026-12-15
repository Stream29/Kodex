package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventWaitFrame
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.eventWaitSegment
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliHandlers
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.agentOrDefaultTarget
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliUsage
import io.github.stream29.kodex.app.cloudbackend.cli.core.decodeStrictJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.requireJsonObject
import io.github.stream29.kodex.app.cloudbackend.cli.core.selfOrOperatorTarget
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.rpc.server.AgentOperationRejected
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val askWaitLogger = KotlinLogging.logger {}

internal fun CliHandlers.registerCliAskWaitCommands(
    backend: CliCoreBackend,
    awaitAnswer: suspend (AgentId, AskId, RevertClock) -> RequestUserInputResponse,
    draining: Deferred<Unit>,
    segmentLimit: Duration = 90.seconds,
    ownership: CliAskWaitOwnership = CliAskWaitOwnership(null, "local"),
    cleanupScope: CoroutineScope? = null,
    cancelAskUser: suspend (AgentId, AskId, AskUserCancellationReason, RevertClock) -> Unit = { _, _, _, _ -> },
    reconnectGrace: Duration = 15.seconds,
) {
    suspend fun segment(agentId: AgentId, entry: AskUserEntry, expectedRevertClock: RevertClock): CliResult.Stream {
        val askId = entry.askId
        val owner = if (cleanupScope != null && entry.isPending && entry.deliveryMode == AskUserDeliveryMode.SynchronousCli) {
            ownership.attach(agentId, expectedRevertClock, askId, segmentLimit + reconnectGrace + 30.seconds)
        } else null
        suspend fun finish(cancel: Boolean) {
            if (owner == null) return
            try {
                if (owner.releaseIfCurrent() && cancel) {
                    cancelAskUser(agentId, askId, AskUserCancellationReason.WaiterDisconnected, expectedRevertClock)
                }
            } catch (failure: Exception) {
                askWaitLogger.warn(failure) {
                    "Could not release AskUser waiter for agent=$agentId revertClock=${expectedRevertClock.value} ask=$askId."
                }
            }
        }
        val reconnect = CliStreamFrame.Reconnect(
            CliResumeCursor.AskWait(agentId.value, askId.value, expectedRevertClock.value), null,
        )
        return CliResult.Stream(flow {
            suspend fun result(answer: RequestUserInputResponse) {
                emit(CliStreamFrame.Stdout(CliJson.encodeToString(RequestUserInputResponse.serializer(), answer) + "\n"))
                emit(CliStreamFrame.Exit(0))
            }
            val answer = entry.answer?.response
            if (answer != null) {
                result(answer)
                return@flow
            }
            try {
                eventWaitSegment(
                    timeoutAt = null, shutdown = draining, maxSegment = segmentLimit,
                    reconnectPayload = { Json.encodeToJsonElement(CliStreamFrame.Reconnect.serializer(), reconnect) },
                ) { awaitAnswer(agentId, askId, expectedRevertClock) }.collect { frame ->
                    when (frame) {
                        EventWaitFrame.KeepAlive -> emit(null)
                        is EventWaitFrame.Reconnect -> emit(reconnect)
                        is EventWaitFrame.Result -> result(frame.value)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val code = when (failure) {
                    is BusinessRejected -> failure.code
                    is AgentOperationRejected -> failure.code
                    is AgentNotFound -> BusinessErrorCode.AGENT_NOT_FOUND
                    is AskAnswerRejected -> when {
                        failure.alreadyCancelled -> BusinessErrorCode.ASK_ALREADY_CANCELLED
                        failure.alreadyAnswered -> BusinessErrorCode.ASK_ALREADY_ANSWERED
                        else -> BusinessErrorCode.ASK_NOT_FOUND
                    }
                    is RevertClockMismatchException -> BusinessErrorCode.REVERT_CLOCK_MISMATCH
                    else -> BusinessErrorCode.INTERNAL
                }
                emit(CliStreamFrame.Stderr("${code.name}\n"))
                emit(CliStreamFrame.Exit(1))
            }
        }, onDisconnect = { reconnected ->
            if (reconnected && owner != null) {
                checkNotNull(cleanupScope).launch {
                    delay(reconnectGrace)
                    finish(cancel = true)
                }
            } else {
                finish(cancel = true)
            }
        }, onSettled = { finish(cancel = false) })
    }

    createAskAndWait = { args ->
        args.operands(0)
        val target = selfOrOperatorTarget(args)
        val parsed = decodeStrictJson(RequestUserInputArgs.serializer(), requireJsonObject(args), "Invalid AskUser question JSON.")
        if (draining.isCompleted) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        // Once creation starts, return the stream's cleanup receipt even if the request disconnects.
        withContext(NonCancellable) {
            val (created, revertClock) = try {
                backend.createAskUserWithEpoch(target, parsed, AskUserDeliveryMode.SynchronousCli)
            } catch (mismatch: RevertClockMismatchException) {
                rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH, cause = mismatch)
            } catch (rejected: AgentOperationRejected) {
                rejectBusiness(rejected.code, cause = rejected)
            }
            try {
                segment(target, created, revertClock)
            } catch (failure: Exception) {
                if (cleanupScope != null) {
                    try {
                        cancelAskUser(target, created.askId, AskUserCancellationReason.WaiterDisconnected, revertClock)
                    } catch (cleanupFailure: Exception) {
                        failure.addSuppressed(cleanupFailure)
                    }
                }
                throw failure
            }
        }
    }
    resumeAsk = { cursor ->
        if (cursor.agentId < 0 || cursor.askId <= 0 || cursor.revertClock < 1L) cliUsage("Invalid AskUser cursor.")
        val target = AgentId(cursor.agentId)
        val askId = AskId(cursor.askId)
        val expectedRevertClock = RevertClock(cursor.revertClock)
        requireAgentTarget(target.value)
        val existing = try {
            backend.readAskUserAtEpoch(target, askId, expectedRevertClock)
        } catch (mismatch: RevertClockMismatchException) {
            rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH, cause = mismatch)
        } catch (rejected: AgentOperationRejected) {
            rejectBusiness(rejected.code, cause = rejected)
        } ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)
        segment(target, existing, expectedRevertClock)
    }
    command(CliCommandId.AskWait) { args ->
        val rawAskId = args.option("--ask")?.also { args.operands(0) } ?: run {
            args.operands(1)
            args.operand(0, "ask-id")
        }
        val askId = AskId(rawAskId.toIntOrNull()?.takeIf { it > 0 } ?: cliUsage("ask-id must be a positive integer."))
        val target = agentOrDefaultTarget(args)
        requireAgentTarget(target.value)
        val (existing, revertClock) = try {
            backend.readAskUserAtCurrentEpoch(target, askId)
        } catch (mismatch: RevertClockMismatchException) {
            rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH, cause = mismatch)
        } catch (rejected: AgentOperationRejected) {
            rejectBusiness(rejected.code, cause = rejected)
        } ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)
        segment(target, existing, revertClock)
    }
}
