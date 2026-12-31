@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentsession.CreationConditions
import io.github.stream29.kodex.agentsession.CreationDefaultWorkspace
import io.github.stream29.kodex.agentsession.CreationDefaults
import io.github.stream29.kodex.agentsession.CreationFacts
import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.isAbsoluteOrHome
import io.github.stream29.kodex.agentsession.toAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.app.backend.persistence.PostgresMcpServerStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.LlmBlockReason
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.admit
import io.github.stream29.kodex.app.settings.contract.isLlmCatalogConnected
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.normalizeRejection
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.backend.http.toBusinessRejected
import io.github.stream29.kodex.cli.contract.CliCwd
import io.github.stream29.kodex.cli.contract.hasValidCliCwdSyntax
import io.github.stream29.kodex.cli.contract.resolveCliCwd
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.FileReadError
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.env.protocol.matchEnvironmentName
import io.github.stream29.kodex.env.protocol.resolveAgentCwdPrefix
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.isAbsolutePathForPlatform
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.rpc.models.AgentListItem
import io.github.stream29.kodex.rpc.models.AgentListPage
import io.github.stream29.kodex.rpc.models.AgentListQuery
import io.github.stream29.kodex.rpc.models.AgentScheduleListQuery
import io.github.stream29.kodex.rpc.models.CallerHint
import io.github.stream29.kodex.rpc.models.CliRunnerInput
import io.github.stream29.kodex.rpc.models.CliWorkspaceInput
import io.github.stream29.kodex.rpc.models.CreateScheduleRequest
import io.github.stream29.kodex.rpc.models.EnvironmentRevokeReceipt
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnMode
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnRequest
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnResult
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.ResourceScopeTransferReceipt
import io.github.stream29.kodex.rpc.models.RootSpawnOutcome
import io.github.stream29.kodex.rpc.models.RootSpawnStage
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SessionSummaryItem
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import java.nio.charset.CharacterCodingException
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException

private const val DefaultRemoteFileMaxBytes: Int = 1024 * 1024

private val ValidAgentSessionTypes: Set<String> =
    AgentSessionType.entries.mapTo(mutableSetOf()) { it.wireName }

internal data class ResolvedCallerHint(
    val host: AgentCliHostKey?,
    val agentId: AgentId?,
    val invocationId: String?,
)

internal fun resolveBackendInstanceId(
    explicit: String?,
    bridge: CloudEnvironmentRuntimeBridge,
): String =
    explicit?.takeIf(String::isNotBlank)
        ?: bridge.currentHub()?.channel?.backendInstanceId?.value?.takeIf(String::isNotBlank)
        ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Backend instance identity is unavailable.")

internal fun requireGlobalDatabase(
    explicit: PostgresDatabase?,
    bridge: CloudEnvironmentRuntimeBridge,
): PostgresDatabase =
    explicit
        ?: bridge.currentDatabase()
        ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Database access is unavailable.")

internal suspend fun CloudBusinessCall.verifyCredentialBeforeWrite() {
    if (!translateAuthRejection { identity.credential?.verify() == true }) {
        rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
    }
}

/**
 * Resolves caller hints without allowing client-supplied hints to override a verified AgentCli host
 * or grant Operator callers AgentCli file-source / managed-wait privileges.
 */
internal fun CloudBusinessCall.resolveCallerHint(hint: CallerHint?): ResolvedCallerHint {
    val verifiedHost = identity.host
    if (verifiedHost != null) {
        return ResolvedCallerHint(
            host = verifiedHost,
            agentId = verifiedHost.agentId,
            invocationId = verifiedHost.invocationId,
        )
    }
    return ResolvedCallerHint(
        host = null,
        agentId = hint?.agentId,
        invocationId = hint?.invocationId?.trim()?.takeIf(String::isNotEmpty),
    )
}

internal fun resolveAuthoritativeEnvironmentMatch(
    match: EnvironmentNameMatch,
    phase: String,
): EnvironmentDescriptor = when (match) {
    is EnvironmentNameMatch.Unique -> match.environment
    EnvironmentNameMatch.Unknown ->
        rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = phase)
    EnvironmentNameMatch.Ambiguous ->
        rejectBusinessTarget(BusinessTargetRejectionReason.AmbiguousEnvironment, phase = phase)
    EnvironmentNameMatch.Revoked ->
        rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRevoked, phase = phase)
}

