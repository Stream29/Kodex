package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Tokens address one dialog instance, not just the underlying client. */
public sealed interface AcpClientDialog {
    public data object Hidden : AcpClientDialog

    public data class Details(
        public val token: Long,
        public val client: AcpClientConfig,
        public val probing: Boolean = false,
        public val probeError: String? = null,
    ) : AcpClientDialog

    public data class Editing(
        public val token: Long,
        public val isNew: Boolean,
        public val clientId: String?,
        public val name: String,
        public val environmentId: String,
        public val command: String,
        public val argsText: String,
        public val defaults: Map<String, String> = emptyMap(),
        public val cachedConfigOptions: List<AcpConfigOption> = emptyList(),
        public val saving: Boolean = false,
        public val error: String? = null,
        public val probing: Boolean = false,
        public val probeError: String? = null,
    ) : AcpClientDialog

    public data class Deleting(
        public val token: Long,
        public val client: AcpClientConfig,
        public val deleting: Boolean = false,
        public val error: String? = null,
    ) : AcpClientDialog
}

public data class AcpConfigState(
    public val clients: List<AcpClientConfig> = emptyList(),
    public val dialog: AcpClientDialog = AcpClientDialog.Hidden,
    public val loading: Boolean = true,
    public val loadError: String? = null,
    public val environments: List<EnvironmentDescriptor> = emptyList(),
)

/** Settings child for persisted ACP client profiles. Call intents on the serial frontend scope. */
public interface AcpConfigViewModel : AutoCloseable {
    public val state: StateFlow<AcpConfigState>
    /** Observe the Settings host's inventory, including offline, non-revoked environments. */
    public fun observeEnvironments(environments: StateFlow<List<EnvironmentDescriptor>>)
    /** Reload clients without overwriting an open editor's draft. */
    public fun refresh()
    public fun add(defaultEnvironmentId: String = "")
    public fun details(clientId: String)
    public fun edit(token: Long)
    /** Updates name and defaults; launch settings are editable only for a new client. */
    public fun updateDraft(
        token: Long,
        name: String,
        environmentId: String,
        command: String,
        argsText: String,
        defaults: Map<String, String>,
    )
    public fun save(token: Long)
    /** Probe the saved launch settings. Save a new profile before probing. */
    public fun probeOptions(token: Long)
    public fun requestDelete(token: Long)
    public fun confirmDelete(token: Long)
    public fun dismiss(token: Long)
}

/** Loads on creation. Call intents on the serial frontend scope. */
public expect fun createAcpConfigViewModel(scope: CoroutineScope, business: AcpBusiness): AcpConfigViewModel
