package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer

/** Platform-specific secret input, explicit clipboard interaction and browser registration. */
public interface AccessSettingsRenderer {
    public val fields: SettingsRenderer
    /** True only for a Web renderer with a native registration bridge. */
    public val hasPasskeyRegistration: Boolean

    /** Native input must check [isReadOnly] before publishing, even before [readOnly] recomposes. */
    @Composable
    public fun RenderPasswordField(
        label: String,
        value: String,
        autoFocus: Boolean,
        readOnly: Boolean,
        isReadOnly: () -> Boolean,
        onChange: (String) -> Unit,
    )

    /** Displays [value] and copies it only on explicit user action. Never persist it. */
    @Composable
    public fun CopyableText(value: String, copyLabel: String)

    /** Complete native registration; throws if it cannot be confirmed. */
    public suspend fun registerPasskey(label: String): Unit
}

/** Keep defaults off the virtual Compose call: Wasm cannot link its generated default implementation. */
@Composable
public expect fun AccessSettingsRenderer.PasswordField(
    label: String,
    value: String,
    autoFocus: Boolean = false,
    readOnly: Boolean = false,
    isReadOnly: () -> Boolean = { readOnly },
    onChange: (String) -> Unit,
): Unit

/** Settings fields that can handle credentials without exposing their contents. */
public interface PasswordSettingsRenderer : SettingsRenderer {
    @Composable
    public fun PasswordField(
        token: Any,
        label: String,
        value: String,
        onChange: (String) -> Unit,
    )

    @Composable
    public fun PasswordField(
        token: Any,
        label: String,
        value: String,
        autoFocus: Boolean,
        onChange: (String) -> Unit,
    )
}