private fun isAbsoluteOrHomeForRemoteFile(path: String, platform: OsPlatform? = null): Boolean =
    path == "~" || path.startsWith("~/") ||
        ((platform == null || platform == OsPlatform.Windows) && path.startsWith("~\\")) ||
        if (platform != null) isAbsolutePathForPlatform(path, platform)
        else path.startsWith('/') || isAbsolutePathForPlatform(path, OsPlatform.Windows)

/**
 * Evaluates a request [RemoteFileRef] content slot strictly AFTER target authorization.
 * Uses only the verified AgentCli host environment for implicit host reads; Operator callers
 * without an explicit environment require an absolute/`~/` path on the sole online environment.
 */
internal suspend fun CloudBusinessCall.readRemoteFileText(
    file: RemoteFileRef,
    field: String,
    phase: String,
    admission: CloudAdmission,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    maxBytes: Int = DefaultRemoteFileMaxBytes,
): String {
    val explicitSelector: String?
    val resolvedPath: String
    if (file.environment != null) {
        explicitSelector = file.environment
        resolvedPath = file.path
    } else {
        val raw = file.path
        val separator = raw.indexOf(':')
        val windowsDrive = separator == 1 &&
            (raw[0] in 'A'..'Z' || raw[0] in 'a'..'z') &&
            (raw.getOrNull(2) == '/' || raw.getOrNull(2) == '\\')
        val qualified = separator >= 0 && !windowsDrive && raw.take(separator).none { it == '/' || it == '\\' }
        if (qualified) {
            explicitSelector = raw.substring(0, separator)
            resolvedPath = raw.substring(separator + 1)
        } else {
            explicitSelector = null
            resolvedPath = raw
        }
    }
    if (resolvedPath.isBlank() || '\u0000' in resolvedPath) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidFilePath, field = field, phase = phase)
    }
    val hostEnvId = identity.host?.environmentId
    val (targetEnvId, workingDirectory) = if (explicitSelector != null) {
        if (explicitSelector.isBlank() || '\u0000' in explicitSelector) {
            rejectBusinessInput(BusinessInputRejectionReason.InvalidFilePath, field = field, phase = phase)
        }
        val environments = admission.read { environmentBridge.getEnvironments() }
        val matched = resolveAuthoritativeEnvironmentMatch(environments.matchEnvironmentName(explicitSelector), phase = phase)
        when (matched.status) {
            EnvironmentStatus.Online -> matched.environmentId to "~"
            EnvironmentStatus.Offline ->
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
            EnvironmentStatus.Revoked ->
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRevoked, phase = phase)
        }
    } else if (hostEnvId != null) {
        val base = if (isAbsoluteOrHomeForRemoteFile(resolvedPath)) {
            "~"
        } else {
            file.callerCwd?.takeIf { it.isNotBlank() && '\u0000' !in it }
                ?: rejectBusinessInput(BusinessInputRejectionReason.RelativePathRequiresEnvironment, field = field, phase = phase)
        }
        hostEnvId to base
    } else {
        if (!isAbsoluteOrHomeForRemoteFile(resolvedPath)) {
            rejectBusinessInput(BusinessInputRejectionReason.RelativePathRequiresEnvironment, field = field, phase = phase)
        }
        val online = admission.read { environmentBridge.getEnvironments() }
            .filter { it.status == EnvironmentStatus.Online && !isTombstoneEnvironment(it) }
        val environment = when (online.size) {
            0 -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
            1 -> online.single()
            else -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRequired, phase = phase)
        }
        if (!isAbsoluteOrHomeForRemoteFile(resolvedPath, environment.osPlatform)) {
            rejectBusinessInput(BusinessInputRejectionReason.PathNotAbsoluteOnEnvironment, field = field, phase = phase)
        }
        environment.environmentId to "~"
    }

    val channel = environmentBridge.currentHub()?.channel
        ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Daemon file access is unavailable.")
    channel.inventory.bindEnvironment(identity.user, targetEnvId)
        ?: rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = phase)

    val result = daemon {
        EnvironmentFileSystem(channel, targetEnvId).readFile(resolvedPath, maxBytes.toLong(), workingDirectory)
    }
    val payload = when (result) {
        is RemoteExecutionResult.Success -> result.value
        is RemoteExecutionResult.Failure -> {
            when ((result.state as? RemoteCallState.FailedToolError)?.code) {
                "PROCESS_FD_PATH_UNSUPPORTED",
                "NON_REGULAR_FILE_UNSUPPORTED",
                FileReadError.NotRegular,
                -> rejectBusinessInput(BusinessInputRejectionReason.DisallowedFileSource, field = field, phase = phase)

                FileReadError.NotFound -> rejectBusiness(
                    BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                    "Remote file was not found.",
                )
            }
            if ((result.state as? RemoteCallState.FailedNotDispatched)?.reason == NotDispatchedReason.EnvironmentOffline) {
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
            }
            rejectBusiness(BusinessErrorCode.UNAVAILABLE, result.agentFacingMessage)
        }
    }
    val bytes = when (payload.outcome) {
        is FileReadOutcome.Completed -> checkNotNull(payload.bytes)
        is FileReadOutcome.TooLarge ->
            rejectBusinessInput(BusinessInputRejectionReason.FileTooLarge, field = field, phase = phase)
        is FileReadOutcome.RevisionMismatch ->
            error("Unconditional remote file read rejected by daemon.")
    }
    return try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidFileUtf8, field = field, phase = phase)
    }
}

