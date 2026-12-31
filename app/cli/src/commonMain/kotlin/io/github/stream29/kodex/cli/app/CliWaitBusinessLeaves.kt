package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.cli.contract.CliArguments
import io.github.stream29.kodex.cli.contract.CliAskAddress
import io.github.stream29.kodex.cli.contract.CliJson
import io.github.stream29.kodex.cli.contract.CliRenderedOutput
import io.github.stream29.kodex.cli.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.contract.cliBusinessFailureOutput
import io.github.stream29.kodex.cli.contract.cliJsonOutput
import io.github.stream29.kodex.cli.contract.cliOperationBusinessFailureOutput
import io.github.stream29.kodex.cli.contract.cliOperationItemsOutput
import io.github.stream29.kodex.cli.contract.cliOperationSuccessOutput
import io.github.stream29.kodex.cli.contract.projectAskUserEntryJson
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.parseDynamicEventIdOrNull
import io.github.stream29.kodex.eventbus.contract.publicPayloadElement
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.AwaitEventWaitResult
import io.github.stream29.kodex.rpc.models.AwaitEventsRequest
import io.github.stream29.kodex.rpc.models.CreateAskUserRequest
import io.github.stream29.kodex.rpc.models.ListAskUsersQuery
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.publicScriptEventId
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Registers the six Wait domain native CLI business leaves (`ask create`, `ask list`, `ask get`,
 * `ask answer`, `ask wait`, `event await`) strictly over shared `AgentBusiness` / `GlobalBusiness`
 * ports without modifying the central registry or falling back to legacy `POST /api/cli`.
 */
