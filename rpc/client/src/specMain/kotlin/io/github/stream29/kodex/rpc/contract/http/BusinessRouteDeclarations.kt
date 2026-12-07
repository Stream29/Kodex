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
    val legacy: String? = businessMethod,
    val requiresBearer: Boolean = false,
)

internal val noUrl = BusinessUrl(Unit.serializer())
private val agentField = BusinessUrlField("agentId", BusinessToken.AgentId)
internal val agentUrl = BusinessUrl(BusinessParameters.Agent.serializer(), path = listOf(agentField))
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
    BusinessParameters.Terminal.serializer(), path = listOf(BusinessUrlField("ref", BusinessToken.Opaque128)),
)
internal val terminalFollowUrl = BusinessUrl(
    BusinessParameters.TerminalFollow.serializer(),
    path = listOf(BusinessUrlField("ref", BusinessToken.Opaque128)),
    query = listOf(BusinessUrlField("offset", BusinessToken.ULong)),
)
internal val catalogUrl = BusinessUrl(
    BusinessParameters.Catalog.serializer(), query = listOf(BusinessUrlField("includeArchived", BusinessToken.Boolean)),
)
internal val outputUrl = BusinessUrl(
    BusinessParameters.Output.serializer(),
    path = listOf(agentField, BusinessUrlField("nonce", BusinessToken.Long), BusinessUrlField("textKey", BusinessToken.Opaque128)),
    query = listOf(BusinessUrlField("offset", BusinessToken.UInt)),
)
private val acpSessionField = BusinessUrlField("acpSessionId", BusinessToken.AcpSessionId)
internal val acpTextUrl = BusinessUrl(
    BusinessParameters.AcpText.serializer(), path = listOf(BusinessUrlField("textKey", BusinessToken.Opaque128)),
)
internal val acpSessionUrl = BusinessUrl(BusinessParameters.AcpSession.serializer(), path = listOf(acpSessionField))
internal val acpSubmitCommandUrl = BusinessUrl(
    BusinessParameters.AcpSubmitCommand.serializer(),
    path = listOf(acpSessionField, BusinessUrlField("commandId", BusinessToken.AcpSubmitCommandId)),
)
internal val acpAskUrl = BusinessUrl(
    BusinessParameters.AcpAsk.serializer(),
    path = listOf(acpSessionField, BusinessUrlField("askId", BusinessToken.AskId)),
)
internal val acpSessionStreamUrl = BusinessUrl(
    BusinessParameters.AcpSessionStream.serializer(),
    path = listOf(acpSessionField),
    query = listOf(BusinessUrlField("afterSeq", BusinessToken.Int)),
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
): BusinessHttpRoute<P, B, R> = BusinessHttpRoute(
    family, id, method, path, url, body, result, response, businessMethod, legacy,
    scope, requiresBearer, budget, wait, recovery, errors,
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
