@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.agentruntime.contract.EventRouter
import io.github.stream29.kodex.agentruntime.contract.EventSelection
import io.github.stream29.kodex.agentruntime.contract.EventSelectionRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventAwaitRequest
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventRouter as PostgresEventRouter
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventRouterNotifications
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventSelectResult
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
import io.github.stream29.kodex.utils.rpcexception.AgentCompleted
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal val DefaultCliAskWaitSegmentLimit: Duration = 90.seconds
private val AskWaitGroupRetentionGrace: Duration = 3.minutes

private val AskPayloadJson: Json = Json {
    ignoreUnknownKeys = true
}

/** Canonical EventRouter key emitted atomically by `AskUserAnswerTransaction`. */
internal fun cliAskUserAnsweredEventKey(agentId: AgentId, askId: AskId): String =
    "ask_user:${agentId.value}:${askId.value}:answered"

internal fun askWaitResumeArgs(agentId: AgentId, askId: AskId): List<String> =
    listOf("ask", "wait", "--agent", agentId.value.toString(), "--ask", askId.value.toString())

/**
 * Decoupled server-side port for `POST /cli` `ask create --wait` and `ask wait`.
 *
 * `ask create --wait` writes the A-track ask atomically with [AskUserDeliveryMode.SynchronousCli]
 * to obtain `(agentId, askId)`, then waits on `ask_user:<agentId>:<askId>:answered`.
 * Segment reconnects resume via `ask wait --agent <agentId> --ask <askId>` and NEVER invoke
 * [createAskUser] again.
 */
internal interface CliAskWaitBackend {
    val segmentLimit: Duration get() = DefaultCliAskWaitSegmentLimit
    val draining: Deferred<Unit>? get() = null

    /** Atomically persists one AskUser entry on the Agent's A-track. */
    suspend fun createAskUser(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SynchronousCli,
    ): AskUserEntry

    /** Reads the current A-track AskUser entry (null if not found). */
    suspend fun findAskUser(agentId: AgentId, askId: AskId): AskUserEntry?

    /** Waits until the durable ask `(agentId, askId)` is answered and returns its response. */
    suspend fun awaitAskAnswer(agentId: AgentId, askId: AskId): RequestUserInputResponse
}

/** Registers `kodex ask create --wait` and `kodex ask wait` on [CliCommandRegistry]. */
internal fun CliCommandRegistry.registerCliAskWaitCommands(backend: CliAskWaitBackend) {
    require(backend.segmentLimit.isFinite() && backend.segmentLimit.isPositive()) {
        "Ask wait segmentLimit must be finite and positive."
    }

    streaming(
        "ask", "create",
        summary = "Create a user-input prompt and return its receipt, or wait synchronously for the answer with --wait.",
        options = listOf(
            CliOption(
                "--wait",
                description = "Wait synchronously for the user's answer and print the structured answer JSON.",
            ),
        ),
        whenFlag = "--wait",
    ) { args ->
        args.operands(0)
        val target = selfOrOperatorTarget(args)
        val payload = requireJsonObject(args)
        val parsed = decodeStrictJson(RequestUserInputArgs.serializer(), payload, "Invalid AskUser question JSON.")
        if (backend.draining?.isCompleted == true) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
        val created = try {
            backend.createAskUser(target, parsed, AskUserDeliveryMode.SynchronousCli)
        } catch (_: AgentNotFound) {
            rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        } catch (_: AgentCompleted) {
            rejectBusiness(BusinessErrorCode.AGENT_COMPLETED)
        }
        streamAskAnswerSegment(
            backend = backend,
            agentId = target,
            askId = created.askId,
            alreadyAnswered = created.answer?.response,
        )
    }

    streaming(
        "ask", "wait",
        summary = "Wait for an existing AskUser prompt to be answered and print its structured answer JSON.",
        usage = "[<ask-id>]",
        options = listOf(
            CliOption("--agent", "ID", "Target Agent ID (defaults to KODEX_AGENT_ID).", aliases = listOf("-a")),
            CliOption("--ask", "ID", "Existing AskUser ID to wait on."),
        ),
    ) { args ->
        val askOption = args.option("--ask")
        val rawAskId = if (askOption != null) {
            args.operands(0)
            askOption
        } else {
            args.operands(1)
            args.operand(0, "ask-id")
        }
        val target = agentOrDefaultTarget(args)
        val askId = parseStreamingAskId(rawAskId)
        if (backend.draining?.isCompleted == true) {
            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
        val existing = try {
            backend.findAskUser(target, askId)
        } catch (_: AgentNotFound) {
            rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        } ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)

        streamAskAnswerSegment(
            backend = backend,
            agentId = target,
            askId = askId,
            alreadyAnswered = existing.answer?.response,
        )
    }
}

