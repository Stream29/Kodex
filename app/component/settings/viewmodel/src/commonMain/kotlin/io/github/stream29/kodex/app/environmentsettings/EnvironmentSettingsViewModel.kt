package io.github.stream29.kodex.app.environmentsettings

import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

public actual fun createEnvironmentSettingsViewModel(
    dependencies: EnvironmentSettingsDependencies,
    ownerScope: CoroutineScope,
): EnvironmentSettingsViewModel = DefaultEnvironmentSettingsViewModel(dependencies, ownerScope)

private fun orderEnvironments(list: List<EnvironmentDescriptor>): List<EnvironmentDescriptor> =
    list.sortedWith(
        compareBy<EnvironmentDescriptor> {
            if (it.environmentId == BuiltInLocalEnvironmentId || it.environmentId.value.trim() == BuiltInLocalEnvironmentIdValue) 0 else 1
        }.thenBy { it.environmentId.value },
    )

private class DefaultEnvironmentSettingsViewModel(
    private val dependencies: EnvironmentSettingsDependencies,
    ownerScope: CoroutineScope,
) : EnvironmentSettingsViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var closed = false
    private val mutableRevoking = MutableStateFlow<Set<EnvironmentId>>(emptySet())

    override val environments: StateFlow<List<EnvironmentDescriptor>> = dependencies.environments
        .map(::orderEnvironments)
        .stateIn(scope, SharingStarted.Eagerly, orderEnvironments(dependencies.environments.value))
    override val revokingEnvironmentIds: StateFlow<Set<EnvironmentId>> = mutableRevoking.asStateFlow()

    private val active: Boolean
        get() = !closed && owner.isActive

    init {
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    override fun revokeEnvironment(environmentId: EnvironmentId) {
        if (!active) return
        if (environmentId == BuiltInLocalEnvironmentId ||
            environmentId.value.trim() == BuiltInLocalEnvironmentIdValue
        ) {
            return
        }
        val current = dependencies.environments.value.firstOrNull { it.environmentId == environmentId } ?: return
        if (current.status == EnvironmentStatus.Revoked) return
        var admitted = false
        mutableRevoking.update { existing ->
            if (environmentId in existing) existing else {
                admitted = true
                existing + environmentId
            }
        }
        if (!admitted) return
        scope.launch {
            try {
                dependencies.revoke(environmentId)
                dependencies.dismissFailure()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                dependencies.reportFailure(failure)
            } finally {
                mutableRevoking.update { it - environmentId }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        mutableRevoking.value = emptySet()
        owner.cancel()
    }
}
