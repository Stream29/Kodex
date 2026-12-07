package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpCommitPage
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEventPage
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.AcpSourceConfig
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpSubmitResult
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer

/** Parallel ACP business routes, decoupled from built-in Agent routes. */
public object AcpBusinessRoutes {
    private val envList = ListSerializer(AcpEnvironmentSummary.serializer())
    private val configList = ListSerializer(AcpSourceConfig.serializer())
    private val sessionList = ListSerializer(AcpSessionSummary.serializer())

    private fun acp(
        id: String,
        businessMethod: String,
        path: String,
        scope: BusinessScope = BusinessScope.AcpSession,
        requiresBearer: Boolean = false,
        vararg errors: BusinessErrorCode,
    ) = BusinessOperation(
        family = BusinessFamily.Acp,
        id = id,
        businessMethod = businessMethod,
        path = path,
        scope = scope,
        requiresBearer = requiresBearer,
        errors = errors.toSet(),
        legacy = null,
    )

    public val listEnvironments: BusinessHttpRoute<Unit, Unit, List<AcpEnvironmentSummary>> =
        acp("P01", "listEnvironments", "/acp/environments", scope = BusinessScope.Environment)
            .get(envList, BusinessBudget.Q)

    public val listConfigs: BusinessHttpRoute<Unit, Unit, List<AcpSourceConfig>> =
        acp("P02", "listConfigs", "/acp/configs", scope = BusinessScope.AcpConfig)
            .get(configList, BusinessBudget.Q)

    public val upsertConfig: BusinessHttpRoute<Unit, BusinessRequests.UpsertAcpConfig, AcpSourceConfig> =
        acp("P03", "upsertConfig", "/acp/configs", scope = BusinessScope.AcpConfig, errors = arrayOf(BusinessErrorCode.INVALID_REQUEST))
            .post(BusinessRequests.UpsertAcpConfig.serializer(), AcpSourceConfig.serializer(), BusinessBudget.W)

    public val listSessions: BusinessHttpRoute<Unit, BusinessRequests.ListAcpSessions, List<AcpSessionSummary>> =
        acp("P04", "listSessions", "/acp/sessions/list")
            .post(BusinessRequests.ListAcpSessions.serializer(), sessionList, BusinessBudget.Q)

    public val spawnSession: BusinessHttpRoute<Unit, BusinessRequests.SpawnAcpSession, AcpSessionSummary> =
        acp(
            "P05",
            "spawnSession",
            "/acp/sessions",
            errors = arrayOf(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, BusinessErrorCode.UNAVAILABLE),
        ).post(BusinessRequests.SpawnAcpSession.serializer(), AcpSessionSummary.serializer(), BusinessBudget.W)

