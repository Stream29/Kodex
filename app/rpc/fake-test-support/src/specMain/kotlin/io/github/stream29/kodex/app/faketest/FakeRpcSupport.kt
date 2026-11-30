@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.faketest

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.cli.app.KodexApplication
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.cli.rpc.RpcSessionViews
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.BackendSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import kotlinx.rpc.RpcServer
import kotlin.coroutines.CoroutineContext

public expect class FakeBackendServices {
    public val global: GlobalRpc
    public val runtime: AgentRuntimeRpc
    public fun register(server: RpcServer)
    public fun upsertEnvironment(descriptor: EnvironmentDescriptor)
    public suspend fun seedHistory(
        cwd: Path,
        name: String,
        events: Map<Int, IndexCommit>,
        environmentId: String = BuiltInLocalEnvironmentIdValue,
    ): AgentId
}

public expect class FakeRpcFrontendFixture : CoroutineScope {
    override val coroutineContext: CoroutineContext
    public val root: Path
    public val services: RpcServices
    public val views: RpcSessionViews
    public val global: RpcGlobalSettings
    public val sessions: PersistedSessionViewModelRegistry
    public val drafts: DefaultNewSessionViewModelFactory
    public val models: StateFlow<List<ModelInfo>>
    public val failures: StateFlow<List<Throwable>>
    public suspend fun create(name: String = "Test Session"): PersistedSessionViewModel
    public fun draft(): NewSessionViewModel
    public suspend fun closeAndJoin()
}

public expect fun fakeDefaultBackendSettings(
    model: OpenAiModelId = OpenAiModelId("test-model"),
): BackendSettings

public expect fun fakeTestSettings(name: String = "", cwd: Path = Path(".")): KodexAgentSettings

public expect suspend fun FlowCollector<ResponsesStreamEvent>.fakeTestAnswer()

public expect suspend fun fakeDeleteTestDirectory(path: Path)

public expect suspend fun <R> withFakeBackendServices(
    home: Path,
    defaults: BackendSettings = fakeDefaultBackendSettings(),
    models: List<ModelInfo> = listOf(
        ModelInfo(
            slug = OpenAiModelId("test-model"),
            displayName = "Test Model",
            contextWindow = 100_000,
            maxContextWindow = 100_000,
        ),
    ),
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { fakeTestAnswer() },
    search: suspend (SearchCommands) -> SearchResponse = { SearchResponse(output = "") },
    seed: suspend CoroutineScope.(FakeBackendServices) -> Unit = {},
    block: suspend CoroutineScope.(FakeBackendServices) -> R,
): R

public expect suspend fun startFakeRpcFrontendFixture(
    scope: CoroutineScope,
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { fakeTestAnswer() },
    seed: suspend CoroutineScope.(FakeBackendServices, Path) -> Unit = { _, _ -> },
    frontendDispatcher: CoroutineDispatcher? = null,
): FakeRpcFrontendFixture

public expect suspend fun <R> withFakeKodexApplication(
    home: Path,
    workingDirectory: Path,
    applicationWidth: Int? = null,
    defaults: BackendSettings = fakeDefaultBackendSettings(),
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { fakeTestAnswer() },
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R
