package io.github.stream29.kodex.rpc.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.getAgentAncestry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentCreationMode
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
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
    private val allocate: suspend (AgentId, AgentCwd, AgentProviderConfig, KodexAgentSession) -> StoredAgent,
    private val discardUninitialized: suspend (AgentId) -> Boolean,
    private val record: suspend (KodexAgentSession, StableSubagentCreatedEvent) -> Unit,
    private val submit: suspend (KodexAgentSession, List<ContentItem>) -> Unit,
    private val creation: AgentCreationResolver,
) {
    private class ParentChanged(val rejection: SubagentSpawnRejection) : IllegalStateException()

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
        val name = request.name.trim()
        val parentSettings = parent.storage.getSettingsAtOrNull(Int.MAX_VALUE)
            ?: return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource)
        if (parentSettings.subagentCreationMode == SubagentCreationMode.Reject) {
            return SubagentSpawnResult.Rejected(SubagentSpawnRejection.CreationRejected)
        }
        val settings = when (val decision = creation.resolve(
            parentSettings, request.cwd, request.providerConfig, request.requestUserInputMode, models,
        )) {
            is AgentCreation.Ready -> decision.settings
            is AgentCreation.Rejected -> return SubagentSpawnResult.Rejected(when (decision.reason) {
                SessionSpawnRejection.InvalidSource -> SubagentSpawnRejection.InvalidSource
                SessionSpawnRejection.InvalidConfiguration -> SubagentSpawnRejection.InvalidConfiguration
                SessionSpawnRejection.ProviderUnavailable -> SubagentSpawnRejection.ProviderUnavailable
                SessionSpawnRejection.UnknownEnvironment -> SubagentSpawnRejection.UnknownEnvironment
                SessionSpawnRejection.EnvironmentOffline -> SubagentSpawnRejection.EnvironmentOffline
                SessionSpawnRejection.EnvironmentRevoked -> SubagentSpawnRejection.EnvironmentRevoked
                SessionSpawnRejection.EnvironmentRequired, SessionSpawnRejection.InvalidDirectory ->
                    SubagentSpawnRejection.InvalidDirectory
            })
        }

        var allocated: StoredAgent? = null
        lateinit var childOwner: KodexAgentSession
        lateinit var child: StoredAgent
        try {
            parent.runtime.withExecutionSettings { currentSettings ->
                if (parent.runtime.agentId != parentId || parent.runtime.invocationId != request.source.invocationId ||
                    !parent.coroutineContext.job.isActive
                ) {
                    throw ParentChanged(SubagentSpawnRejection.InvalidSource)
                }
                if (currentSettings.subagentCreationMode == SubagentCreationMode.Reject) {
                    throw ParentChanged(SubagentSpawnRejection.CreationRejected)
                }
                if (currentSettings.cwd != parentSettings.cwd) {
                    throw ParentChanged(SubagentSpawnRejection.InvalidDirectory)
                }
                val selection = request.providerConfig
                val parentProviderChanged = when {
                    selection == null -> currentSettings.runner.providerConfig != parentSettings.runner.providerConfig
                    selection is AgentProviderSelection.Responses && selection.providerId == null ->
                        (currentSettings.runner.providerConfig as? AgentProviderConfig.Responses)?.providerId !=
                            (parentSettings.runner.providerConfig as? AgentProviderConfig.Responses)?.providerId
                    else -> false
                }
                if (parentProviderChanged ||
                    (request.requestUserInputMode == null && currentSettings.requestUserInputMode != parentSettings.requestUserInputMode)
                ) {
                    throw ParentChanged(SubagentSpawnRejection.InvalidConfiguration)
                }
                // Remember the allocation inside the closure even if the caller cancels on handoff.
                child = withContext(NonCancellable) {
                    allocate(parentId, settings.cwd, settings.runner.providerConfig, parent).also { allocated = it }
                }
            }
            val instructions = subagentHierarchyInstructions(repository.getAgentAncestry(child).map { it.value })
            childOwner = checkNotNull(repository.openAgent(child.agentId))
            childOwner.runtime.modify { storage -> storage.initialize(settings.copy(instructions = instructions, name = name)) }
        } catch (moved: ParentChanged) {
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

    private companion object {
        val Logger = KotlinLogging.logger("SubagentSpawn")
    }
}
