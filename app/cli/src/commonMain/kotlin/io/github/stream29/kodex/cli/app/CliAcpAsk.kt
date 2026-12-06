package io.github.stream29.kodex.cli.app

import com.github.ajalt.clikt.core.UsageError
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserSnapshot
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.serialization.SerializationException

internal fun resolveAcpAskTarget(
    explicitAgent: AgentId?,
    explicitSession: AcpSessionId?,
    env: (String) -> String?,
): AcpSessionId? {
    if (explicitAgent != null) return null
    return explicitSession ?: env(KodexAcpSessionIdEnvironmentVariable)?.trim()?.takeIf { it.isNotEmpty() }
        ?.let(::parseAcpSessionEnvironmentId)
}

internal fun validateAskInput(command: KodexLeafCommand, env: (String) -> String?) {
    val acpSessionId = try {
        when (command) {
            is AskTargetCommand -> resolveAcpAskTarget(command.agent.agentId, command.acpSessionId, env)
            is AskAnswerCommand -> resolveAcpAskTarget(command.agentId, command.acpSessionId, env)
            else -> return
        }
    } catch (invalid: IllegalStateException) {
        throw UsageError(invalid.message ?: "Invalid ACP session ID.")
    }

    when (command) {
        is AskCreateCommand -> {
            if (command.waitForAnswer && acpSessionId == null) {
                throw UsageError("--wait requires an ACP session.", paramName = "--wait")
            }
            // Keep schema errors from inline JSON in the usage boundary, before opening a client.
            val inline = (command.arguments as? CliPayloadInput.Inline)?.value ?: return
            try {
                if (acpSessionId == null) CliToolJson.decodeFromJsonElement(RequestUserInputArgs.serializer(), inline)
                else AcpContractJson.decodeFromJsonElement(AcpAskUserArgs.serializer(), inline)
            } catch (_: SerializationException) {
                throw UsageError("Expected a valid question JSON object.", paramName = "--json")
            }
        }
        is AskAnswerCommand -> {
            if (command.agentId == null && acpSessionId == null) {
                throw UsageError("Specify --agent <id> for a built-in Agent or --acp-session <id> for an ACP session.")
            }
        }
        else -> Unit
    }
}

internal suspend fun AcpBusiness.readAcpAskUsers(sessionId: AcpSessionId): List<AcpAskUserEntry> {
    val commit = queryCommits(
        sessionId,
        fromInclusive = 0,
        toInclusive = Int.MAX_VALUE,
        types = setOf(AcpCommitType.AskUserSnapshot),
        direction = AcpCommitDirection.Desc,
        limit = 1,
    ).records.lastOrNull() ?: return emptyList()
    return AcpContractJson.decodeFromString(AcpAskUserSnapshot.serializer(), commit.payloadJson).entries
}
