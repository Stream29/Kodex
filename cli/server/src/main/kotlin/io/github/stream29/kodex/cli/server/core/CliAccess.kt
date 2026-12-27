package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.AgentAccessReviewer
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.cli.server.contract.ParsedStaticArgs
import io.github.stream29.kodex.cli.server.streaming.waitStream
import io.github.stream29.kodex.cli.usage.contract.CliCommandId
import io.github.stream29.kodex.cli.usage.contract.CliCommandId.*
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The result is an address, never an owner or a grant. The service checks the actual record. */
internal enum class CliTarget {
    Explicit, ExplicitOrHost, OptionalOrHost, ExplicitOrChildAsks, AskAddress, ParentFilter,
    Invocation, ImplicitEnvironment, TerminalHost, TerminalRecord, TerminalList, ScheduleRecord,
    EventSources, Collection, NonAgent;

    fun resolve(context: CliContext, args: CliArguments): AgentId? = when (this) {
        Explicit -> AgentId(checkNotNull(args.explicitAgentId))
        ExplicitOrHost -> (args.explicitAgentId ?: context.agentId)?.let(::AgentId)
            ?: cliUsage("Specify --agent or use an Agent execution context.")
        OptionalOrHost -> (args.explicitAgentId ?: context.agentId)?.let(::AgentId)
        // Null selects the authenticated Agent's pending child asks, not its own history.
        ExplicitOrChildAsks -> args.explicitAgentId?.let(::AgentId)
        AskAddress -> AgentId(args.requireParsed<ParsedStaticArgs.Ask>().address.agent)
        ParentFilter -> args.requireParsed<ParsedStaticArgs.AgentList>().parentAgentId?.let(::AgentId)
        Invocation -> context.agentId?.takeIf { context.invocationId != null }?.let(::AgentId)
        ImplicitEnvironment -> context.agentId?.takeIf { args.option("--env") == null }?.let(::AgentId)
        TerminalHost -> context.host?.agentId
        EventSources -> context.host?.takeIf { it.terminalId == null }?.agentId
        // A terminal reference (including a cursor) and a schedule ID are not proof of an Agent ID.
        TerminalRecord, TerminalList, ScheduleRecord, Collection, NonAgent -> null
    }
}

internal data class CliAccess(val action: AgentAction?, val target: CliTarget) {
    init {
        require((action == null) == (target == CliTarget.NonAgent))
    }

    suspend fun review(context: CliContext, reviewer: AgentAccessReviewer, agent: AgentId?): Boolean {
        if (action == null) return true
        if (agent == null && (target == CliTarget.OptionalOrHost || target == CliTarget.ImplicitEnvironment)) return true
        context.requiresAgentDeliveryCheck = true
        if (agent != null) return reviewer.review(agent, action) is AgentAccessDecision.Allowed
        if (reviewAgentAccess(originalAgentCaller(), action) == AgentScope.None) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        return true
    }
}

internal val nonAgentAccess: CliAccess = CliAccess(null, CliTarget.NonAgent)

/** Project a hidden address as the command's ordinary missing target, without opening its input. */
internal suspend fun CliContext.deniedAgentTarget(id: CliCommandId, agent: AgentId, args: CliArguments): CliResult {
    suspend fun missing(phase: String) = executeSessionAgentEnvelope(agentId = agent, initialPhase = phase) {
        throw AgentNotFound()
    }
    return when (id) {
        AgentList -> executeSessionAgentEnvelope(initialPhase = "list") {
            buildJsonObject { put("has_more", false); put("items", JsonArray(emptyList())) }
        }
        SessionDelete -> executeSessionAgentEnvelope(initialRootAgentId = agent, initialPhase = "delete") {
            buildJsonObject { put("root_agent_id", agent.value); put("deleted", false) }
        }
        SessionArchive, SessionUnarchive -> executeSessionAgentEnvelope(
            initialRootAgentId = agent, initialPhase = if (id == SessionArchive) "archive" else "unarchive",
        ) { throw SessionNotFound() }
        SessionRename -> executeSessionAgentEnvelope(initialRootAgentId = agent, initialPhase = "rename") {
            throw CliOperationRejected("target_not_found", "The target does not exist.")
        }
        AgentSpawn, SessionSpawn -> executeSessionAgentEnvelope(initialPhase = "spawn") {
            throw mapSessionSpawnRejection(SessionSpawnRejection.InvalidSource)
        }
        AgentRead -> missing("read")
        AgentStatus -> missing("status")
        AgentRename -> missing("rename")
        AgentConfigSet -> missing("preflight")
        AgentCommit -> missing("commit")
        AgentSubmit -> missing("submit")
        AgentResume -> missing("resume")
        AgentStop -> missing("stop")
        AgentThrow -> missing("throw")
        AgentFork -> missing("fork")
        AgentCompact -> missing("compact")
        AgentRevert -> missing("revert")
        AskAnswer -> missing("answer")
        AskWait -> waitStream { throw AgentNotFound() }
        AskCreate -> {
            if (!args.flag("--wait")) throw AgentNotFound()
            waitStream(cancelOnDrain = true) { throw AgentNotFound() }
        }
        else -> throw AgentNotFound()
    }
}

