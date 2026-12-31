package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.AgentSqlQueryResult
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.backend.http.BusinessControlAcceptedStatus
import io.github.stream29.kodex.backend.http.CliOperationEnvelope
import io.github.stream29.kodex.backend.http.CliOperationErrorDetail
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.cli.contract.CliEnvironmentListRow
import io.github.stream29.kodex.cli.contract.CliParseOptions
import io.github.stream29.kodex.cli.contract.CliRenderedOutput
import io.github.stream29.kodex.cli.contract.CliSettingsEditRejected
import io.github.stream29.kodex.cli.contract.DynamicMcpCommand
import io.github.stream29.kodex.cli.contract.RenderedTerminalSlice
import io.github.stream29.kodex.cli.contract.cliJsonOutput
import io.github.stream29.kodex.cli.contract.cliOperationFailureOutput
import io.github.stream29.kodex.cli.contract.cliOperationItemsOutput
import io.github.stream29.kodex.cli.contract.cliOperationSuccessOutput
import io.github.stream29.kodex.cli.contract.formatCliTerminalFollowLine
import io.github.stream29.kodex.cli.contract.formatUnavailableMcpServerDiagnostic
import io.github.stream29.kodex.cli.contract.projectAcpAddProbeFailureOutput
import io.github.stream29.kodex.cli.contract.projectAcpClientDeleteResult
import io.github.stream29.kodex.cli.contract.projectAcpClientListResult
import io.github.stream29.kodex.cli.contract.projectAcpClientResult
import io.github.stream29.kodex.cli.contract.projectAcpClientUsageOutput
import io.github.stream29.kodex.cli.contract.projectAcpEnvironmentsResult
import io.github.stream29.kodex.cli.contract.projectAgentConfigGetResult
import io.github.stream29.kodex.cli.contract.projectAgentForkResult
import io.github.stream29.kodex.cli.contract.projectAgentListResult
import io.github.stream29.kodex.cli.contract.projectAgentReadResult
import io.github.stream29.kodex.cli.contract.projectAgentRenameResult
import io.github.stream29.kodex.cli.contract.projectAgentSchedulesOutput
import io.github.stream29.kodex.cli.contract.projectAgentSqlQueryOutput
import io.github.stream29.kodex.cli.contract.projectAgentSqlSchemaOutput
import io.github.stream29.kodex.cli.contract.projectAgentStatusResult
import io.github.stream29.kodex.cli.contract.projectAgentStopOutput
import io.github.stream29.kodex.cli.contract.projectAgentThrowOutput
import io.github.stream29.kodex.cli.contract.projectAllSchedulesOutput
import io.github.stream29.kodex.cli.contract.projectAskAnswerResult
import io.github.stream29.kodex.cli.contract.projectAskListOutput
import io.github.stream29.kodex.cli.contract.projectAskUserReceiptJson
import io.github.stream29.kodex.cli.contract.projectAskWaitOutput
import io.github.stream29.kodex.cli.contract.projectCliEnvironments
import io.github.stream29.kodex.cli.contract.projectCompactionStatusResult
import io.github.stream29.kodex.cli.contract.projectDynamicMcpCallOutput
import io.github.stream29.kodex.cli.contract.projectDynamicMcpServerHelpOutput
import io.github.stream29.kodex.cli.contract.projectDynamicMcpToolHelpOutput
import io.github.stream29.kodex.cli.contract.projectEnvironmentConnectResult
import io.github.stream29.kodex.cli.contract.projectEnvironmentRemoveReceiptResult
import io.github.stream29.kodex.cli.contract.projectEnvironmentRemoveResult
import io.github.stream29.kodex.cli.contract.projectEnvironmentRenameResult
import io.github.stream29.kodex.cli.contract.projectEnvironmentShellCatalogResult
import io.github.stream29.kodex.cli.contract.projectEventAwaitOutput
import io.github.stream29.kodex.cli.contract.projectEventOutcomeOutput
import io.github.stream29.kodex.cli.contract.projectGenerateImageOutput
import io.github.stream29.kodex.cli.contract.projectHookAddReceiptResult
import io.github.stream29.kodex.cli.contract.projectHookAddResult
import io.github.stream29.kodex.cli.contract.projectHookListOutput
import io.github.stream29.kodex.cli.contract.projectHookRemoveOutput
import io.github.stream29.kodex.cli.contract.projectMcpAddOAuthFailureOutput
import io.github.stream29.kodex.cli.contract.projectMcpAddResult
import io.github.stream29.kodex.cli.contract.projectMcpListOutput
import io.github.stream29.kodex.cli.contract.projectMcpLoginResult
import io.github.stream29.kodex.cli.contract.projectMcpLogoutResult
import io.github.stream29.kodex.cli.contract.projectMcpManagedServerStateResult
import io.github.stream29.kodex.cli.contract.projectMcpRemoveResult
import io.github.stream29.kodex.cli.contract.projectMcpStatusResult
import io.github.stream29.kodex.cli.contract.projectOrchestratedSpawnOutput
import io.github.stream29.kodex.cli.contract.projectProviderCatalogEntryResult
import io.github.stream29.kodex.cli.contract.projectProviderDeleteResult
import io.github.stream29.kodex.cli.contract.projectProviderListResult
import io.github.stream29.kodex.cli.contract.projectProviderLoginResult
import io.github.stream29.kodex.cli.contract.projectProviderModelsRefreshResult
import io.github.stream29.kodex.cli.contract.projectProviderRoutingPatchResult
import io.github.stream29.kodex.cli.contract.projectProviderSummaryResult
import io.github.stream29.kodex.cli.contract.projectProviderTestOutput
import io.github.stream29.kodex.cli.contract.projectResourceScopeTransferReceiptResult
import io.github.stream29.kodex.cli.contract.projectResourceScopeTransferResult
import io.github.stream29.kodex.cli.contract.projectRootSpawnOutcomeOutput
import io.github.stream29.kodex.cli.contract.projectScheduleDeleteOutput
import io.github.stream29.kodex.cli.contract.projectScheduleRecordResult
import io.github.stream29.kodex.cli.contract.projectScriptKillResult
import io.github.stream29.kodex.cli.contract.projectScriptReadOutput
import io.github.stream29.kodex.cli.contract.projectScriptRunDetails
import io.github.stream29.kodex.cli.contract.projectScriptRunOutputResult
import io.github.stream29.kodex.cli.contract.projectScriptRunsResult
import io.github.stream29.kodex.cli.contract.projectSearchOutput
import io.github.stream29.kodex.cli.contract.projectSessionArchiveResult
import io.github.stream29.kodex.cli.contract.projectSessionDeleteResult
import io.github.stream29.kodex.cli.contract.projectSessionListResult
import io.github.stream29.kodex.cli.contract.projectSessionRenameResult
import io.github.stream29.kodex.cli.contract.projectSettingsEditRejectedOutput
import io.github.stream29.kodex.cli.contract.projectSettingsGetOutput
import io.github.stream29.kodex.cli.contract.projectSettingsSetOutput
import io.github.stream29.kodex.cli.contract.projectSubagentSpawnResultOutput
import io.github.stream29.kodex.cli.contract.projectToolListOutput
import io.github.stream29.kodex.cli.contract.projectToolRoutingSettingsResult
import io.github.stream29.kodex.cli.contract.projectTurnControlAcceptedResult
import io.github.stream29.kodex.cli.contract.renderUtf8SafeTerminalSlice
import io.github.stream29.kodex.cli.contract.withFinalNewline
import io.github.stream29.kodex.cli.usage.contract.CliHookSection
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.models.AgentCommitsPage
import io.github.stream29.kodex.rpc.models.AgentListPage
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaWireOutcome
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotProjection
import io.github.stream29.kodex.rpc.models.AskUserReceipt
import io.github.stream29.kodex.rpc.models.AwaitEventWaitResult
import io.github.stream29.kodex.rpc.models.CompactResult
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentRevokeReceipt
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.GenerateImageResult
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnResult
import io.github.stream29.kodex.rpc.models.ResourceScopeTransferReceipt
import io.github.stream29.kodex.rpc.models.RootSpawnOutcome
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookReceipt
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSummaryItem
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration

