package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId

internal fun fixtureSettings(name: String = "") = KodexAgentSettings(
    cwd = AgentCwd(TestDaemonId, "."),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
    name = name,
)

internal fun userMessage(text: String = "hello") = StableUserMessage(listOf(ContentItem.InputText(text)))

internal suspend fun MutableKodexAgentStorage.append(vararg commits: AgentCommit): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList())
}

internal suspend fun InMemoryKodexSessionRepository.createInitialized(settings: KodexAgentSettings = fixtureSettings()): AgentId =
    create(settings.cwd, settings.runner.providerConfig).also { checkNotNull(storageOrNull(it)).initialize(settings) }

internal suspend fun KodexAgentStorage.projectState() =
    currentMainTrackFrontier().let { getStateAt(it.revertClock, it.mainTrackIndex) }