/** All ordinary handlers must pass this exhaustive classification at registration. */
internal fun CliCommandId.access(): CliAccess = when (this) {
    AgentRead, AgentStatus -> CliAccess(AgentAction.History, CliTarget.Explicit)
    AgentRename, SessionRename -> CliAccess(AgentAction.Configure, CliTarget.Explicit)
    AgentSubmit, AgentResume, AgentStop, AgentCompact, AgentRevert,
    SessionArchive, SessionUnarchive, SessionDelete -> CliAccess(AgentAction.Control, CliTarget.Explicit)
    AgentCommit -> CliAccess(AgentAction.Control, CliTarget.ExplicitOrHost)
    AgentThrow -> CliAccess(AgentAction.Control, CliTarget.Invocation)
    AgentConfigGet -> CliAccess(AgentAction.History, CliTarget.ExplicitOrHost)
    AgentConfigSet -> CliAccess(AgentAction.Configure, CliTarget.ExplicitOrHost)
    AgentSpawn, SessionSpawn -> CliAccess(AgentAction.Derive, CliTarget.Invocation)
    AgentFork -> CliAccess(AgentAction.Derive, CliTarget.Explicit)
    AgentList -> CliAccess(AgentAction.ListAgents, CliTarget.ParentFilter)
    SessionList -> CliAccess(AgentAction.Personal, CliTarget.Collection)
    AgentSql -> CliAccess(AgentAction.Sql, CliTarget.Collection)
    AskCreate -> CliAccess(AgentAction.Ask, CliTarget.ExplicitOrHost)
    AskList -> CliAccess(AgentAction.Ask, CliTarget.ExplicitOrChildAsks)
    AskGet, AskWait, AskAnswer -> CliAccess(AgentAction.Ask, CliTarget.AskAddress)
    ScheduleCreate, ScheduleList -> CliAccess(AgentAction.Schedule, CliTarget.ExplicitOrHost)
    ScheduleUpdate, ScheduleDelete -> CliAccess(AgentAction.Schedule, CliTarget.ScheduleRecord)
    EventAwait -> CliAccess(AgentAction.Observe, CliTarget.EventSources)
    Image -> CliAccess(AgentAction.Media, CliTarget.OptionalOrHost)
    Search -> CliAccess(AgentAction.History, CliTarget.OptionalOrHost)
    ShellList, ShellAdd, ShellUpdate, ShellRemove, ShellRefresh -> CliAccess(AgentAction.History, CliTarget.ImplicitEnvironment)
    TerminalSpawn -> CliAccess(AgentAction.Terminal, CliTarget.TerminalHost)
    TerminalList -> CliAccess(AgentAction.Terminal, CliTarget.TerminalList)
    TerminalDetails, TerminalRead, TerminalWrite, TerminalKill -> CliAccess(AgentAction.Terminal, CliTarget.TerminalRecord)
    AcpEnvs, AcpClientList, AcpClientAdd, AcpClientProbe, AcpClientUsage, AcpClientDelete, AcpClientTransferScope,
    EnvironmentList, EnvironmentConnect, EnvironmentRename, EnvironmentRemove, EnvironmentTransferScope,
    HookList, HookAdd, HookRemove, McpList, McpStatus, McpAdd, McpRemove, McpReconnect, McpEnable, McpDisable,
    McpLogout, McpLogin, McpTransferScope, ProviderList, ProviderAddCodexApi, ProviderAddDeepSeekResponses,
    ProviderAddGeminiInteractions, ProviderUpdate, ProviderDelete, ProviderTest, ProviderRouting, ProviderModelsList,
    ProviderModelsRefresh, ProviderLogin, ProviderTransferScope, SettingsGet, SettingsSet, ToolList -> nonAgentAccess
}