/**
 * Pure local CLI output projection facade for [CliBusinessDriver] and migrated domain leaves.
 *
 * Maps grounded shared business DTOs into existing CLI operation envelopes and raw/stream text
 * formats via `:cli-contract`, preserving exit codes, status codes, result kinds, and null
 * omission without making backend calls or introducing new protocol shapes.
 */
internal object CliLocalOutput {

    // --- Envelope & raw primitives ---

    fun rendered(output: CliRenderedOutput): CliBusinessOutput.Rendered =
        CliBusinessOutput.Rendered(output)

    fun operationSuccess(
        result: JsonObject = CliOperationEnvelope.EmptyJsonObject,
        statusCode: Int = 200,
    ): CliBusinessOutput.Rendered = rendered(cliOperationSuccessOutput(result = result, statusCode = statusCode))

    fun operationAccepted(
        agentId: AgentId,
        receipt: TurnControlAccepted,
    ): CliBusinessOutput.Rendered = operationSuccess(
        result = projectTurnControlAcceptedResult(agentId, receipt),
        statusCode = BusinessControlAcceptedStatus,
    )

    fun operationFailure(
        code: String,
        message: String,
        phase: String,
        outcome: CliOperationOutcome,
        agentId: AgentId? = null,
        rootAgentId: AgentId? = null,
        parentAgentId: AgentId? = null,
        details: List<CliOperationErrorDetail>? = null,
        statusCode: Int = 200,
    ): CliBusinessOutput.Rendered = rendered(
        cliOperationFailureOutput(
            code = code,
            message = message,
            phase = phase,
            outcome = outcome,
            agentId = agentId,
            rootAgentId = rootAgentId,
            parentAgentId = parentAgentId,
            details = details,
            statusCode = statusCode,
        ),
    )

