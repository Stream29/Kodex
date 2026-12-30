package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.BrowserPushPhase
import io.github.stream29.kodex.app.settings.contract.BrowserPushState
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.WebPushClient
import io.github.stream29.kodex.rpc.client.http.WebPushRequestException
import io.github.stream29.kodex.rpc.client.http.WebPushRequestException.Reason
import io.github.stream29.kodex.rpc.contract.http.WebPushRegistration
import io.github.stream29.kodex.rpc.contract.http.WebPushStatus
import io.github.stream29.kodex.rpc.contract.http.WebPushUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

private enum class Refresh { Independent, VisibleTail }

public actual fun browserPush(
    scope: CoroutineScope,
    client: WebPushClient,
    acceptsCommands: () -> Boolean,
    pageVisible: () -> Boolean,
    onPageHidden: (onHidden: () -> Unit) -> AutoCloseable,
    inspect: suspend (publicKey: String, fingerprint: String?) -> BrowserPushCheck,
    subscribe: suspend (publicKey: String) -> WebPushRegistration,
): BrowserPush = object : BrowserPush {
    private val ui = MutableStateFlow(BrowserPushState("Checking browser subscription…", phase = BrowserPushPhase.Busy))
    override val state = ui.asStateFlow()
    private var owner: String? = null
    private val highestVersions = mutableMapOf<String, Long>()
    private var current: WebPushStatus? = null
    private var updating: CompletableDeferred<Unit>? = null
    private var pending: Refresh? = null
    private var refreshScheduled = false
    private val backoff = SessionRecoveryBackoff { Random.nextDouble(0.8, 1.2) }
    private var recovery: Job? = null
    private var wake: CompletableDeferred<Unit>? = null

    override fun requireUpgrade() {
        ui.value = BrowserPushState(
            "Update this app to manage notifications.", phase = BrowserPushPhase.UpgradeRequired,
        )
        recovery?.cancel()
    }

    private fun admitted() = ui.value.phase != BrowserPushPhase.UpgradeRequired && acceptsCommands()

    private fun settingsAdmitted() = scope.isActive && admitted()

    private fun acceptedVersion(status: WebPushStatus): Long? {
        val binding = status.bindingId
        if (owner != null && owner != binding) return null
        val version = status.version.toLongOrNull() ?: return null
        val highest = highestVersions[binding]
        return version.takeIf { highest == null || it >= highest }
    }

    // Even a superseded read can veto an older click without publishing settings.
    private fun observeVersion(status: WebPushStatus): Boolean {
        val version = acceptedVersion(status) ?: return false
        highestVersions[status.bindingId] = version
        return true
    }

    private fun visibleDemand() = ui.subscriptionCount.value > 0 && pageVisible()

    override fun refreshWorkspace() = requestRefresh(Refresh.Independent)

    override fun refresh() = requestRefresh(if (recovery == null) Refresh.Independent else Refresh.VisibleTail)

    private fun requestRefresh(request: Refresh) {
        if (!settingsAdmitted()) return
        // A workspace check also covers settings, but must survive the last observer leaving.
        if (pending != Refresh.Independent) pending = request
        wake?.complete(Unit)
        scheduleRefresh()
    }

    private fun canRefresh() = pending != null && updating == null && settingsAdmitted() &&
        (pending != Refresh.VisibleTail || visibleDemand())

    private fun scheduleRefresh() {
        if (refreshScheduled || !canRefresh()) return
        refreshScheduled = true
        scope.launch {
            try {
                // A user gesture can start a change while this refresh is still queued.
                if (!canRefresh()) return@launch
                val previous = ui.value
                ui.value = if (previous.phase == BrowserPushPhase.Busy) {
                    BrowserPushState("Checking browser subscription…", phase = BrowserPushPhase.Busy)
                } else {
                    BrowserPushState(
                        listOfNotNull(previous.message, "Checking again…").joinToString(" "),
                        enabled = previous.enabled, phase = BrowserPushPhase.Busy,
                    )
                }
                if (reconcile(null) && settingsAdmitted() && visibleDemand()) recoverRead()
            } finally {
                if (!settingsAdmitted() || !visibleDemand()) backoff.reset()
                refreshScheduled = false
                scheduleRefresh()
            }
        }
    }

    // Keep the original slot until both the retry and its demand listeners have stopped.
    private suspend fun recoverRead() = coroutineScope {
        if (pending != null) return@coroutineScope
        val retry = launch(start = CoroutineStart.LAZY) {
            while (isActive && settingsAdmitted() && visibleDemand() && pending == null) {
                val signal = CompletableDeferred<Unit>()
                wake = signal
                try {
                    withTimeoutOrNull(backoff.next()) { signal.await() }
                } finally {
                    wake = null
                }
                if (!reconcile(null, recovering = true)) break
            }
        }
        recovery = retry
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            ui.subscriptionCount.first { it == 0 }
            retry.cancel()
        }
        try {
            onPageHidden { retry.cancel() }.use { retry.join() }
        } finally {
            observer.cancel()
            recovery = null
            if (retry.isCancelled) backoff.reset()
        }
    }

    override fun setEnabled(enabled: Boolean) {
        val previous = current ?: return
        if (updating != null || !settingsAdmitted() || !(if (enabled) ui.value.canEnable else ui.value.canDisable)) return
        val decision = CompletableDeferred<Unit>()
        updating = decision
        ui.value = BrowserPushState("Updating browser subscription…", phase = BrowserPushPhase.Busy)
        // Enter the browser permission API directly on the original user gesture.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var subscribing = enabled
            try {
                val registration = if (enabled) subscribe(requireNotNull(previous.publicKey)) else null
                if (!settingsAdmitted()) return@launch
                subscribing = false
                val result = client.change(WebPushUpdate(previous.bindingId, previous.version, registration))
                observeVersion(result)
                reconcile(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (!settingsAdmitted()) return@launch
                // Includes conflicts and lost replies. Never repeat a write or unsubscribe a possibly reused endpoint.
                val write = when {
                    subscribing -> null
                    failure is WebPushRequestException -> failure
                    else -> WebPushRequestException(null, Reason.Request)
                }
                reconcile(null, FailedChange(enabled, write))
            } finally {
                decision.complete(Unit)
                updating = null
                scheduleRefresh()
            }
        }
    }

    /**
     * @return True only when a settings GET was interrupted in transport.
     * @param result Null when the current status must be read rather than taken from a write reply.
     * @param change Null unless this read follows an unconfirmed change.
     */
    private suspend fun reconcile(
        result: WebPushStatus?, change: FailedChange? = null, recovering: Boolean = false,
    ): Boolean {
        val context = currentCoroutineContext()
        fun active() = context.isActive && settingsAdmitted() && (!recovering || visibleDemand())
        if (!active()) return false
        if (recovering && pending != null) return false
        if (result == null && change == null && pending == Refresh.VisibleTail && !visibleDemand()) return false
        var interrupted = false
        try {
            val status = result ?: run {
                // Only a fresh read covers pending hints, including after an unconfirmed change.
                pending = null
                try {
                    client.current()
                } catch (failure: BusinessTransportUnavailable) {
                    interrupted = change == null
                    // Preserve the classified feedback for both pure reads and write reconciliation.
                    throw (failure.cause as? WebPushRequestException ?: failure)
                }.also { observeVersion(it) }
            }
            if (!active()) return false
            if (owner == null) {
                owner = status.bindingId
                highestVersions.keys.removeAll { it != status.bindingId }
            }
            if (owner != status.bindingId) {
                current = null
                if (pending == Refresh.VisibleTail) pending = null
                ui.value = BrowserPushState("Sign-in changed. Reload before changing notifications.")
                return false
            }
            current = status
            // Settings stay busy through inspection, but clicks only need the binding decision.
            if (result != null || change != null) {
                updating?.complete(Unit)
            } else if (ui.subscriptionCount.value == 0) {
                if (active()) ui.value = BrowserPushState(unknownStatus(null, null))
                return false
            }
            val check = status.publicKey?.let { key ->
                try {
                    inspect(key, status.fingerprint)
                } catch (failure: Throwable) {
                    if (failure is CancellationException) throw failure
                    // Local matching is unknown, but the server's registration is still authoritative.
                    null
                }
            }
            if (!active()) return false
            val matched = status.enabled && check == BrowserPushCheck.Matched
            ui.value = BrowserPushState(
                status.message(check, matched, change), enabled = matched,
                canDisable = pending == null && status.enabled,
                canEnable = pending == null && !matched && check in setOf(BrowserPushCheck.Ready, BrowserPushCheck.Matched),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (read: Throwable) {
            if (active()) {
                val failure = read as? WebPushRequestException ?: WebPushRequestException(null, Reason.Request)
                ui.value = BrowserPushState(unknownStatus(change, failure))
            }
        } finally {
            if (!interrupted) backoff.reset()
        }
        return interrupted
    }

    override fun pendingChange(): (suspend () -> Unit)? =
        updating?.takeUnless { it.isCompleted }?.let { it::await }

    override suspend fun checkOpen(root: Int, binding: String, version: String): (() -> Boolean)? {
        if (!admitted() || owner != null && owner != binding) return null
        val status = client.current(root)
        if (!observeVersion(status) || !status.enabled || status.bindingId != binding || status.version != version) {
            return null
        }
        return { admitted() && acceptedVersion(status) != null }
    }
}

/** @property write Null when the browser subscription step did not complete. */
private class FailedChange(val enabling: Boolean, val write: WebPushRequestException?)

private fun WebPushRequestException.description(): String {
    val status = httpStatus?.let { "HTTP $it" }
    val detail = when (reason) {
        Reason.Http -> when (httpStatus) {
            401 -> "sign-in required"
            403 -> "access denied"
            409 -> "registration conflict"
            426 -> "update required"
            else -> return status ?: "request failed"
        }
        Reason.Timeout -> "timed out"
        Reason.Request -> "request failed"
        Reason.Read -> "could not read response"
        Reason.TooLarge -> "response too large"
        Reason.InvalidUtf8 -> "invalid UTF-8"
        Reason.InvalidJson -> "invalid JSON response"
    }
    return if (status == null) detail else "$status, $detail"
}

private fun FailedChange.description(): String {
    if (write == null) return "Browser subscription interrupted."
    val action = if (enabling) "Enable" else "Disable"
    return "$action request: ${write.description()}."
}

/** @return Null if the response gives no specific next step. */
private fun WebPushRequestException.advice(): String? = when (httpStatus) {
    401 -> "Check your sign-in."
    403 -> "Check your access to this workspace."
    426 -> "Update or reload this app."
    409 -> "Review the registration."
    else -> null
}

/**
 * @param change Null on an independent refresh.
 * @param read Null when local inspection was skipped, not a failed request.
 */
private fun unknownStatus(change: FailedChange?, read: WebPushRequestException?): String = buildString {
    if (change != null) append("${change.description()} ")
    append("Subscription status unknown")
    if (read != null) append(": ${read.description()}")
    append(". ")
    append(read?.advice() ?: change?.write?.advice() ?: "Check again.")
}

/**
 * @param check Null if push is not configured or local inspection failed.
 * @param change Null unless reconciling an unconfirmed change.
 * @return Supporting text, or null when the switch alone conveys the current status.
 */
private fun WebPushStatus.message(check: BrowserPushCheck?, matched: Boolean, change: FailedChange?): String? {
    if (matched && change?.enabling != false) return null
    val stopping = change?.enabling == false
    val condition = when {
        publicKey == null -> "Push is not configured on this server."
        check == null -> "Could not verify this browser’s subscription."
        check == BrowserPushCheck.Unsupported -> "This browser needs HTTPS and Web Push support."
        check == BrowserPushCheck.Updating -> "Update or reopen this app."
        check == BrowserPushCheck.NotReady -> "Notifications aren’t ready yet."
        check == BrowserPushCheck.Denied -> "Notifications are blocked."
        enabled && !matched -> "This browser doesn’t match the registration."
        else -> null
    }
    if (stopping && !enabled) return listOfNotNull("No active registration.", condition).joinToString(" ")
    val requestAdvice = change?.write?.advice()
    val advice = when {
        stopping && !matched && change.write?.httpStatus == 409 -> "Review the registration, then use Stop sending."
        stopping && requestAdvice != null -> requestAdvice
        stopping && !matched -> "Use Stop sending to try again."
        stopping -> "Turn off again to stop notifications."
        publicKey == null || check == BrowserPushCheck.Unsupported || check == BrowserPushCheck.Updating -> null
        check == null -> "Check again."
        check == BrowserPushCheck.NotReady -> "Check again shortly."
        check == BrowserPushCheck.Denied -> "Allow notifications in site settings, then check again."
        requestAdvice != null -> requestAdvice
        enabled -> "Turn on again to reconnect."
        change != null -> "Try turning notifications on again."
        else -> return null
    }
    return listOfNotNull(change?.description(), if (stopping) "Still registered." else null, condition, advice)
        .joinToString(" ")
}
