package io.github.stream29.kodex.agentsession.test

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentsession.contract.AcpProviderFactory
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Clock

/** Dependencies for session tests that do not execute external services. */
public fun testKodexAgentDependencies(
    client: OpenAiClient = mockOpenAiClient(),
    clock: Clock = Clock.System,
    turnStore: TurnStore? = null,
    execClient: SpawnTerminalClient? = null,
    acpProviderFactory: AcpProviderFactory? = null,
): KodexAgentDependencies {
    val model = ModelInfo(
        slug = OpenAiModelId(TestModel),
        displayName = "Test Model",
        contextWindow = 100_000L,
        maxContextWindow = 100_000L,
    )
    return KodexAgentDependencies(
        providerResolver = { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2) },
        client = client,
        modelCatalog = TestModelCatalogStore(model),
        contextSettings = TestAgentContextSettings,
        clock = clock,
        turnStore = turnStore,
        acpProviderFactory = acpProviderFactory,
        toolSetFactory = execClient?.let { fake -> { _, _, _ -> emptyList<io.github.stream29.kodex.tool.contract.Tool>() to fake } },
    ).withTestToolSet()
}

public const val TestDaemonId: String = "test-daemon"

/** Supplies an inert tool set unless the test injects its own tools. Never starts a process. */
public fun KodexAgentDependencies.withTestToolSet(): KodexAgentDependencies {
    if (toolSetFactory != null) return this
    return KodexAgentDependencies(
        client = client,
        modelCatalog = modelCatalog,
        contextSettings = contextSettings,
        clock = clock,
        turnStore = turnStore,
        remoteContextProvider = remoteContextProvider,
        additionalToolSpecs = additionalToolSpecs,
        registeredEnvironmentNames = registeredEnvironmentNames,
        providerResolver = providerResolver,
        modelResolver = modelResolver,
        acpProviderFactory = acpProviderFactory,
        loadAgentPath = loadAgentPath,
        readCompletionStatus = readCompletionStatus,
        availableShellsProvider = availableShellsProvider,
        toolSetFactory = { _, _, _ -> emptyList<io.github.stream29.kodex.tool.contract.Tool>() to TestExecClient },
    )
}

private object TestExecClient : SpawnTerminalClient {
    override val activeSessions: StateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>> = MutableStateFlow(emptyMap())

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): SpawnTerminalStart =
        error("This test did not configure daemon command execution.")

    override fun close(): Unit = Unit
}

private class TestModelCatalogStore(
    model: ModelInfo,
) : OpenAiModelCatalogStore {
    override val models: StateFlow<List<ModelInfo>> =
        MutableStateFlow(listOf(model))

    override val status: StateFlow<ModelCatalogStatus> =
        MutableStateFlow(ModelCatalogStatus(source = ModelCatalogSource.BuiltIn, modelCount = 1))

    override suspend fun refresh(): ModelCatalogRefreshResult =
        ModelCatalogRefreshResult(outcome = ModelCatalogRefreshOutcome.Succeeded, status = status.value)

    override fun resolve(model: OpenAiModelId): ModelInfo =
        models.value.first().copy(slug = model)

    override fun close(): Unit = Unit
}

private const val TestModel: String = "test-model"
