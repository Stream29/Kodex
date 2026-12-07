package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

public data class NewAcpSessionState(
    public val cwd: String = "",
    public val initialPrompt: String = "",
    public val configOverrides: Map<String, String> = emptyMap(),
    public val revision: Long = 0,
    public val loading: Boolean = true,
    public val submitting: Boolean = false,
    public val loadError: String? = null,
    public val actionError: String? = null,
    public val clients: List<AcpClientConfig> = emptyList(),
    public val selectedClient: AcpClientConfig? = null,
    public val configOptions: List<AcpConfigOption> = emptyList(),
    public val probingOptions: Boolean = false,
    public val probeError: String? = null,
) {
    public val canStart: Boolean
        get() = !loading && !submitting && loadError == null && cwd.isNotBlank() &&
            selectedClient?.let { it.online && it in clients } == true

    public val canSend: Boolean
        get() = canStart && initialPrompt.isNotBlank()
}

/**
 * Reusable creation draft. Starting requires a registered online client profile.
 * Pass null to [setConfigOverride] to inherit the selected client's default again.
 */
public interface NewAcpSessionViewModel : AutoCloseable {
    public val state: StateFlow<NewAcpSessionState>
    public fun refresh()
    /** Refreshes availability and selects the requested ACP client profile (and optional directory). */
    public fun openForClient(clientConfigId: String, cwd: String? = null)
    public fun selectClient(client: AcpClientConfig)
    public fun setWorkingDirectory(cwd: String)
    public fun setInitialPrompt(text: String)
    public fun setConfigOverride(configId: String, value: String?)
    public fun effectiveOptionValue(option: AcpConfigOption): String

    /**
     * Spawns once for the exact draft revision. Success reports the persisted ID and clears the
     * consumed prompt and overrides if unedited. Failure preserves the draft and is not replayed.
     */
    public fun submit(expectedRevision: Long)
}

/** Call intents on the serial frontend scope; the host owns navigation in [onCreated]. */
public expect fun createNewAcpSessionViewModel(
    scope: CoroutineScope,
    business: AcpBusiness,
    resolveDefaultDirectory: suspend (AcpClientConfig) -> String?,
    onCreated: (AcpSessionId) -> Unit,
): NewAcpSessionViewModel
