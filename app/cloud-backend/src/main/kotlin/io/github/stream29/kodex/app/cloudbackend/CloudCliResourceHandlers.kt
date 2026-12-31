package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.queryAgentCwd
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.auth.withAuthenticatedAgentCaller
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.models.CallerHint
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentOwnerClass
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.UpdateProviderWireRequest
import io.github.stream29.kodex.rpc.models.UpsertApiKeyProviderWireRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellMode
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.utils.shellclient.ShellName

private suspend fun <T> CloudBusinessCall.withVerifiedResourceCaller(block: suspend () -> T): T {
    val host = identity.host ?: return block()
    return withAuthenticatedAgentCaller(host.agentId, host.invocationId, block)
}

/**
 * Authoritative `G61` (`renameEnvironment`) handler supporting ID-based renames and committed
 * visible by-name selection once before delegating to [EnvironmentInventory.renameChecked].
 *
 * Ready for 1-line wiring in `CloudEnvironmentBusinessRoutes.kt:44` alongside `handleRevokeEnvironment`.
 */
internal suspend fun CloudBusinessCall.handleRenameEnvironment(
    admission: CloudAdmission,
    inventory: EnvironmentInventory,
    body: BusinessRequests.RenameEnvironment,
): EnvironmentDescriptor = globalOutcome {
    admission.run {
        val owner = identity.user.requireWriteOwner(body.scope)
        val requestedName = body.environmentName
        val targetId = if (requestedName != null) {
            if ('\u0000' in requestedName) {
                rejectBusinessInput(
                    BusinessInputRejectionReason.InvalidArguments,
                    field = "environmentName",
                    phase = "resolve_environment",
                )
            }
            val matched = resolveAuthoritativeEnvironmentMatch(
                inventory.matchManagedEnvironment(identity.user, requestedName),
                phase = "resolve_environment",
            )
            inventory.requireEnvironment(identity.user, matched.environmentId, owner)
            matched.environmentId
        } else {
            val explicitId = checkNotNull(body.environmentId)
            inventory.requireEnvironment(identity.user, explicitId, owner)
            explicitId
        }
        inventory.renameChecked(identity.user, owner, targetId, body.displayName)
    }
}

/**
 * Authoritative `G103` (`upsertAcpClientConfig`) handler preserving direct `environmentId` calls
 * while resolving by-name `environmentName` calls once against committed visible environments.
 */
internal suspend fun CloudBusinessCall.handleUpsertAcpClientConfig(
    admission: CloudAdmission,
    acp: AcpClientConfigService,
    inventory: EnvironmentInventory?,
    environmentBridge: CloudEnvironmentRuntimeBridge?,
    body: BusinessRequests.UpsertAcpClientConfig,
): AcpClientConfig {
    val user = identity.user
    val owner = user.requireWriteOwner(body.scope)
    if (body.name.isBlank() || '\u0000' in body.name) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "name", phase = "upsert_acp_client")
    }
    if (body.command.isBlank() || '\u0000' in body.command) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "command", phase = "upsert_acp_client")
    }
    if (body.args.any { '\u0000' in it }) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "args", phase = "upsert_acp_client")
    }
    return globalOutcome {
        admission.run {
            val explicitEnvironmentId = body.environmentId
            val resolvedEnvironmentId = if (explicitEnvironmentId != null) {
                explicitEnvironmentId
            } else {
                val selector = checkNotNull(body.environmentName)
                if ('\u0000' in selector) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.InvalidArguments,
                        field = "environmentName",
                        phase = "resolve_environment",
                    )
                }
                val resolvedInventory = inventory
                    ?: environmentBridge?.currentHub()?.channel?.inventory
                    ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Environment inventory is unavailable.")
                val matched = resolveAuthoritativeEnvironmentMatch(
                    resolvedInventory.matchManagedEnvironment(user, selector),
                    phase = "resolve_environment",
                )
                val bound = resolvedInventory.bindEnvironment(user, matched.environmentId)
                val boundOwner = bound?.owner
                if (bound == null || boundOwner == null || boundOwner == ResourceOwner.Platform || !owner.isDownwardClosedReference(boundOwner)) {
                    rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
                }
                bound.environmentId.value
            }
            acp.upsertChecked(user, owner, body.id, body.name, resolvedEnvironmentId, body.command, body.args, body.defaults)
        }
    }
}

