package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.openai.OpenAiErrorResponse
import io.github.stream29.kodex.openai.OpenAiResponseResultException
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.escapeOpenAiDiagnosticText
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.searchForCli
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.serialization.SerializationException

private const val WebSearchProviderPreferencesHint =
    "Check Settings > User > Shared settings > Provider preferences."

/**
 * Registers shared CLI dynamic-tool routes (`G163` web search) onto [CloudBusinessRoutes].
 *
 * `G163` is a `POST + Snapshot + NeverReplay` write-wait route (`SX`) served through
 * `CloudBusinessRoutes.unary` -> `serveWriteWait` with one-attempt command-nonce admission,
 * target `History` review prior to remote `commandsFile` evaluation, and uncertain-billing
 * (`BusinessEffect.Unknown`) propagation on upstream response failures.
 */
internal fun CloudBusinessRoutes.registerCliToolDomains(
    admission: CloudAdmission,
    database: PostgresDatabase,
    sessions: SessionOperations,
    repository: PostgresKodexSessionRepository,
    providers: ProviderManager,
    client: OpenAiClient,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    remoteFiles: CloudCliRemoteFileGateway? = null,
) {
    val fileGateway = remoteFiles ?: CloudCliRemoteFileGateway(environmentBridge, admission)

    unary(G.runWebSearch) { _, body ->
        withVerifiedAgentCaller {
            val targetAgent = body.agentId ?: resolveCallerHint(body.callerHint).agentId
            // Review target History access before evaluating any remote commandsFile.
            if (targetAgent != null) {
                database.requireAgentOwner(targetAgent, AgentAction.History)
            }

            val commands = body.commands ?: run {
                val rawJson = fileGateway.readText(this, checkNotNull(body.commandsFile), field = "commandsFile")
                decodeSearchCommands(rawJson)
            }
            validateSearchCommands(commands)

            globalOutcome {
                if (targetAgent == null) {
                    admission.run {
                        executeWebSearch(user, providers, client, commands, "global", BusinessErrorCode.UNAVAILABLE)
                    }
                } else {
                    sessions.withPersistedAgent(targetAgent, AgentAction.History) { record ->
                        val settings = repository.getAgentStorage(targetAgent)?.getSettingsAtOrNull(Long.MAX_VALUE)
                            ?: throw AgentNotFound()
                        val sessionId = settings.threadId.ifEmpty {
                            settings.firstWindowId.ifEmpty { "agent:${record.rootAgentId}" }
                        }
                        executeWebSearch(user, providers, client, commands, sessionId, BusinessErrorCode.PROVIDER_UNAVAILABLE)
                    }
                }
            }
        }
    }
}

private fun decodeSearchCommands(rawJson: String): SearchCommands = try {
    CliToolStrictJson.decodeFromString(SearchCommands.serializer(), rawJson)
} catch (failure: SerializationException) {
    rejectBusinessInput(
        BusinessInputRejectionReason.InvalidJsonPayload,
        field = "commandsFile",
        phase = "parse_commands",
        cause = failure,
    )
} catch (failure: IllegalArgumentException) {
    rejectBusinessInput(
        BusinessInputRejectionReason.InvalidJsonPayload,
        field = "commandsFile",
        phase = "parse_commands",
        cause = failure,
    )
}

private fun validateSearchCommands(commands: SearchCommands) {
    commands.searchQuery?.forEach { query ->
        val days = query.recency
        if (days != null && days < 0L) {
            rejectBusinessInput(
                BusinessInputRejectionReason.InvalidArguments,
                field = "recency",
                phase = "validate_commands",
            )
        }
    }
}

private suspend fun executeWebSearch(
    caller: UserContext,
    providers: ProviderManager,
    client: OpenAiClient,
    commands: SearchCommands,
    sessionId: String,
    code: BusinessErrorCode,
): SearchResponse {
    val route = providers.execution(caller).resolveWebSearchClient { detail ->
        throw BusinessRejected(code, BusinessEffect.NotApplied, message = detail)
    } ?: throw BusinessRejected(
        code = code,
        effect = BusinessEffect.NotApplied,
        message = "No usable Web Search provider was found. $WebSearchProviderPreferencesHint",
    )
    return try {
        client.searchForCli(commands, sessionId, route)
    } catch (failure: OpenAiResponseResultException) {
        val message = "Web search was requested, but processing and billing are uncertain."
        throw BusinessRejected(
            code = code,
            effect = BusinessEffect.Unknown,
            message = message,
            details = "$message ${failure.error.formatSearchDiagnostic()}",
        )
    }
}

private fun OpenAiErrorResponse.formatSearchDiagnostic(): String = buildList {
    val facts = diagnostic
    facts?.httpStatus?.let { add("HTTP $it") }
    fun field(name: String, vararg values: String?) {
        values.filterNotNull().distinct().forEach { add("$name=${escapeOpenAiDiagnosticText(it)}") }
    }
    field("requestId", facts?.requestId)
    field("oaiRequestId", facts?.oaiRequestId)
    field("cfRay", facts?.cfRay)
    field("code", error?.code, code, facts?.errorCode)
    field("type", error?.type, type, facts?.errorType)
    field("param", facts?.errorParam)
    field("message", error?.message, message, facts?.errorMessage)
    field("detail", detail)
}.joinToString("; ")
