package io.github.stream29.kodex.app.sessioncatalog.contract

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

public actual fun <T : Any> createManualFoldPersistence(): ManualFoldPersistence<T> =
    ManualFoldPersistenceImpl()

private class ManualFoldPersistenceImpl<T : Any> : ManualFoldPersistence<T> {
    private val activeEdit = atomic<Any?>(null)
    private val mutablePersistence = MutableStateFlow<T?>(null)
    override val persistence: StateFlow<T?> = mutablePersistence.asStateFlow()

    override fun canRestore(onlyIfUntouched: Boolean): Boolean =
        !onlyIfUntouched || (activeEdit.value == null && mutablePersistence.value == null)

    override fun recordManualEdit(apply: () -> T) {
        val token = Any()
        activeEdit.value = token
        try {
            val snapshot = apply()
            if (activeEdit.value === token) {
                mutablePersistence.value = snapshot
            }
        } finally {
            activeEdit.compareAndSet(token, null)
        }
    }
}