/**
 * Reads an API key from a daemon-side [RemoteFileRef] strictly after scope/target authorization,
 * applies the existing CLI secret-trim rule, rejects blank keys with 422 `INPUT_REJECTED`, and
 * re-verifies the caller credential before returning the secret for immediate write-only use.
 */
internal suspend fun CloudBusinessCall.readProviderApiKeyFromFile(
    admission: CloudAdmission,
    environmentBridge: CloudEnvironmentRuntimeBridge?,
    file: RemoteFileRef,
    field: String,
    phase: String,
): String {
    val bridge = environmentBridge
        ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Daemon file access is unavailable.")
    val secret = readRemoteFileText(
        file = file,
        field = field,
        phase = phase,
        admission = admission,
        environmentBridge = bridge,
    ).trim()
    if (secret.isEmpty()) {
        rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = field, phase = phase)
    }
    if ('\u0000' in secret) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = field, phase = phase)
    }
    verifyCredentialBeforeWrite()
    return secret
}

/**
 * Shared `G90` (`upsertApiKeyProvider`) handler consuming [UpsertApiKeyProviderWireRequest].
 * Verifies write scope (and target provider ownership when updating by `id`) strictly before
 * reading any daemon-side [UpsertApiKeyProviderWireRequest.apiKeyFile]; `callerHint` never grants
 * file-source authority.
 */
internal suspend fun CloudBusinessCall.handleUpsertApiKeyProvider(
    admission: CloudAdmission,
    providers: ProviderManager,
    environmentBridge: CloudEnvironmentRuntimeBridge?,
    request: UpsertApiKeyProviderWireRequest,
): ProviderSummary {
    val apiKeyFile = request.apiKeyFile
    if (request.apiKey != null && apiKeyFile != null) {
        rejectBusinessInput(
            BusinessInputRejectionReason.MutuallyExclusiveOptions,
            field = "apiKeyFile",
            phase = "upsert_provider",
        )
    }
    identity.user.requireWriteOwner(request.scope)
    val effective = if (apiKeyFile != null) {
        val existingId = request.id
        if (existingId != null) {
            // Confirm target provider visibility and scope ownership before opening a remote secret file.
            admission.read { providers.requireProviderScope(identity.user, existingId, request.scope) }
        }
        val secret = readProviderApiKeyFromFile(
            admission = admission,
            environmentBridge = environmentBridge,
            file = apiKeyFile,
            field = "apiKeyFile",
            phase = "upsert_provider",
        )
        request.toDomainRequest(resolvedApiKey = secret)
    } else {
        request.toDomainRequest()
    }
    return globalOutcome { admission.run { providers.upsertApiKey(identity.user, effective) } }
}

/**
 * Shared `G91` (`updateProvider`) handler consuming [UpdateProviderWireRequest].
 * Verifies write scope and target provider ownership strictly before reading any daemon-side
 * [UpdateProviderWireRequest.apiKeyFile]; `callerHint` never grants file-source authority.
 */
internal suspend fun CloudBusinessCall.handleUpdateProvider(
    admission: CloudAdmission,
    providers: ProviderManager,
    environmentBridge: CloudEnvironmentRuntimeBridge?,
    request: UpdateProviderWireRequest,
): ProviderSummary {
    val apiKeyFile = request.apiKeyFile
    if (request.apiKey != null && apiKeyFile != null) {
        rejectBusinessInput(
            BusinessInputRejectionReason.MutuallyExclusiveOptions,
            field = "apiKeyFile",
            phase = "update_provider",
        )
    }
    identity.user.requireWriteOwner(request.scope)
    val effective = if (apiKeyFile != null) {
        // Confirm target provider visibility and scope ownership before opening a remote secret file.
        admission.read { providers.requireProviderScope(identity.user, request.id, request.scope) }
        val secret = readProviderApiKeyFromFile(
            admission = admission,
            environmentBridge = environmentBridge,
            file = apiKeyFile,
            field = "apiKeyFile",
            phase = "update_provider",
        )
        request.toDomainRequest(resolvedApiKey = secret)
    } else {
        request.toDomainRequest()
    }
    return globalOutcome { admission.run { providers.update(identity.user, effective) } }
}

