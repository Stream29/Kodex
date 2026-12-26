package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Complete contents of one CAS domain, never a copy of the effective settings. */
public data class SharedPreferencesLayer(
    public val scope: SettingsScope,
    public val revision: Long,
    public val patch: SharedSettingsPatch,
    public val directories: List<String>,
    public val rejected: List<String> = emptyList(),
)

public interface SharedPreferencesDependencies {
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    public val acpClients: StateFlow<List<AcpClientConfig>>
    public val snapshots: StateFlow<SharedSettingsSnapshot>
    public suspend fun read(): SharedSettingsSnapshot
    /** Null is a revision conflict; a transport error does not authorize replay. */
    public suspend fun compareAndSet(layer: SharedPreferencesLayer): SharedSettingsSnapshot?
}

public data class SharedPreferenceOption(
    public val key: String,
    public val label: String,
    internal val patch: SharedSettingsPatch?,
) {
    public val enabled: Boolean get() = patch != null
}

public data class SharedPreferenceField(
    public val key: String,
    public val label: String,
    public val selectedKey: String,
    public val options: List<SharedPreferenceOption>,
)

public data class SharedPreferencesPage(
    public val layer: SharedPreferencesLayer,
    public val sections: Map<String, List<SharedPreferenceField>>,
    public val inheritedDirectories: List<String>,
)

public data class SharedPreferencesState(
    public val pages: Map<SettingsScope, SharedPreferencesPage> = emptyMap(),
    public val drafts: Map<SettingsScope, String> = emptyMap(),
    public val saving: Boolean = false,
    public val error: String? = null,
    public val closed: Boolean = false,
)

/** Commands refer to the rendered layer so an old menu cannot overwrite a newer snapshot. */
public interface SharedPreferencesViewModel : AutoCloseable {
    public val state: StateFlow<SharedPreferencesState>
    public fun refresh(): Unit
    public fun select(page: SharedPreferencesPage, fieldKey: String, optionKey: String): Unit
    public fun resetOverrides(page: SharedPreferencesPage): Unit
    /** An empty draft opens the editor, null dismisses it. */
    public fun editDirectory(scope: SettingsScope, draft: String?): Unit
    public fun addDirectory(page: SharedPreferencesPage): Unit
    public fun removeDirectory(page: SharedPreferencesPage, path: String): Unit
    public fun acceptDirectory(page: SharedPreferencesPage, path: String, accepted: Boolean): Unit
    override fun close(): Unit
}

/** Validates [raw] as a candidate custom directory for this layer only; never represents an operation outcome. */
public expect fun SharedPreferencesLayer.directoryError(raw: String): String?

public expect fun createSharedPreferencesViewModel(
    dependencies: SharedPreferencesDependencies,
    ownerScope: CoroutineScope,
): SharedPreferencesViewModel
