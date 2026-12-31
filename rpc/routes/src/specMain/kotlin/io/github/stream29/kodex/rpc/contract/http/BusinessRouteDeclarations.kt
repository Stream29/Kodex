package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.time.Duration

internal data class BusinessOperation(
    val family: BusinessFamily,
    val id: String,
    val businessMethod: String,
    val path: String,
    val scope: BusinessScope,
    val errors: Set<BusinessErrorCode>,
)

internal val noUrl = BusinessUrl(Unit.serializer())
private val agentField = BusinessUrlField("agentId", BusinessToken.AgentId)
internal val agentUrl = BusinessUrl(BusinessParameters.Agent.serializer(), path = listOf(agentField))
internal val agentOrSelfUrl = BusinessUrl(
    BusinessParameters.AgentOrSelf.serializer(),
    path = listOf(BusinessUrlField("agentId", BusinessToken.AgentIdOrSelf)),
)
internal val rootUrl = BusinessUrl(
    BusinessParameters.Root.serializer(), path = listOf(BusinessUrlField("rootAgentId", BusinessToken.AgentId)),
)
internal val askUrl = BusinessUrl(
    BusinessParameters.Ask.serializer(), path = listOf(agentField, BusinessUrlField("askId", BusinessToken.AskId)),
)
internal val attemptUrl = BusinessUrl(
    BusinessParameters.Attempt.serializer(), path = listOf(BusinessUrlField("ref", BusinessToken.Opaque128)),
)
internal val terminalUrl = BusinessUrl(
    BusinessParameters.Terminal.serializer(), path = listOf(BusinessUrlField("ref", BusinessToken.TerminalRef)),
)
internal val terminalFollowUrl = BusinessUrl(
    BusinessParameters.TerminalFollow.serializer(),
    path = listOf(BusinessUrlField("ref", BusinessToken.TerminalRef)),
    query = listOf(BusinessUrlField("offset", BusinessToken.ULong)),
)
internal val providerUrl = BusinessUrl(
    BusinessParameters.Provider.serializer(),
    path = listOf(BusinessUrlField("providerId", BusinessToken.ProviderId)),
)
internal val acpClientUrl = BusinessUrl(
    BusinessParameters.AcpClient.serializer(),
    path = listOf(BusinessUrlField("clientId", BusinessToken.ProviderId)),
)
internal val environmentUrl = BusinessUrl(
    BusinessParameters.Environment.serializer(),
    path = listOf(BusinessUrlField("environmentId", BusinessToken.EnvironmentId)),
)
internal fun <P, B, R> BusinessOperation.route(
    method: BusinessHttpMethod,
    url: BusinessUrl<P>,
    body: KSerializer<B>?,
    result: KSerializer<R>,
    response: BusinessHttpResponse,
    budget: BusinessBudget,
    wait: Duration = budget.wait,
    recovery: BusinessRecovery = budget.recovery,
    successStatus: Int = response.status,
): BusinessHttpRoute<P, B, R> = BusinessHttpRoute(
    family, id, method, path, url, body, result, response, businessMethod,
    scope, budget, wait, recovery, errors, successStatus,
)

internal fun <P, R> BusinessOperation.get(
    url: BusinessUrl<P>, result: KSerializer<R>, budget: BusinessBudget,
    response: BusinessHttpResponse = BusinessHttpResponse.Json, recovery: BusinessRecovery = budget.recovery,
): BusinessHttpRoute<P, Unit, R> = route(BusinessHttpMethod.GET, url, null, result, response, budget, recovery = recovery)

internal fun <R> BusinessOperation.get(result: KSerializer<R>, budget: BusinessBudget): BusinessHttpRoute<Unit, Unit, R> =
    get(noUrl, result, budget)

internal fun <P, B, R> BusinessOperation.post(
    url: BusinessUrl<P>, body: KSerializer<B>, result: KSerializer<R>, budget: BusinessBudget,
    wait: Duration = budget.wait, recovery: BusinessRecovery = budget.recovery,
    response: BusinessHttpResponse = BusinessHttpResponse.Json,
): BusinessHttpRoute<P, B, R> = route(BusinessHttpMethod.POST, url, body, result, response, budget, wait, recovery)

internal fun <B, R> BusinessOperation.post(
    body: KSerializer<B>, result: KSerializer<R>, budget: BusinessBudget,
    wait: Duration = budget.wait, response: BusinessHttpResponse = BusinessHttpResponse.Json,
): BusinessHttpRoute<Unit, B, R> = post(noUrl, body, result, budget, wait, response = response)

internal fun <P, R> BusinessOperation.post(
    url: BusinessUrl<P>, result: KSerializer<R>, budget: BusinessBudget,
): BusinessHttpRoute<P, Unit, R> = route(BusinessHttpMethod.POST, url, null, result, BusinessHttpResponse.Json, budget)

internal fun <P, B> BusinessOperation.command(
    url: BusinessUrl<P>, body: KSerializer<B>, budget: BusinessBudget,
): BusinessHttpRoute<P, B, Unit> = post(url, body, Unit.serializer(), budget, response = BusinessHttpResponse.NoContent)

internal fun <P> BusinessOperation.command(url: BusinessUrl<P>, budget: BusinessBudget): BusinessHttpRoute<P, Unit, Unit> =
    route(BusinessHttpMethod.POST, url, null, Unit.serializer(), BusinessHttpResponse.NoContent, budget)

internal fun <P, R> BusinessOperation.watch(
    url: BusinessUrl<P>, result: KSerializer<R>, recovery: BusinessRecovery = BusinessRecovery.RefreshSnapshot,
): BusinessHttpRoute<P, Unit, R> = get(url, result, BusinessBudget.S, BusinessHttpResponse.Snapshot, recovery)

internal fun <P, B, R> BusinessOperation.writeWait(
    url: BusinessUrl<P>,
    body: KSerializer<B>,
    result: KSerializer<R>,
    budget: BusinessBudget = BusinessBudget.S,
): BusinessHttpRoute<P, B, R> {
    require(budget == BusinessBudget.S || budget == BusinessBudget.SX) {
        "Write-wait route $id must use S or SX stream budget."
    }
    return route(
        BusinessHttpMethod.POST,
        url,
        body,
        result,
        BusinessHttpResponse.Snapshot,
        budget,
        wait = budget.wait,
        recovery = BusinessRecovery.NeverReplay,
    )
}

internal fun <B, R> BusinessOperation.writeWait(
    body: KSerializer<B>,
    result: KSerializer<R>,
    budget: BusinessBudget = BusinessBudget.S,
): BusinessHttpRoute<Unit, B, R> = writeWait(noUrl, body, result, budget)