    fun raw(
        body: String,
        exitCode: Int = 0,
        statusCode: Int = 200,
    ): CliBusinessOutput.Rendered = rendered(
        CliRenderedOutput(
            body = body,
            exitCode = exitCode,
            statusCode = statusCode,
            resultKind = CliResultKind.Raw,
        ),
    )

    fun <T> json(
        serializer: SerializationStrategy<T>,
        value: T,
        statusCode: Int = 200,
        exitCode: Int = 0,
    ): CliBusinessOutput.Rendered = rendered(
        cliJsonOutput(serializer = serializer, value = value, statusCode = statusCode, exitCode = exitCode),
    )

    // --- ACP ---

    fun acpEnvs(environments: List<EnvironmentDescriptor>): CliBusinessOutput.Rendered =
        operationSuccess(projectAcpEnvironmentsResult(environments))

    fun acpClientList(configs: List<AcpClientConfig>): CliBusinessOutput.Rendered =
        operationSuccess(projectAcpClientListResult(configs))

    fun acpClient(config: AcpClientConfig): CliBusinessOutput.Rendered =
        operationSuccess(projectAcpClientResult(config))

    fun acpClientAddProbeFailure(
        savedClientId: String,
        code: String,
        detail: String? = null,
        outcome: CliOperationOutcome = CliOperationOutcome.Failed,
        statusCode: Int = 200,
    ): CliBusinessOutput.Rendered = rendered(
        projectAcpAddProbeFailureOutput(
            savedClientId = savedClientId,
            code = code,
            detail = detail,
            outcome = outcome,
            statusCode = statusCode,
        ),
    )

    fun acpClientUsage(
        id: String,
        owner: String,
        state: AcpAccountUsageState,
        cached: Boolean,
    ): CliBusinessOutput.Rendered = rendered(
        projectAcpClientUsageOutput(id = id, owner = owner, state = state, cached = cached),
    )

    fun acpClientDelete(id: String, deleted: Boolean): CliBusinessOutput.Rendered =
        operationSuccess(projectAcpClientDeleteResult(id = id, deleted = deleted))

    fun acpClientTransferScope(ref: ResourceRef.AcpClient, owner: ResourceOwner): CliBusinessOutput.Rendered =
        operationSuccess(projectResourceScopeTransferResult(ref, owner))

    // --- Environment ---

    fun environmentList(environments: List<EnvironmentDescriptor>): CliBusinessOutput.Rendered =
        rendered(cliOperationItemsOutput(CliEnvironmentListRow.serializer(), projectCliEnvironments(environments)))