private sealed interface AskWaitStep {
    data class Answered(val response: RequestUserInputResponse) : AskWaitStep
    data object Reconnect : AskWaitStep
}

private fun streamAskAnswerSegment(
    backend: CliAskWaitBackend,
    agentId: AgentId,
    askId: AskId,
    alreadyAnswered: RequestUserInputResponse?,
): CliResult.Stream = CliResult.Stream(
    flow {
        if (alreadyAnswered != null) {
            emit(CliStreamFrame.Stdout(CliJson.encodeToString(RequestUserInputResponse.serializer(), alreadyAnswered) + "\n"))
            emit(CliStreamFrame.Exit(0))
            return@flow
        }
        try {
            val step = coroutineScope {
                val waiter = async { backend.awaitAskAnswer(agentId, askId) }
                try {
                    select<AskWaitStep> {
                        waiter.onAwait { AskWaitStep.Answered(it) }
                        backend.draining?.onAwait { AskWaitStep.Reconnect }
                        onTimeout(backend.segmentLimit) { AskWaitStep.Reconnect }
                    }
                } finally {
                    waiter.cancel()
                }
            }
            when (step) {
                is AskWaitStep.Answered -> {
                    emit(
                        CliStreamFrame.Stdout(
                            CliJson.encodeToString(RequestUserInputResponse.serializer(), step.response) + "\n",
                        ),
                    )
                    emit(CliStreamFrame.Exit(0))
                }
                AskWaitStep.Reconnect -> {
                    emit(
                        CliStreamFrame.Reconnect(
                            resumeArgs = askWaitResumeArgs(agentId, askId),
                            remainingMs = null,
                        ),
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: BusinessRejected) {
            emit(CliStreamFrame.Stderr("${rejected.code.name}\n"))
            emit(CliStreamFrame.Exit(1))
        } catch (_: AgentNotFound) {
            emit(CliStreamFrame.Stderr("${BusinessErrorCode.AGENT_NOT_FOUND.name}\n"))
            emit(CliStreamFrame.Exit(1))
        } catch (_: Exception) {
            emit(CliStreamFrame.Stderr("${BusinessErrorCode.INTERNAL.name}\n"))
            emit(CliStreamFrame.Exit(1))
        }
    },
)

/** Creates a [CliAskWaitBackend] backed by the contract [EventRouter] and A-track ask operations. */
internal fun createCliAskWaitBackend(
    createAskUser: suspend (AgentId, RequestUserInputArgs, AskUserDeliveryMode) -> AskUserEntry,
    findAskUser: suspend (AgentId, AskId) -> AskUserEntry?,
    eventRouter: EventRouter,
    segmentLimit: Duration = DefaultCliAskWaitSegmentLimit,
    draining: Deferred<Unit>? = null,
    clock: Clock = Clock.System,
): CliAskWaitBackend = EventRouterCliAskWaitBackend(
    createAsk = createAskUser,
    findAsk = findAskUser,
    eventRouter = eventRouter,
    segmentLimit = segmentLimit,
    draining = draining,
    clock = clock,
)

/** Convenience adapter bridging [CliCoreBackend] + contract [EventRouter] to [CliAskWaitBackend] for T20 wiring. */
internal fun CliCoreBackend.asCliAskWaitBackend(
    eventRouter: EventRouter,
    segmentLimit: Duration = DefaultCliAskWaitSegmentLimit,
    draining: Deferred<Unit>? = null,
): CliAskWaitBackend = createCliAskWaitBackend(
    createAskUser = ::createAskUser,
    findAskUser = { agentId, askId -> listAskUsers(agentId).firstOrNull { it.askId == askId } },
    eventRouter = eventRouter,
    segmentLimit = segmentLimit,
    draining = draining,
    clock = clock,
)

/** Creates a [CliAskWaitBackend] backed directly by PostgreSQL [PostgresEventRouter] for T20 wiring. */
internal fun createPostgresCliAskWaitBackend(
    createAskUser: suspend (AgentId, RequestUserInputArgs, AskUserDeliveryMode) -> AskUserEntry,
    findAskUser: suspend (AgentId, AskId) -> AskUserEntry?,
    postgresEventRouter: PostgresEventRouter,
    notifications: EventRouterNotifications,
    segmentLimit: Duration = DefaultCliAskWaitSegmentLimit,
    draining: Deferred<Unit>? = null,
    clock: Clock = Clock.System,
): CliAskWaitBackend = createPostgresCliAskWaitBackend(
    createAskUser = createAskUser,
    findAskUser = findAskUser,
    postgresEventRouter = postgresEventRouter,
    withGroupSubscription = notifications::withSubscription,
    segmentLimit = segmentLimit,
    draining = draining,
    clock = clock,
)

internal fun createPostgresCliAskWaitBackend(
    createAskUser: suspend (AgentId, RequestUserInputArgs, AskUserDeliveryMode) -> AskUserEntry,
    findAskUser: suspend (AgentId, AskId) -> AskUserEntry?,
    postgresEventRouter: PostgresEventRouter,
    withGroupSubscription: suspend (UUID, suspend (ReceiveChannel<Unit>) -> RequestUserInputResponse) -> RequestUserInputResponse,
    segmentLimit: Duration = DefaultCliAskWaitSegmentLimit,
    draining: Deferred<Unit>? = null,
    clock: Clock = Clock.System,
): CliAskWaitBackend = PostgresEventRouterCliAskWaitBackend(
    createAsk = createAskUser,
    findAsk = findAskUser,
    router = postgresEventRouter,
    withGroupSubscription = withGroupSubscription,
    segmentLimit = segmentLimit,
    draining = draining,
    clock = clock,
)

private class EventRouterCliAskWaitBackend(
    private val createAsk: suspend (AgentId, RequestUserInputArgs, AskUserDeliveryMode) -> AskUserEntry,
    private val findAsk: suspend (AgentId, AskId) -> AskUserEntry?,
    private val eventRouter: EventRouter,
    override val segmentLimit: Duration,
    override val draining: Deferred<Unit>?,
    private val clock: Clock,
) : CliAskWaitBackend {
    override suspend fun createAskUser(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = createAsk(agentId, arguments, deliveryMode)

    override suspend fun findAskUser(agentId: AgentId, askId: AskId): AskUserEntry? = findAsk(agentId, askId)

    override suspend fun awaitAskAnswer(agentId: AgentId, askId: AskId): RequestUserInputResponse {
        val eventKey = cliAskUserAnsweredEventKey(agentId, askId)
        val groupId = UUID.randomUUID().toString()
        val initial = eventRouter.await(
            EventSelectionRequest(
                groupId = groupId,
                eventKeys = setOf(eventKey),
                timeoutAt = null,
                target = null,
                expiresAt = clock.now() + segmentLimit + AskWaitGroupRetentionGrace,
            ),
        )
        resolveSelectionOrNull(initial, agentId, askId)?.let { return it }
        // Recheck durable A-track after registering on EventRouter to close any write/subscribe window.
        val afterRegister = findAsk(agentId, askId) ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)
        afterRegister.answer?.response?.let { return it }

        return eventRouter.observe(groupId).mapNotNull { selection ->
            when (selection) {
                EventSelection.Pending -> null
                is EventSelection.Won.Event -> decodeAskResponsePayload(selection.payload)
                EventSelection.Won.Timeout, EventSelection.Cancelled, null -> recheckTerminalAsk(agentId, askId)
            }
        }.first()
    }

    private suspend fun resolveSelectionOrNull(
        selection: EventSelection,
        agentId: AgentId,
        askId: AskId,
    ): RequestUserInputResponse? = when (selection) {
        EventSelection.Pending -> null
        is EventSelection.Won.Event -> decodeAskResponsePayload(selection.payload)
        EventSelection.Won.Timeout, EventSelection.Cancelled -> recheckTerminalAsk(agentId, askId)
    }

    private suspend fun recheckTerminalAsk(agentId: AgentId, askId: AskId): RequestUserInputResponse {
        val current = findAsk(agentId, askId) ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)
        return current.answer?.response ?: rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH)
    }
}

private class PostgresEventRouterCliAskWaitBackend(
    private val createAsk: suspend (AgentId, RequestUserInputArgs, AskUserDeliveryMode) -> AskUserEntry,
    private val findAsk: suspend (AgentId, AskId) -> AskUserEntry?,
    private val router: PostgresEventRouter,
    private val withGroupSubscription: suspend (UUID, suspend (ReceiveChannel<Unit>) -> RequestUserInputResponse) -> RequestUserInputResponse,
    override val segmentLimit: Duration,
    override val draining: Deferred<Unit>?,
    private val clock: Clock,
) : CliAskWaitBackend {
    override suspend fun createAskUser(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = createAsk(agentId, arguments, deliveryMode)

    override suspend fun findAskUser(agentId: AgentId, askId: AskId): AskUserEntry? = findAsk(agentId, askId)

    override suspend fun awaitAskAnswer(agentId: AgentId, askId: AskId): RequestUserInputResponse {
        val eventKey = cliAskUserAnsweredEventKey(agentId, askId)
        val groupId = UUID.randomUUID()
        val initial = router.await(
            EventAwaitRequest(
                selectGroupId = groupId,
                eventKeys = listOf(eventKey),
                timeoutAt = null,
                expiresAt = clock.now() + segmentLimit + AskWaitGroupRetentionGrace,
            ),
        )
        when (initial) {
            is EventSelectResult.Won -> return decodeAskResponsePayload(initial.payload)
            EventSelectResult.Cancelled -> return recheckTerminalAsk(agentId, askId)
            EventSelectResult.Pending -> Unit
        }
        return withGroupSubscription(groupId) { changes ->
            while (true) {
                when (val state = router.read(groupId)) {
                    is EventSelectResult.Won -> return@withGroupSubscription decodeAskResponsePayload(state.payload)
                    EventSelectResult.Cancelled, null -> return@withGroupSubscription recheckTerminalAsk(agentId, askId)
                    EventSelectResult.Pending -> Unit
                }
                val durable = findAsk(agentId, askId) ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)
                durable.answer?.response?.let { return@withGroupSubscription it }
                val signal = changes.receiveCatching()
                if (signal.isClosed) {
                    signal.exceptionOrNull()?.let { throw it }
                    rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
    }

    private suspend fun recheckTerminalAsk(agentId: AgentId, askId: AskId): RequestUserInputResponse {
        val current = findAsk(agentId, askId) ?: rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND)
        return current.answer?.response ?: rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH)
    }
}

private fun decodeAskResponsePayload(payload: JsonElement): RequestUserInputResponse =
    AskPayloadJson.decodeFromJsonElement(RequestUserInputResponse.serializer(), payload)

private fun parseStreamingAskId(raw: String): AskId {
    val value = raw.toIntOrNull()?.takeIf { it > 0 } ?: cliUsage("ask-id must be a positive integer.")
    return AskId(value)
}
