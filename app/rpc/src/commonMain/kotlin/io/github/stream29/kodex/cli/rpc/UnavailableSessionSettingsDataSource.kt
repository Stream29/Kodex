@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataSource
import io.github.stream29.kodex.app.settings.contract.SessionSettingsDataState
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

public actual object UnavailableSessionSettingsDataSource : SessionSettingsDataSource {
    actual override val state: StateFlow<SessionSettingsDataState> =
        MutableStateFlow<SessionSettingsDataState>(SessionSettingsDataState.Unavailable).asStateFlow()
    actual override val controlsSnapshot: StateFlow<ControlsSnapshot?> =
        MutableStateFlow<ControlsSnapshot?>(null).asStateFlow()
    actual override val turnErrors: Flow<TurnError> = emptyFlow()

    actual override suspend fun tryUpdateSettings(
        expectedRevision: Long,
        settings: KodexAgentSettings,
    ): Boolean = false

    actual override suspend fun submitExecutionConfiguration(
        expectedRevision: Long,
        commandId: String,
        intent: ExecutionConfigurationIntent,
    ): TurnControlAccepted? = null

    actual override suspend fun tryRenameSession(expectedRevision: Long, sessionName: String): Boolean = false

    actual override fun close(): Unit = Unit
}