    fun environmentConnect(command: EnvironmentConnectCommand): CliBusinessOutput.Rendered =
        operationSuccess(projectEnvironmentConnectResult(command))

    fun environmentRename(updated: EnvironmentDescriptor): CliBusinessOutput.Rendered =
        operationSuccess(projectEnvironmentRenameResult(updated))

    fun environmentRemove(receipt: EnvironmentRevokeReceipt): CliBusinessOutput.Rendered =
        operationSuccess(projectEnvironmentRemoveReceiptResult(receipt))

    fun environmentRemove(envName: String, removed: Boolean): CliBusinessOutput.Rendered =
        operationSuccess(projectEnvironmentRemoveResult(envName = envName, removed = removed))

    fun resourceScopeTransfer(receipt: ResourceScopeTransferReceipt): CliBusinessOutput.Rendered =
        operationSuccess(projectResourceScopeTransferReceiptResult(receipt))

    fun resourceScopeTransfer(ref: ResourceRef, owner: ResourceOwner): CliBusinessOutput.Rendered =
        operationSuccess(projectResourceScopeTransferResult(ref, owner))

    // --- Session ---

    fun sessionList(items: List<SessionSummaryItem>): CliBusinessOutput.Rendered =
        operationSuccess(projectSessionListResult(items))

    fun orchestratedSpawn(result: OrchestratedSpawnResult): CliBusinessOutput.Rendered =
        rendered(projectOrchestratedSpawnOutput(result))

    fun rootSpawnOutcome(outcome: RootSpawnOutcome): CliBusinessOutput.Rendered =
        rendered(projectRootSpawnOutcomeOutput(outcome))

    fun subagentSpawnResult(result: SubagentSpawnResult): CliBusinessOutput.Rendered =
        rendered(projectSubagentSpawnResultOutput(result))

    fun sessionRename(rootAgentId: AgentId, canonicalName: String): CliBusinessOutput.Rendered =
        operationSuccess(projectSessionRenameResult(rootAgentId, canonicalName))

    fun sessionArchive(receipt: SessionArchiveReceipt): CliBusinessOutput.Rendered =
        operationSuccess(projectSessionArchiveResult(receipt))

    fun sessionUnarchive(receipt: SessionArchiveReceipt): CliBusinessOutput.Rendered =
        operationSuccess(projectSessionArchiveResult(receipt))

    fun sessionDelete(rootAgentId: AgentId, deleted: Boolean): CliBusinessOutput.Rendered =
        operationSuccess(projectSessionDeleteResult(rootAgentId, deleted))

    // --- Agent ---

    fun agentList(
        page: AgentListPage,
        environments: List<EnvironmentDescriptor> = emptyList(),
    ): CliBusinessOutput.Rendered = operationSuccess(projectAgentListResult(page, environments))

    fun agentRead(agentId: AgentId, page: AgentCommitsPage): CliBusinessOutput.Rendered =
        operationSuccess(projectAgentReadResult(agentId, page))

    fun agentRename(agentId: AgentId, canonicalName: String): CliBusinessOutput.Rendered =
        operationSuccess(projectAgentRenameResult(agentId, canonicalName))

    fun agentStatus(
        snapshot: AgentStatusSnapshotProjection,
        catalogs: List<ProviderCatalogEntry> = emptyList(),
        environments: List<EnvironmentDescriptor> = emptyList(),
    ): CliBusinessOutput.Rendered =
        operationSuccess(projectAgentStatusResult(snapshot, catalogs, environments))

    fun agentCompactionStatus(agentId: AgentId, result: CompactResult): CliBusinessOutput.Rendered =
        operationSuccess(projectCompactionStatusResult(agentId, result))

    fun agentConfigGet(
        snapshot: AgentStatusSnapshotProjection,
        environments: List<EnvironmentDescriptor> = emptyList(),
        frozenDefaultModel: String? = null,
        configOptions: List<AcpConfigOption> = emptyList(),
    ): CliBusinessOutput.Rendered = operationSuccess(
        projectAgentConfigGetResult(snapshot, environments, frozenDefaultModel, configOptions),
    )

    fun agentConfigSet(agentId: AgentId, receipt: TurnControlAccepted): CliBusinessOutput.Rendered =
        operationAccepted(agentId, receipt)

