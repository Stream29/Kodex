@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.AccessPasskeyRegistrationException
import io.github.stream29.kodex.app.web.renderer.ui.BrowserGlobal
import io.github.stream29.kodex.app.web.renderer.ui.BrowserUiPasswordEditor
import io.github.stream29.kodex.app.web.renderer.ui.JsErrorMeta
import io.github.stream29.kodex.app.web.renderer.ui.JsFunctionClass
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.TextInputCursorState
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.cli.settings.AccessSettingsRenderer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.unsafeCast

@Composable
internal fun rememberComposeAccessSettingsRenderer(): AccessSettingsRenderer {
    val fields = rememberComposeSettingsRenderer()
    return remember(fields) { ComposeAccessSettingsRenderer(fields) }
}

private class ComposeAccessSettingsRenderer(override val fields: SettingsRenderer) : AccessSettingsRenderer {
    override val hasPasskeyRegistration: Boolean get() = hasNativePasskeyRegistration()

    @Composable
    override fun RenderPasswordField(
        label: String, value: String, autoFocus: Boolean, readOnly: Boolean,
        isReadOnly: () -> Boolean, onChange: (String) -> Unit,
    ) {
        BrowserPasswordField(label, value, autoFocus, readOnly, isReadOnly, onChange)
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
    label: String, value: String, autoFocus: Boolean, readOnly: Boolean,
    isReadOnly: () -> Boolean = { readOnly }, onChange: (String) -> Unit,
) {
    val cursorState = remember { TextInputCursorState(value) }
    val cursor = cursorState.project(value, enabled = true)
    BrowserUiPasswordEditor(
        text = value,
        cursorOffset = cursor,
        onChange = { next, offset ->
            if (cursorState.observe(next, offset)) onChange(next)
            null
        },
        onSubmit = { _, _ -> },
        label = label,
        enabled = true,
        readOnly = readOnly,
        isReadOnly = isReadOnly,
        autoFocus = autoFocus,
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
private fun hasNativePasskeyRegistration(): Boolean =
    BrowserGlobal.kodexRegisterPasskeyRef is JsFunctionClass

private fun registerNativePasskey(label: String, done: (String) -> Unit) {
    try {
        if (!hasNativePasskeyRegistration()) {
            done("Browser passkey registration is unavailable.")
            return
        }
        Promise.resolve(BrowserGlobal.kodexRegisterPasskey(label)).then<JsAny?>(
            onFulfilled = {
                done("")
                null
            },
            onRejected = { error ->
                val meta = error.unsafeCast<JsErrorMeta>()
                val ctorName = (meta.constructor?.name as? JsString)?.toString()
                val message = (meta.message as? JsString)?.toString()
                done(
                    if (ctorName == "DisplayError" && message != null) message
                    else "The browser did not confirm passkey registration.",
                )
                null
            },
        )
    } catch (_: Throwable) {
        done("The browser could not start passkey registration.")
    }
}