internal fun CliBusinessLeafRegistryBuilder.registerWaitLeaves() {
    // 1. ask create -> A78 (async SteerTurn) or A79 (synchronous --wait over POST + Snapshot + NeverReplay).
    command(CliCommandId.AskCreate) { context, arguments ->
        val wait = arguments.flag("--wait")
        val explicitAgentId = arguments.explicitAgentId?.let(::AgentId)
        context.operationPhase = "ask_create"
        val resolved = context.resolveTextSlotForCommand(CliCommandId.AskCreate, arguments)
        val request = when (val slot = resolved.slot) {
            is CliResolvedTextSlot.InlineText -> CreateAskUserRequest(
                arguments = decodeStrictCliJsonObject(
                    rawText = slot.text,
                    deserializer = RequestUserInputArgs.serializer(),
                    invalidObjectMessage = "Invalid AskUser question JSON.",
                ),
                argumentsFile = null,
                agentId = explicitAgentId,
                callerHint = context.callerHintOrNull,
            )
            is CliResolvedTextSlot.RemoteFileRef -> CreateAskUserRequest(
                arguments = null,
                argumentsFile = context.requireRemoteFileRef(slot.rawPath),
                agentId = explicitAgentId,
                callerHint = context.callerHintOrNull,
            )
            CliResolvedTextSlot.Absent ->
                throw CliBusinessUsageException("Specify --json, --file, or --stdin.")
        }
        if (wait) {
            val response = context.agent.createAskAndWait(request)
            CliBusinessOutput.Rendered(
                cliJsonOutput(RequestUserInputResponse.serializer(), response),
            )
        } else {
            val receipt = context.agent.createAskUser(request)
            CliBusinessOutput.Rendered(
                cliOperationSuccessOutput(
                    result = projectAskUserEntryJson(receipt.agentId, receipt.entry, receipt.revertClock),
                ),
            )
        }
    }

    // 2. ask list -> A81 (omitted --agent keeps agentId = null for pending direct-child asks).
    command(CliCommandId.AskList) { context, arguments ->
        context.operationPhase = "ask_list"
        val explicitAgentId = arguments.explicitAgentId?.let(::AgentId)
        val receipts = context.agent.listAskUsers(
            ListAskUsersQuery(
                agentId = explicitAgentId,
                callerHint = context.callerHintOrNull,
            ),
        )
        CliBusinessOutput.Rendered(
            cliOperationItemsOutput(
                items = JsonArray(
                    receipts.map { receipt ->
                        projectAskUserEntryJson(receipt.agentId, receipt.entry, receipt.revertClock)
                    },
                ),
            ),
        )
    }

    // 3. ask get -> A80 (reads one question at the current revert clock; null projects to ASK_UNAVAILABLE).
    command(CliCommandId.AskGet) { context, arguments ->
        val address = arguments.requireAskAddress(CliCommandId.AskGet)
        val target = AgentId(address.agent)
        val askId = AskId(address.local)
        context.operationPhase = "ask_get"
        val receipt = context.agent.readAskUser(target, askId)
        if (receipt == null) {
            CliBusinessOutput.Rendered(
                cliOperationBusinessFailureOutput(
                    code = BusinessErrorCode.ASK_UNAVAILABLE,
                    phase = "ask_get",
                    message = "Question unavailable.",
                    outcome = CliOperationOutcome.Rejected,
                ),
            )
        } else {
            CliBusinessOutput.Rendered(
                cliOperationSuccessOutput(
                    result = projectAskUserEntryJson(receipt.agentId, receipt.entry, receipt.revertClock),
                ),
            )
        }
    }

    // 4. ask answer -> A58 (independent write-lock first-answer with useCurrentRevertClock = true).
    command(CliCommandId.AskAnswer) { context, arguments ->
        val address = arguments.requireAskAddress(CliCommandId.AskAnswer)
        val target = AgentId(address.agent)
        val askId = AskId(address.local)
        context.operationPhase = "answer"
        context.activeAgentId = target
        val resolved = context.resolveTextSlotForCommand(CliCommandId.AskAnswer, arguments)
        val request = when (val slot = resolved.slot) {
            is CliResolvedTextSlot.InlineText -> BusinessRequests.SubmitAnswer(
                expectedRevertClock = null,
                response = decodeStrictCliJsonObject(
                    rawText = slot.text,
                    deserializer = RequestUserInputResponse.serializer(),
                    invalidObjectMessage = "Invalid AskUser answer JSON.",
                ),
                useCurrentRevertClock = true,
                responseFile = null,
                callerHint = context.callerHintOrNull,
            )
            is CliResolvedTextSlot.RemoteFileRef -> BusinessRequests.SubmitAnswer(
                expectedRevertClock = null,
                response = null,
                useCurrentRevertClock = true,
                responseFile = context.requireRemoteFileRef(slot.rawPath),
                callerHint = context.callerHintOrNull,
            )
            CliResolvedTextSlot.Absent ->
                throw CliBusinessUsageException("Specify --json, --file, or --stdin.")
        }
        val answered = context.agent.submitAskUserAnswer(target, askId, request)
        val resolvedRevertClock = answered.answer?.resolvedRevertClock
            ?: throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                StatelessAgentRoutes.submitAskUserAnswer.id,
                "Answered ask receipt omitted resolved_revert_clock.",
            )
        val entry = projectAskUserEntryJson(target, answered, resolvedRevertClock)
        val result = buildJsonObject {
            put("agent_id", target.value)
            put("ask_id", entry.getValue("ask_id"))
            put("resolved_revert_clock", entry.getValue("revert_clock"))
            put("resolved_event_id", entry.getValue("resolved_event_id"))
            put("entry", entry)
        }
        CliBusinessOutput.Rendered(cliOperationSuccessOutput(result = result))
    }

    // 5. ask wait -> A82 (read-only FiniteStream single-value observer; never withdraws on disconnect).
    command(CliCommandId.AskWait) { context, arguments ->
        val address = arguments.requireAskAddress(CliCommandId.AskWait)
        val target = AgentId(address.agent)
        val askId = AskId(address.local)
        context.operationPhase = "ask_wait"
        context.activeAgentId = target
        val response = context.agent.awaitAskUserAnswer(target, askId).firstOrNull()
            ?: throw BusinessCallException(
                BusinessCallFailure.Transient,
                AgentBusinessRoutes.awaitAskUserAnswer.id,
                "Ask user answer stream ended before delivering an answer.",
            )
        CliBusinessOutput.Rendered(
            cliJsonOutput(RequestUserInputResponse.serializer(), response),
        )
    }

    // 6. event await -> G166 (read-only FiniteStream single-value observer; premature EOF fails, TurnEnded prints empty body).
    command(CliCommandId.EventAwait) { context, arguments ->
        context.operationPhase = "event_await"
        val parsed = arguments.requireEventAwaitArgs()
        val timeoutSeconds = parsed.timeout?.inWholeSeconds
        if (timeoutSeconds != null && timeoutSeconds <= 0L) {
            throw CliBusinessUsageException("--timeout must be a positive, finite integer number of seconds.")
        }
        val eventIds = arguments.values("--event")
        val preflightFailure = validateUnconstructibleEventIdsOrNull(eventIds)
        if (preflightFailure != null) {
            CliBusinessOutput.Rendered(preflightFailure)
        } else {
            val request = AwaitEventsRequest(
                eventIds = eventIds,
                timeoutSeconds = timeoutSeconds,
                message = arguments.option("--message"),
                callerHint = context.callerHintOrNull,
            )
            val waitResult = context.global.awaitEvents(request).firstOrNull()
                ?: throw BusinessCallException(
                    BusinessCallFailure.Transient,
                    GlobalBusinessRoutes.awaitEvents.id,
                    "Event await stream ended before delivering a result.",
                )
            val rendered = when (waitResult) {
                is AwaitEventWaitResult.Outcome -> projectEventOutcomeOutput(waitResult.outcome)
                AwaitEventWaitResult.TurnEnded -> CliRenderedOutput(
                    body = "",
                    exitCode = 0,
                    resultKind = CliResultKind.Raw,
                )
            }
            CliBusinessOutput.Rendered(rendered)
        }
    }
}

