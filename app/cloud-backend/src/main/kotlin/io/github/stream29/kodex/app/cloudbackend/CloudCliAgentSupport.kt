package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentsession.SessionRejectionReason
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.AgentCallerVerifier
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.cli.contract.CliCwd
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
import io.github.stream29.kodex.env.protocol.isCwdEnvironmentName
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.env.protocol.matchEnvironmentName
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.isAbsolutePathForPlatform
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.llm.ExecutionAdmission
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.models.AgentTargetToken
import io.github.stream29.kodex.rpc.models.CallerHint
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal const val CloudAgentRemoteTextMaxBytes: Int = 1024 * 1024

private val StrictAgentCliJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
}

/**
 * Backend-owned collaborators required by shared Agent business routes (`A43`, `A57`, `A58`, `A61`,
 * `A74`–`A82`) without depending on `:cli-server` or introducing new domain state.
 */
internal class CloudAgentCliSupport(
    val database: PostgresDatabase,
    val admission: CloudAdmission,
    val environments: EnvironmentInventory,
    val environmentBridge: CloudEnvironmentRuntimeBridge,
    val providers: ProviderManager,
    val executionAdmission: ExecutionAdmission,
    val readRootLifecycle: suspend (AgentId) -> SessionLifecycle,
)

/**
 * Resolves an optional Agent target using the authenticated `AgentCli` host first (ignoring any
 * client-supplied [callerHint]), and falls back to [callerHint] for Operator target location only.
 */
internal fun CloudBusinessCall.resolveAgentTargetOrDefault(
    explicit: AgentId?,
    callerHint: CallerHint?,
    phase: String,
): AgentId {
    if (explicit != null) return explicit
    identity.host?.let { return it.agentId }
    return callerHint?.agentId ?: rejectBusinessTarget(BusinessTargetRejectionReason.MissingTarget, phase = phase)
}

/**
 * Resolves `BusinessParameters.AgentOrSelf` (`A61`): numeric IDs were already reviewed by
 * `CloudBusinessAccess` (ignoring [callerHint]); literal `"self"` resolves from the authenticated
 * `AgentCli` host first (ignoring [callerHint]) or falls back to Operator [callerHint] for target
 * location only, and always requires a real-ID `requireAgentOwner` check in the handler.
 */
internal fun CloudBusinessCall.resolveSelfOrNumericTarget(
    token: AgentTargetToken,
    callerHint: TurnControlRequests.CallerHint? = null,
    phase: String,
): Pair<AgentId, Boolean> {
    token.agentIdOrNull?.let { return it to false }
    identity.host?.let { return it.agentId to true }
    callerHint?.agentId?.let { return it to true }
    rejectBusinessTarget(BusinessTargetRejectionReason.MissingTarget, phase = phase)
}

/**
 * Authoritatively resolves a Current-head CLI `A61` ([TurnControlRequests.SwitchLlm]) request:
 * resolves optional `rawCwd` and `unresolvedProvider` server-side, reads the target's current head
 * and settings from one snapshot, runs same-head [ExecutionAdmission.resolve] preflight when the
 * caller owns the target, re-verifies the credential, and returns a clean [TurnControlRequests.SwitchLlm]
 * bound to that exact `head.revertClock`.
 */
