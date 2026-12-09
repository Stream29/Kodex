@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataSource
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

public actual object UnavailableSessionSettingsDataSource : SessionSettingsDataSource {
    actual override val state: StateFlow<SessionSettingsDataState> =
        MutableStateFlow<SessionSettingsDataState>(SessionSettingsDataState.Unavailable).asStateFlow()

    actual override suspend fun tryUpdateSettings(
        expectedRevision: Long,
        settings: KodexAgentSettings,
    ): Boolean = false

    actual override suspend fun tryReconfigureExecution(
        expectedRevision: Long,
        request: ReconfigureAgentExecutionRequest,
    ): ReconfigureAgentExecutionResult = ReconfigureAgentExecutionResult.Rejected(
        ReconfigureAgentExecutionRejection.Unsupported,
        "No session selected.",
    )

    actual override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean = false

    actual override fun close(): Unit = Unit
}
