package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.auth.AgentInvocationVerifier

import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentCreationMode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult

internal class BackendSubagentSpawner(
    private val repository: SessionApplicationService,
    private val invocations: AgentInvocationVerifier,
    private val creation: AgentCreationResolver,
    private val models: (String?) -> List<ModelInfo>,
    private val checkAdmission: () -> Unit,
) {
    suspend fun spawn(request: SubagentSpawnRequest): SubagentSpawnResult {
        checkAdmission()
        val parentId = request.source.agentId
        val invocation = request.source.invocationId
        fun reject(reason: SubagentSpawnRejection) = SubagentSpawnResult.Rejected(reason)
        if (!invocations.isLive(parentId, invocation)) return reject(SubagentSpawnRejection.InvalidSource)
        if (request.message.isBlank()) return reject(SubagentSpawnRejection.InvalidMessage)
        if (request.name.isBlank() || request.name.any { it.isISOControl() }) {
            return reject(SubagentSpawnRejection.InvalidConfiguration)
        }
        val parent = readCreationSource(repository, parentId) ?: return reject(SubagentSpawnRejection.InvalidSource)
        if (parent.subagentCreationMode == SubagentCreationMode.Reject) {
            return reject(SubagentSpawnRejection.CreationRejected)
        }
        val settings = when (val decision = creation.resolve(
            parent, request.cwd, request.providerConfig, models,
        )) {
            is AgentCreation.Ready -> decision.settings
            is AgentCreation.Rejected -> return reject(decision.reason.toSubagentRejection())
        }
        if (!invocations.isLive(parentId, invocation)) return reject(SubagentSpawnRejection.InvalidSource)
        val current = readCreationSource(repository, parentId) ?: return reject(SubagentSpawnRejection.InvalidSource)
        if (current.subagentCreationMode == SubagentCreationMode.Reject) {
            return reject(SubagentSpawnRejection.CreationRejected)
        }
        if (current.cwd != parent.cwd) return reject(SubagentSpawnRejection.InvalidDirectory)
        if (current.creationFacts() != parent.creationFacts()) return reject(SubagentSpawnRejection.InvalidConfiguration)
        checkAdmission()
        // The repository writes the child, parent anchor and first-input obligation in one transaction.
        val child = repository.spawnSubagent(
            parentId, settings.copy(name = request.name.trim(), instructions = "").withFreshHistoryIdentity(),
            StableUserMessage(listOf(ContentItem.InputText(request.message))),
        )
        return SubagentSpawnResult.Created(
            rootAgentId = child.rootAgentId,
            parentAgentId = parentId,
            agentId = child.agentId,
            completionEventId = DynamicEventId.Completed(child.agentId).encode(),
        )
    }
}

private fun SessionSpawnRejection.toSubagentRejection(): SubagentSpawnRejection = when (this) {
    SessionSpawnRejection.InvalidSource -> SubagentSpawnRejection.InvalidSource
    SessionSpawnRejection.InvalidConfiguration -> SubagentSpawnRejection.InvalidConfiguration
    SessionSpawnRejection.ProviderUnavailable -> SubagentSpawnRejection.ProviderUnavailable
    SessionSpawnRejection.UnknownEnvironment -> SubagentSpawnRejection.UnknownEnvironment
    SessionSpawnRejection.EnvironmentOffline -> SubagentSpawnRejection.EnvironmentOffline
    SessionSpawnRejection.EnvironmentRevoked -> SubagentSpawnRejection.EnvironmentRevoked
    SessionSpawnRejection.EnvironmentRequired, SessionSpawnRejection.InvalidDirectory ->
        SubagentSpawnRejection.InvalidDirectory
}
