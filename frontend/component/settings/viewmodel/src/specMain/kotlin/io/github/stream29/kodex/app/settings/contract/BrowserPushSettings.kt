package io.github.stream29.kodex.app.settings.contract

import kotlinx.coroutines.flow.StateFlow

public enum class BrowserPushPhase { Idle, Busy, UpgradeRequired }

/**
 * @property message Supporting text, or null when the current state needs no explanation.
 */
public class BrowserPushState(
    public val message: String?,
    public val enabled: Boolean = false,
    public val canEnable: Boolean = false,
    public val canDisable: Boolean = false,
    public val phase: BrowserPushPhase = BrowserPushPhase.Idle,
)

public interface BrowserPushSettings {
    public val state: StateFlow<BrowserPushState>
    public fun refresh()
    public fun setEnabled(enabled: Boolean)
}
