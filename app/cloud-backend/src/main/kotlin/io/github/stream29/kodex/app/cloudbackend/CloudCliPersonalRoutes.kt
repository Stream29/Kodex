@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.AgentProviderUnavailable
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.contract.AgentCallerVerifier
import io.github.stream29.kodex.agentstorage.contract.AgentSqlInputBytes
import io.github.stream29.kodex.agentstorage.contract.AgentSqlSchemaOutcome
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEventWaits
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.withAuthenticatedAgentCaller
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.normalizeRejection
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.toBusinessRejected
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.FileReadError
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.matchEnvironmentName
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.environment.host.EnvironmentRejected
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.isAbsolutePathForPlatform
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.eventbus.contract.parseDynamicEventIdOrNull
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.provider.ImagePayloadInputRejected
import io.github.stream29.kodex.provider.ImagePayloadProviderFailed
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.generateImageForCli
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.BusinessTargetRejectionReason
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaWireOutcome
import io.github.stream29.kodex.rpc.models.AwaitEventWaitResult
import io.github.stream29.kodex.rpc.models.GenerateImageResult
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.ImageGifOptions
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.github.stream29.kodex.rpc.models.ReferencedImageInput
import io.github.stream29.kodex.rpc.models.RemoteFileRef
import io.github.stream29.kodex.utils.imageinspection.InvalidImageException
import io.github.stream29.kodex.utils.imageinspection.detectImageInfo
import io.github.stream29.kodex.utils.imageinspection.detectRawMediaMimeType
import io.github.stream29.kodex.utils.imageinspection.detectWebpDimensions
import io.github.stream29.kodex.utils.images.PromptImageMode
import io.github.stream29.kodex.utils.images.PromptImageTransformRequest
import io.github.stream29.kodex.utils.images.PromptImages
import io.github.stream29.kodex.utils.images.codec.HostPromptImageTransformer
import io.github.stream29.kodex.utils.images.codec.ImageCodecException
import io.github.stream29.kodex.utils.images.codec.UnsupportedImageCodecException
import io.github.stream29.kodex.utils.images.planPromptImage
import io.github.stream29.kodex.utils.images.toPromptImage
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import java.nio.charset.CharacterCodingException
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow

private const val PersonalImageMaxSourceBytes: Long = 64L * 1024 * 1024
private const val PersonalImageMinResizeDimension: Int = 256
private const val PersonalImageMaxResizeAttempts: Int = 6
private const val PersonalImageProviderPreferencesHint: String =
    "Check Settings > User > Shared settings > Provider preferences."

/**
 * Registers the shared Cloud business routes for personal SQL (`G164`/`G165`), event observation
 * (`G166`), and media generation (`G167`) directly on [CloudBusinessRoutes], without falling back
 * to `POST /api/cli` or widening authorization, SQL read-only boundaries, or replay rules.
 *
 * Registration invocation is owned by the Cloud composition root (`CloudBackendAssembly`).
 */
