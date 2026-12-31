@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessControlAcceptedStatus
import io.github.stream29.kodex.cli.contract.cliOperationSuccessOutput
import io.github.stream29.kodex.cli.contract.projectAcpEnvironmentsResult
import io.github.stream29.kodex.cli.contract.projectSessionArchiveResult
import io.github.stream29.kodex.cli.contract.projectTurnControlAcceptedResult
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.flow.first
import kotlin.uuid.Uuid

/**
 * Complete native CLI business command registry binding all 85 static [CliCommandId] entries
 * and dynamic MCP across the three representative leaves and the seven domain leaf batches.
 */
internal fun defaultCliBusinessLeafRegistry(): CliBusinessLeafRegistry =
    CliBusinessLeafRegistryBuilder().apply {
        registerInitialRepresentativeLeaves()
        registerResourcesLeaves()
        registerProvidersLeaves()
        registerMcpLeaves()
        registerSessionsLeaves()
        registerAgentsLeaves()
        registerWaitLeaves()
        registerToolsLeaves()
    }.buildComplete()

internal fun CliBusinessLeafRegistryBuilder.registerInitialRepresentativeLeaves() {
    // 1. acp envs -> G36 first frame + local projection (no extra live-lease RPC, no persistent subscription).
    command(CliCommandId.AcpEnvs) { context, _ ->
        context.operationPhase = "acp_envs"
        val environments = context.global.getEnvironmentsFlow().first()
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(result = projectAcpEnvironmentsResult(environments)),
        )
    }

    // 2. agent submit -> A57 (inline --message and --stdin converge to ContentItem.InputText;
    //    --file passes TurnControlRequests.RemoteFile for post-auth backend VFS evaluation).
    command(CliCommandId.AgentSubmit) { context, arguments ->
        val target = AgentId(checkNotNull(arguments.explicitAgentId) { "Missing validated Agent ID." })
        context.operationPhase = "submit"
        context.activeAgentId = target
        val resolved = context.resolveTextSlotForCommand(CliCommandId.AgentSubmit, arguments)
        val commandId = Uuid.generateV7().toString()
        val request = when (val slot = resolved.slot) {
            is CliResolvedTextSlot.InlineText -> {
                if (slot.text.isEmpty()) {
                    throw CliBusinessUsageException("Message text must not be empty.")
                }
                TurnControlRequests.Submit(
                    commandId = commandId,
                    content = listOf(ContentItem.InputText(slot.text)),
                )
            }
            is CliResolvedTextSlot.RemoteFileRef -> {
                if (slot.rawPath.isBlank() || '\u0000' in slot.rawPath) {
                    throw CliBusinessUsageException("Invalid --file path.")
                }
                TurnControlRequests.Submit(
                    commandId = commandId,
                    contentFile = TurnControlRequests.RemoteFile(
                        path = slot.rawPath,
                        callerCwd = context.workingDirectory?.takeIf { it.isNotBlank() && '\u0000' !in it },
                    ),
                    callerHint = context.callerHintOrNull?.let { hint ->
                        TurnControlRequests.CallerHint(
                            agentId = hint.agentId,
                            invocationId = hint.invocationId,
                        )
                    },
                )
            }
            CliResolvedTextSlot.Absent ->
                throw CliBusinessUsageException("Specify --message, --file, or --stdin.")
        }
        val accepted = context.agent.submit(agentId = target, request = request)
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(
                result = projectTurnControlAcceptedResult(target, accepted),
                statusCode = BusinessControlAcceptedStatus,
            ),
        )
    }

    // 3. session archive -> G118 (direct reuse preserving root_agent_id, lifecycle, changed).
    command(CliCommandId.SessionArchive) { context, arguments ->
        val rootId = AgentId(checkNotNull(arguments.explicitAgentId) { "Missing validated Agent ID." })
        context.operationPhase = "archive"
        context.activeRootAgentId = rootId
        val receipt = context.global.archiveSession(rootId)
        CliBusinessOutput.Rendered(
            cliOperationSuccessOutput(result = projectSessionArchiveResult(receipt)),
        )
    }
}
