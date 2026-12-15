package io.github.stream29.kodex.app.webrenderersmoke

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import kotlin.time.Clock
import kotlin.time.Instant

internal fun emptyControlsSnapshot(): ControlsSnapshot = ControlsSnapshot(version = 0L, commands = emptyList())

internal fun activeTestTurnState(phase: TurnPhase = TurnPhase.Running): TurnState.Active =
    TurnState.Active(TurnLeaseId("test-lease"), TurnClock(1), phase)

internal suspend fun InMemoryKodexAgentStorage.commit(
    commit: AgentCommit,
    timestamp: Instant = Clock.System.now(),
): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(
        revertClock = frontier.revertClock,
        turnClock = frontier.turnClock,
        mainTrackIndex = frontier.mainTrackIndex.takeIf { it >= 0 },
        commits = listOf(commit),
        timestamp = timestamp,
    )
}

internal suspend fun InMemoryKodexAgentStorage.revert(untilExclusive: Int) {
    val frontier = currentMainTrackFrontier()
    revertTo(frontier.revertClock, frontier.turnClock, untilExclusive - 1)
}

internal fun ExecutionRunnerTarget.toProviderConfig(current: AgentProviderConfig): AgentProviderConfig = when (this) {
    is ExecutionRunnerTarget.Responses -> AgentProviderConfig.Responses(
        providerId = providerId ?: (current as? AgentProviderConfig.Responses)?.providerId ?: "default-provider",
        model = model,
        reasoningEffort = reasoning.effort,
        serviceTier = serviceTier,
    )
    is ExecutionRunnerTarget.Acp -> AgentProviderConfig.Acp(
        clientConfigId = clientConfigId,
        configOverrides = configOverrides,
    )
}

internal fun KodexAgentSettings.applyTestExecutionIntent(
    intent: ExecutionConfigurationIntent,
    catalogs: List<ProviderCatalogEntry> = emptyList(),
    defaultProviderId: String? = catalogs.firstOrNull { ProviderCapability.Llm in it.provider.capabilities }?.provider?.id,
): KodexAgentSettings =
    when (intent) {
        is ExecutionConfigurationIntent.Target -> copy(
            cwd = intent.cwd,
            runner = AgentRunnerSettings.fresh(intent.runner.toProviderConfig(runner.providerConfig)),
        )
        is ExecutionConfigurationIntent.Patch.Responses -> {
            val current = runner as? AgentRunnerSettings.Responses
            val old = current?.providerConfig
            val id = requireNotNull(intent.providerId ?: old?.providerId ?: defaultProviderId) { "No Responses provider." }
            val entry = requireNotNull(catalogs.firstOrNull { it.provider.id == id }) { "Missing catalog for $id." }
            val selected = requireNotNull(entry.chooseResponses(
                old?.toSelection(), intent.model, intent.reasoningEffort, intent.serviceTier,
            )) { "Unsupported Responses configuration for $id." }.bind(id)
            val next = if (current != null && old?.providerId == id && old.model == selected.model) {
                current.copy(providerConfig = selected)
            } else AgentRunnerSettings.Responses(selected)
            copy(cwd = intent.cwd ?: cwd, runner = next)
        }
        is ExecutionConfigurationIntent.Patch.Model -> {
            val current = runner as AgentRunnerSettings.Responses
            copy(runner = current.copy(providerConfig = current.providerConfig.copy(model = intent.value)))
        }
        is ExecutionConfigurationIntent.Patch.Provider -> {
            val current = runner as AgentRunnerSettings.Responses
            val nextProvider = intent.value ?: current.providerConfig.providerId
            copy(runner = current.copy(providerConfig = current.providerConfig.copy(providerId = nextProvider)))
        }
        is ExecutionConfigurationIntent.Patch.ReasoningOptions -> {
            val current = runner as AgentRunnerSettings.Responses
            copy(runner = current.copy(
                providerConfig = current.providerConfig.copy(reasoningEffort = intent.value.effort),
            ))
        }
        is ExecutionConfigurationIntent.Patch.Tier -> {
            val current = runner as AgentRunnerSettings.Responses
            copy(runner = current.copy(providerConfig = current.providerConfig.copy(serviceTier = intent.value)))
        }
        is ExecutionConfigurationIntent.Patch.Tools -> {
            val current = runner as AgentRunnerSettings.Responses
            copy(runner = current.copy(toolChoice = intent.value))
        }
        is ExecutionConfigurationIntent.Patch.ParallelToolCalls -> {
            val current = runner as AgentRunnerSettings.Responses
            copy(runner = current.copy(parallelToolCalls = intent.value))
        }
        is ExecutionConfigurationIntent.Patch.Includes -> {
            val current = runner as AgentRunnerSettings.Responses
            copy(runner = current.copy(include = intent.value))
        }
        is ExecutionConfigurationIntent.Patch.Text -> {
            val current = runner as AgentRunnerSettings.Responses
            copy(runner = current.copy(text = intent.value))
        }
        is ExecutionConfigurationIntent.Patch.PromptCacheKey -> {
            val current = runner as AgentRunnerSettings.Responses
            copy(runner = current.copy(promptCacheKey = intent.value))
        }
        is ExecutionConfigurationIntent.Patch.AcpOption ->
            applyTestExecutionIntent(ExecutionConfigurationIntent.Patch.AcpOptions(mapOf(intent.id to intent.value)))
        is ExecutionConfigurationIntent.Patch.AcpOptions -> {
            val current = runner as AgentRunnerSettings.Acp
            val updatedOverrides = current.providerConfig.configOverrides.toMutableMap()
            for ((id, value) in intent.overrides) {
                if (value == null) updatedOverrides.remove(id) else updatedOverrides[id] = value
            }
            copy(runner = current.copy(providerConfig = current.providerConfig.copy(configOverrides = updatedOverrides)))
        }
        is ExecutionConfigurationIntent.Patch.Runner -> copy(
            runner = AgentRunnerSettings.fresh(intent.value.toProviderConfig(runner.providerConfig)),
        )
        is ExecutionConfigurationIntent.Patch.Workspace -> copy(cwd = intent.cwd)
        is ExecutionConfigurationIntent.Patch.WorkingDirectory -> copy(cwd = cwd.copy(path = intent.value))
    }
