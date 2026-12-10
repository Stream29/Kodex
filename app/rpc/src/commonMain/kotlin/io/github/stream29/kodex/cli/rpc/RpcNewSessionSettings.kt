package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.SettingsUpdateQueue
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.settings.createNewSessionDefaultsViewModel
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.CancellationException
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
    override val operationFailure = global.operationFailure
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
    ): Boolean {
        if (closed) return false
        return updates.submit {
            try {
                global.settings.editField(expected, { select(it.newSession) },
                    { it.copy(newSession = replace(it.newSession)) }, global::ensureActive)
                global.dismissOperationFailure()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { global.reportOperationFailure(failure) }
        }
    }
    private fun <F> admitResponses(
        expected: F,
        select: (AgentProviderSelection.Responses) -> F,
        replace: (AgentProviderSelection.Responses) -> AgentProviderSelection.Responses,
    ) = admit(
        true to expected,
        { value ->
            val responses = value.providerConfig as? AgentProviderSelection.Responses
            (responses != null) to responses?.let(select)
        },
        { it.copy(providerConfig = replace(it.providerConfig as AgentProviderSelection.Responses)) },
    )

    override fun admitProvider(expected: String?, requested: String?) =
        admitResponses(expected, { it.providerId }, { it.copy(providerId = requested) })
    override fun admitModel(expected: OpenAiModelId, requested: OpenAiModelId) =
        admitResponses(expected, { it.model }, { it.copy(model = requested) })
    override fun admitReasoningEffort(expected: ReasoningEffort, requested: ReasoningEffort) =
        admitResponses(expected, { it.reasoningEffort }, { it.copy(reasoningEffort = requested) })
    override fun admitServiceTier(expected: ServiceTier, requested: ServiceTier) =
        admitResponses(expected, { it.serviceTier }, { it.copy(serviceTier = requested) })
    override fun admitRequestUserInputMode(expected: RequestUserInputMode, requested: RequestUserInputMode) =
        admit(expected, { it.requestUserInputMode }, { it.copy(requestUserInputMode = requested) })
    override fun reportFailure(failure: Throwable) { global.reportOperationFailure(failure) }
    override fun dismissFailure() { global.dismissOperationFailure() }
    override fun close() { closed = true; updates.close() }
}
