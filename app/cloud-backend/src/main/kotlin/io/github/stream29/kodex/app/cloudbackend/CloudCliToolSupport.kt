package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.AgentCallerVerifier
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.FileReadError
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.FileWriteConflictReason
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.isTombstoneEnvironment
import io.github.stream29.kodex.env.protocol.matchEnvironmentName
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.isAbsolutePathForPlatform
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import java.nio.charset.CharacterCodingException
import kotlin.io.encoding.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json

internal const val CliRemoteTextFileMaxBytes: Int = 1024 * 1024

internal val CliToolStrictJson: Json = Json {
    ignoreUnknownKeys = false
    isLenient = false
}

/**
 * Re-verifies the live caller credential via the [AgentCallerVerifier] installed by
 * `CloudBusinessRoutes.callerContext()`, falling back to direct credential verification.
 */
private suspend fun CloudBusinessCall.reverifyToolCaller() {
    val verifier = currentCoroutineContext()[AgentCallerVerifier]
    if (verifier != null) {
        verifier.verify()
    } else {
        verifyCredentialBeforeWrite()
    }
}

internal data class CloudCliMediaTarget(
    val environmentId: EnvironmentId,
    val workingDirectory: String = "~",
)

internal fun requireRemoteFiles(remoteFiles: CloudCliRemoteFileGateway?): CloudCliRemoteFileGateway =
    remoteFiles ?: throw BusinessRejected(
        code = BusinessErrorCode.UNAVAILABLE,
        effect = BusinessEffect.NotApplied,
        message = "Daemon file access is unavailable.",
    )

/**
 * Server-side VFS gateway for R5 `RemoteFileRef` content slots and post-tool MCP media storage.
 *
 * Always evaluate [readText] only after target authorization succeeds. Deterministic pre-write
 * input/target rejections throw 422 `INPUT_REJECTED` / `TARGET_REJECTED` (`BusinessEffect.NotApplied`)
 * so exclusive command attempts are not downgraded to `Unconfirmed`.
 */
