package io.github.stream29.kodex.cli.server.streaming

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.server.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.server.core.*
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.tool.spawnterminal.publicScriptEventId
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import kotlin.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*

private val logger = KotlinLogging.logger {}

/** Bind the wait to collection by the HTTP writer. */
internal fun CliContext.waitStream(
    cancelOnDrain: Boolean = false,
    block: suspend () -> CliResult.Text,
): CliResult.Stream = CliResult.Stream(
    frames = flow {
        val result = try {
            val output = try {
                Result.success(block())
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Result.failure<CliResult.Text>(failure)
            }
            // The flow may have waited past a role change, token revocation or host exit.
            if (!identity.credential.verify()) rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
            output.getOrThrow()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val rejection = when (failure) {
                is AuthRejected -> failure.toBusinessRejected()
                is DynamicEventException -> BusinessRejected(failure.toBusinessRejected().code)
                is AgentNotActive -> BusinessRejected(BusinessErrorCode.AGENT_NOT_FOUND)
                is BackendStopping -> BusinessRejected(BusinessErrorCode.UNAVAILABLE)
                else -> failure.normalizeRejection() as? BusinessRejected
                    ?: BusinessRejected(failure.cliDomainBusinessErrorCodeOrNull() ?: run {
                        logger.warn(forLog(failure)) { "Wait service unavailable" }
                        BusinessErrorCode.UNAVAILABLE
                    })
            }
            // Only explicit business diagnostics belong in the terminal frame.
            cliBusinessFailure(rejection, describe = { "" })
        }
        emit(if (result.exitCode == 0) CliStreamFrame.TerminalResult(result.body, "", 0, CliResultKind.Raw)
            else CliStreamFrame.TerminalResult("", result.body, result.exitCode, CliResultKind.Raw))
    },
    cancelOnDrain = cancelOnDrain,
)

private fun EventOutcome.cliOutput(): CliResult.Text {
    val encoded = CliJson.encodeToJsonElement(EventOutcome.serializer(), this).jsonObject
    val publicEventId = when (this) {
        is EventOutcome.Occurred -> publicScriptEventId(eventId)
        is EventOutcome.TimedOut -> publicScriptEventId(eventId)
        is EventOutcome.Retired -> publicScriptEventId(eventId)
        is EventOutcome.DeliveryFailed -> null
    }
    val projected = if (publicEventId != null) {
        encoded + ("event_id" to JsonPrimitive(publicEventId))
    } else {
        encoded
    }
    if (this !is EventOutcome.Occurred) return cliJson(JsonObject(projected))
    val payload = publicPayloadElement().projectScriptExitPayloadIfKnown(eventId)
    return cliJson(JsonObject(projected - "payload_json" - "owner_agent_id" + ("payload" to payload)))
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

public fun CliHandlers.registerCliEventAwaitCommand(
    isAcpRunner: suspend (AgentId) -> Boolean?,
    awaitExternal: suspend (List<DynamicEventId>, Duration?) -> EventOutcome,
    awaitManaged: suspend (AgentId, List<DynamicEventId>, Duration, String?) -> EventOutcome?,
): Unit {
    command(CliCommandId.EventAwait) { args ->
        val ids = args.values("--event")
        val targets = ids.map { parseDynamicEventIdOrNull(it) ?: rejectBusiness(BusinessErrorCode.INVALID_EVENT_ID) }
        if (targets.distinct().size != targets.size) cliUsage("Specify each --event ID only once.")
        val timeout = args.requireParsed<ParsedStaticArgs.EventAwait>().timeout
        val managedAgent = args.target?.takeIf { agent ->
            isAcpRunner(agent)
                ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        }
        if (managedAgent == null) {
            if (ids.isEmpty()) cliUsage("External event await requires at least one --event ID.")
            waitStream { awaitExternal(targets, timeout).cliOutput() }
        } else {
            if (timeout == null) cliUsage("Managed ACP event await requires --timeout SEC.")
            val message = args.option("--message")
            waitStream { awaitManaged(managedAgent, targets, timeout, message)?.cliOutput() ?: CliResult.Text("") }
        }
    }
}
