package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

public actual fun buildExecutionTargetOptions(
    environments: List<EnvironmentDescriptor>,
    acpClients: List<AcpClientConfig>,
): List<ExecutionTargetOption> {
    val envById = environments.associateBy { it.environmentId.value }
    val builtInOptions = environments.map { env ->
        val envId = env.environmentId.value
        val label = env.displayName.takeIf(String::isNotBlank) ?: envId
        ExecutionTargetOption(
            target = ExecutionTarget.BuiltIn(envId),
            label = label,
            environmentLabel = label,
            online = env.status == EnvironmentStatus.Online,
            clientConfig = null,
        )
    }
    val acpOptions = acpClients.map { client ->
        val env = envById[client.environmentId]
        val envLabel = env?.displayName?.takeIf(String::isNotBlank)
            ?: client.environmentName.takeIf(String::isNotBlank)
            ?: client.environmentId
        val online = client.online && (env == null || env.status == EnvironmentStatus.Online)
        ExecutionTargetOption(
            target = ExecutionTarget.AcpClient(client.id, client.environmentId),
            label = client.name.takeIf(String::isNotBlank) ?: client.id,
            environmentLabel = envLabel,
            online = online,
            clientConfig = client,
        )
    }
    return builtInOptions + acpOptions
}

public actual fun createExecutionTargetPickerViewModel(
    dependencies: ExecutionTargetPickerDependencies,
    ownerScope: CoroutineScope,
): ExecutionTargetPickerViewModel = DefaultExecutionTargetPickerViewModel(dependencies, ownerScope)

private class DefaultExecutionTargetPickerViewModel(
    private val dependencies: ExecutionTargetPickerDependencies,
    ownerScope: CoroutineScope,
) : ExecutionTargetPickerViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private val mutableState = MutableStateFlow(
        ExecutionTargetPickerState(
            targets = dependencies.targets.value,
            selectedTarget = dependencies.initialTarget,
            cwd = dependencies.initialCwd,
        ),
    )
    override val state: StateFlow<ExecutionTargetPickerState> = mutableState.asStateFlow()
    private val waits = mutableSetOf<Job>()
    private val active: Boolean get() = owner.isActive && !mutableState.value.closed

    init {
        scope.launch {
            dependencies.targets.collect { updatedTargets ->
                if (active) {
                    mutableState.update { it.copy(targets = updatedTargets) }
                }
            }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    override fun selectTarget(target: ExecutionTarget) {
        if (!active) return
        mutableState.update { current ->
            if (current.submitting || current.selectedTarget == target) return@update current
            val nextCwd = if (current.selectedTarget.environmentId == target.environmentId) {
                current.cwd
            } else {
                dependencies.defaultCwdFor(target)
            }
            current.copy(
                selectedTarget = target,
                cwd = nextCwd,
                error = null,
            )
        }
    }

    override fun updateCwd(cwd: String) {
        if (!active) return
        mutableState.update { current ->
            if (current.submitting) current else current.copy(cwd = cwd, error = null)
        }
    }

    override suspend fun submit(cwdOverride: String?): Boolean {
        if (!active) return false
        val snapshot = mutableState.value
        if (snapshot.submitting) return false
        val trimmedCwd = (cwdOverride ?: snapshot.cwd).trim()
        if (trimmedCwd.isEmpty()) {
            mutableState.update { it.copy(error = "Working directory must not be blank.") }
            return false
        }
        val selectedOption = snapshot.selectedOption
        if (selectedOption != null && !selectedOption.online) {
            mutableState.update { it.copy(error = "Selected target is offline.") }
            return false
        }
        val target = snapshot.selectedTarget
        val runner = dependencies.resolveProviderFor(target)
        val runnerMatchesTarget = when (target) {
            is ExecutionTarget.BuiltIn -> runner is AgentProviderConfig.Responses
            is ExecutionTarget.AcpClient -> runner is AgentProviderConfig.Acp && runner.clientConfigId == target.clientConfigId
        }
        if (!runnerMatchesTarget) {
            mutableState.update { it.copy(error = "Selected runner does not match target.") }
            return false
        }
        mutableState.update { it.copy(cwd = trimmedCwd, submitting = true, error = null) }
        return coroutineScope {
            currentCoroutineContext().ensureActive()
            val wait = currentCoroutineContext().job
            waits += wait
            try {
                if (!active) return@coroutineScope false
                val committed = dependencies.commit(
                    ExecutionTargetSelection(
                        cwd = AgentCwd(target.environmentId, trimmedCwd),
                        providerConfig = runner,
                    ),
                )
                if (active) {
                    mutableState.update { it.copy(submitting = false) }
                }
                committed
            } catch (cancelled: CancellationException) {
                if (active) {
                    mutableState.update { it.copy(submitting = false) }
                }
                throw cancelled
            } catch (failure: Exception) {
                if (active) {
                    mutableState.update {
                        it.copy(
                            submitting = false,
                            error = failure.message?.takeIf(String::isNotBlank)
                                ?: "Failed to update execution target.",
                        )
                    }
                }
                false
            } finally {
                waits -= wait
            }
        }
    }

    override fun close() {
        if (mutableState.value.closed) return
        mutableState.value = mutableState.value.copy(closed = true, submitting = false)
        waits.toList().forEach { it.cancel() }
        owner.cancel()
    }
}
