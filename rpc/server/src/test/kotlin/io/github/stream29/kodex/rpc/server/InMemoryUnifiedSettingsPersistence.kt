package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

internal class InMemoryUnifiedSettingsPersistence : UnifiedSettingsPersistence {
    private val stored = MutableStateFlow<UnifiedSettings?>(null)
    val current: UnifiedSettings? get() = stored.value
    val revision: Long get() = current?.revision ?: 0L
    var beforeSave: suspend () -> Unit = {}
    override val revisions = stored.map { it?.revision }

    override suspend fun load(defaults: UnifiedSettings): UnifiedSettings = current ?: defaults

    override suspend fun save(value: UnifiedSettings): Long? {
        beforeSave()
        val previous = current
        if ((previous?.revision ?: 0L) != value.revision) return null
        val next = value.copy(revision = value.revision + 1)
        return if (stored.compareAndSet(previous, next)) next.revision else null
    }
}
