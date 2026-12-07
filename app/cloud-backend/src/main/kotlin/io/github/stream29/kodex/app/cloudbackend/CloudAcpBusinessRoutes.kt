package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAskAlreadyAnswered
import io.github.stream29.kodex.acp.backend.AcpAskNotFound
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpSessionService
import io.github.stream29.kodex.acp.backend.AcpSqlQueryService
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.isAcpSubmitCommandId
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.rpc.contract.http.AcpBusinessRoutes as P
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow

internal fun CloudBusinessRoutes.registerAcpDomains(
    sessions: AcpSessionService,
    environments: AcpEnvironmentBridgeProvider,
    sql: AcpSqlQueryService?,
) {
    stream(P.streamCatalogNonce) { _, _ -> sessions.streamCatalogNonce() }
    stream(P.followText) { p, _ -> sessions.followActiveText(p.textKey) }
    unary(P.listEnvironments) { _, _ -> sessions.listEnvironments().filter { it.online } }
    unary(P.listConfigs) { _, _ -> sessions.listConfigs() }
    unary(P.upsertConfig) { _, input -> sessions.upsertConfig(input.provider, input.defaults) }
    unary(P.listClientConfigs) { _, _ -> sessions.listClientConfigs() }
    unary(P.upsertClientConfig) { _, input ->
        try {
            sessions.upsertClientConfig(input.id, input.name, input.environmentId, input.command, input.args, input.defaults)
        } catch (_: IllegalArgumentException) {
            rejectBusiness(INVALID_REQUEST)
        }
    }
    unary(P.deleteClientConfig) { _, input -> sessions.deleteClientConfig(input.id) }
    unary(P.probeClientConfigOptions) { _, input -> acpCommand { sessions.probeClientConfigOptions(input.id, input.cwd) } }
    unary(P.listSessions) { _, input -> sessions.listSessions(input.environmentName, input.includeArchived) }
    unary(P.spawnSession) { _, input ->
        if (input.cwd.isBlank()) rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
        val environmentName = input.environmentName
        val boundEnvironmentId = identity.boundEnvironmentId
        val targetId = when {
            environmentName != null -> environments.resolveEnvironmentByName(environmentName)?.environmentId
                ?: rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
            input.clientConfigId != null -> null
            boundEnvironmentId != null -> boundEnvironmentId.value
            else -> environments.listAcpEnvironments().singleOrNull { it.online && it.agyAcp }?.environmentId
                ?: rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
        }
        try {
            sessions.spawnSession(targetId, input.provider, input.cwd, input.configOverrides, input.initialParts, input.clientConfigId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
        } catch (_: IllegalStateException) {
            // An ACP request may already have reached the daemon.
            throw BusinessRejected(UNAVAILABLE)
        }
    }
    unary(P.getSession) { p, _ -> sessions.requireSummary(p.acpSessionId) }
    unary(P.readEvents) { p, input ->
        sessions.requireSummary(p.acpSessionId)
        if (input.limit !in 1..1000) rejectBusiness(INVALID_REQUEST)
        sessions.readEvents(p.acpSessionId, input.afterSeq, input.beforeSeq, input.limit, input.view)
    }
    unary(P.countCommitsIn) { p, input ->
        requireCommitRange(input.fromInclusive, input.toInclusive)
        acpCommand { sessions.countCommitsIn(p.acpSessionId, input.fromInclusive, input.toInclusive, input.types) }
    }
    unary(P.queryCommits) { p, input ->
        requireCommitRange(input.fromInclusive, input.toInclusive)
        if (input.limit !in 1..1000) rejectBusiness(INVALID_REQUEST)
        acpCommand {
            sessions.queryCommits(p.acpSessionId, input.fromInclusive, input.toInclusive, input.types, input.direction, input.limit)
        }
    }
    unary(P.createAcpAskUser) { p, input ->
        acpCommand { sessions.createAcpAskUser(p.acpSessionId, input.arguments, input.waitForAnswer) }
    }
    unary(P.submitAcpAskUserAnswer) { p, input ->
        acpCommand { sessions.submitAcpAskUserAnswer(p.acpSessionId, p.askId, input.answers) }
    }
    stream(P.awaitAcpAskUserAnswer) { p, _ ->
        sessions.requireSummary(p.acpSessionId)
        flow { emit(acpCommand { sessions.awaitAcpAskUserAnswer(p.acpSessionId, p.askId) }) }
    }
    stream(P.streamSession) { p, _ ->
        sessions.requireSummary(p.acpSessionId)
        sessions.streamSession(p.acpSessionId, p.afterSeq)
    }
    unary(P.submitPrompt) { p, input ->
        if (input.parts.isEmpty()) rejectBusiness(INVALID_REQUEST)
        acpCommand { sessions.submitPrompt(p.acpSessionId, input.parts) }
    }
    unary(P.submitPromptCommand) { p, input ->
        if (input.parts.isEmpty() || !isAcpSubmitCommandId(input.commandId)) rejectBusiness(INVALID_REQUEST)
        acpCommand { sessions.submitPrompt(p.acpSessionId, input.parts, input.commandId) }
    }
    unary(P.getSubmitReceipt) { p, _ ->
        acpCommand { sessions.getSubmitReceipt(p.acpSessionId, p.commandId) }
    }
    unary(P.getLatestHandoff) { p, _ ->
        acpCommand { sessions.getLatestHandoff(p.acpSessionId) }
    }
    unary(P.stopSession) { p, _ -> acpCommand { sessions.stopSession(p.acpSessionId) } }
    unary(P.keepSessionAlive) { p, _ -> acpCommand { sessions.keepSessionAlive(p.acpSessionId) } }
    unary(P.setSessionConfig) { p, input ->
        if (input.configId.isBlank()) rejectBusiness(INVALID_REQUEST)
        acpCommand { sessions.setConfigOption(p.acpSessionId, input.configId, input.value) }
        sessions.requireSummary(p.acpSessionId)
    }
    unary(P.renameSession) { p, input ->
        if (input.title.isBlank()) rejectBusiness(INVALID_REQUEST)
        acpCommand { sessions.renameSession(p.acpSessionId, input.title) }
    }
    unary(P.setArchived) { p, input -> acpCommand { sessions.setArchived(p.acpSessionId, input.archived) } }
    unary(P.deleteSession) { p, _ ->
        if (sessions.requireSummary(p.acpSessionId).state is AcpSessionStateValue.Running) rejectBusiness(TURN_BUSY)
        try {
            if (!sessions.deleteSession(p.acpSessionId)) rejectBusiness(SESSION_NOT_FOUND)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            rejectBusiness(TURN_BUSY)
        }
    }
    unary(P.queryAcpSql) { _, input -> runCloudAcpSql(sql, input.sql) }
    unary(P.getAcpSqlSchema) { _, _ -> CloudAcpSqlSchema }
}

private suspend fun AcpSessionService.requireSummary(id: AcpSessionId) =
    getSessionSummary(id) ?: rejectBusiness(SESSION_NOT_FOUND)

private fun requireCommitRange(fromInclusive: Int, toInclusive: Int) {
    if (fromInclusive < 0 || toInclusive < fromInclusive) rejectBusiness(INVALID_REQUEST)
}

private inline fun <T> acpCommand(block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: AcpAskNotFound) {
    rejectBusiness(ASK_NOT_FOUND)
} catch (_: AcpAskAlreadyAnswered) {
    rejectBusiness(ASK_ALREADY_ANSWERED)
} catch (_: NoSuchElementException) {
    rejectBusiness(SESSION_NOT_FOUND)
} catch (_: IllegalArgumentException) {
    rejectBusiness(INVALID_REQUEST)
} catch (_: IllegalStateException) {
    throw BusinessRejected(UNAVAILABLE)
}