internal suspend fun CloudBusinessCall.resolveSwitchLlmCurrent(
    support: CloudAgentCliSupport,
    target: AgentId,
    request: TurnControlRequests.SwitchLlm,
    agent: AgentControlOperations,
): TurnControlRequests.SwitchLlm {
    val rawCwd = request.rawCwd
    val unresolvedProvider = request.unresolvedProvider
    val explicitIntent = request.intent
    val workspace: ExecutionWorkspace? = rawCwd?.let { raw ->
        val resolved = when (val resolvedCwd = resolveCliCwd(raw) {
            support.admission.read { support.environmentBridge.getEnvironments() }
        }) {
            null -> rejectBusinessInput(BusinessInputRejectionReason.InvalidCwd, field = "rawCwd", phase = "preflight")
            is CliCwd.Collision -> rejectBusinessTarget(BusinessTargetRejectionReason.AmbiguousCwd, phase = "preflight")
            is CliCwd.Path -> return@let ExecutionWorkspace(resolvedCwd.path)
            is CliCwd.Named -> resolvedCwd
        }
        val named = resolved.cwd
        when (val match = resolved.match) {
            is EnvironmentNameMatch.Unique -> when (match.environment.status) {
                EnvironmentStatus.Revoked ->
                    rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRevoked, phase = "preflight")
                EnvironmentStatus.Online,
                EnvironmentStatus.Offline,
                -> ExecutionWorkspace(named.path, match.environment.environmentId.value)
            }
            EnvironmentNameMatch.Unknown ->
                rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = "preflight")
            EnvironmentNameMatch.Ambiguous ->
                rejectBusinessTarget(BusinessTargetRejectionReason.AmbiguousEnvironment, phase = "preflight")
            EnvironmentNameMatch.Revoked ->
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRevoked, phase = "preflight")
        }
    }

    val resolvedProvider: LlmConfig? = unresolvedProvider?.let { unresolved ->
        val catalogs = support.admission.read { support.providers.catalog(user).currentCatalogs() }
        val entry = catalogs.firstOrNull { it.provider.id == unresolved.providerId }
            ?: rejectBusinessInput(
                BusinessInputRejectionReason.InvalidModelConfiguration,
                field = "unresolvedProvider",
                phase = "preflight",
            )
        if (ProviderCapability.Llm !in entry.provider.capabilities) {
            rejectBusinessInput(
                BusinessInputRejectionReason.InvalidModelConfiguration,
                field = "unresolvedProvider",
                phase = "preflight",
            )
        }
        val effort = unresolved.effort
        val tier = unresolved.tier
        when (entry.provider.protocol) {
            ProviderProtocol.ChatGptOAuth, ProviderProtocol.CodexApi -> {
                val resolvedEffort = effort ?: rejectBusinessInput(
                    BusinessInputRejectionReason.InvalidModelConfiguration,
                    field = "unresolvedProvider",
                    phase = "preflight",
                )
                LlmConfig.Codex(entry.provider.id, unresolved.model, resolvedEffort, tier)
            }
            ProviderProtocol.DeepSeekResponses -> {
                if (tier != null || effort == null) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.InvalidModelConfiguration,
                        field = "unresolvedProvider",
                        phase = "preflight",
                    )
                }
                LlmConfig.DeepSeek(entry.provider.id, unresolved.model, effort)
            }
            ProviderProtocol.GeminiInteractions -> {
                if (tier != null) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.InvalidModelConfiguration,
                        field = "unresolvedProvider",
                        phase = "preflight",
                    )
                }
                LlmConfig.Gemini(entry.provider.id, unresolved.model, thinkingLevel = effort)
            }
        }
    }

    val intent: ExecutionConfigurationIntent = when {
        resolvedProvider != null -> ExecutionConfigurationIntent.Target(workspace, resolvedProvider)
        explicitIntent is ExecutionConfigurationIntent.Target -> {
            val config = explicitIntent.config
            if (config is LlmConfig.Acp && config.overrides.keys.any(String::isBlank)) {
                rejectBusinessInput(
                    BusinessInputRejectionReason.InvalidModelConfiguration,
                    field = "intent",
                    phase = "preflight",
                )
            }
            if (workspace != null) explicitIntent.copy(cwd = workspace) else explicitIntent
        }
        explicitIntent != null -> explicitIntent
        workspace != null -> ExecutionConfigurationIntent.Workspace(workspace)
        else -> rejectBusinessInput(
            BusinessInputRejectionReason.InvalidModelConfiguration,
            field = "intent",
            phase = "preflight",
        )
    }

    val configHead = try {
        agent.readConfigurationHead(target)
    } catch (failure: AgentOperationRejected) {
        if (failure.reason == SessionRejectionReason.AGENT_NOT_INITIALIZED) {
            rejectBusinessTarget(BusinessTargetRejectionReason.InvalidSource, phase = "preflight")
        }
        throw failure
    }
    if (configHead.owner.userId == originalAgentCaller().userId) {
        val field = when {
            unresolvedProvider != null -> "unresolvedProvider"
            explicitIntent != null -> "intent"
            else -> "rawCwd"
        }
        val admitted = try {
            support.executionAdmission.resolve(configHead.settings, intent)
        } catch (rejected: RejectedControl) {
            rethrowSwitchLlmPreflightRejection(rejected, field)
        }
        admitted.releaseGuard?.invoke()
    }
    // Re-verify caller credential after any catalog/VFS preflight I/O before enqueueing control.
    currentCoroutineContext()[AgentCallerVerifier]?.verify?.invoke()
    return TurnControlRequests.SwitchLlm(
        commandId = request.commandId,
        targetRevertClock = configHead.head.revertClock,
        intent = intent,
        resume = request.resume,
    )
}

