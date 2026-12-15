@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.settings.contract.AccessPasskeyRegistrationException
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.settings.AccessSettingsRenderer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    override fun PasswordField(
        label: String, value: String, autoFocus: Boolean, readOnly: Boolean, onChange: (String) -> Unit,
    ) {
        BrowserPasswordField(label, value, autoFocus, readOnly, onChange)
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
internal fun BrowserPasswordField(
    label: String, value: String, autoFocus: Boolean, readOnly: Boolean, onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange,
        modifier = rememberInitialFocusModifier(autoFocus, enabled = true).fillMaxWidth(),
        label = { UiText(label) }, singleLine = true, readOnly = readOnly,
        shape = RoundedCornerShape(6.dp), visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = if (allowsFocusProjection()) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outline,
        ),
    )
}

@Composable
internal fun ComposeCopyableText(
    fields: SettingsRenderer,
    value: String,
    copyLabel: String,
) {
    key(value) {
        val scope = rememberCoroutineScope()
        var copyJob by remember { mutableStateOf<Job?>(null) }
        var copied by remember { mutableStateOf<Boolean?>(null) }
        KodexSelectionContainer { UiText(value) }
        fields.Action(copyLabel, {
            copyJob?.cancel()
            copyJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                copied = copyBrowserText(value)
                if (copied == true) {
                    delay(2_000)
                    copied = null
                }
            }
        }, true, false, UiActionRole.Normal)
        when (copied) {
            true -> UiText("Copied.", UiTextRole.Supporting)
            false -> UiText("Clipboard unavailable. Select and copy the text above.", UiTextRole.Supporting)
            null -> Unit
        }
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
