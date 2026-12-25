package io.github.stream29.kodex.app.settings.contract

import kotlinx.coroutines.flow.StateFlow

public class BrowserPushState(
    public val message: String,
    public val enabled: Boolean = false,
    public val canEnable: Boolean = false,
    public val canDisable: Boolean = false,
    public val busy: Boolean = false,
)

public interface BrowserPushSettings {
    public val state: StateFlow<BrowserPushState>
    public fun refresh()
    public fun setEnabled(enabled: Boolean)
}
