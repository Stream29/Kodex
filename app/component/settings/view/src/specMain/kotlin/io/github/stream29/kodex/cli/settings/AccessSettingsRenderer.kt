package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.ui.SettingsRenderer

/** Platform-specific secret input, explicit clipboard interaction and browser registration. */
public interface AccessSettingsRenderer {
    public val fields: SettingsRenderer
    /** True only for a Web renderer with a native registration bridge. */
    public val hasPasskeyRegistration: Boolean

    @Composable
    public fun PasswordField(label: String, value: String, onChange: (String) -> Unit)

    /** Displays [value] and copies it only on explicit user action. Never persist it. */
    @Composable
    public fun CopyableText(value: String, copyLabel: String)

    /** Complete native registration; throws if it cannot be confirmed. */
    public suspend fun registerPasskey(label: String): Unit
}
