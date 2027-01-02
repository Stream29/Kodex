package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessScope
import io.github.stream29.kodex.rpc.contract.http.BusinessScope.*
import io.github.stream29.kodex.rpc.contract.http.BusinessToken
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest

/** Scope is the target binding on the route, not an inference from its HTTP verb or name. */
private val BusinessScope.agentAction: AgentAction?
    get() = when (this) {
        Global, Access, Settings, Provider, OAuthTarget, OAuthAttempt, Environment, McpServer, AcpConfig -> null
        HistoryWindow -> AgentAction.History
        PersistentAgent, AgentInvocation, CurrentTurn, SessionRoot -> AgentAction.Control
        AgentConfiguration -> AgentAction.Configure
        SpawnSource, ForkSource -> AgentAction.Derive
        Ask -> AgentAction.Ask
        ScheduleRecord -> AgentAction.Schedule
        Subagents -> AgentAction.ListAgents
        AgentState -> AgentAction.Observe
        LiveAgent, ActiveOutput, PersonalCatalog, PersonalTabs,
        PersonalTurnErrors, PersonalSchedules -> AgentAction.Personal
        EnvironmentTerminal, TerminalList -> AgentAction.Terminal
        AgentSql -> AgentAction.Sql
        EventObserve -> AgentAction.Observe
        AgentMedia -> AgentAction.Media
    }

internal data class BusinessAccessBinding(val target: BusinessScope, val action: AgentAction?)

internal val businessAccessBindings: Map<String, BusinessAccessBinding> = BusinessRoutes.all.associate { route ->
    val fields = route.url.path + route.url.query
    check(route.scope.agentAction != null || fields.none {
        it.token == BusinessToken.AgentId || it.token == BusinessToken.AgentIdOrSelf ||
            it.token == BusinessToken.AskId || it.token == BusinessToken.TerminalRef
    }) { "Unclassified business target: ${route.id}" }
    route.id to BusinessAccessBinding(route.scope, route.scope.agentAction)
}.also { check(it.size == BusinessRoutes.all.size) { "Duplicate business operation ID" } }

internal suspend fun PostgresDatabase.reviewBusinessAccess(
    route: BusinessHttpRoute<*, *, *>, parameters: Any?, body: Any?,
) {
    val binding = businessAccessBindings.getValue(route.id)
    val action = binding.action ?: return
    val caller = originalAgentCaller()
    if (reviewAgentAccess(caller, action) == AgentScope.None) rejectBusiness(BusinessErrorCode.FORBIDDEN)
    if (binding.target == SpawnSource) {
        // SessionOperations validates the source and invocation together, returning the typed
        // InvalidSource result. A separate URL-style lookup would turn that result into a 404.
        check(body is SessionSpawnRequest || body is OrchestratedSpawnRequest)
        return
    }
    if (parameters is BusinessParameters.AgentOrSelf) {
        // Numeric targets are verified here; literal "self" is resolved to its real AgentId and
        // verified with requireAgentOwner(resolvedAgentId, action) inside the route handler.
        parameters.agentId.agentIdOrNull?.let { requireAgentOwner(it, action) }
        return
    }
    // Never turn a collection into N point reads. Schedules and terminals resolve their trusted
    // records in the service; the catalog filters tabs (including parents) in the read snapshot.
    requireBusinessTarget(parameters, action)
}
