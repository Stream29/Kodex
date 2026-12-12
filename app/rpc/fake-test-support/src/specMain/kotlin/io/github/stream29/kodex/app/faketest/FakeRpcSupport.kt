@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.faketest

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.cli.app.KodexApplication
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.RpcSessionViews
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessSessionBusiness
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import kotlin.coroutines.CoroutineContext

public const val FakeDaemonId: String = "test-daemon"

public expect class FakeBackendServices {
    public val client: BusinessHttpClient
    public val global: GlobalBusiness
    public val agent: StatelessAgentBusiness
    public val session: StatelessSessionBusiness
    public fun upsertEnvironment(descriptor: EnvironmentDescriptor)
    public fun seedWorkspaceEntries(environmentId: String, result: WorkspaceEntriesResult)
    public fun seedWorkspaceFile(environmentId: String, rootDirectory: String, result: WorkspaceFileReadResult)
    public suspend fun seedHistory(
        cwd: Path,
        name: String,
        events: Map<Int, IndexCommit>,
        environmentId: String = FakeDaemonId,
    ): AgentId
    public suspend fun emitTurnError(agentId: AgentId, error: TurnError)
    public suspend fun setAcpConfigOptions(agentId: AgentId, options: List<AcpConfigOption>)
}

public expect class FakeRpcFrontendFixture : CoroutineScope {
    override val coroutineContext: CoroutineContext
    public val root: Path
    public val backend: FakeBackendServices
    public val client: BusinessHttpClient
    public val globalBusiness: GlobalBusiness
    public val agentBusiness: StatelessAgentBusiness
    public val sessionBusiness: StatelessSessionBusiness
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

public expect fun fakeTestSettings(name: String = "", cwd: String = "."): KodexAgentSettings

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
    decorate: (BusinessHttpClient) -> BusinessHttpClient = { it },
): FakeRpcFrontendFixture

public expect suspend fun <R> withFakeKodexApplication(
    home: Path,
    workingDirectory: String,
    applicationWidth: Int? = null,
    defaults: BackendSettings = fakeDefaultBackendSettings(),
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { fakeTestAnswer() },
    decorate: (BusinessHttpClient) -> BusinessHttpClient = { it },
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R