/** Initial authoritative environment selection for shell/script catalog routes (`G110`–`G114`). */
internal data class SelectedShellEnvironment(
    val environmentId: EnvironmentId,
    val owner: ResourceOwner,
)

internal fun ResourceOwner.toEnvironmentOwnerClass(): EnvironmentOwnerClass = when (this) {
    is ResourceOwner.User -> EnvironmentOwnerClass.User
    is ResourceOwner.Tenant -> EnvironmentOwnerClass.Tenant
    ResourceOwner.Platform -> EnvironmentOwnerClass.Platform
}

/**
 * Resolves the target environment for `G110`–`G114` (`script list/add/update/remove/refresh`):
 * - Explicit [environmentId]: binds committed visible environment once.
 * - Explicit [environmentName]: resolves authoritatively via [EnvironmentInventory.matchManagedEnvironment].
 * - Implicit (both null): resolves verified `AgentCli` host or `Operator` [callerHint] agent `cwd`
 *   after `AgentAction.History` review without falling back if the bound environment is inactive;
 *   when no agent context applies, selects the unique online (or sole active) environment.
 */
internal suspend fun CloudBusinessCall.resolveShellTargetEnvironment(
    admission: CloudAdmission,
    inventory: EnvironmentInventory,
    database: PostgresDatabase?,
    readAgentCwd: (suspend (AgentId) -> AgentCwd?)?,
    explicitEnvironmentId: EnvironmentId? = null,
    environmentName: String? = null,
    callerHint: CallerHint? = null,
    expectedOwner: ResourceOwner? = null,
    phase: String,
): SelectedShellEnvironment {
    require(explicitEnvironmentId == null || environmentName == null) {
        "Cannot specify both explicitEnvironmentId and environmentName."
    }
    if (explicitEnvironmentId != null) {
        val bound = admission.read { inventory.bindEnvironment(identity.user, explicitEnvironmentId) }
        val boundOwner = bound?.owner
        if (bound == null || boundOwner == null || (expectedOwner != null && boundOwner != expectedOwner)) {
            rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
        }
        return SelectedShellEnvironment(bound.environmentId, boundOwner)
    }
    if (environmentName != null) {
        if (environmentName.isBlank() || '\u0000' in environmentName) {
            rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "environmentName", phase = phase)
        }
        val matched = resolveAuthoritativeEnvironmentMatch(
            admission.read { inventory.matchManagedEnvironment(identity.user, environmentName) },
            phase = "resolve_environment",
        )
        // Re-verify the initial by-name match against committed state without falling back.
        val bound = admission.read { inventory.bindEnvironment(identity.user, matched.environmentId) }
        val boundOwner = bound?.owner
        if (bound == null || boundOwner == null || (expectedOwner != null && boundOwner != expectedOwner)) {
            rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
        }
        return SelectedShellEnvironment(bound.environmentId, boundOwner)
    }

    val active = admission.read { inventory.list(identity.user) }
        .filter { !isTombstoneEnvironment(it) && it.status != EnvironmentStatus.Revoked }

    val callerAgentId = resolveCallerHint(callerHint).agentId
    val boundSelected = if (callerAgentId != null) {
        val db = database ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Database access is unavailable.")
        val cwdLoader: suspend (AgentId) -> AgentCwd? = readAgentCwd
            ?: { id -> db.suspendTransaction { queryAgentCwd(id) } }
        val boundId = withVerifiedResourceCaller {
            if (db.reviewAgentTarget(callerAgentId, AgentAction.History) !is AgentAccessDecision.Allowed) {
                rejectBusinessTarget(BusinessTargetRejectionReason.InvalidCallerHint, phase = phase)
            }
            cwdLoader(callerAgentId)?.environmentId?.trim().orEmpty()
        }
        if (boundId.isNotEmpty()) {
            // Never fall back to another online/active environment when the agent's bound environment is gone.
            active.firstOrNull { it.environmentId.value == boundId }
                ?: rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = phase)
        } else {
            null
        }
    } else {
        null
    }
    val selected = boundSelected ?: run {
        val online = active.filter { it.status == EnvironmentStatus.Online }
        when {
            online.size == 1 -> online.single()
            online.isEmpty() && active.size == 1 -> active.single()
            active.isEmpty() -> rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = phase)
            else -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRequired, phase = phase)
        }
    }

    // Confirm the initially selected candidate is still valid in committed state; never fall back.
    val committed = admission.read { inventory.bindEnvironment(identity.user, selected.environmentId) }
        ?: rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = phase)
    val committedOwner = committed.owner
        ?: rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
    if (expectedOwner != null && committedOwner != expectedOwner) {
        rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
    }
    return SelectedShellEnvironment(committed.environmentId, committedOwner)
}

