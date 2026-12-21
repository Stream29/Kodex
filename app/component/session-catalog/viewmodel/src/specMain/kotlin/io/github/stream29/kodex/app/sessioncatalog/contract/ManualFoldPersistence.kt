package io.github.stream29.kodex.app.sessioncatalog.contract

import kotlinx.coroutines.flow.StateFlow

/**
 * Tracks host-local manual fold persistence for one catalog sidebar.
 *
 * [persistence] remains `null` until a manual edit completes; any non-null snapshot
 * (including an empty one) marks the sidebar as user-touched. Protected restores
 * (`onlyIfUntouched = true`) are rejected while a manual edit is in flight or after
 * a manual snapshot has been published.
 */
public interface ManualFoldPersistence<T : Any> {
    public val persistence: StateFlow<T?>
    public fun canRestore(onlyIfUntouched: Boolean): Boolean
    public fun recordManualEdit(apply: () -> T)
}

public expect fun <T : Any> createManualFoldPersistence(): ManualFoldPersistence<T>