    fun agentCommit(agentId: AgentId, receipt: TurnControlAccepted): CliBusinessOutput.Rendered =
        operationAccepted(agentId, receipt)

    fun agentSubmit(agentId: AgentId, receipt: TurnControlAccepted): CliBusinessOutput.Rendered =
        operationAccepted(agentId, receipt)

    fun agentResume(agentId: AgentId, receipt: TurnControlAccepted): CliBusinessOutput.Rendered =
        operationAccepted(agentId, receipt)

    fun agentStop(agentId: AgentId, result: StopResult): CliBusinessOutput.Rendered =
        rendered(projectAgentStopOutput(agentId, result))

    fun agentThrow(agentId: AgentId, result: StopResult): CliBusinessOutput.Rendered =
        rendered(projectAgentThrowOutput(agentId, result))

    fun agentFork(forkedRootAgentId: AgentId): CliBusinessOutput.Rendered =
        operationSuccess(projectAgentForkResult(forkedRootAgentId))

    fun agentCompact(agentId: AgentId, receipt: TurnControlAccepted): CliBusinessOutput.Rendered =
        operationAccepted(agentId, receipt)

    fun agentRevert(agentId: AgentId, receipt: TurnControlAccepted): CliBusinessOutput.Rendered =
        operationAccepted(agentId, receipt)

    fun agentSqlSchema(outcome: AgentSqlSchemaWireOutcome): CliBusinessOutput.Rendered =
        rendered(projectAgentSqlSchemaOutput(outcome))

    fun agentSqlQuery(
        result: AgentSqlQueryResult,
        phase: String = "query",
        statusCode: Int? = null,
    ): CliBusinessOutput.Rendered = rendered(projectAgentSqlQueryOutput(result, phase, statusCode))

    // --- Ask ---

    fun askCreate(receipt: AskUserReceipt): CliBusinessOutput.Rendered =
        operationSuccess(projectAskUserReceiptJson(receipt))

    fun askList(receipts: List<AskUserReceipt>): CliBusinessOutput.Rendered =
        rendered(projectAskListOutput(receipts))

    fun askGet(receipt: AskUserReceipt): CliBusinessOutput.Rendered =
        operationSuccess(projectAskUserReceiptJson(receipt))

    fun askAnswer(agentId: AgentId, answered: AskUserEntry): CliBusinessOutput.Rendered =
        operationSuccess(projectAskAnswerResult(agentId, answered))

    fun askWait(response: RequestUserInputResponse): CliBusinessOutput.Rendered =
        rendered(projectAskWaitOutput(response))

    // --- Event ---

    fun eventAwait(result: AwaitEventWaitResult): CliBusinessOutput.Rendered =
        rendered(projectEventAwaitOutput(result))

    fun eventOutcome(outcome: EventOutcome): CliBusinessOutput.Rendered =
        rendered(projectEventOutcomeOutput(outcome))

    // --- Hook ---

    fun hookList(
        sectionHooks: List<Pair<CliHookSection, List<UserNotificationHook>>>,
        environments: List<EnvironmentDescriptor>,
    ): CliBusinessOutput.Rendered = rendered(projectHookListOutput(sectionHooks, environments))

    fun hookAdd(
        section: CliHookSection,
        receipt: SaveUserNotificationHookReceipt,
    ): CliBusinessOutput.Rendered = operationSuccess(projectHookAddReceiptResult(section, receipt))

    fun hookAdd(
        section: CliHookSection,
        name: String,
        envName: String?,
    ): CliBusinessOutput.Rendered = operationSuccess(projectHookAddResult(section, name, envName))

    fun hookRemove(
        section: CliHookSection,
        name: String,
        removed: Boolean,
    ): CliBusinessOutput.Rendered = rendered(projectHookRemoveOutput(section, name, removed))

    // --- Image ---

    fun image(result: GenerateImageResult): CliBusinessOutput.Rendered =
        rendered(projectGenerateImageOutput(result))

    // --- LLM / Provider ---

    fun providerList(
        settings: SharedSettingsSnapshot,
        providers: List<ProviderSummary>,
    ): CliBusinessOutput.Rendered = operationSuccess(projectProviderListResult(settings, providers))