private fun CliArguments.requireAskAddress(commandId: CliCommandId): CliAskAddress =
    (parsed as? ParsedStaticArgs.Ask)?.address
        ?: error("Expected parsed Ask address for ${commandId.name}.")

private fun CliArguments.requireEventAwaitArgs(): ParsedStaticArgs.EventAwait =
    parsed as? ParsedStaticArgs.EventAwait
        ?: error("Expected parsed EventAwait arguments.")

private fun CliBusinessLeafContext.requireRemoteFileRef(rawPath: String): RemoteFileRef {
    if (rawPath.isBlank() || '\u0000' in rawPath) {
        throw CliBusinessUsageException("Invalid --file path.")
    }
    return remoteFileRef(rawPath)
}

/**
 * Parses and strictly decodes a JSON object from inline `--json` or `--stdin` text without echoing
 * raw input values or secrets in diagnostics.
 */
private fun <T> decodeStrictCliJsonObject(
    rawText: String,
    deserializer: DeserializationStrategy<T>,
    invalidObjectMessage: String,
): T {
    val element = try {
        CliJson.parseToJsonElement(rawText)
    } catch (_: IllegalArgumentException) {
        throw CliBusinessUsageException("Expected valid JSON input.")
    }
    val obj = element as? JsonObject
        ?: throw CliBusinessUsageException("Expected a JSON object.")
    return try {
        CliJson.decodeFromJsonElement(deserializer, obj)
    } catch (_: IllegalArgumentException) {
        throw CliBusinessUsageException(invalidObjectMessage)
    }
}

/**
 * Handles `--event` inputs that cannot cross [AwaitEventsRequest]'s constructor invariants (blank
 * entries or exact duplicate strings) while preserving original `CliEventAwaitCommand` precedence:
 * `INVALID_EVENT_ID` (exit 1) before duplicate usage error (exit 2). Constructible inputs go to
 * `G166` so authentication, `EventObserve` authorization, and protocol checks run first.
 */
private fun validateUnconstructibleEventIdsOrNull(eventIds: List<String>): CliRenderedOutput? {
    if (eventIds.none(String::isBlank) && eventIds.distinct().size == eventIds.size) return null
    val targets = eventIds.map { raw ->
        parseDynamicEventIdOrNull(raw)
            ?: return cliBusinessFailureOutput(BusinessErrorCode.INVALID_EVENT_ID)
    }
    if (targets.distinct().size != targets.size) {
        throw CliBusinessUsageException("Specify each --event ID only once.")
    }
    return null
}

private fun projectEventOutcomeOutput(outcome: EventOutcome): CliRenderedOutput {
    val encoded = CliJson.encodeToJsonElement(EventOutcome.serializer(), outcome).jsonObject
    val publicEventId = when (outcome) {
        is EventOutcome.Occurred -> publicScriptEventId(outcome.eventId)
        is EventOutcome.TimedOut -> publicScriptEventId(outcome.eventId)
        is EventOutcome.Retired -> publicScriptEventId(outcome.eventId)
        is EventOutcome.DeliveryFailed -> null
    }
    val projected = if (publicEventId != null) {
        encoded + ("event_id" to JsonPrimitive(publicEventId))
    } else {
        encoded
    }
    if (outcome !is EventOutcome.Occurred) return cliJsonOutput(JsonObject(projected))
    val payload = try {
        outcome.publicPayloadElement()
    } catch (failure: IllegalArgumentException) {
        throw BusinessCallException(
            BusinessCallFailure.Unconfirmed,
            GlobalBusinessRoutes.awaitEvents.id,
            "Event await payload was not valid JSON.",
            failure,
        )
    }.projectScriptExitPayloadIfKnown(outcome.eventId)
    return cliJsonOutput(JsonObject(projected - "payload_json" - "owner_agent_id" + ("payload" to payload)))
}

private fun JsonElement.projectScriptExitPayloadIfKnown(eventId: String): JsonElement {
    if (parseDynamicEventIdOrNull(eventId) !is DynamicEventId.Exited) return this
    val obj = this as? JsonObject ?: return this
    val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (type != "terminal_exited") return this
    return buildJsonObject {
        for ((key, value) in obj) {
            when (key) {
                "type" -> put("type", JsonPrimitive("script_run_exited"))
                "terminal_id" -> if ("run_id" !in obj) put("run_id", value) else put(key, value)
                "command" -> if ("script" !in obj) put("script", value) else put(key, value)
                else -> put(key, value)
            }
        }
    }
}