internal class CloudCliRemoteFileGateway(
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
    private val admission: CloudAdmission,
) {
    suspend fun readText(
        call: CloudBusinessCall,
        ref: RemoteFileRef,
        field: String,
        maxBytes: Int = CliRemoteTextFileMaxBytes,
    ): String {
        val (source, path) = resolveReadSource(call, ref, field)
        val channel = environmentBridge.currentHub()?.channel
            ?: throw BusinessRejected(
                code = BusinessErrorCode.UNAVAILABLE,
                effect = BusinessEffect.NotApplied,
                message = "Daemon file access is unavailable.",
            )
        channel.inventory.bindEnvironment(originalAgentCaller(), source.environmentId)
            ?: rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = "read_file")

        val outcome = call.daemon {
            EnvironmentFileSystem(channel, source.environmentId)
                .readFile(path, maxBytes.toLong(), source.workingDirectory)
        }
        val bytes = when (outcome) {
            is RemoteExecutionResult.Success -> when (outcome.value.outcome) {
                is FileReadOutcome.Completed -> checkNotNull(outcome.value.bytes)
                is FileReadOutcome.TooLarge -> rejectBusinessInput(
                    BusinessInputRejectionReason.FileTooLarge,
                    field = field,
                    phase = "read_file",
                )
                is FileReadOutcome.RevisionMismatch ->
                    error("Unconditional CLI remote file read rejected by daemon.")
            }
            is RemoteExecutionResult.Failure -> mapReadFailure(outcome, field)
        }
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            rejectBusinessInput(
                BusinessInputRejectionReason.InvalidFileUtf8,
                field = field,
                phase = "read_file",
            )
        }
        call.reverifyToolCaller()
        return text
    }

    /**
     * Resolves the output environment for saving inline MCP images after the MCP tool has already
     * executed. Every failure uses [effectOnFailure] (`Accepted` or `Partial`) with `phase = "save_media"`
     * and never marks the already-executed tool call as `NotApplied`.
     */
    suspend fun resolveMediaTargetAfterTool(
        call: CloudBusinessCall,
        database: PostgresDatabase,
        repository: PostgresKodexSessionRepository,
        connectStore: EnvironmentInventory,
        outputEnvironmentName: String?,
        targetAgent: AgentId?,
        effectOnFailure: BusinessEffect,
    ): CloudCliMediaTarget {
        if (targetAgent != null) {
            val decision = database.reviewAgentTarget(targetAgent, AgentAction.Media)
            if (decision !is AgentAccessDecision.Allowed) {
                rejectBusinessOutcome(
                    code = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                    effect = effectOnFailure,
                    phase = "save_media",
                    message = "Target agent media access was denied after MCP tool execution.",
                )
            }
        } else if (reviewAgentAccess(originalAgentCaller(), AgentAction.Media) == AgentScope.None) {
            rejectBusinessOutcome(
                code = BusinessErrorCode.FORBIDDEN,
                effect = effectOnFailure,
                phase = "save_media",
                message = "Caller lacks media permission to store MCP tool images.",
            )
        }

        val environments = admission.read { environmentBridge.getEnvironments() }
        if (outputEnvironmentName != null) {
            if (outputEnvironmentName.isBlank()) {
                rejectBusinessOutcome(
                    code = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                    effect = effectOnFailure,
                    phase = "save_media",
                    message = "Output environment name must not be blank.",
                )
            }
            val matched = when (val result = environments.matchEnvironmentName(outputEnvironmentName)) {
                is EnvironmentNameMatch.Unique -> result.environment
                EnvironmentNameMatch.Unknown -> rejectBusinessOutcome(
                    code = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                    effect = effectOnFailure,
                    phase = "save_media",
                    message = "Unknown execution environment '$outputEnvironmentName' for saving MCP media.",
                )
                EnvironmentNameMatch.Ambiguous -> rejectBusinessOutcome(
                    code = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                    effect = effectOnFailure,
                    phase = "save_media",
                    message = "Ambiguous execution environment '$outputEnvironmentName' for saving MCP media.",
                )
                EnvironmentNameMatch.Revoked -> rejectBusinessOutcome(
                    code = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                    effect = effectOnFailure,
                    phase = "save_media",
                    message = "Execution environment '$outputEnvironmentName' has been revoked.",
                )
            }
            if (matched.status != EnvironmentStatus.Online) {
                rejectBusinessOutcome(
                    code = BusinessErrorCode.UNAVAILABLE,
                    effect = effectOnFailure,
                    phase = "save_media",
                    message = "Execution environment '$outputEnvironmentName' is offline.",
                )
            }
            return CloudCliMediaTarget(matched.environmentId)
        }

        val online = environments.filter { it.status == EnvironmentStatus.Online && !isTombstoneEnvironment(it) }
        if (targetAgent != null) {
            val cwd = try {
                database.requireAgentOwner(
                    targetAgent,
                    AgentAction.Media,
                    missing = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                )
                val stored = repository.getAgentCwd(targetAgent) ?: rejectBusinessOutcome(
                    code = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                    effect = effectOnFailure,
                    phase = "save_media",
                    message = "Agent ${targetAgent.value} was not found when saving MCP media.",
                )
                connectStore.requireEnvironment(call.user, EnvironmentId(stored.environmentId))
                stored
            } catch (rejected: BusinessRejected) {
                rejectBusinessOutcome(
                    code = rejected.code,
                    effect = effectOnFailure,
                    phase = "save_media",
                    message = rejected.message ?: "Unable to resolve agent media environment after MCP tool execution.",
                    cause = rejected,
                )
            }
            val envId = EnvironmentId(cwd.environmentId)
            if (online.none { it.environmentId == envId }) {
                rejectBusinessOutcome(
                    code = BusinessErrorCode.UNAVAILABLE,
                    effect = effectOnFailure,
                    phase = "save_media",
                    message = "The bound environment for Agent ${targetAgent.value} is offline; specify output environment.",
                )
            }
            return CloudCliMediaTarget(envId, cwd.path)
        }

        return when (online.size) {
            0 -> rejectBusinessOutcome(
                code = BusinessErrorCode.UNAVAILABLE,
                effect = effectOnFailure,
                phase = "save_media",
                message = "No online execution environment is available for MCP media files.",
            )
            1 -> CloudCliMediaTarget(online.single().environmentId)
            else -> rejectBusinessOutcome(
                code = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                effect = effectOnFailure,
                phase = "save_media",
                message = "Multiple execution environments are online; specify output environment.",
            )
        }
    }

    suspend fun saveMediaAfterTool(
        call: CloudBusinessCall,
        target: CloudCliMediaTarget,
        homeRelativePath: String,
        bytes: ByteArray,
        effectOnFailure: BusinessEffect,
    ): String {
        try {
            call.reverifyToolCaller()
        } catch (rejected: BusinessRejected) {
            rejectBusinessOutcome(
                code = rejected.code,
                effect = effectOnFailure,
                phase = "save_media",
                message = rejected.message ?: "Caller credential verification failed before saving MCP media.",
                cause = rejected,
            )
        }
        val channel = environmentBridge.currentHub()?.channel
            ?: rejectBusinessOutcome(
                code = BusinessErrorCode.UNAVAILABLE,
                effect = effectOnFailure,
                phase = "save_media",
                message = "Daemon file access is unavailable for saving MCP media.",
            )
        channel.inventory.bindEnvironment(originalAgentCaller(), target.environmentId)
            ?: rejectBusinessOutcome(
                code = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                effect = effectOnFailure,
                phase = "save_media",
                message = "Execution environment is no longer visible when saving MCP media.",
            )
        val kodexHome = channel.kodexHome(target.environmentId)
            ?: rejectBusinessOutcome(
                code = BusinessErrorCode.UNAVAILABLE,
                effect = effectOnFailure,
                phase = "save_media",
                message = "The selected execution environment went offline before saving MCP media.",
            )
        val path = "${kodexHome.trimEnd('/', '\\')}/$homeRelativePath"
        val writeResult = call.daemon {
            EnvironmentFileSystem(channel, target.environmentId)
                .writeFile(path, bytes, FileWriteCondition.CreateNew, createParents = true)
        }
        return when (writeResult) {
            is RemoteExecutionResult.Success -> when (val outcome = writeResult.value) {
                is FileWriteOutcome.Written -> outcome.stat.canonicalPath
                is FileWriteOutcome.Conflict -> {
                    val effect = when (outcome.reason) {
                        FileWriteConflictReason.AlreadyExists -> effectOnFailure
                        FileWriteConflictReason.NotFound,
                        FileWriteConflictReason.RevisionMismatch,
                        -> BusinessEffect.Unknown
                    }
                    rejectBusinessOutcome(
                        code = BusinessErrorCode.UNAVAILABLE,
                        effect = effect,
                        phase = "save_media",
                        message = "Could not create MCP media file: ${outcome.reason}.",
                    )
                }
            }
            is RemoteExecutionResult.Failure -> {
                val effect = if (writeResult.state.sideEffectsPossible) BusinessEffect.Unknown else effectOnFailure
                rejectBusinessOutcome(
                    code = BusinessErrorCode.UNAVAILABLE,
                    effect = effect,
                    phase = "save_media",
                    message = writeResult.agentFacingMessage,
                )
            }
        }
    }

    private suspend fun resolveReadSource(
        call: CloudBusinessCall,
        ref: RemoteFileRef,
        field: String,
    ): Pair<CloudCliMediaTarget, String> {
        val explicitSelector: String?
        val path: String
        if (ref.environment != null) {
            explicitSelector = ref.environment
            path = ref.path
        } else {
            val raw = ref.path
            val separator = raw.indexOf(':')
            val windowsDrive = separator == 1 &&
                (raw[0] in 'A'..'Z' || raw[0] in 'a'..'z') &&
                (raw.getOrNull(2) == '/' || raw.getOrNull(2) == '\\')
            val qualified = separator >= 0 && !windowsDrive && raw.take(separator).none { it == '/' || it == '\\' }
            if (qualified) {
                explicitSelector = raw.substring(0, separator)
                path = raw.substring(separator + 1)
            } else {
                explicitSelector = null
                path = raw
            }
        }

        if (path.isBlank() || '\u0000' in path) {
            rejectBusinessInput(BusinessInputRejectionReason.InvalidFilePath, field = field, phase = "read_file")
        }
        if (explicitSelector != null) {
            if (explicitSelector.isBlank() || '\u0000' in explicitSelector) {
                rejectBusinessInput(BusinessInputRejectionReason.InvalidFilePath, field = field, phase = "read_file")
            }
            val matched = matchOnlineEnvironment(explicitSelector)
            return CloudCliMediaTarget(matched.environmentId) to path
        }

        val hostEnvironmentId = call.identity.host?.environmentId
        if (hostEnvironmentId != null) {
            val workingDirectory = if (isAbsoluteOrHomePath(path)) {
                "~"
            } else {
                ref.callerCwd?.takeIf { it.isNotBlank() && '\u0000' !in it }
                    ?: rejectBusinessInput(
                        BusinessInputRejectionReason.RelativePathRequiresEnvironment,
                        field = field,
                        phase = "read_file",
                    )
            }
            return CloudCliMediaTarget(hostEnvironmentId, workingDirectory) to path
        }

        // Operator without explicit environment prefix: only allow single online environment + absolute/~ path.
        if (!isAbsoluteOrHomePath(path)) {
            rejectBusinessInput(
                BusinessInputRejectionReason.RelativePathRequiresEnvironment,
                field = field,
                phase = "read_file",
            )
        }
        val online = admission.read { environmentBridge.getEnvironments() }
            .filter { it.status == EnvironmentStatus.Online && !isTombstoneEnvironment(it) }
        val environment = when (online.size) {
            0 -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = "read_file")
            1 -> online.single()
            else -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRequired, phase = "read_file")
        }
        if (!isAbsoluteOrHomePath(path, environment.osPlatform)) {
            rejectBusinessInput(
                BusinessInputRejectionReason.PathNotAbsoluteOnEnvironment,
                field = field,
                phase = "read_file",
            )
        }
        return CloudCliMediaTarget(environment.environmentId) to path
    }

    private suspend fun matchOnlineEnvironment(selector: String): EnvironmentDescriptor {
        val environments = admission.read { environmentBridge.getEnvironments() }
        val matched = when (val result = environments.matchEnvironmentName(selector)) {
            is EnvironmentNameMatch.Unique -> result.environment
            EnvironmentNameMatch.Unknown ->
                rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = "read_file")
            EnvironmentNameMatch.Ambiguous ->
                rejectBusinessTarget(BusinessTargetRejectionReason.AmbiguousEnvironment, phase = "read_file")
            EnvironmentNameMatch.Revoked ->
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRevoked, phase = "read_file")
        }
        if (matched.status != EnvironmentStatus.Online) {
            rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = "read_file")
        }
        return matched
    }

    private fun mapReadFailure(failure: RemoteExecutionResult.Failure, field: String): Nothing {
        when ((failure.state as? RemoteCallState.FailedToolError)?.code) {
            "PROCESS_FD_PATH_UNSUPPORTED",
            "NON_REGULAR_FILE_UNSUPPORTED",
            FileReadError.NotRegular,
            -> rejectBusinessInput(
                BusinessInputRejectionReason.DisallowedFileSource,
                field = field,
                phase = "read_file",
            )
            FileReadError.NotFound -> throw BusinessRejected(
                code = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                effect = BusinessEffect.NotApplied,
                message = "Remote file was not found.",
            )
        }
        if ((failure.state as? RemoteCallState.FailedNotDispatched)?.reason == NotDispatchedReason.EnvironmentOffline) {
            rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = "read_file")
        }
        throw BusinessRejected(
            code = BusinessErrorCode.UNAVAILABLE,
            effect = BusinessEffect.NotApplied,
            message = failure.agentFacingMessage,
        )
    }

    private fun isAbsoluteOrHomePath(path: String, platform: OsPlatform? = null): Boolean =
        path == "~" || path.startsWith("~/") ||
            ((platform == null || platform == OsPlatform.Windows) && path.startsWith("~\\")) ||
            if (platform != null) isAbsolutePathForPlatform(path, platform)
            else path.startsWith('/') || isAbsolutePathForPlatform(path, OsPlatform.Windows)
}

internal fun decodeMcpMediaBase64(raw: String): ByteArray? {
    var nonWhitespaceCount = 0
    for (ch in raw) {
        if (ch.isWhitespace()) continue
        if (nonWhitespaceCount == MaxMediaPayloadBytes) return null
        nonWhitespaceCount++
    }
    if (nonWhitespaceCount == 0) return null
    val compact: CharSequence = if (nonWhitespaceCount == raw.length) {
        raw
    } else {
        raw.filterNotTo(StringBuilder(nonWhitespaceCount), Char::isWhitespace)
    }
    return try {
        Base64.Default.decode(compact).takeIf { it.isNotEmpty() }
    } catch (_: IllegalArgumentException) {
        null
    }
}
