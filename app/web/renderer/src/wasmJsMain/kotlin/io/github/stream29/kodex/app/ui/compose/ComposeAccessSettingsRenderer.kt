@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.AccessPasskeyRegistrationException
import io.github.stream29.kodex.app.ui.BrowserUiPasswordEditor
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
    val cursorState = remember { PasswordCursorState(value) }
    val cursor = cursorState.project(value, enabled = true)
    BrowserUiPasswordEditor(
        text = value,
        cursorOffset = cursor,
        onChange = { next, offset ->
            val safeOffset = offset.coerceIn(0, next.length)
            if (cursorState.observe(next, safeOffset)) onChange(next)
            null
        },
        onSubmit = { _, _ -> },
        label = label,
        enabled = true,
        readOnly = readOnly,
        autoFocus = autoFocus,
    )
}

private class PasswordCursorState(initialText: String) {
    private var cursor by mutableIntStateOf(initialText.length)
    private var externalText = initialText
    private var observedText = initialText

    fun project(text: String, enabled: Boolean): Int {
        if (text != externalText) {
            externalText = text
            observedText = text
        }
        if (!enabled) observedText = text
        return cursor.coerceIn(0, text.length)
    }

    fun observe(text: String, cursor: Int): Boolean {
        this.cursor = cursor
        if (text == observedText) return false
        observedText = text
        return true
    }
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