/**
 * Authoritative `G37` (`revokeEnvironment`) handler supporting ID or authoritative by-name lookup
 * while preserving the initial selected environment ID and display name in [EnvironmentRevokeReceipt].
 */
internal suspend fun CloudBusinessCall.handleRevokeEnvironment(
    admission: CloudAdmission,
    inventory: EnvironmentInventory,
    body: BusinessRequests.RevokeEnvironment,
): EnvironmentRevokeReceipt = globalOutcome {
    admission.run {
        val owner = identity.user.requireWriteOwner(body.scope)
        val requestedName = body.environmentName
        val targetId: EnvironmentId
        val selectedName: String
        if (requestedName != null) {
            val matched = resolveAuthoritativeEnvironmentMatch(
                inventory.matchManagedEnvironment(identity.user, requestedName),
                phase = "resolve_environment",
            )
            targetId = matched.environmentId
            selectedName = matched.displayName
            inventory.requireEnvironment(identity.user, targetId, owner)
        } else {
            targetId = checkNotNull(body.environmentId)
            val bound = inventory.bindEnvironment(identity.user, targetId)
            if (bound == null || bound.owner != owner) {
                rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
            }
            selectedName = bound.displayName
        }
        val removed = inventory.revoke(identity.user, owner, targetId)
        EnvironmentRevokeReceipt(
            environmentId = targetId,
            displayName = selectedName,
            removed = removed,
        )
    }
}

/**
 * Authoritative `G145` (`transferResourceScope`) handler preserving ID-based transfers while
 * resolving by-name environment transfers against committed visible records once.
 */
internal suspend fun CloudBusinessCall.handleTransferResourceScope(
    admission: CloudAdmission,
    body: BusinessRequests.TransferResourceScope,
    providers: ProviderManager,
    inventory: EnvironmentInventory,
    mcpStore: PostgresMcpServerStore,
    acp: AcpClientConfigService,
): ResourceScopeTransferReceipt = globalOutcome {
    admission.run {
        if (!identity.user.role.canManageTenant) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        val requestedName = body.environmentName
        if (requestedName != null) {
            val matched = resolveAuthoritativeEnvironmentMatch(
                inventory.matchManagedEnvironment(identity.user, requestedName),
                phase = "resolve_environment",
            )
            val ref = ResourceRef.Environment(matched.environmentId)
            val owner = executeResourceScopeTransfer(
                identity.user, ref, body.targetScope, providers, inventory, mcpStore, acp,
            )
            ResourceScopeTransferReceipt(
                resource = ref,
                owner = owner,
                selectedEnvironmentName = matched.displayName,
            )
        } else {
            val ref = checkNotNull(body.resource)
            val owner = executeResourceScopeTransfer(
                identity.user, ref, body.targetScope, providers, inventory, mcpStore, acp,
            )
            ResourceScopeTransferReceipt(
                resource = ref,
                owner = owner,
            )
        }
    }
}

internal suspend fun handleListSessionSummaries(
    sessions: SessionOperations,
    includeArchived: Boolean,
): List<SessionSummaryItem> = globalOutcome {
    sessions.listSessionSummaries(includeArchived).map { summary ->
        SessionSummaryItem(
            rootAgentId = summary.rootAgentId,
            name = summary.name,
            lifecycle = summary.lifecycle,
            hasError = summary.hasError,
            running = summary.running,
            createdAt = summary.createdAt,
            updatedAt = summary.updatedAt,
        )
    }
}