internal fun CloudBusinessRoutes.registerCliPersonalDomains(
    database: PostgresDatabase,
    admission: CloudAdmission,
    agentSql: PostgresAgentSql,
    waits: PostgresEventWaits,
    turnStore: TurnStore,
    sessions: SessionOperations,
    agents: AgentReadService,
    providers: ProviderManager,
    openAiClient: OpenAiClient,
    environmentInventory: EnvironmentInventory,
    environmentBridge: CloudEnvironmentRuntimeBridge,
) {
    val media = PersonalVfsMediaSupport(
        database = database,
        admission = admission,
        agents = agents,
        environmentInventory = environmentInventory,
        environmentBridge = environmentBridge,
    )

    // G164: Read-only Agent SQL public schema discovery (Bearer callers only, kodex_sql_ro + RLS).
    unary(G.readAgentSqlSchema) { _, _ ->
        requireSqlBearerCaller()
        withVerifiedPersonalCaller {
            when (val outcome = admission.read { agentSql.schema() }) {
                is AgentSqlSchemaOutcome.Success -> AgentSqlSchemaWireOutcome.Success(outcome.schema)
                is AgentSqlSchemaOutcome.Failure -> AgentSqlSchemaWireOutcome.Failure(outcome.result)
            }
        }
    }

    // G165: Read-only Agent SQL query (Bearer callers only; QI 16 MiB read budget; kodex_sql_ro + RLS).
    unary(G.queryAgentSql) { _, body ->
        requireSqlBearerCaller()
        withVerifiedPersonalCaller {
            val sql = body.query ?: run {
                val fileRef = checkNotNull(body.queryFile) { "AgentSqlQueryRequest missing query and queryFile." }
                val text = media.readRemoteTextFile(
                    call = this,
                    ref = fileRef,
                    maxBytes = AgentSqlInputBytes,
                    field = "queryFile",
                    phase = "query",
                )
                verifyPersonalCaller()
                text
            }
            admission.read { agentSql.query(sql) }
        }
    }

    // G166: Stateless read-only event observation (external wait or verified non-terminal ACP managed wait).
    stream(G.awaitEvents) { _, body ->
        withVerifiedPersonalCaller {
            identity.recheckProcessCredential()
            admission.ensureAdmission()
            val timeout = body.timeoutSeconds?.let { seconds ->
                seconds.seconds.takeIf(Duration::isFinite)
                    ?: rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "timeoutSeconds", phase = "await")
            }
            body.message?.let { text ->
                if (text.isBlank() || '\n' in text || '\r' in text || '\u0000' in text) {
                    rejectBusinessInput(BusinessInputRejectionReason.InvalidArguments, field = "message", phase = "await")
                }
            }
            val targets = body.eventIds.map { raw ->
                parseDynamicEventIdOrNull(raw) ?: rejectBusiness(BusinessErrorCode.INVALID_EVENT_ID)
            }
            if (targets.distinct().size != targets.size) {
                rejectBusinessInput(BusinessInputRejectionReason.DuplicateEventId, field = "eventIds", phase = "await")
            }
            // Only a verified non-terminal AgentCli host may enter managed ACP wait; callerHint never grants it.
            val nonTerminalHostAgent = identity.host?.takeIf { it.terminalId == null }?.agentId
            val managedAgent = nonTerminalHostAgent?.takeIf { agent ->
                waits.isAcpRunner(agent) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
            }
            if (managedAgent == null) {
                if (targets.isEmpty()) {
                    rejectBusinessInput(BusinessInputRejectionReason.EventIdRequired, field = "eventIds", phase = "await")
                }
            } else if (timeout == null) {
                rejectBusinessInput(BusinessInputRejectionReason.TimeoutRequired, field = "timeoutSeconds", phase = "await")
            }

            flow {
                val value = withVerifiedPersonalCaller {
                    val result = try {
                        val waitResult = if (managedAgent == null) {
                            AwaitEventWaitResult.Outcome(waits.await(targets, timeout).scrubWireOwner())
                        } else {
                            val outcome = waits.awaitManaged(
                                agent = managedAgent,
                                targets = targets,
                                timeout = checkNotNull(timeout),
                                message = body.message,
                                turns = turnStore,
                            )
                            if (outcome == null) {
                                AwaitEventWaitResult.TurnEnded
                            } else {
                                AwaitEventWaitResult.Outcome(outcome.scrubWireOwner())
                            }
                        }
                        Result.success(waitResult)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Result.failure(mapEventWaitFailure(failure))
                    }
                    // Re-verify credential after waiting (role change, token revocation, or host exit)
                    // before emitting either the waited outcome or a domain error.
                    verifyPersonalCaller()
                    result.getOrThrow()
                }
                emit(value)
            }
        }
    }

    // G167: Image generation / editing over POST + Snapshot + NeverReplay write-wait (AgentAction.Media).
    unary(G.generateImage) { _, body ->
        withVerifiedPersonalCaller {
            // AgentCli always ignores callerHint in favor of its authenticated host; Operator hint only locates.
            val targetAgentId = body.agentId ?: identity.host?.agentId ?: body.callerHint?.agentId
            val target = media.resolveMediaTarget(
                caller = identity.user,
                environmentName = body.environmentName,
                agentId = targetAgentId,
                phase = "target",
            )
            media.requireOutputVisible(target, phase = "target")

            val paths = body.referenceImagePaths
            var remainingEncodedBytes = MaxMediaPayloadBytes.toLong()
            val referencedImages = paths.map { rawPath ->
                if (remainingEncodedBytes < 4L) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.ImageTooLarge,
                        field = "referenceImagePaths",
                        phase = "prepare_references",
                    )
                }
                val sourceBytes = media.readReferenceBytes(
                    call = this,
                    defaultTarget = target,
                    rawPath = rawPath,
                    maxBytes = PersonalImageMaxSourceBytes,
                    phase = "prepare_references",
                )
                if (sourceBytes.isEmpty()) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.EmptyInput,
                        field = "referenceImagePaths",
                        phase = "prepare_references",
                    )
                }
                val maxFinalRawBytes = maxRawBytesForEncodedBudget(remainingEncodedBytes)
                val prepared = preparePersonalReferenceImage(sourceBytes, maxFinalRawBytes)
                if (prepared.bytes.isEmpty()) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.EmptyInput,
                        field = "referenceImagePaths",
                        phase = "prepare_references",
                    )
                }
                val encodedLength = encodedBase64Length(prepared.bytes.size.toLong())
                if (encodedLength > remainingEncodedBytes) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.ImageTooLarge,
                        field = "referenceImagePaths",
                        phase = "prepare_references",
                    )
                }
                val encoded = Base64.Default.encode(prepared.bytes)
                remainingEncodedBytes -= encoded.length.toLong()
                ReferencedImageInput(
                    base64 = encoded,
                    mimeType = prepared.mimeType,
                )
            }

            val arguments = ImageGenToolArguments(
                prompt = body.prompt.trim(),
                referencedImages = referencedImages,
                gif = body.gif?.let { ImageGifOptions(frameCount = it.frameCount, frameDurationMs = it.frameDurationMs) },
            )

            if (paths.isNotEmpty()) {
                verifyPersonalCaller()
                if (targetAgentId != null) {
                    database.requireAgentOwner(targetAgentId, AgentAction.Media)
                }
                media.requireOutputVisible(target, phase = "preflight")
            }

            val payload = invokePersonalImageProvider(
                call = this,
                admission = admission,
                sessions = sessions,
                providers = providers,
                openAiClient = openAiClient,
                targetAgentId = targetAgentId,
                arguments = arguments,
            )

            val knownIds = targetAgentId?.let { mapOf("agentId" to it.value.toString()) }.orEmpty()
            val generatedBytes = decodePersonalMediaBase64(payload.base64)
                ?: rejectBusinessOutcome(
                    code = BusinessErrorCode.PROVIDER_FAILED,
                    effect = BusinessEffect.Unknown,
                    phase = "decode_output",
                    knownIds = knownIds,
                    message = "Generated image payload is empty, invalid, or exceeds the 10 MiB limit.",
                )
            val extension = imageExtensionForMimeType(payload.mimeType)

            // Post-generation, pre-write re-verification: never classify post-generation failure as NotApplied
            // and never retry generation on save failure.
            try {
                verifyPersonalCaller()
            } catch (failure: BusinessRejected) {
                rejectBusinessOutcome(
                    code = failure.code,
                    effect = BusinessEffect.Unknown,
                    phase = "save_preflight",
                    knownIds = knownIds,
                    message = failure.message,
                    cause = failure,
                )
            }
            if (targetAgentId != null) {
                try {
                    database.requireAgentOwner(targetAgentId, AgentAction.Media)
                } catch (failure: BusinessRejected) {
                    rejectBusinessOutcome(
                        code = failure.code,
                        effect = BusinessEffect.Partial,
                        phase = "save_preflight",
                        knownIds = knownIds,
                        message = failure.message,
                        cause = failure,
                    )
                }
            }
            val savedPath = media.saveGeneratedImage(
                call = this,
                target = target,
                homeRelativePath = "media/generated/global/${Uuid.random()}-image.$extension",
                bytes = generatedBytes,
                knownIds = knownIds,
            )
            GenerateImageResult(path = savedPath)
        }
    }
}

