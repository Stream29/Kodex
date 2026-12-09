package io.github.stream29.kodex.rpc.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.job

internal class BackendSubagentSpawner(
    private val repository: KodexSessionRepository,
    private val models: (providerId: String?) -> List<ModelInfo>,
    private val allocate: suspend (AgentId, KodexAgentSession) -> StoredAgent,
    private val discardUninitialized: suspend (AgentId) -> Boolean,
    private val record: suspend (KodexAgentSession, StableSubagentCreatedEvent) -> Unit,
    private val submit: suspend (KodexAgentSession, List<ContentItem>) -> Unit,
    private val providerStore: BackendProviderStore? = null,
    private val acpClientConfigService: AcpClientConfigService? = null,
    private val validateEnvironmentDirectory: suspend (String, DirectoryQuery) -> DirectoryValidationResult? = { _, _ -> null },
    private val getEnvironmentDescriptor: suspend (String) -> EnvironmentDescriptor? = { null },
) {
    private class ParentEnvironmentMovedException(val rejection: SubagentSpawnRejection) : IllegalStateException()

    private suspend fun verifyExpectedEnvironmentName(
        sessionEnvId: String,
        expectedEnvironmentName: String?,
    ): SubagentSpawnRejection? {
        if (expectedEnvironmentName == null) return null
        if (expectedEnvironmentName.isBlank() || ':' in expectedEnvironmentName) {
            return SubagentSpawnRejection.EnvironmentNameMismatch
        }
        val descriptor = getEnvironmentDescriptor(sessionEnvId)
            ?: return SubagentSpawnRejection.EnvironmentNameMismatch
        val isTombstone = descriptor.status == EnvironmentStatus.Revoked &&
            descriptor.displayName == descriptor.environmentId.value
        val publicName = descriptor.displayName.takeUnless { isTombstone || it.isBlank() || ':' in it }
            ?: return SubagentSpawnRejection.EnvironmentNameMismatch
        return if (publicName == expectedEnvironmentName) null else SubagentSpawnRejection.EnvironmentNameMismatch
    }

    suspend fun spawn(parent: KodexAgentSession, request: SubagentSpawnRequest): SubagentSpawnResult {
        val parentId = request.source.agentId
        if (parent.runtime.agentId != parentId || parent.runtime.invocationId != request.source.invocationId ||
            !parent.coroutineContext.job.isActive
        ) {
            return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource)
        }
        if (request.message.isBlank()) return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidMessage)
        if (request.name.isBlank() || request.name.any { it.isISOControl() }) {
            return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidConfiguration)
        }
        val expectedEnvName = request.expectedEnvironmentName
        if (expectedEnvName != null) {
            if (expectedEnvName.isBlank() || ':' in expectedEnvName) {
                return SubagentSpawnResult.Rejected(SubagentSpawnRejection.EnvironmentNameMismatch)
            }
            if (request.workingDirectory.isNullOrBlank()) {
                return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidDirectory)
            }
        }
        val name = request.name.trim()
        val parentSettings = parent.storage.getSettingsAtOrNull(Int.MAX_VALUE)
            ?: return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource)
        val sessionEnvId = repository.getSessionEnvironmentId(parentId)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource)
        verifyExpectedEnvironmentName(sessionEnvId, expectedEnvName)?.let { rejection ->
            return SubagentSpawnResult.Rejected(rejection)
        }
        var directoryFailure: DirectoryQueryFailure? = null
        val settings = when (val decision = decideSubagentCreation(
            parent = parentSettings,
            environmentId = sessionEnvId,
            modelOverride = request.model,
            effortOverride = request.reasoningEffort,
            directoryOverride = request.workingDirectory,
            providerIdOverride = request.providerId?.trim()?.takeIf(String::isNotEmpty),
            acpClientConfigIdOverride = request.acpClientConfigId?.trim()?.takeIf(String::isNotEmpty),
            acpConfigOverrides = request.acpConfigOverrides,
            defaultProviderId = { providerStore?.defaultLlmProviderId() },
            hasLlmProvider = { id ->
                providerStore?.getProviderRecord(id)?.let { ProviderCapability.Llm in it.capabilities } ?: true
            },
            resolveAcpClientConfig = { id -> acpClientConfigService.resolveBinding(id, sessionEnvId).configForSpawn() },
            models = models,
            resolveDirectory = { value, _ ->
                val result = validateEnvironmentDirectory(
                    sessionEnvId,
                    DirectoryQuery(value, parentSettings.cwd, sessionEnvId),
                )
                when (result) {
                    is DirectoryValidationResult.Directory -> result.path
                    is DirectoryValidationResult.Failure -> {
                        directoryFailure = result.reason
                        null
                    }
                    null -> {
                        directoryFailure = DirectoryQueryFailure.EnvironmentOffline
                        null
                    }
                }
            },
        )) {
            is SubagentCreationDecision.Allowed -> decision.settings
            SubagentCreationDecision.Rejected.CreationRejected ->
                return SubagentSpawnResult.Rejected(SubagentSpawnRejection.CreationRejected)
            SubagentCreationDecision.Rejected.InvalidDirectory ->
                return SubagentSpawnResult.Rejected(when (directoryFailure) {
                    DirectoryQueryFailure.UnknownEnvironment -> SubagentSpawnRejection.UnknownEnvironment
                    DirectoryQueryFailure.EnvironmentOffline -> SubagentSpawnRejection.EnvironmentOffline
                    DirectoryQueryFailure.EnvironmentRevoked -> SubagentSpawnRejection.EnvironmentRevoked
                    else -> SubagentSpawnRejection.InvalidDirectory
                })
            SubagentCreationDecision.Rejected.InvalidConfiguration ->
                return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidConfiguration)
        }

        var allocated: StoredAgent? = null
        lateinit var childOwner: KodexAgentSession
        lateinit var child: StoredAgent
        try {
            parent.runtime.modify {
                if (parent.runtime.agentId != parentId || parent.runtime.invocationId != request.source.invocationId ||
                    !parent.coroutineContext.job.isActive
                ) {
                    throw ParentEnvironmentMovedException(SubagentSpawnRejection.InvalidSource)
                }
                val currentEnvId = repository.getSessionEnvironmentId(parentId)
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: throw ParentEnvironmentMovedException(SubagentSpawnRejection.InvalidSource)
                if (currentEnvId != sessionEnvId) {
                    throw ParentEnvironmentMovedException(
                        if (expectedEnvName != null) SubagentSpawnRejection.EnvironmentNameMismatch else SubagentSpawnRejection.InvalidDirectory,
                    )
                }
                verifyExpectedEnvironmentName(currentEnvId, expectedEnvName)?.let { rejection ->
                    throw ParentEnvironmentMovedException(rejection)
                }
                // Remember the allocation inside the closure even if the caller cancels on handoff.
                child = withContext(NonCancellable) { allocate(parentId, parent).also { allocated = it } }
                val instructions = subagentHierarchyInstructions(ancestry(child).map { it.value })
                childOwner = checkNotNull(repository.openAgent(child.agentId))
                childOwner.runtime.modify { state -> state.initialize(settings.copy(instructions = instructions, name = name)) }
            }
        } catch (moved: ParentEnvironmentMovedException) {
            return SubagentSpawnResult.Rejected(moved.rejection)
        } catch (_: AgentResumeNotAdmittedException) {
            check(allocated == null) { "Unexpected owner rejection after allocation." }
            return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource)
        } catch (failure: Throwable) {
            allocated?.let { known ->
                withContext(NonCancellable) {
                    runCatching { discardUninitialized(known.agentId) }.onFailure(failure::addSuppressed)
                }
            }
            throw failure
        }
        try {
            record(parent, StableSubagentCreatedEvent(child.agentId, name, request.message))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Logger.warn(failure) { "Child ${child.agentId} was initialized but its creation could not be recorded." }
            return SubagentSpawnResult.Partial(child.rootAgentId, parentId, child.agentId, SubagentSpawnStage.Record)
        }
        try {
            submit(childOwner, listOf(ContentItem.InputText(request.message)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Logger.warn(failure) { "Child ${child.agentId} was recorded but first input acceptance was not confirmed." }
            return SubagentSpawnResult.Partial(child.rootAgentId, parentId, child.agentId, SubagentSpawnStage.Submit)
        }
        return SubagentSpawnResult.Created(child.rootAgentId, parentId, child.agentId)
    }

    private suspend fun ancestry(child: StoredAgent): List<AgentId> {
        val childToRoot = mutableListOf(child.agentId)
        val visited = mutableSetOf(child.agentId)
        var parentId = child.parentAgentId
        while (parentId != null) {
            check(visited.add(parentId)) { "Cyclic Agent ancestry." }
            val parent = checkNotNull(repository.getAgentRecord(parentId))
            check(parent.rootAgentId == child.rootAgentId) { "Agent ancestry crossed a Session boundary." }
            childToRoot += parentId
            parentId = parent.parentAgentId
        }
        return childToRoot.asReversed()
    }

    private companion object {
        val Logger = KotlinLogging.logger("SubagentSpawn")
    }
}