    public val getSession: BusinessHttpRoute<BusinessParameters.AcpSession, Unit, AcpSessionSummary> =
        acp("P06", "getSession", "/acp/sessions/{acpSessionId}", errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND))
            .get(acpSessionUrl, AcpSessionSummary.serializer(), BusinessBudget.Q)

    public val readEvents: BusinessHttpRoute<BusinessParameters.AcpSession, BusinessRequests.ReadAcpEvents, AcpEventPage> =
        acp("P07", "readEvents", "/acp/sessions/{acpSessionId}/events", errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND))
            .post(acpSessionUrl, BusinessRequests.ReadAcpEvents.serializer(), AcpEventPage.serializer(), BusinessBudget.QX)

    public val streamSession: BusinessHttpRoute<BusinessParameters.AcpSessionStream, Unit, AcpSessionStreamEvent> =
        acp("P08", "streamSession", "/acp/sessions/{acpSessionId}/events/stream", errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND))
            .watch(acpSessionStreamUrl, AcpSessionStreamEvent.serializer())

    public val submitPrompt: BusinessHttpRoute<BusinessParameters.AcpSession, BusinessRequests.SubmitAcpPrompt, AcpSubmitResult> =
        acp(
            "P09",
            "submitPrompt",
            "/acp/sessions/{acpSessionId}/prompts",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.UNAVAILABLE, BusinessErrorCode.INVALID_REQUEST),
        ).post(acpSessionUrl, BusinessRequests.SubmitAcpPrompt.serializer(), AcpSubmitResult.serializer(), BusinessBudget.WX)

    public val stopSession: BusinessHttpRoute<BusinessParameters.AcpSession, Unit, Unit> =
        acp("P10", "stopSession", "/acp/sessions/{acpSessionId}/stop", errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND))
            .command(acpSessionUrl, BusinessBudget.W)

    public val setSessionConfig: BusinessHttpRoute<BusinessParameters.AcpSession, BusinessRequests.SetAcpConfigOption, AcpSessionSummary> =
        acp(
            "P11",
            "setSessionConfig",
            "/acp/sessions/{acpSessionId}/config",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAVAILABLE),
        ).post(acpSessionUrl, BusinessRequests.SetAcpConfigOption.serializer(), AcpSessionSummary.serializer(), BusinessBudget.W)

    public val renameSession: BusinessHttpRoute<BusinessParameters.AcpSession, BusinessRequests.RenameAcpSession, AcpSessionSummary> =
        acp(
            "P12",
            "renameSession",
            "/acp/sessions/{acpSessionId}/rename",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.INVALID_REQUEST),
        ).post(acpSessionUrl, BusinessRequests.RenameAcpSession.serializer(), AcpSessionSummary.serializer(), BusinessBudget.W)

    public val setArchived: BusinessHttpRoute<BusinessParameters.AcpSession, BusinessRequests.ArchiveAcpSession, AcpSessionSummary> =
        acp("P13", "setArchived", "/acp/sessions/{acpSessionId}/archive", errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND))
            .post(acpSessionUrl, BusinessRequests.ArchiveAcpSession.serializer(), AcpSessionSummary.serializer(), BusinessBudget.W)

    public val deleteSession: BusinessHttpRoute<BusinessParameters.AcpSession, Unit, Boolean> =
        acp(
            "P14",
            "deleteSession",
            "/acp/sessions/{acpSessionId}/delete",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.TURN_BUSY),
        ).post(acpSessionUrl, Boolean.serializer(), BusinessBudget.W)

    public val queryAcpSql: BusinessHttpRoute<Unit, BusinessRequests.QuerySql, AgentSqlQueryResult> =
        acp(
            "P15",
            "queryAcpSql",
            "/acp/sql/query",
            requiresBearer = true,
            errors = arrayOf(BusinessErrorCode.INVALID_REQUEST),
        ).post(
            BusinessRequests.QuerySql.serializer(),
            AgentSqlQueryResult.serializer(),
            BusinessBudget.QS,
            response = BusinessHttpResponse.SqlJson,
        )

    public val getAcpSqlSchema: BusinessHttpRoute<Unit, Unit, AgentSqlSchemaResult> =
        acp(
            "P16",
            "getAcpSqlSchema",
            "/acp/sql/schema",
            requiresBearer = true,
        ).get(AgentSqlSchemaResult.serializer(), BusinessBudget.QS)

    public val listClientConfigs: BusinessHttpRoute<Unit, Unit, List<AcpClientConfig>> =
        acp("P17", "listClientConfigs", "/acp/clients", scope = BusinessScope.AcpConfig)
            .get(ListSerializer(AcpClientConfig.serializer()), BusinessBudget.QX)

    public val upsertClientConfig: BusinessHttpRoute<Unit, BusinessRequests.UpsertAcpClientConfig, AcpClientConfig> =
        acp(
            "P18", "upsertClientConfig", "/acp/clients", scope = BusinessScope.AcpConfig,
            errors = arrayOf(BusinessErrorCode.INVALID_REQUEST),
        ).post(BusinessRequests.UpsertAcpClientConfig.serializer(), AcpClientConfig.serializer(), BusinessBudget.W)

    public val deleteClientConfig: BusinessHttpRoute<Unit, BusinessRequests.DeleteAcpClientConfig, Boolean> =
        acp(
            "P19", "deleteClientConfig", "/acp/clients/delete", scope = BusinessScope.AcpConfig,
        ).post(BusinessRequests.DeleteAcpClientConfig.serializer(), Boolean.serializer(), BusinessBudget.W)

    public val probeClientConfigOptions: BusinessHttpRoute<Unit, BusinessRequests.ProbeAcpClientConfig, AcpClientConfig> =
        acp(
            "P20", "probeClientConfigOptions", "/acp/clients/probe", scope = BusinessScope.AcpConfig,
            errors = arrayOf(BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAVAILABLE),
        ).post(BusinessRequests.ProbeAcpClientConfig.serializer(), AcpClientConfig.serializer(), BusinessBudget.W)

    public val streamCatalogNonce: BusinessHttpRoute<Unit, Unit, Long> =
        acp("P21", "streamCatalogNonce", "/acp/catalog/changes", scope = BusinessScope.Global)
            .watch(noUrl, Long.serializer())

    public val followText: BusinessHttpRoute<BusinessParameters.AcpText, Unit, String> =
        acp("P22", "followText", "/acp/text/{textKey}/follow", scope = BusinessScope.ActiveOutput)
            .watch(acpTextUrl, String.serializer(), BusinessRecovery.FiniteStream)

    public val keepSessionAlive: BusinessHttpRoute<BusinessParameters.AcpSession, Unit, Unit> =
        acp("P23", "keepSessionAlive", "/acp/sessions/{acpSessionId}/keep-alive", errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND))
            .command(acpSessionUrl, BusinessBudget.W)

    public val createAcpAskUser: BusinessHttpRoute<BusinessParameters.AcpSession, BusinessRequests.CreateAcpAsk, AcpAskUserEntry> =
        acp("P24", "createAcpAskUser", "/acp/sessions/{acpSessionId}/asks",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAVAILABLE),
        ).post(acpSessionUrl, BusinessRequests.CreateAcpAsk.serializer(), AcpAskUserEntry.serializer(), BusinessBudget.W)

    public val submitAcpAskUserAnswer: BusinessHttpRoute<BusinessParameters.AcpAsk, BusinessRequests.SubmitAcpAnswer, AcpAskUserEntry> =
        acp("P25", "submitAcpAskUserAnswer", "/acp/sessions/{acpSessionId}/asks/{askId}/answer",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.ASK_NOT_FOUND,
                BusinessErrorCode.ASK_ALREADY_ANSWERED, BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAVAILABLE),
        ).post(acpAskUrl, BusinessRequests.SubmitAcpAnswer.serializer(), AcpAskUserEntry.serializer(), BusinessBudget.W)

    public val awaitAcpAskUserAnswer: BusinessHttpRoute<BusinessParameters.AcpAsk, Unit, AcpAskUserAnswer> =
        acp("P26", "awaitAcpAskUserAnswer", "/acp/sessions/{acpSessionId}/asks/{askId}/await",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.ASK_NOT_FOUND, BusinessErrorCode.UNAVAILABLE),
        ).watch(acpAskUrl, AcpAskUserAnswer.serializer(), BusinessRecovery.FiniteStream)

    public val countCommitsIn: BusinessHttpRoute<BusinessParameters.AcpSession, BusinessRequests.CountAcpCommits, Int> =
        acp("P27", "countCommitsIn", "/acp/sessions/{acpSessionId}/commits/count",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.INVALID_REQUEST),
        ).post(acpSessionUrl, BusinessRequests.CountAcpCommits.serializer(), Int.serializer(), BusinessBudget.Q)

    public val queryCommits: BusinessHttpRoute<BusinessParameters.AcpSession, BusinessRequests.QueryAcpCommits, AcpCommitPage> =
        acp("P28", "queryCommits", "/acp/sessions/{acpSessionId}/commits/query",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.INVALID_REQUEST),
        ).post(acpSessionUrl, BusinessRequests.QueryAcpCommits.serializer(), AcpCommitPage.serializer(), BusinessBudget.QX)

    public val submitPromptCommand:
        BusinessHttpRoute<BusinessParameters.AcpSession, BusinessRequests.SubmitAcpCommand, AcpSubmitReceipt> =
        acp(
            "P29", "submitPromptCommand", "/acp/sessions/{acpSessionId}/prompt-commands",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAVAILABLE),
        ).post(acpSessionUrl, BusinessRequests.SubmitAcpCommand.serializer(), AcpSubmitReceipt.serializer(), BusinessBudget.WX)

    public val getSubmitReceipt: BusinessHttpRoute<BusinessParameters.AcpSubmitCommand, Unit, AcpSubmitReceipt?> =
        acp(
            "P30", "getSubmitReceipt", "/acp/sessions/{acpSessionId}/prompt-commands/{commandId}",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.INVALID_REQUEST, BusinessErrorCode.UNAVAILABLE),
        ).get(acpSubmitCommandUrl, AcpSubmitReceipt.serializer().nullable, BusinessBudget.Q)

    public val getLatestHandoff: BusinessHttpRoute<BusinessParameters.AcpSession, Unit, AcpSubmitReceipt?> =
        acp(
            "P31", "getLatestHandoff", "/acp/sessions/{acpSessionId}/prompt-commands",
            errors = arrayOf(BusinessErrorCode.SESSION_NOT_FOUND, BusinessErrorCode.UNAVAILABLE),
        ).get(acpSessionUrl, AcpSubmitReceipt.serializer().nullable, BusinessBudget.Q)

    public val all: List<BusinessHttpRoute<*, *, *>> = listOf(
        listEnvironments,
        listConfigs,
        upsertConfig,
        listSessions,
        spawnSession,
        getSession,
        readEvents,
        streamSession,
        submitPrompt,
        stopSession,
        setSessionConfig,
        renameSession,
        setArchived,
        deleteSession,
        queryAcpSql,
        getAcpSqlSchema,
        listClientConfigs,
        upsertClientConfig,
        deleteClientConfig,
        probeClientConfigOptions,
        streamCatalogNonce,
        followText,
        keepSessionAlive,
        createAcpAskUser,
        submitAcpAskUserAnswer,
        awaitAcpAskUserAnswer,
        countCommitsIn,
        queryCommits,
        submitPromptCommand,
        getSubmitReceipt,
        getLatestHandoff,
    )
}