private fun CloudBusinessCall.requireSqlBearerCaller() {
    if (identity.caller != BusinessCaller.OperatorBearer && identity.caller != BusinessCaller.AgentCli) {
        rejectBusiness(BusinessErrorCode.FORBIDDEN)
    }
}

private suspend fun <T> CloudBusinessCall.withVerifiedPersonalCaller(block: suspend () -> T): T {
    val host = identity.host ?: return block()
    return withAuthenticatedAgentCaller(host.agentId, host.invocationId, block)
}

private suspend fun verifyPersonalCaller() {
    val verifier = currentCoroutineContext()[AgentCallerVerifier]
        ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
    verifier.verify()
}

private fun EventOutcome.scrubWireOwner(): EventOutcome = when (this) {
    is EventOutcome.Occurred -> if (ownerAgentId == null) this else copy(ownerAgentId = null)
    else -> this
}

private fun mapEventWaitFailure(failure: Exception): Exception = when (failure) {
    is BusinessRejected -> failure
    is AuthRejected -> failure.toBusinessRejected()
    is DynamicEventException -> {
        val translated = failure.toBusinessRejected()
        if (translated.code in G.awaitEvents.domainErrors || translated.code == BusinessErrorCode.FORBIDDEN) {
            translated
        } else {
            BusinessRejected(BusinessErrorCode.UNAVAILABLE, BusinessEffect.NotApplied, cause = failure)
        }
    }
    is AgentNotFound, is AgentNotActive -> BusinessRejected(
        BusinessErrorCode.AGENT_NOT_FOUND,
        BusinessEffect.NotApplied,
        cause = failure,
    )
    is BackendStopping -> failure
    else -> failure.normalizeRejection()
}