internal suspend fun CloudBusinessCall.handleListAgents(
    admission: CloudAdmission,
    sessions: SessionOperations,
    inventory: EnvironmentInventory,
    query: AgentListQuery,
): AgentListPage = globalOutcome {
    val types = query.sessionTypes
    if (types != null && types.any { it !in ValidAgentSessionTypes }) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidArguments,
            field = "sessionTypes",
            phase = "list",
        )
    }
    val page = sessions.listAgents(
        AgentCatalogQuery(
            parentAgentId = query.parentAgentId,
            sessionTypes = types,
            offset = query.offset,
            limit = query.limit,
        ),
    )
    val environments = if (page.items.isEmpty()) emptyList() else admission.read { inventory.snapshot(identity.user) }
    val environmentNames = mutableMapOf<String, String>()
    AgentListPage(
        items = page.items.map { item ->
            val environmentName = environmentNames.getOrPut(item.cwd.environmentId) {
                resolveAgentCwdPrefix(environments, item.cwd.environmentId)
            }
            AgentListItem(
                agentId = item.agentId,
                rootAgentId = item.rootAgentId,
                parentAgentId = item.parentAgentId,
                sessionType = item.sessionType,
                name = item.name,
                state = item.state.toAgentStateValue(),
                running = item.running,
                cwd = item.cwd,
                environmentName = environmentName,
                createdAt = item.createdAt,
                updatedAt = item.updatedAt,
            )
        },
        hasMore = page.hasMore,
    )
}

internal suspend fun CloudBusinessCall.handleListAgentSchedules(
    admission: CloudAdmission,
    schedules: ScheduleService,
    database: PostgresDatabase?,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    query: AgentScheduleListQuery,
): List<ScheduleRecord> = withVerifiedAgentCaller {
    globalOutcome {
        val target = query.rootAgentId
            ?: resolveCallerHint(query.callerHint).agentId
            ?: rejectBusinessTarget(BusinessTargetRejectionReason.MissingTarget, phase = "list")
        requireGlobalDatabase(database, environmentBridge).requireAgentOwner(target, AgentAction.Schedule)
        try {
            admission.read { schedules.list(target) }
        } catch (failure: IllegalArgumentException) {
            if (failure.hasCauseOfType<NonRootScheduleTargetException>()) {
                rejectBusinessTarget(BusinessTargetRejectionReason.NonRootTarget, phase = "list")
            }
            throw failure
        }
    }
}

internal suspend fun CloudBusinessCall.handleCreateSchedule(
    admission: CloudAdmission,
    schedules: ScheduleService,
    database: PostgresDatabase?,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    request: CreateScheduleRequest,
): ScheduleRecord = withVerifiedAgentCaller {
    globalOutcome {
        val target = request.rootAgentId
            ?: resolveCallerHint(request.callerHint).agentId
            ?: rejectBusinessTarget(BusinessTargetRejectionReason.MissingTarget, phase = "create")
        requireGlobalDatabase(database, environmentBridge).requireAgentOwner(target, AgentAction.Schedule)
        val inlineMessage = request.message
        val messageFile = request.messageFile
        val message: String = when {
            inlineMessage != null -> inlineMessage
            messageFile != null -> {
                val loaded = readRemoteFileText(
                    file = messageFile,
                    field = "messageFile",
                    phase = "create",
                    admission = admission,
                    environmentBridge = environmentBridge,
                )
                if (loaded.isBlank()) {
                    rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = "messageFile", phase = "create")
                }
                verifyCredentialBeforeWrite()
                loaded
            }
            else -> rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = "message", phase = "create")
        }
        try {
            admission.run { schedules.create(target, request.trigger, request.description, message) }
        } catch (failure: IllegalArgumentException) {
            if (failure.hasCauseOfType<NonRootScheduleTargetException>()) {
                rejectBusinessTarget(BusinessTargetRejectionReason.NonRootTarget, phase = "create")
            }
            throw failure
        }
    }
}

