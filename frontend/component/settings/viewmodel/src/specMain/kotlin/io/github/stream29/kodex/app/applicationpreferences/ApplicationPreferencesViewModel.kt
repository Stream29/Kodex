package io.github.stream29.kodex.app.applicationpreferences

import kotlinx.coroutines.flow.StateFlow

/** Transient whole-column widths; a resize leaves the other side's fractional request untouched. */
public interface ApplicationPreferencesDependencies {
    public val widths: StateFlow<Pair<Int, Int>>
    public fun setLeftWidth(columns: Int): Unit
    public fun setRightWidth(columns: Int): Unit
    public fun reportFailure(failure: Throwable): Unit
}

/** Clamp to the minimum for display only; never persist a corrected width during observation. */
public data class ApplicationPreferencesState(
    public val leftWidth: Int,
    public val rightWidth: Int,
    public val closed: Boolean = false,
)

public interface ApplicationPreferencesViewModel : AutoCloseable {
    public val state: StateFlow<ApplicationPreferencesState>
    public fun setLeftWidth(columns: Int): Unit
    public fun setRightWidth(columns: Int): Unit
    override fun close(): Unit
}