private suspend fun invokePersonalImageProvider(
    call: CloudBusinessCall,
    admission: CloudAdmission,
    sessions: SessionOperations,
    providers: ProviderManager,
    openAiClient: OpenAiClient,
    targetAgentId: AgentId?,
    arguments: ImageGenToolArguments,
): GeneratedImagePayload {
    val knownIds = targetAgentId?.let { mapOf("agentId" to it.value.toString()) }.orEmpty()
    return try {
        if (targetAgentId == null) {
            admission.run {
                val (providerTarget, model) = providers.execution(call.user).resolveImageClient()
                    ?: rejectBusinessOutcome(
                        code = BusinessErrorCode.PROVIDER_UNAVAILABLE,
                        effect = BusinessEffect.NotApplied,
                        phase = "resolve_provider",
                        message = "No usable Image Generation provider was found. $PersonalImageProviderPreferencesHint",
                    )
                openAiClient.generateImageForCli(arguments, imageModel = model, target = providerTarget)
            }
        } else {
            sessions.withPersistedAgent(targetAgentId, AgentAction.Media) {
                val (providerTarget, model) = providers.execution(call.user).resolveImageClient()
                    ?: throw AgentProviderUnavailable("No Image Generation provider is configured.")
                openAiClient.generateImageForCli(arguments, imageModel = model, target = providerTarget)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: BusinessRejected) {
        throw failure
    } catch (failure: AgentNotFound) {
        rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND, cause = failure)
    } catch (failure: AgentNotActive) {
        rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND, cause = failure)
    } catch (failure: AgentProviderUnavailable) {
        rejectBusinessOutcome(
            code = BusinessErrorCode.PROVIDER_UNAVAILABLE,
            effect = BusinessEffect.NotApplied,
            phase = "resolve_provider",
            knownIds = knownIds,
            message = failure.message,
            cause = failure,
        )
    } catch (failure: ImagePayloadInputRejected) {
        rejectBusinessOutcome(
            code = BusinessErrorCode.UNSUPPORTED_IMAGE_INPUT,
            effect = BusinessEffect.NotApplied,
            phase = "prepare_request",
            knownIds = knownIds,
            message = failure.message?.takeIf(String::isNotBlank) ?: "Image request was rejected.",
            cause = failure,
        )
    } catch (failure: ImagePayloadProviderFailed) {
        rejectBusinessOutcome(
            code = BusinessErrorCode.PROVIDER_FAILED,
            effect = BusinessEffect.Unknown,
            phase = "generate",
            knownIds = knownIds,
            message = failure.message?.takeIf(String::isNotBlank) ?: "Image generation failed.",
            cause = failure,
        )
    } catch (failure: IllegalArgumentException) {
        throw classifyGlobalIllegalArgument(failure)
    }
}