private fun requireValidShellName(raw: String, field: String, phase: String): String {
    val trimmed = raw.trim()
    return try {
        ShellName(trimmed).value
    } catch (_: IllegalArgumentException) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = field, phase = phase)
    }
}

/**
 * Shared `G110` (`listEnvironmentShells`) handler returning [EnvironmentShellCatalog] populated
 * with the initial selected environment's [EnvironmentOwnerClass] before any concurrent transfer.
 */
internal suspend fun CloudBusinessCall.handleListEnvironmentShells(
    admission: CloudAdmission,
    inventory: EnvironmentInventory,
    shells: ShellCatalogService,
    database: PostgresDatabase? = null,
    readAgentCwd: (suspend (AgentId) -> AgentCwd?)? = null,
    explicitEnvironmentId: EnvironmentId? = null,
    environmentName: String? = null,
    callerHint: CallerHint? = null,
): EnvironmentShellCatalog = globalOutcome {
    val selected = resolveShellTargetEnvironment(
        admission = admission,
        inventory = inventory,
        database = database,
        readAgentCwd = readAgentCwd,
        explicitEnvironmentId = explicitEnvironmentId,
        environmentName = environmentName,
        callerHint = callerHint,
        expectedOwner = null,
        phase = "script_list",
    )
    admission.read { shells.list(selected.environmentId) }
        .copy(ownerClass = selected.owner.toEnvironmentOwnerClass())
}

/**
 * Shared `G111` (`upsertEnvironmentShell`) handler supporting direct/by-name/implicit environment
 * selection and post-authorization remote [scriptFile] evaluation (`script add` / `script update`),
 * returning [EnvironmentShellCatalog] with the initially selected environment's [EnvironmentOwnerClass].
 */
internal suspend fun CloudBusinessCall.handleUpsertEnvironmentShell(
    admission: CloudAdmission,
    inventory: EnvironmentInventory,
    shells: ShellCatalogService,
    environmentBridge: CloudEnvironmentRuntimeBridge? = null,
    database: PostgresDatabase? = null,
    readAgentCwd: (suspend (AgentId) -> AgentCwd?)? = null,
    explicitEnvironmentId: EnvironmentId? = null,
    environmentName: String? = null,
    callerHint: CallerHint? = null,
    name: String,
    mode: UpsertEnvironmentShellMode,
    base: String? = null,
    script: String? = null,
    scriptFile: RemoteFileRef? = null,
    description: String? = null,
    scope: ResourceScope? = null,
): EnvironmentShellCatalog = globalOutcome {
    val phase = if (mode == UpsertEnvironmentShellMode.CreateOnly) "script_add" else "script_update"
    val validName = requireValidShellName(name, field = "name", phase = phase)
    val validBase = base?.let { requireValidShellName(it, field = "base", phase = phase) }
    if (script != null && scriptFile != null) {
        rejectBusinessInput(BusinessInputRejectionReason.MutuallyExclusiveOptions, field = "script", phase = phase)
    }
    if (mode == UpsertEnvironmentShellMode.CreateOnly && script == null && scriptFile == null) {
        rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = "script", phase = phase)
    }
    val owner = identity.user.requireWriteOwner(scope)
    val selected = resolveShellTargetEnvironment(
        admission = admission,
        inventory = inventory,
        database = database,
        readAgentCwd = readAgentCwd,
        explicitEnvironmentId = explicitEnvironmentId,
        environmentName = environmentName,
        callerHint = callerHint,
        expectedOwner = owner,
        phase = phase,
    )
    val resolvedScript = if (scriptFile != null) {
        val bridge = environmentBridge
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Daemon file access is unavailable.")
        val loaded = readRemoteFileText(
            file = scriptFile,
            field = "scriptFile",
            phase = phase,
            admission = admission,
            environmentBridge = bridge,
        )
        if (loaded.isBlank()) {
            rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = "scriptFile", phase = phase)
        }
        if ('\u0000' in loaded) {
            rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "scriptFile", phase = phase)
        }
        verifyCredentialBeforeWrite()
        loaded
    } else {
        if (script != null) {
            if (script.isBlank()) {
                rejectBusinessInput(BusinessInputRejectionReason.EmptyInput, field = "script", phase = phase)
            }
            if ('\u0000' in script) {
                rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "script", phase = phase)
            }
        }
        script
    }
    admission.run {
        shells.upsert(
            environmentId = selected.environmentId,
            expectedOwner = owner,
            name = validName,
            mode = mode,
            base = validBase,
            script = resolvedScript,
            description = description,
        )
    }.copy(ownerClass = selected.owner.toEnvironmentOwnerClass())
}