internal suspend fun CloudBusinessCall.handleUpdateSchedule(
    admission: CloudAdmission,
    schedules: ScheduleService,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    body: BusinessRequests.UpdateSchedule,
): ScheduleRecord = withVerifiedAgentCaller {
    globalOutcome {
        val messageFile = body.messageFile
        val message = if (messageFile != null) {
            // Review schedule visibility and authorization before evaluating the remote file slot.
            admission.read { schedules.get(body.scheduleId) }
                ?: rejectBusiness(BusinessErrorCode.SCHEDULE_NOT_FOUND)
            val loaded = readRemoteFileText(
                file = messageFile,
                field = "messageFile",
                phase = "update",
                admission = admission,
                environmentBridge = environmentBridge,
            )
            if (loaded.isBlank()) {
                rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = "messageFile", phase = "update")
            }
            verifyCredentialBeforeWrite()
            loaded
        } else {
            body.message
        }
        admission.run { schedules.update(body.scheduleId, body.trigger, body.description, message, body.enabled) }
    }
}

/**
 * Orchestrated CLI spawn (`G151`) reusing [SessionOperations.spawnSession],
 * [SessionOperations.spawnSubagent], and [AgentControlOperations.submit] without altering `G45`.
 */
internal suspend fun CloudBusinessCall.executeOrchestratedSpawn(
    admission: CloudAdmission,
    sessions: SessionOperations,
    agent: AgentControlOperations?,
    providers: ProviderManager,
    unified: PostgresUnifiedSettingsStore,
    database: PostgresDatabase?,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    request: OrchestratedSpawnRequest,
): OrchestratedSpawnResult = withVerifiedAgentCaller {
    globalOutcome {
        val callerHint = request.callerHint
        val caller = resolveCallerHint(callerHint)
        if (caller.host == null && callerHint != null && callerHint.invocationId != null && callerHint.agentId == null) {
            rejectBusinessTarget(BusinessTargetRejectionReason.InvalidCallerHint, phase = "spawn")
        }
        val source = if (caller.agentId != null && caller.invocationId != null) {
            SessionSpawnSource(caller.agentId, caller.invocationId)
        } else {
            null
        }
        val spawnSubagent = request.mode == OrchestratedSpawnMode.DeriveIfInvoked && source != null

        fun rejectSpawn(reason: SessionSpawnRejection): OrchestratedSpawnResult =
            if (spawnSubagent) {
                OrchestratedSpawnResult.Subagent(SubagentSpawnResult.Rejected(reason.toSubagentSpawnRejection()))
            } else {
                OrchestratedSpawnResult.Root(RootSpawnOutcome.Rejected(reason))
            }

        // Verify derivation access on the candidate source before opening any remote file.
        if (source != null) {
            val db = requireGlobalDatabase(database, environmentBridge)
            if (db.reviewAgentTarget(source.agentId, AgentAction.Derive) !is AgentAccessDecision.Allowed) {
                return@globalOutcome rejectSpawn(SessionSpawnRejection.InvalidSource)
            }
        }

        val requestName = request.name
        val requestCwd = request.cwd
        val requestRunner = request.runner
        val inlineInitialMessage = request.initialMessage
        val initialMessageFile = request.initialMessageFile

        // Validate static inputs before creating any session or reading remote files.
        if (spawnSubagent) {
            if (requestName.isNullOrBlank()) {
                rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "name", phase = "spawn")
            }
            if (inlineInitialMessage == null && initialMessageFile == null) {
                rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = "initialMessage", phase = "spawn")
            }
            if (inlineInitialMessage != null && inlineInitialMessage.isBlank()) {
                rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = "initialMessage", phase = "spawn")
            }
        } else if (inlineInitialMessage != null || initialMessageFile != null) {
            if (agent == null) {
                rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Initial message submission is unavailable.")
            }
        }

        if (requestCwd is CliWorkspaceInput.Raw && !hasValidCliCwdSyntax(requestCwd.raw)) {
            rejectBusinessInput(BusinessInputRejectionReason.InvalidCwd, field = "cwd", phase = "spawn")
        }
        if (requestRunner is CliRunnerInput.Resolved) {
            val resolvedConfig = requestRunner.config
            if (resolvedConfig is LlmConfig.Acp && resolvedConfig.overrides.keys.any(String::isBlank)) {
                rejectBusinessInput(BusinessInputRejectionReason.InvalidModelConfiguration, field = "runner", phase = "spawn")
            }
        }

        val initialMessage: String? = when {
            inlineInitialMessage != null -> inlineInitialMessage
            initialMessageFile != null -> {
                val loaded = readRemoteFileText(
                    file = initialMessageFile,
                    field = "initialMessageFile",
                    phase = "spawn",
                    admission = admission,
                    environmentBridge = environmentBridge,
                )
                if (spawnSubagent) {
                    if (loaded.isBlank()) {
                        rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = "initialMessageFile", phase = "spawn")
                    }
                } else if (loaded.isEmpty()) {
                    rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = "initialMessageFile", phase = "spawn")
                }
                verifyCredentialBeforeWrite()
                loaded
            }
            else -> null
        }

        val folded = when (val result = foldOrchestratedSpawnOptions(
            admission = admission,
            sessions = sessions,
            providers = providers,
            unified = unified,
            environmentBridge = environmentBridge,
            cwdInput = requestCwd,
            runnerInput = requestRunner,
            source = source,
        )) {
            is OrchestratedOptionFold.Ready -> result
            is OrchestratedOptionFold.Rejected -> return@globalOutcome rejectSpawn(result.reason)
        }

        if (spawnSubagent) {
            val reply = sessions.spawnSubagent(
                SubagentSpawnRequest(
                    source = checkNotNull(source),
                    name = checkNotNull(requestName),
                    message = checkNotNull(initialMessage),
                    cwd = folded.cwd,
                    providerConfig = folded.provider,
                ),
                folded.conditions,
            )
            return@globalOutcome OrchestratedSpawnResult.Subagent(reply)
        }

        val spawned = when (val reply = sessions.spawnSession(
            SessionSpawnRequest(
                cwd = folded.cwd,
                providerConfig = folded.provider,
                source = source,
                name = requestName,
            ),
            folded.conditions,
        )) {
            is SessionSpawnResult.Created -> reply
            is SessionSpawnResult.Rejected -> return@globalOutcome OrchestratedSpawnResult.Root(
                RootSpawnOutcome.Rejected(reply.reason),
            )
        }

        val completionEventId = DynamicEventId.Completed(spawned.rootAgentId).encode()
        if (initialMessage == null) {
            return@globalOutcome OrchestratedSpawnResult.Root(
                RootSpawnOutcome.Created(
                    rootAgentId = spawned.rootAgentId,
                    invocationId = spawned.invocationId,
                    initialRevertClock = spawned.initialRevertClock,
                    submitted = false,
                    completionEventId = completionEventId,
                ),
            )
        }

        try {
            checkNotNull(agent).submit(
                spawned.rootAgentId,
                TurnControlRequests.Submit(
                    commandId = Uuid.generateV7().toString(),
                    content = listOf(ContentItem.InputText(initialMessage)),
                    expectedInvocationId = spawned.invocationId.takeIf(String::isNotEmpty),
                ),
            )
            OrchestratedSpawnResult.Root(
                RootSpawnOutcome.Created(
                    rootAgentId = spawned.rootAgentId,
                    invocationId = spawned.invocationId,
                    initialRevertClock = spawned.initialRevertClock,
                    submitted = true,
                    completionEventId = completionEventId,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            OrchestratedSpawnResult.Root(
                RootSpawnOutcome.Partial(
                    rootAgentId = spawned.rootAgentId,
                    initialRevertClock = spawned.initialRevertClock,
                    stage = RootSpawnStage.Submit,
                    effect = classifyRootSubmitFailureEffect(failure),
                    completionEventId = completionEventId,
                ),
            )
        }
    }
}

