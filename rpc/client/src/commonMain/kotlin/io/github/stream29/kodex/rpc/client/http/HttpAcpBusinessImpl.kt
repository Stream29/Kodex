package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEventPage
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.AcpSourceConfig
import io.github.stream29.kodex.acp.contract.AcpSubmitResult
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import io.github.stream29.kodex.rpc.contract.http.AcpBusinessRoutes as P
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as Param
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as Body
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull

public actual fun httpAcpBusiness(client: BusinessHttpClient): AcpBusiness = HttpAcpBusiness(client)

private class HttpAcpBusiness(
    private val http: BusinessHttpClient,
) : AcpBusiness {
    override fun streamCatalogNonce(): Flow<Long> = http.snapshots(P.streamCatalogNonce, Unit, Unit)

    override fun followText(textKey: String): Flow<String> = http.snapshots(P.followText, Param.AcpText(textKey), Unit)

    override suspend fun listEnvironments(): List<AcpEnvironmentSummary> =
        http.unary(P.listEnvironments, Unit, Unit)

    override suspend fun listConfigs(): List<AcpSourceConfig> =
        http.unary(P.listConfigs, Unit, Unit)

    override suspend fun upsertConfig(provider: AcpProvider, defaults: Map<String, String>): AcpSourceConfig =
        http.unary(P.upsertConfig, Unit, Body.UpsertAcpConfig(provider, defaults))

    override suspend fun listClientConfigs(): List<AcpClientConfig> =
        http.unary(P.listClientConfigs, Unit, Unit)

    override suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig =
        http.unary(P.upsertClientConfig, Unit, Body.UpsertAcpClientConfig(id, name, environmentId, command, args, defaults))

    override suspend fun deleteClientConfig(id: String): Boolean =
        http.unary(P.deleteClientConfig, Unit, Body.DeleteAcpClientConfig(id))

    override suspend fun probeClientConfigOptions(id: String, cwd: String?): AcpClientConfig =
        http.unary(P.probeClientConfigOptions, Unit, Body.ProbeAcpClientConfig(id, cwd))

    override suspend fun listSessions(
        environmentName: String?,
        includeArchived: Boolean,
    ): List<AcpSessionSummary> =
        http.unary(P.listSessions, Unit, Body.ListAcpSessions(environmentName, includeArchived))

    override suspend fun spawnSession(
        environmentName: String?,
        provider: AcpProvider,
        cwd: String,
        configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?,
    ): AcpSessionSummary = spawnSession(environmentName, provider, cwd, configOverrides, initialParts, clientConfigId = null)

    override suspend fun spawnSession(
        environmentName: String?,
        provider: AcpProvider,
        cwd: String,
        configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?,
        clientConfigId: String?,
    ): AcpSessionSummary =
        http.unary(
            P.spawnSession,
            Unit,
            Body.SpawnAcpSession(environmentName, provider, cwd, configOverrides, initialParts, clientConfigId),
        )

    override suspend fun getSession(sessionId: AcpSessionId): AcpSessionSummary =
        http.unary(P.getSession, Param.AcpSession(sessionId), Unit)

    override suspend fun readEvents(
        sessionId: AcpSessionId,
        afterSeq: Int?,
        beforeSeq: Int?,
        limit: Int,
        view: AcpReadView,
    ): AcpEventPage =
        http.unary(P.readEvents, Param.AcpSession(sessionId), Body.ReadAcpEvents(afterSeq, beforeSeq, limit, view))

    override suspend fun countCommitsIn(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
    ) = http.unary(P.countCommitsIn, Param.AcpSession(sessionId), Body.CountAcpCommits(fromInclusive, toInclusive, types))

    override suspend fun queryCommits(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
        direction: AcpCommitDirection, limit: Int,
    ) = http.unary(
        P.queryCommits, Param.AcpSession(sessionId), Body.QueryAcpCommits(fromInclusive, toInclusive, types, direction, limit),
    )

    override suspend fun createAcpAskUser(sessionId: AcpSessionId, args: AcpAskUserArgs, waitForAnswer: Boolean) =
        http.unary(P.createAcpAskUser, Param.AcpSession(sessionId), Body.CreateAcpAsk(args, waitForAnswer))

    override suspend fun submitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int, answers: AcpAskUserAnswer) =
        http.unary(P.submitAcpAskUserAnswer, Param.AcpAsk(sessionId, askId), Body.SubmitAcpAnswer(answers))

    override suspend fun awaitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int) =
        http.snapshots(P.awaitAcpAskUserAnswer, Param.AcpAsk(sessionId, askId), Unit).firstOrNull()
            ?: throw BusinessCallException(BusinessCallFailure.Unconfirmed)

    override fun streamSession(sessionId: AcpSessionId, afterSeq: Int?): Flow<AcpSessionStreamEvent> =
        http.snapshots(P.streamSession, Param.AcpSessionStream(sessionId, afterSeq ?: -1), Unit)

    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>): AcpSubmitResult =
        http.unary(P.submitPrompt, Param.AcpSession(sessionId), Body.SubmitAcpPrompt(parts))

    override suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>, commandId: String) =
        http.unary(P.submitPromptCommand, Param.AcpSession(sessionId), Body.SubmitAcpCommand(parts, commandId))

    override suspend fun getSubmitReceipt(sessionId: AcpSessionId, commandId: String) =
        http.unary(P.getSubmitReceipt, Param.AcpSubmitCommand(sessionId, commandId), Unit)

    override suspend fun getLatestHandoff(sessionId: AcpSessionId) =
        http.unary(P.getLatestHandoff, Param.AcpSession(sessionId), Unit)

    override suspend fun stopSession(sessionId: AcpSessionId) {
        http.unary(P.stopSession, Param.AcpSession(sessionId), Unit)
    }

    override suspend fun keepSessionAlive(sessionId: AcpSessionId) {
        http.unary(P.keepSessionAlive, Param.AcpSession(sessionId), Unit)
    }

    override suspend fun setSessionConfig(
        sessionId: AcpSessionId,
        configId: String,
        value: String,
    ): AcpSessionSummary =
        http.unary(P.setSessionConfig, Param.AcpSession(sessionId), Body.SetAcpConfigOption(configId, value))

    override suspend fun renameSession(sessionId: AcpSessionId, title: String): AcpSessionSummary =
        http.unary(P.renameSession, Param.AcpSession(sessionId), Body.RenameAcpSession(title))

    override suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): AcpSessionSummary =
        http.unary(P.setArchived, Param.AcpSession(sessionId), Body.ArchiveAcpSession(archived))

    override suspend fun deleteSession(sessionId: AcpSessionId): Boolean =
        http.unary(P.deleteSession, Param.AcpSession(sessionId), Unit)

    override suspend fun queryAcpSql(sql: String): AgentSqlQueryResult =
        http.unary(P.queryAcpSql, Unit, Body.QuerySql(sql))

    override suspend fun getAcpSqlSchema(): AgentSqlSchemaResult =
        http.unary(P.getAcpSqlSchema, Unit, Unit)
}
