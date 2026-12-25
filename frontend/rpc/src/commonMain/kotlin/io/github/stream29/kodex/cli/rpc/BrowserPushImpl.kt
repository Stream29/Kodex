package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.BrowserPushState
import io.github.stream29.kodex.rpc.client.http.WebPushClient
import io.github.stream29.kodex.rpc.contract.http.WebPushRegistration
import io.github.stream29.kodex.rpc.contract.http.WebPushStatus
import io.github.stream29.kodex.rpc.contract.http.WebPushUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

public actual fun browserPush(
    scope: CoroutineScope,
    client: WebPushClient,
    acceptsCommands: () -> Boolean,
    inspect: suspend (publicKey: String, fingerprint: String?) -> BrowserPushCheck,
    subscribe: suspend (publicKey: String) -> WebPushRegistration,
): BrowserPush = object : BrowserPush {
    private val ui = MutableStateFlow(BrowserPushState("Checking browser subscription…", busy = true))
    override val state = ui.asStateFlow()
    private var owner: String? = null
    private var current: WebPushStatus? = null
    private var updating = false
    private var revision = 0L

    override fun refresh() {
        if (!updating && acceptsCommands()) {
            val request = ++revision
            scope.launch { reconcile(request, null) }
        }
    }

    override fun setEnabled(enabled: Boolean) {
        val previous = current ?: return
        if (updating || !acceptsCommands() || !(if (enabled) ui.value.canEnable else ui.value.canDisable)) return
        updating = true
        val request = ++revision
        ui.value = BrowserPushState("Updating browser subscription…", busy = true)
        // Enter the browser permission API directly on the original user gesture.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val registration = if (enabled) subscribe(requireNotNull(previous.publicKey)) else null
                if (!acceptsCommands()) return@launch
                val result = client.change(WebPushUpdate(previous.bindingId, previous.version, registration))
                reconcile(request, result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Includes conflicts and lost replies. Never repeat a write or unsubscribe a possibly reused endpoint.
                ui.value = BrowserPushState("Change not confirmed. Checking again…", busy = true)
                reconcile(request, null, enabled)
            } finally {
                updating = false
            }
        }
    }

    private suspend fun reconcile(request: Long, result: WebPushStatus?, failedChange: Boolean? = null) {
        if (revision != request || !acceptsCommands()) return
        if (!updating) ui.value = BrowserPushState("Checking browser subscription…", busy = true)
        try {
            val status = result ?: client.current()
            if (revision != request || !acceptsCommands()) return
            if (owner == null) owner = status.bindingId
            if (owner != status.bindingId) {
                current = null
                ui.value = BrowserPushState("Sign-in changed. Reload before changing notifications.")
                return
            }
            current = status
            val check = status.publicKey?.let { inspect(it, status.fingerprint) }
            if (revision != request || !acceptsCommands()) return
            val matched = status.enabled && check == BrowserPushCheck.Matched
            val message = when {
                failedChange == false && status.enabled -> "Still registered. Try stopping notifications again."
                check == null -> "Push is not configured on this server."
                check == BrowserPushCheck.Unsupported -> "This browser needs HTTPS and Web Push support."
                check == BrowserPushCheck.Updating -> "Update or reopen this app to activate notifications."
                check == BrowserPushCheck.Denied -> "Allow notifications in site settings, then check again."
                matched -> "New questions in root sessions only. Message text stays private."
                failedChange == true -> "Could not enable notifications. Check site permissions and try again."
                status.enabled -> "The browser subscription changed. Turn on again to reconnect."
                else -> "Get a private reminder when a root session needs an answer."
            }
            ui.value = BrowserPushState(
                message, enabled = matched, canDisable = status.enabled,
                canEnable = !matched && check in setOf(BrowserPushCheck.Ready, BrowserPushCheck.Matched),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            if (revision == request) ui.value = BrowserPushState("Subscription status unknown. Check again.")
        }
    }

    override suspend fun canOpen(root: Int, binding: String, version: String): Boolean {
        if (!acceptsCommands() || updating || owner != null && owner != binding) return false
        val status = client.current(root)
        return acceptsCommands() && !updating && (owner == null || owner == binding) && status.enabled &&
            status.bindingId == binding && status.version == version
    }
}