    fun providerSummary(provider: ProviderSummary): CliBusinessOutput.Rendered =
        operationSuccess(projectProviderSummaryResult(provider))

    fun providerDelete(providerId: String, deleted: Boolean): CliBusinessOutput.Rendered =
        operationSuccess(projectProviderDeleteResult(providerId, deleted))

    fun providerTest(result: TestProviderConnectionResult): CliBusinessOutput.Rendered =
        rendered(projectProviderTestOutput(result))

    fun providerRoutingEffective(settings: SharedSettingsSnapshot): CliBusinessOutput.Rendered =
        operationSuccess(projectToolRoutingSettingsResult(settings))

    fun providerRoutingScoped(
        webSearchProvider: SettingChoice<String>,
        imageProvider: SettingChoice<String>,
    ): CliBusinessOutput.Rendered =
        operationSuccess(projectProviderRoutingPatchResult(webSearchProvider, imageProvider))

    fun providerModelsList(entry: ProviderCatalogEntry): CliBusinessOutput.Rendered =
        operationSuccess(projectProviderCatalogEntryResult(entry))

    fun providerModelsRefresh(result: ModelCatalogRefreshResult): CliBusinessOutput.Rendered =
        operationSuccess(projectProviderModelsRefreshResult(result))

    fun providerLogin(
        reloginProviderId: String? = null,
        status: String = "committed",
    ): CliBusinessOutput.Rendered = operationSuccess(projectProviderLoginResult(reloginProviderId, status))

    fun providerTransferScope(ref: ResourceRef.Provider, owner: ResourceOwner): CliBusinessOutput.Rendered =
        operationSuccess(projectResourceScopeTransferResult(ref, owner))

    // --- MCP & Dynamic MCP ---

    fun mcpList(servers: List<McpManagedServerState>): CliBusinessOutput.Rendered =
        rendered(projectMcpListOutput(servers))

    fun mcpStatus(state: McpManagedServerState, tools: List<McpCatalogTool>): CliBusinessOutput.Rendered =
        operationSuccess(projectMcpStatusResult(state, tools))

    fun mcpAdd(
        name: String,
        transport: String,
        enabled: Boolean,
        envName: String? = null,
        oauthEnabled: Boolean? = null,
    ): CliBusinessOutput.Rendered = operationSuccess(
        projectMcpAddResult(
            name = name,
            transport = transport,
            enabled = enabled,
            envName = envName,
            oauthEnabled = oauthEnabled,
        ),
    )

    fun mcpRemove(name: String, removed: Boolean = true): CliBusinessOutput.Rendered =
        operationSuccess(projectMcpRemoveResult(name = name, removed = removed))

    fun mcpManagedServerState(state: McpManagedServerState): CliBusinessOutput.Rendered =
        operationSuccess(projectMcpManagedServerStateResult(state))

    fun mcpLogout(name: String, loggedOut: Boolean = true): CliBusinessOutput.Rendered =
        operationSuccess(projectMcpLogoutResult(name = name, loggedOut = loggedOut))

    fun mcpLogin(name: String, status: String = "committed"): CliBusinessOutput.Rendered =
        operationSuccess(projectMcpLoginResult(name = name, status = status))

    fun mcpAddOAuthFailure(
        serverName: String,
        code: String,
        message: String,
        phase: String,
        outcome: CliOperationOutcome,
        statusCode: Int = 200,
    ): CliBusinessOutput.Rendered = rendered(
        projectMcpAddOAuthFailureOutput(
            serverName = serverName,
            code = code,
            message = message,
            phase = phase,
            outcome = outcome,
            statusCode = statusCode,
        ),
    )

    fun mcpTransferScope(ref: ResourceRef.McpServer, owner: ResourceOwner): CliBusinessOutput.Rendered =
        operationSuccess(projectResourceScopeTransferResult(ref, owner))

    fun dynamicMcpServerHelp(server: String, tools: List<McpCatalogTool>): CliBusinessOutput.Rendered =
        rendered(projectDynamicMcpServerHelpOutput(server = server, tools = tools))