private data class PersonalMediaTarget(
    val environmentId: EnvironmentId,
    val workingDirectory: String = "~",
)

private class PersonalVfsMediaSupport(
    private val database: PostgresDatabase,
    private val admission: CloudAdmission,
    private val agents: AgentReadService,
    private val environmentInventory: EnvironmentInventory,
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
) {
    suspend fun resolveMediaTarget(
        caller: UserContext,
        environmentName: String?,
        agentId: AgentId?,
        phase: String,
    ): PersonalMediaTarget {
        if (agentId != null) {
            database.requireAgentOwner(agentId, AgentAction.Media)
        }
        if (environmentName != null) {
            return explicitEnvironmentTarget(environmentName, phase = phase)
        }
        if (agentId != null) {
            val cwd = agents.getAgentCwd(agentId) ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
            val envId = try {
                EnvironmentId(cwd.environmentId)
            } catch (failure: IllegalArgumentException) {
                rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY, cause = failure)
            }
            environmentInventory.requireEnvironment(caller, envId)
            if (onlineEnvironments().none { it.environmentId == envId }) {
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
            }
            return PersonalMediaTarget(envId, cwd.path)
        }
        val online = onlineEnvironments()
        return when (online.size) {
            0 -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
            1 -> PersonalMediaTarget(online.single().environmentId)
            else -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRequired, phase = phase)
        }
    }

    suspend fun requireOutputVisible(target: PersonalMediaTarget, phase: String) {
        val channel = requireChannel()
        requireVisible(channel, target.environmentId, phase)
    }

    suspend fun readRemoteTextFile(
        call: CloudBusinessCall,
        ref: RemoteFileRef,
        maxBytes: Int,
        field: String,
        phase: String,
    ): String {
        val (source, path) = resolveRemoteFileRef(
            hostEnvironmentId = call.identity.host?.environmentId,
            ref = ref,
            field = field,
            phase = phase,
        )
        val bytes = readBoundedDaemonFile(
            call = call,
            target = source,
            path = path,
            maxBytes = maxBytes.toLong(),
            tooLargeReason = BusinessInputRejectionReason.FileTooLarge,
            field = field,
            phase = phase,
        )
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (failure: CharacterCodingException) {
            rejectBusinessInput(
                BusinessInputRejectionReason.InvalidFileUtf8,
                field = field,
                phase = phase,
                cause = failure,
            )
        }
    }

    suspend fun readReferenceBytes(
        call: CloudBusinessCall,
        defaultTarget: PersonalMediaTarget,
        rawPath: String,
        maxBytes: Long,
        phase: String,
    ): ByteArray {
        val (source, path) = resolveSourcePath(
            rawPath = rawPath,
            field = "referenceImagePaths",
            phase = phase,
        ) { defaultTarget }
        return readBoundedDaemonFile(
            call = call,
            target = source,
            path = path,
            maxBytes = maxBytes,
            tooLargeReason = BusinessInputRejectionReason.ImageTooLarge,
            field = "referenceImagePaths",
            phase = phase,
        )
    }

    suspend fun saveGeneratedImage(
        call: CloudBusinessCall,
        target: PersonalMediaTarget,
        homeRelativePath: String,
        bytes: ByteArray,
        knownIds: Map<String, String>,
    ): String {
        val channel = environmentBridge.currentHub()?.channel
            ?: rejectBusinessOutcome(
                code = BusinessErrorCode.UNAVAILABLE,
                effect = BusinessEffect.Partial,
                phase = "save_preflight",
                knownIds = knownIds,
                message = "Daemon file access is unavailable.",
            )
        if (channel.inventory.bindEnvironment(originalAgentCaller(), target.environmentId) == null) {
            rejectBusinessOutcome(
                code = BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                effect = BusinessEffect.Partial,
                phase = "save_preflight",
                knownIds = knownIds,
                message = "Execution environment not found.",
            )
        }
        val kodexHome = channel.kodexHome(target.environmentId)
            ?: rejectBusinessOutcome(
                code = BusinessErrorCode.UNAVAILABLE,
                effect = BusinessEffect.Partial,
                phase = "save",
                knownIds = knownIds,
                message = "The selected execution environment went offline.",
            )
        val fullPath = "${kodexHome.trimEnd('/', '\\')}/$homeRelativePath"
        val writeResult = call.daemon {
            EnvironmentFileSystem(channel, target.environmentId).writeFile(
                path = fullPath,
                bytes = bytes,
                condition = FileWriteCondition.CreateNew,
                createParents = true,
            )
        }
        return when (writeResult) {
            is RemoteExecutionResult.Success -> when (val outcome = writeResult.value) {
                is FileWriteOutcome.Written -> outcome.stat.canonicalPath
                is FileWriteOutcome.Conflict -> rejectBusinessOutcome(
                    code = BusinessErrorCode.UNAVAILABLE,
                    effect = BusinessEffect.Partial,
                    phase = "save",
                    knownIds = knownIds,
                    message = "Could not create generated image file: ${outcome.reason}.",
                )
            }
            is RemoteExecutionResult.Failure -> {
                val effect = if (writeResult.sideEffectsPossible) BusinessEffect.Unknown else BusinessEffect.Partial
                val code = when (val terminal = writeResult.state) {
                    is RemoteCallState.FailedToolError -> when (terminal.code) {
                        "RESULT_TYPE_MISMATCH", "FILE_TRANSFER_FAILED" -> BusinessErrorCode.INTERNAL
                        "FILE_TRANSFER_TIMEOUT" -> BusinessErrorCode.DEADLINE_EXCEEDED
                        else -> BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY
                    }
                    else -> BusinessErrorCode.UNAVAILABLE
                }
                rejectBusinessOutcome(
                    code = code,
                    effect = effect,
                    phase = "save",
                    knownIds = knownIds,
                    message = writeResult.agentFacingMessage,
                )
            }
        }
    }

    private suspend fun resolveRemoteFileRef(
        hostEnvironmentId: EnvironmentId?,
        ref: RemoteFileRef,
        field: String,
        phase: String,
    ): Pair<PersonalMediaTarget, String> {
        val explicitEnv = ref.environment
        if (explicitEnv != null) {
            if (ref.path.isBlank() || '\u0000' in ref.path) {
                rejectBusinessInput(BusinessInputRejectionReason.InvalidFilePath, field = field, phase = phase)
            }
            return explicitEnvironmentTarget(explicitEnv, phase = phase) to ref.path
        }
        return resolveSourcePath(ref.path, field = field, phase = phase) { path ->
            if (hostEnvironmentId != null) {
                val base = if (isAbsoluteOrHome(path)) {
                    "~"
                } else {
                    ref.callerCwd?.takeIf { it.isNotBlank() && '\u0000' !in it }
                        ?: rejectBusinessInput(
                            BusinessInputRejectionReason.RelativePathRequiresEnvironment,
                            field = field,
                            phase = phase,
                        )
                }
                PersonalMediaTarget(hostEnvironmentId, base)
            } else {
                if (!isAbsoluteOrHome(path)) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.RelativePathRequiresEnvironment,
                        field = field,
                        phase = phase,
                    )
                }
                val online = onlineEnvironments()
                val environment = when (online.size) {
                    0 -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
                    1 -> online.single()
                    else -> rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRequired, phase = phase)
                }
                if (!isAbsoluteOrHome(path, environment.osPlatform)) {
                    rejectBusinessInput(
                        BusinessInputRejectionReason.PathNotAbsoluteOnEnvironment,
                        field = field,
                        phase = phase,
                    )
                }
                PersonalMediaTarget(environment.environmentId)
            }
        }
    }

    private suspend fun resolveSourcePath(
        rawPath: String,
        field: String,
        phase: String,
        defaultTarget: suspend (String) -> PersonalMediaTarget,
    ): Pair<PersonalMediaTarget, String> {
        if (rawPath.isBlank() || '\u0000' in rawPath) {
            rejectBusinessInput(BusinessInputRejectionReason.InvalidFilePath, field = field, phase = phase)
        }
        val separator = rawPath.indexOf(':')
        val windowsDrive = separator == 1 && (rawPath[0] in 'A'..'Z' || rawPath[0] in 'a'..'z') &&
            (rawPath.getOrNull(2) == '/' || rawPath.getOrNull(2) == '\\')
        val qualified = separator >= 0 && !windowsDrive && rawPath.take(separator).none { it == '/' || it == '\\' }
        val path = if (qualified) rawPath.substring(separator + 1) else rawPath
        if (path.isBlank()) {
            rejectBusinessInput(BusinessInputRejectionReason.InvalidFilePath, field = field, phase = phase)
        }
        val target = if (qualified) {
            val selector = rawPath.substring(0, separator)
            if (selector.isBlank()) {
                rejectBusinessInput(BusinessInputRejectionReason.InvalidFilePath, field = field, phase = phase)
            }
            explicitEnvironmentTarget(selector, phase = phase)
        } else {
            defaultTarget(path)
        }
        return target to path
    }

    private suspend fun readBoundedDaemonFile(
        call: CloudBusinessCall,
        target: PersonalMediaTarget,
        path: String,
        maxBytes: Long,
        tooLargeReason: BusinessInputRejectionReason,
        field: String,
        phase: String,
    ): ByteArray {
        val channel = requireChannel()
        requireVisible(channel, target.environmentId, phase)
        val result = call.daemon {
            EnvironmentFileSystem(channel, target.environmentId).readFile(
                path = path,
                maxBytes = maxBytes,
                workingDirectory = target.workingDirectory,
            )
        }
        return when (result) {
            is RemoteExecutionResult.Success -> when (result.value.outcome) {
                is FileReadOutcome.Completed -> checkNotNull(result.value.bytes)
                is FileReadOutcome.TooLarge -> rejectBusinessInput(tooLargeReason, field = field, phase = phase)
                is FileReadOutcome.RevisionMismatch -> error("Unconditional CLI file read rejected by daemon.")
            }
            is RemoteExecutionResult.Failure -> {
                when ((result.state as? RemoteCallState.FailedToolError)?.code) {
                    "PROCESS_FD_PATH_UNSUPPORTED",
                    "NON_REGULAR_FILE_UNSUPPORTED",
                    FileReadError.NotRegular,
                    -> rejectBusinessInput(
                        BusinessInputRejectionReason.DisallowedFileSource,
                        field = field,
                        phase = phase,
                    )
                }
                if ((result.state as? RemoteCallState.FailedNotDispatched)?.reason == NotDispatchedReason.EnvironmentOffline) {
                    rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
                }
                throw EnvironmentRejected.Value(result, sideEffecting = false).toBusinessRejected()
            }
        }
    }

    private suspend fun explicitEnvironmentTarget(selector: String, phase: String): PersonalMediaTarget {
        if (selector.isBlank()) {
            rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRequired, phase = phase)
        }
        val environments = admission.read { environmentBridge.getEnvironments() }
        val environment = when (val match = environments.matchEnvironmentName(selector)) {
            is EnvironmentNameMatch.Unique -> match.environment
            EnvironmentNameMatch.Unknown ->
                rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = phase)
            EnvironmentNameMatch.Ambiguous ->
                rejectBusinessTarget(BusinessTargetRejectionReason.AmbiguousEnvironment, phase = phase)
            EnvironmentNameMatch.Revoked ->
                rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentRevoked, phase = phase)
        }
        if (environment.status != EnvironmentStatus.Online) {
            rejectBusinessTarget(BusinessTargetRejectionReason.EnvironmentOffline, phase = phase)
        }
        return PersonalMediaTarget(environment.environmentId)
    }

    private suspend fun onlineEnvironments(): List<EnvironmentDescriptor> =
        admission.read { environmentBridge.getEnvironments() }
            .filter { it.status == EnvironmentStatus.Online }

    private fun requireChannel(): EnvironmentChannel =
        environmentBridge.currentHub()?.channel
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, "Daemon file access is unavailable.")

    private suspend fun requireVisible(channel: EnvironmentChannel, environmentId: EnvironmentId, phase: String) {
        channel.inventory.bindEnvironment(originalAgentCaller(), environmentId)
            ?: rejectBusinessTarget(BusinessTargetRejectionReason.UnknownEnvironment, phase = phase)
    }

    private fun isAbsoluteOrHome(path: String, platform: OsPlatform? = null): Boolean =
        path == "~" || path.startsWith("~/") ||
            ((platform == null || platform == OsPlatform.Windows) && path.startsWith("~\\")) ||
            if (platform != null) isAbsolutePathForPlatform(path, platform)
            else path.startsWith('/') || isAbsolutePathForPlatform(path, OsPlatform.Windows)
}

