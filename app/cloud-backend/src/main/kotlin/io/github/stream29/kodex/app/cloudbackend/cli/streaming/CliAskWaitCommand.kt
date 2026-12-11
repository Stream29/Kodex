package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventWaitFrame
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.eventWaitSegment
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCommandRegistry
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliOption
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.agentOrDefaultTarget
import io.github.stream29.kodex.app.cloudbackend.cli.core.cliUsage
import io.github.stream29.kodex.app.cloudbackend.cli.core.decodeStrictJson
import io.github.stream29.kodex.app.cloudbackend.cli.core.requireJsonObject
import io.github.stream29.kodex.app.cloudbackend.cli.core.selfOrOperatorTarget
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliStreamFrame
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

internal fun CliCommandRegistry.registerCliAskWaitCommands(
    backend: CliCoreBackend,
    awaitAnswer: suspend (AgentId, AskId) -> RequestUserInputResponse,
    draining: Deferred<Unit>,
    segmentLimit: Duration = 90.seconds,
    ownership: CliAskWaitOwnership = CliAskWaitOwnership(null, "local"),
    cleanupScope: CoroutineScope? = null,
    cancelAskUser: suspend (AgentId, AskId, AskUserCancellationReason) -> Unit = { _, _, _ -> },
    reconnectGrace: Duration = 15.seconds,
) {
    suspend fun segment(agentId: AgentId, entry: AskUserEntry): CliResult.Stream {
        val askId = entry.askId
        val owner = if (cleanupScope != null && entry.isPending) {
            ownership.attach(agentId, askId, segmentLimit + reconnectGrace + 30.seconds)
        } else null
        suspend fun finish(cancel: Boolean) {
            if (owner == null) return
            try {
                if (owner.releaseIfCurrent() && cancel) {
                    cancelAskUser(agentId, askId, AskUserCancellationReason.WaiterDisconnected)
                }
            } catch (failure: Exception) {
                askWaitLogger.warn(failure) { "Could not release AskUser waiter for agent=$agentId ask=$askId." }
            }
        }
        val reconnect = CliStreamFrame.Reconnect(
            listOf("ask", "wait", "--agent", agentId.value.toString(), "--ask", askId.value.toString()), null,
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
                ) { awaitAnswer(agentId, askId) }.collect { frame ->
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
                    is AgentNotFound -> BusinessErrorCode.AGENT_NOT_FOUND
                    is AskAnswerRejected -> BusinessErrorCode.ASK_NOT_FOUND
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

    streaming(
        "ask", "create",
        summary = "Create a user-input prompt and optionally wait for the answer.",
        options = listOf(CliOption("--wait", description = "Wait for and print the structured answer.")),
        whenFlag = "--wait",
    ) { args ->
        args.operands(0)
        val target = selfOrOperatorTarget(args)
        val parsed = decodeStrictJson(RequestUserInputArgs.serializer(), requireJsonObject(args), "Invalid AskUser question JSON.")
        if (draining.isCompleted) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        // Once creation starts, return the stream's cleanup receipt even if the request disconnects.
        withContext(NonCancellable) {
            val created = backend.createAskUser(target, parsed, AskUserDeliveryMode.SynchronousCli)
            try {
                segment(target, created)
            } catch (failure: Exception) {
                if (cleanupScope != null) {
                    try {
                        cancelAskUser(target, created.askId, AskUserCancellationReason.WaiterDisconnected)
                    } catch (cleanupFailure: Exception) {
                        failure.addSuppressed(cleanupFailure)
                    }
                }
                throw failure
            }
        }
    }
    streaming(
        "ask", "wait",
        summary = "Wait for an existing AskUser prompt to be answered.",
        usage = "[<ask-id>]",
        options = listOf(
            CliOption("--agent", "ID", "Target Agent ID (defaults to KODEX_AGENT_ID).", aliases = listOf("-a")),
            CliOption("--ask", "ID", "Existing AskUser ID to wait on."),
        ),
    ) { args ->
        val rawAskId = args.option("--ask")?.also { args.operands(0) } ?: run {
            args.operands(1)
            args.operand(0, "ask-id")
        }
        val askId = AskId(rawAskId.toIntOrNull()?.takeIf { it > 0 } ?: cliUsage("ask-id must be a positive integer."))
        val target = agentOrDefaultTarget(args)
        requireAgentTarget(target.value)
        val existing = backend.listAskUsers(target).firstOrNull { it.askId == askId }
            ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)
        segment(target, existing)
    }
}
