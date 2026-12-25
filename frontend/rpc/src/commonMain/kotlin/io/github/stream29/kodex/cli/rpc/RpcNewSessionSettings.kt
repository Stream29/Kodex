package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.frontend.rpc.settings.SettingsUpdateQueue
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.settings.viewmodel.settings.createNewSessionDefaultsViewModel
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import kotlinx.coroutines.CoroutineScope

public actual fun RpcNewSessionSettings(
    global: RpcGlobalSettings,
    applicationScope: CoroutineScope,
): NewSessionSettingsViewModel = RpcNewSessionSettingsImpl(DefaultsResources(global, applicationScope))

private class RpcNewSessionSettingsImpl(
    private val resources: DefaultsResources,
) : NewSessionSettingsViewModel by resources.child {
    override fun close() {
        resources.child.close()
        resources.dependencies.close()
    }
}

private class DefaultsResources(global: RpcGlobalSettings, scope: CoroutineScope) {
    val dependencies = RpcNewSessionDefaultsDependencies(global, scope)
    val child = createNewSessionDefaultsViewModel(dependencies, scope)
}

private class RpcNewSessionDefaultsDependencies(
    private val global: RpcGlobalSettings,
    applicationScope: CoroutineScope,
) : NewSessionDefaultsDependencies, AutoCloseable {
    private val updates = SettingsUpdateQueue(applicationScope, global::reportOperationFailure)
    private var closed = false
    override val defaults = global.settings.projectState { it.newSession }
    override val providerCatalogs = global.providerCatalogs
    override val environments = global.environments
    override val acpClients = global.acpClients

    override fun admitExecutionDefaults(
        expected: KodexNewSessionSettings,
        environmentId: String?,
        providerConfig: AgentProviderSelection,
    ) = admit(
        expected.defaultEnvironmentId to expected.providerConfig,
        { it.defaultEnvironmentId to it.providerConfig },
        { it.copy(defaultEnvironmentId = environmentId, providerConfig = providerConfig) },
    )

    private fun <F> admit(
        expected: F,
        select: (KodexNewSessionSettings) -> F,
        replace: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    ) {
        check(!closed) { "The New Session defaults editor is closed." }
        updates.enqueue(
            global.captureFailureReporter(
                operation = "New session defaults operation failed",
                isVisible = { !closed },
            ),
        ) {
            check(global.settings.editField(expected, { select(it.newSession) },
                { it.copy(newSession = replace(it.newSession)) }, global::ensureActive)) {
                "The New Session defaults changed before this edit was applied."
            }
        }
    }

    override fun reportFailure(failure: Throwable) {
        global.reportOperationFailure(
            operation = "New session defaults operation failed",
            error = failure,
            visible = !closed,
            fallbackToUnhandled = closed,
        )
    }
    override fun dismissFailure() { global.dismissOperationFailure() }
    override fun close() { closed = true; updates.close() }
}