/**
 * Shared `G112` (`deleteEnvironmentShell`) handler supporting direct/by-name/implicit environment
 * selection and returning [EnvironmentShellCatalog] with the initially selected environment's
 * [EnvironmentOwnerClass].
 */
internal suspend fun CloudBusinessCall.handleDeleteEnvironmentShell(
    admission: CloudAdmission,
    inventory: EnvironmentInventory,
    shells: ShellCatalogService,
    database: PostgresDatabase? = null,
    readAgentCwd: (suspend (AgentId) -> AgentCwd?)? = null,
    explicitEnvironmentId: EnvironmentId? = null,
    environmentName: String? = null,
    callerHint: CallerHint? = null,
    name: String,
    scope: ResourceScope? = null,
): EnvironmentShellCatalog = globalOutcome {
    val validName = requireValidShellName(name, field = "name", phase = "script_remove")
    val owner = identity.user.requireWriteOwner(scope)
    val selected = resolveShellTargetEnvironment(
        admission = admission,
        inventory = inventory,
        database = database,
        readAgentCwd = readAgentCwd,
        explicitEnvironmentId = explicitEnvironmentId,
        environmentName = environmentName,
        callerHint = callerHint,
        expectedOwner = owner,
        phase = "script_remove",
    )
    admission.run {
        shells.removeDerived(owner, DeleteEnvironmentShellRequest(selected.environmentId, validName, scope))
    }.copy(ownerClass = selected.owner.toEnvironmentOwnerClass())
}

/**
 * Shared `G114` (`refreshEnvironmentShells`) handler supporting direct/by-name/implicit
 * environment selection and returning [EnvironmentShellCatalog] with the initially selected
 * environment's [EnvironmentOwnerClass].
 */
internal suspend fun CloudBusinessCall.handleRefreshEnvironmentShells(
    admission: CloudAdmission,
    inventory: EnvironmentInventory,
    shells: ShellCatalogService,
    database: PostgresDatabase? = null,
    readAgentCwd: (suspend (AgentId) -> AgentCwd?)? = null,
    explicitEnvironmentId: EnvironmentId? = null,
    environmentName: String? = null,
    callerHint: CallerHint? = null,
    scope: ResourceScope? = null,
): EnvironmentShellCatalog = globalOutcome {
    val owner = identity.user.requireWriteOwner(scope)
    val selected = resolveShellTargetEnvironment(
        admission = admission,
        inventory = inventory,
        database = database,
        readAgentCwd = readAgentCwd,
        explicitEnvironmentId = explicitEnvironmentId,
        environmentName = environmentName,
        callerHint = callerHint,
        expectedOwner = owner,
        phase = "script_refresh",
    )
    admission.run { daemon { shells.refresh(selected.environmentId, owner) } }
        .copy(ownerClass = selected.owner.toEnvironmentOwnerClass())
}
