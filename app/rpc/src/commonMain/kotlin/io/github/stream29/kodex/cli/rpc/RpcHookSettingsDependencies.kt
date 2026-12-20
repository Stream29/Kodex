package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.hooksettings.HookEditHandle
import io.github.stream29.kodex.app.hooksettings.HookSettingsDependencies
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

/** Binds hook edits (backend or frontend error scope) to the shared application queue and BackendSettings CAS. */
internal class RpcHookSettingsDependencies(
    private val global: RpcGlobalSettings,
    override val hooks: StateFlow<List<NotificationHook>>,
    private val backend: Boolean = false,
    private val write: suspend (suspend () -> Unit) -> Unit,
) : HookSettingsDependencies {
    override val environments = global.environments
    override val supportedTypes: Set<NotificationHookType> =
        if (backend) NotificationHookType.entries.toSet() else setOf(NotificationHookType.StopUnhandledError)

    private suspend fun change(transform: (List<NotificationHook>) -> List<NotificationHook>) {
        while (true) {
            currentCoroutineContext().ensureActive()
            global.ensureActive()
            val old = global.settings.value
            if (backend) {
                val updated = transform(old.hooks)
                if (updated == old.hooks) return
                if (global.settings.compareAndSet(old, old.copy(hooks = updated))) return
            } else {
                val updated = transform(old.frontendErrorHooks)
                if (updated == old.frontendErrorHooks) return
                if (global.settings.compareAndSet(old, old.copy(frontendErrorHooks = updated))) return
            }
            delay(50)
        }
    }

    override fun captureEditor(name: String?): HookEditHandle? {
        val original = name?.let { target ->
            hooks.value.find { it.name == target } ?: return null
        }
        return object : HookEditHandle {
            override val original: NotificationHook? = original
            private var released = false
            override suspend fun save(updated: NotificationHook) {
                check(!released) { "The Hook editor is no longer active." }
                write {
                    change { value ->
                        check(original == null || value.find { it.name == original.name } == original) {
                            "Hook '${original?.name}' changed while it was being edited."
                        }
                        check(updated.name == original?.name || value.none { it.name == updated.name }) {
                            "A Hook named '${updated.name}' already exists."
                        }
                        if (original == null) value + updated
                        else value.map { if (it.name == original.name) updated else it }
                    }
                }
                released = true
            }
            override fun release() { released = true }
        }
    }

    override suspend fun delete(original: NotificationHook) {
        write {
            change { value ->
                check(value.find { it.name == original.name } == original) {
                    "Hook '${original.name}' changed before deletion."
                }
                value.filterNot { it.name == original.name }
            }
        }
    }

    override fun reportFailure(failure: Throwable) { global.reportOperationFailure("Hook settings operation failed", failure) }
}
