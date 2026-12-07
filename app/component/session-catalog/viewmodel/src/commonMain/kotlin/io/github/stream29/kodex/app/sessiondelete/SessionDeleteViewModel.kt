package io.github.stream29.kodex.app.sessiondelete

import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteDependencies
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel

public actual fun createSessionDeleteViewModel(
    ref: SessionRef,
    name: String?,
    dependencies: SessionDeleteDependencies,
): SessionDeleteViewModel = DefaultSessionDeleteViewModel(ref, name, dependencies)

private class DefaultSessionDeleteViewModel(
    override val ref: SessionRef,
    override val name: String?,
    private val dependencies: SessionDeleteDependencies,
) : SessionDeleteViewModel {
    override var isActive: Boolean = true
        private set

    override suspend fun delete(): Boolean {
        check(isActive) { "Delete Session popup is closed." }
        return dependencies.delete(ref)
    }

    override fun close() {
        isActive = false
    }
}