    fun dynamicMcpToolHelp(
        server: String,
        tool: McpCatalogTool,
        options: CliParseOptions = CliParseOptions(allowStdin = true),
    ): CliBusinessOutput.Rendered = rendered(
        projectDynamicMcpToolHelpOutput(server = server, tool = tool, options = options),
    )

    fun dynamicMcpUnavailable(
        serverName: String,
        state: McpManagedServerState?,
        allServers: List<McpManagedServerState>,
        connectTimeout: Duration,
    ): CliBusinessOutput.Rendered = raw(
        body = formatUnavailableMcpServerDiagnostic(serverName, state, allServers, connectTimeout).withFinalNewline(),
        exitCode = 1,
        statusCode = 200,
    )

    fun dynamicMcpCall(result: CallToolResult): CliBusinessOutput.Rendered =
        rendered(projectDynamicMcpCallOutput(result))

    // --- Schedule ---

    fun scheduleRecord(record: ScheduleRecord): CliBusinessOutput.Rendered =
        operationSuccess(projectScheduleRecordResult(record))

    fun scheduleList(records: List<ScheduleRecord>): CliBusinessOutput.Rendered =
        rendered(projectAgentSchedulesOutput(records))

    fun scheduleListAll(entries: List<ManagedScheduleEntry>): CliBusinessOutput.Rendered =
        rendered(projectAllSchedulesOutput(entries))

    fun scheduleDelete(scheduleId: Long, deleted: Boolean): CliBusinessOutput.Rendered =
        rendered(projectScheduleDeleteOutput(scheduleId = scheduleId, deleted = deleted))

    // --- Script ---

    fun scriptCatalog(catalog: EnvironmentShellCatalog, owner: String): CliBusinessOutput.Rendered =
        operationSuccess(projectEnvironmentShellCatalogResult(catalog, owner))

    fun scriptSpawn(result: EnvironmentTerminalOutputResult): CliBusinessOutput.Rendered =
        operationSuccess(projectScriptRunOutputResult(result))

    fun scriptRuns(runs: List<EnvironmentTerminalSummary>): CliBusinessOutput.Rendered =
        operationSuccess(projectScriptRunsResult(runs))

    fun scriptDetails(details: EnvironmentTerminalDetails): CliBusinessOutput.Rendered =
        operationSuccess(projectScriptRunDetails(details))

    fun scriptRead(slice: StdoutSlice): CliBusinessOutput.Rendered =
        rendered(projectScriptReadOutput(slice))

    fun scriptWrite(result: EnvironmentTerminalOutputResult): CliBusinessOutput.Rendered =
        operationSuccess(projectScriptRunOutputResult(result))

    fun scriptKill(ref: ScriptRunRef, terminated: Boolean = true): CliBusinessOutput.Rendered =
        operationSuccess(projectScriptKillResult(ref = ref, terminated = terminated))

    fun renderScriptFollowSlice(
        slice: StdoutSlice,
        terminalRunning: Boolean,
    ): RenderedTerminalSlice = renderUtf8SafeTerminalSlice(slice = slice, terminalRunning = terminalRunning)

    fun formatScriptFollowLine(
        frame: EnvironmentTerminalOutputFrame,
        renderedSlice: RenderedTerminalSlice,
    ): String = formatCliTerminalFollowLine(frame = frame, rendered = renderedSlice)

    // --- Search ---

    fun search(response: SearchResponse): CliBusinessOutput.Rendered =
        rendered(projectSearchOutput(response))

    // --- Settings ---

    fun settingsGet(
        scope: CliScope,
        snapshot: SharedSettingsSnapshot,
        environments: List<EnvironmentDescriptor>,
    ): CliBusinessOutput.Rendered = rendered(projectSettingsGetOutput(scope, snapshot, environments))

    fun settingsSet(saved: SharedSettingsSnapshot?): CliBusinessOutput.Rendered =
        rendered(projectSettingsSetOutput(saved))

    fun settingsEditRejected(rejected: CliSettingsEditRejected): CliBusinessOutput.Rendered =
        rendered(projectSettingsEditRejectedOutput(rejected))

    // --- Tool ---

    fun toolList(dynamicCommands: List<DynamicMcpCommand>): CliBusinessOutput.Rendered =
        rendered(projectToolListOutput(dynamicCommands))
}