private fun rethrowSwitchLlmPreflightRejection(
    rejected: RejectedControl,
    field: String,
): Nothing {
    if (rejected.code == "FORBIDDEN") {
        rejectBusiness(BusinessErrorCode.FORBIDDEN)
    }
    val lowered = rejected.message.orEmpty().lowercase()
    when (rejected.code) {
        SwitchLlmRejection.InvalidWorkspace.name ->
            rejectBusinessInput(
                BusinessInputRejectionReason.InvalidCwd,
                field = "rawCwd",
                phase = "preflight",
                cause = rejected,
            )

        SwitchLlmRejection.TargetUnavailable.name -> when {
            "offline" in lowered || "no execution environment is connected" in lowered ->
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = "preflight")

            "target environment is unavailable" in lowered ->
                rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = "preflight")

            else ->
                rejectBusinessInput(
                    BusinessInputRejectionReason.InvalidModelConfiguration,
                    field = field,
                    phase = "preflight",
                    cause = rejected,
                )
        }

        else ->
            rejectBusinessInput(
                BusinessInputRejectionReason.InvalidModelConfiguration,
                field = field,
                phase = "preflight",
                cause = rejected,
            )
    }
}

internal suspend fun CloudAgentCliSupport.resolveDisplayEnvironmentName(
    user: UserContext,
    environmentId: String,
): String? {
    val snapshot = admission.read { environments.snapshot(user) }
    return snapshot
        .singleOrNull { it.environmentId.value == environmentId && !isTombstoneEnvironment(it) }
        ?.displayName
        ?.takeIf(::isCwdEnvironmentName)
}

/**
 * Reads a UTF-8 text file via the existing daemon VFS after target authorization and re-verifies
 * the caller credential before returning. Operator callers without an explicit environment prefix
 * may read only an absolute or `~/` path on the unique online environment; `callerHint` never
 * grants a file source.
 */
internal suspend fun CloudBusinessCall.readAgentRemoteText(
    support: CloudAgentCliSupport,
    ref: RemoteFileRef,
    field: String,
    phase: String,
    maxBytes: Int = CloudAgentRemoteTextMaxBytes,
): String {
    val (environmentId, workingDirectory, path) = resolveRemoteFileSource(support, ref, field, phase)
    val channel = support.environmentBridge.currentHub()?.channel
        ?: rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
    val bound = support.environments.bindEnvironment(originalAgentCaller(), environmentId)
        ?: rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = phase)
    when (bound.status) {
        EnvironmentStatus.Online -> Unit
        EnvironmentStatus.Revoked ->
            rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRevoked, phase = phase)
        EnvironmentStatus.Offline ->
            rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
    }
    val result = daemon {
        EnvironmentFileSystem(channel, environmentId).readFile(
            path = path,
            maxBytes = maxBytes.toLong(),
            workingDirectory = workingDirectory,
        )
    }
    val file = when (result) {
        is RemoteExecutionResult.Success -> result.value
        is RemoteExecutionResult.Failure -> {
            when ((result.state as? RemoteCallState.FailedToolError)?.code) {
                "PROCESS_FD_PATH_UNSUPPORTED",
                "NON_REGULAR_FILE_UNSUPPORTED",
                FileReadError.NotRegular,
                -> rejectBusinessInput(BusinessInputRejectionReason.DisallowedFileSource, field = field, phase = phase)

                FileReadError.NotFound,
                -> rejectBusinessInput(BusinessInputRejectionReason.InvalidFilePath, field = field, phase = phase)
            }
            if ((result.state as? RemoteCallState.FailedNotDispatched)?.reason == NotDispatchedReason.EnvironmentOffline) {
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
            }
            rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Could not read remote file on environment.")
        }
    }
    val bytes = when (file.outcome) {
        is FileReadOutcome.Completed -> checkNotNull(file.bytes)
        is FileReadOutcome.TooLarge -> rejectBusinessInput(
            BusinessInputRejectionReason.FileTooLarge,
            field = field,
            phase = phase,
        )
        is FileReadOutcome.RevisionMismatch -> error("Unconditional remote file read rejected by daemon.")
    }
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (failure: CharacterCodingException) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidFileUtf8, field = field, phase = phase, cause = failure)
    }
    // Re-verify caller credential after VFS I/O before entering any write operation.
    currentCoroutineContext()[AgentCallerVerifier]?.verify?.invoke()
    return text
}

internal suspend fun <T> CloudBusinessCall.readAgentRemoteJsonObject(
    support: CloudAgentCliSupport,
    ref: RemoteFileRef,
    deserializer: DeserializationStrategy<T>,
    field: String,
    phase: String,
    invalidPayloadReason: BusinessInputRejectionReason,
    maxBytes: Int = CloudAgentRemoteTextMaxBytes,
): T {
    val text = readAgentRemoteText(support, ref, field, phase, maxBytes)
    val element = try {
        StrictAgentCliJson.parseToJsonElement(text)
    } catch (failure: IllegalArgumentException) {
        rejectBusinessInput(BusinessInputRejectionReason.InvalidJsonPayload, field = field, phase = phase, cause = failure)
    }
    val obj = element as? JsonObject
        ?: rejectBusinessInput(BusinessInputRejectionReason.InvalidJsonObject, field = field, phase = phase)
    return try {
        StrictAgentCliJson.decodeFromJsonElement(deserializer, obj)
    } catch (failure: IllegalArgumentException) {
        rejectBusinessInput(invalidPayloadReason, field = field, phase = phase, cause = failure)
    }
}