private class PreparedPersonalReferenceImage(
    val bytes: ByteArray,
    val mimeType: String,
)

private suspend fun preparePersonalReferenceImage(
    sourceBytes: ByteArray,
    maxFinalRawBytes: Long,
): PreparedPersonalReferenceImage {
    try {
        val info = sourceBytes.detectImageInfo()
        if (info != null) {
            var prepared = sourceBytes.toPromptImage(PromptImageMode.Original, HostPromptImageTransformer)
            var preparedBytes = prepared.bytes
            if (preparedBytes.size.toLong() > maxFinalRawBytes) {
                var currentMaxSide = maxOf(info.dimensions.width, info.dimensions.height)
                for (attempt in 0 until PersonalImageMaxResizeAttempts) {
                    val targetMaxSide = if (currentMaxSide > PromptImages.MaxDimension) {
                        PromptImages.MaxDimension
                    } else {
                        maxOf(PersonalImageMinResizeDimension, (currentMaxSide * 3) / 4)
                    }
                    val plan = info.planPromptImage(targetMaxSide)
                    if (plan.outputDimensions == prepared.dimensions) break
                    prepared = HostPromptImageTransformer.transform(PromptImageTransformRequest(sourceBytes, plan))
                    preparedBytes = prepared.bytes
                    currentMaxSide = maxOf(prepared.dimensions.width, prepared.dimensions.height)
                    if (preparedBytes.size.toLong() <= maxFinalRawBytes) break
                }
            }
            return PreparedPersonalReferenceImage(bytes = preparedBytes, mimeType = prepared.mimeType.mime)
        }
        if (sourceBytes.detectRawMediaMimeType() == "image/webp") {
            sourceBytes.detectWebpDimensions()
            return PreparedPersonalReferenceImage(bytes = sourceBytes, mimeType = "image/webp")
        }
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidImageFormat,
            field = "referenceImagePaths",
            phase = "prepare_references",
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: BusinessRejected) {
        throw failure
    } catch (failure: InvalidImageException) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidImageFormat,
            field = "referenceImagePaths",
            phase = "prepare_references",
            cause = failure,
        )
    } catch (failure: ImageCodecException) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidImageFormat,
            field = "referenceImagePaths",
            phase = "prepare_references",
            cause = failure,
        )
    } catch (failure: UnsupportedImageCodecException) {
        rejectBusinessInput(
            BusinessInputRejectionReason.InvalidImageFormat,
            field = "referenceImagePaths",
            phase = "prepare_references",
            cause = failure,
        )
    }
}

private fun encodedBase64Length(rawByteCount: Long): Long {
    require(rawByteCount >= 0L) { "rawByteCount must not be negative." }
    return ((rawByteCount + 2L) / 3L) * 4L
}

private fun maxRawBytesForEncodedBudget(remainingEncodedBytes: Long): Long =
    if (remainingEncodedBytes < 4L) 0L else (remainingEncodedBytes / 4L) * 3L

private fun decodePersonalMediaBase64(raw: String): ByteArray? {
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

private fun imageExtensionForMimeType(mediaType: String): String = when (mediaType.trim().lowercase()) {
    "image/gif" -> "gif"
    "image/jpeg", "image/jpg" -> "jpg"
    "image/webp" -> "webp"
    else -> "png"
}