private sealed interface OrchestratedOptionFold {
    data class Ready(
        val cwd: AgentCwd?,
        val provider: LlmConfig?,
        val conditions: CreationConditions?,
    ) : OrchestratedOptionFold

    data class Rejected(val reason: SessionSpawnRejection) : OrchestratedOptionFold
}

private suspend fun CloudBusinessCall.foldOrchestratedSpawnOptions(
    admission: CloudAdmission,
    sessions: SessionOperations,
    providers: ProviderManager,
    unified: PostgresUnifiedSettingsStore,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    cwdInput: CliWorkspaceInput?,
    runnerInput: CliRunnerInput?,
    source: SessionSpawnSource?,
): OrchestratedOptionFold {
    var environments: List<EnvironmentDescriptor>? = null
    suspend fun loadEnvironments(): List<EnvironmentDescriptor> =
        environments ?: admission.read { environmentBridge.getEnvironments() }.also { environments = it }

    var defaults: CreationDefaults? = null
    suspend fun loadDefaults(): CreationDefaults = defaults ?: admission.read {
        val caller = identity.user
        unified.bind(caller).newSessionSettings { providerId ->
            providers.execution(caller).resolveCreationCatalog(providerId)
        }
    }.also { defaults = it }

    var callerFacts: CreationFacts? = null
    suspend fun loadCaller(src: SessionSpawnSource): CreationFacts? =
        callerFacts ?: sessions.readCreationFacts(src.agentId)?.also { callerFacts = it }

    var borrowedEnvironment: String? = null
    var borrowedWorkspace: AgentCwd? = null
    var usedOnlineFallback = false

    val resolvedCwd: AgentCwd? = when (cwdInput) {
        null -> null
        is CliWorkspaceInput.Exact -> cwdInput.cwd
        is CliWorkspaceInput.Raw -> when (val parsed = resolveCliCwd(cwdInput.raw, ::loadEnvironments)) {
            null -> rejectBusinessInput(BusinessInputRejectionReason.InvalidCwd, field = "cwd", phase = "resolve_environment")
            is CliCwd.Collision -> rejectBusinessTarget(BusinessTargetRejectionReason.AmbiguousCwd, phase = "resolve_environment")
            is CliCwd.Named -> when (val match = parsed.match) {
                EnvironmentNameMatch.Unknown -> return OrchestratedOptionFold.Rejected(SessionSpawnRejection.UnknownEnvironment)
                EnvironmentNameMatch.Ambiguous ->
                    rejectBusinessTarget(BusinessTargetRejectionReason.AmbiguousEnvironment, phase = "resolve_environment")
                EnvironmentNameMatch.Revoked -> return OrchestratedOptionFold.Rejected(SessionSpawnRejection.EnvironmentRevoked)
                is EnvironmentNameMatch.Unique -> when (match.environment.status) {
                    EnvironmentStatus.Online -> AgentCwd(match.environment.environmentId.value, parsed.cwd.path)
                    EnvironmentStatus.Offline -> return OrchestratedOptionFold.Rejected(SessionSpawnRejection.EnvironmentOffline)
                    EnvironmentStatus.Revoked -> return OrchestratedOptionFold.Rejected(SessionSpawnRejection.EnvironmentRevoked)
                }
            }
            is CliCwd.Path -> {
                val relative = !isAbsoluteOrHome(parsed.path)
                val environmentId = if (source != null) {
                    val base = loadCaller(source)?.cwd
                        ?: return OrchestratedOptionFold.Rejected(SessionSpawnRejection.InvalidSource)
                    if (relative) borrowedWorkspace = base
                    base.environmentId
                } else {
                    when (val workspace = loadDefaults().defaultWorkspace) {
                        is CreationDefaultWorkspace.Available -> {
                            if (relative) borrowedWorkspace = workspace.cwd
                            workspace.cwd.environmentId
                        }
                        CreationDefaultWorkspace.Unavailable ->
                            return OrchestratedOptionFold.Rejected(SessionSpawnRejection.UnknownEnvironment)
                        CreationDefaultWorkspace.Unset -> {
                            if (relative) {
                                return OrchestratedOptionFold.Rejected(SessionSpawnRejection.InvalidDirectory)
                            }
                            usedOnlineFallback = true
                            loadEnvironments()
                                .singleOrNull { it.status == EnvironmentStatus.Online }
                                ?.environmentId?.value
                                ?: return OrchestratedOptionFold.Rejected(SessionSpawnRejection.EnvironmentRequired)
                        }
                    }
                }
                borrowedEnvironment = environmentId
                AgentCwd(environmentId, parsed.path)
            }
        }
    }

    val expectedEnvironment = borrowedEnvironment
    val expectedWorkspace = borrowedWorkspace
    val expectedOnlineFallback = usedOnlineFallback
    val conditions = when {
        expectedEnvironment == null -> null
        source == null -> CreationConditions.forExternalRoot { current, _ ->
            when (val currentWorkspace = current.defaultWorkspace) {
                is CreationDefaultWorkspace.Available ->
                    if (currentWorkspace.cwd.environmentId == expectedEnvironment &&
                        (expectedWorkspace == null || currentWorkspace.cwd == expectedWorkspace)
                    ) null else SessionSpawnRejection.InvalidDirectory
                CreationDefaultWorkspace.Unavailable -> SessionSpawnRejection.InvalidDirectory
                CreationDefaultWorkspace.Unset ->
                    if (expectedOnlineFallback) null else SessionSpawnRejection.InvalidDirectory
            }
        }
        else -> CreationConditions(expectedEnvironment, expectedWorkspace)
    }

    val resolvedRunner: LlmConfig? = when (runnerInput) {
        null -> null
        is CliRunnerInput.Resolved -> runnerInput.config
        is CliRunnerInput.UnresolvedProvider -> {
            val catalogs = admission.read { providers.catalog(identity.user).currentCatalogs() }
            val entry = catalogs.firstOrNull {
                it.provider.id == runnerInput.providerId && ProviderCapability.Llm in it.provider.capabilities
            } ?: return OrchestratedOptionFold.Rejected(SessionSpawnRejection.ProviderUnavailable)
            if (!entry.isLlmCatalogConnected) {
                return OrchestratedOptionFold.Rejected(SessionSpawnRejection.ProviderUnavailable)
            }
            val effort = runnerInput.effort
            val tier = runnerInput.tier
            val candidate = when (entry.provider.protocol) {
                ProviderProtocol.ChatGptOAuth, ProviderProtocol.CodexApi -> {
                    val resolvedEffort = effort
                        ?: return OrchestratedOptionFold.Rejected(SessionSpawnRejection.InvalidConfiguration)
                    LlmConfig.Codex(entry.provider.id, runnerInput.model, resolvedEffort, tier)
                }
                ProviderProtocol.DeepSeekResponses -> {
                    if (tier != null || effort == null) {
                        return OrchestratedOptionFold.Rejected(SessionSpawnRejection.InvalidConfiguration)
                    }
                    LlmConfig.DeepSeek(entry.provider.id, runnerInput.model, effort)
                }
                ProviderProtocol.GeminiInteractions -> {
                    if (tier != null) {
                        return OrchestratedOptionFold.Rejected(SessionSpawnRejection.InvalidConfiguration)
                    }
                    LlmConfig.Gemini(entry.provider.id, runnerInput.model, thinkingLevel = effort)
                }
            }
            when (val admitted = entry.admit(candidate)) {
                is LlmAdmission.Ready -> admitted.config
                is LlmAdmission.Blocked -> when (admitted.reason) {
                    LlmBlockReason.ProviderUnavailable,
                    LlmBlockReason.LlmDisabled,
                    LlmBlockReason.CatalogDisconnected,
                    -> return OrchestratedOptionFold.Rejected(SessionSpawnRejection.ProviderUnavailable)
                    LlmBlockReason.ProtocolMismatch,
                    LlmBlockReason.LegacyFieldUnset,
                    LlmBlockReason.ModelMissing,
                    LlmBlockReason.RowIneligible,
                    LlmBlockReason.ParameterUnsupported,
                    -> return OrchestratedOptionFold.Rejected(SessionSpawnRejection.InvalidConfiguration)
                }
                LlmAdmission.Pending,
                LlmAdmission.Unknown,
                -> return OrchestratedOptionFold.Rejected(SessionSpawnRejection.InvalidConfiguration)
            }
        }
    }

    return OrchestratedOptionFold.Ready(resolvedCwd, resolvedRunner, conditions)
}

