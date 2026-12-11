@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import io.github.stream29.kodex.app.settings.contract.AccessPasskeyRegistrationException
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.settings.AccessSettingsRenderer
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

@Composable
internal fun rememberComposeAccessSettingsRenderer(): AccessSettingsRenderer {
    val fields = rememberComposeSettingsRenderer()
    return remember(fields) { ComposeAccessSettingsRenderer(fields) }
}

private class ComposeAccessSettingsRenderer(override val fields: SettingsRenderer) : AccessSettingsRenderer {
    override val hasPasskeyRegistration: Boolean get() = hasNativePasskeyRegistration()

    @Composable
    override fun PasswordField(label: String, value: String, onChange: (String) -> Unit) {
        OutlinedTextField(
            value = value, onValueChange = onChange, modifier = Modifier.fillMaxWidth(),
            label = { UiText(label) }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
    }

    @Composable
    override fun CopyableText(value: String, copyLabel: String) {
        ComposeCopyableText(fields, value, copyLabel)
    }

    override suspend fun registerPasskey(label: String) {
        val error = suspendCancellableCoroutine { continuation ->
            registerNativePasskey(label) { if (continuation.isActive) continuation.resume(it) }
        }
        if (error.isNotBlank()) throw AccessPasskeyRegistrationException(error)
    }
}

@Composable
internal fun ComposeCopyableText(
    fields: SettingsRenderer,
    value: String,
    copyLabel: String,
) {
    val result = remember(value) { mutableStateOf<Boolean?>(null) }
    SelectionContainer { UiText(value) }
    fields.Action(copyLabel, { copyAccessText(value) { copied -> result.value = copied } }, true, false, UiActionRole.Normal)
    when (result.value) {
        true -> UiText("Copied.", UiTextRole.Supporting)
        false -> UiText("Clipboard unavailable. Select and copy the text above.", UiTextRole.Supporting)
        null -> Unit
    }
}

// The DOM bootstrap installs this function only for an authenticated direct backend session.
@JsFun("() => typeof globalThis.kodexRegisterPasskey === 'function'")
private external fun hasNativePasskeyRegistration(): Boolean

@JsFun(
    """(label, done) => {
        try {
            if (typeof globalThis.kodexRegisterPasskey !== 'function') {
                done("Browser passkey registration is unavailable."); return;
            }
            const failed = error => done(error?.constructor?.name === "DisplayError" && typeof error.message === "string"
                ? error.message : "The browser did not confirm passkey registration.");
            Promise.resolve(globalThis.kodexRegisterPasskey(label)).then(() => done(""), failed);
        } catch (_) { done("The browser could not start passkey registration."); }
    }""",
)
private external fun registerNativePasskey(label: String, done: (String) -> Unit)

@JsFun(
    """(value, done) => {
        try {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                navigator.clipboard.writeText(value).then(() => done(true), () => done(false));
            } else { done(false); }
        } catch (_) { done(false); }
    }""",
)
private external fun copyAccessText(value: String, done: (Boolean) -> Unit)