private data class ResolvedRemoteFileSource(
    val environmentId: EnvironmentId,
    val workingDirectory: String,
    val path: String,
)

private suspend fun CloudBusinessCall.resolveRemoteFileSource(
    support: CloudAgentCliSupport,
    ref: RemoteFileRef,
    field: String,
    phase: String,
): ResolvedRemoteFileSource {
    val explicitEnvironment = ref.environment
    if (explicitEnvironment != null) {
        val env = resolveExplicitOnlineEnvironment(support, explicitEnvironment, phase)
        return ResolvedRemoteFileSource(env.environmentId, "~", ref.path)
    }
    val rawPath = ref.path
    val separator = rawPath.indexOf(':')
    val windowsDrive = separator == 1 &&
        (rawPath[0] in 'A'..'Z' || rawPath[0] in 'a'..'z') &&
        (rawPath.getOrNull(2) == '/' || rawPath.getOrNull(2) == '\\')
    val qualified = separator >= 0 && !windowsDrive && rawPath.take(separator).none { it == '/' || it == '\\' }
    if (qualified) {
        val selector = rawPath.substring(0, separator)
        val actualPath = rawPath.substring(separator + 1)
        if (selector.isBlank() || actualPath.isBlank()) {
            rejectBusinessInput(BusinessInputRejectionReason.InvalidFilePath, field = field, phase = phase)
        }
        val env = resolveExplicitOnlineEnvironment(support, selector, phase)
        return ResolvedRemoteFileSource(env.environmentId, "~", actualPath)
    }
    val host = identity.host
    if (host != null) {
        val base = if (isAbsoluteOrHomePath(rawPath)) {
            "~"
        } else {
            ref.callerCwd?.takeIf { it.isNotBlank() && '\u0000' !in it }
                ?: rejectBusinessInput(
                    BusinessInputRejectionReason.RelativePathRequiresEnvironment,
                    field = field,
                    phase = phase,
                )
        }
        return ResolvedRemoteFileSource(host.environmentId, base, rawPath)
    }
    if (!isAbsoluteOrHomePath(rawPath)) {
        rejectBusinessInput(BusinessInputRejectionReason.RelativePathRequiresEnvironment, field = field, phase = phase)
    }
    val online = support.admission.read { support.environmentBridge.getEnvironments() }
        .filter { it.status == EnvironmentStatus.Online && !isTombstoneEnvironment(it) }
    return when (online.size) {
        0 -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
        1 -> {
            val env = online.single()
            if (!isAbsoluteOrHomePath(rawPath, env.osPlatform)) {
                rejectBusinessInput(
                    BusinessInputRejectionReason.PathNotAbsoluteOnEnvironment,
                    field = field,
                    phase = phase,
                )
            }
            ResolvedRemoteFileSource(env.environmentId, "~", rawPath)
        }
        else -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRequired, phase = phase)
    }
}

private suspend fun resolveExplicitOnlineEnvironment(
    support: CloudAgentCliSupport,
    selector: String,
    phase: String,
): EnvironmentDescriptor {
    val environments = support.admission.read { support.environmentBridge.getEnvironments() }
    return when (val match = environments.matchEnvironmentName(selector)) {
        EnvironmentNameMatch.Unknown -> rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = phase)
        EnvironmentNameMatch.Ambiguous -> rejectBusinessTarget(BusinessTargetRejectionReason.AmbiguousEnvironment, phase = phase)
        EnvironmentNameMatch.Revoked -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRevoked, phase = phase)
        is EnvironmentNameMatch.Unique -> when (match.environment.status) {
            EnvironmentStatus.Online -> match.environment
            EnvironmentStatus.Revoked ->
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRevoked, phase = phase)
            EnvironmentStatus.Offline ->
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
        }
    }
}

private fun isAbsoluteOrHomePath(path: String, platform: OsPlatform? = null): Boolean =
    path == "~" || path.startsWith("~/") ||
        ((platform == null || platform == OsPlatform.Windows) && path.startsWith("~\\")) ||
        if (platform != null) isAbsolutePathForPlatform(path, platform)
        else path.startsWith('/') || isAbsolutePathForPlatform(path, OsPlatform.Windows)