private fun SessionSpawnRejection.toSubagentSpawnRejection(): SubagentSpawnRejection = when (this) {
    SessionSpawnRejection.InvalidSource -> SubagentSpawnRejection.InvalidSource
    SessionSpawnRejection.InvalidConfiguration -> SubagentSpawnRejection.InvalidConfiguration
    SessionSpawnRejection.ProviderUnavailable -> SubagentSpawnRejection.ProviderUnavailable
    SessionSpawnRejection.UnknownEnvironment -> SubagentSpawnRejection.UnknownEnvironment
    SessionSpawnRejection.EnvironmentOffline -> SubagentSpawnRejection.EnvironmentOffline
    SessionSpawnRejection.EnvironmentRevoked -> SubagentSpawnRejection.EnvironmentRevoked
    SessionSpawnRejection.EnvironmentRequired, SessionSpawnRejection.InvalidDirectory ->
        SubagentSpawnRejection.InvalidDirectory
}

private fun classifyRootSubmitFailureEffect(failure: Exception): BusinessEffect {
    val rejected = when (val normalized = failure.normalizeRejection()) {
        is BusinessRejected -> normalized
        else -> (failure as? AgentOperationRejected)?.toBusinessRejected()
    }
    return when (rejected?.effect) {
        BusinessEffect.NotApplied, BusinessEffect.Partial -> BusinessEffect.Partial
        else -> BusinessEffect.Unknown
    }
}

private inline fun <reified T : Throwable> Throwable.hasCauseOfType(): Boolean =
    generateSequence(this) { it.cause }.any { it is T }
