package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.BrowserPushSettings
import io.github.stream29.kodex.rpc.client.http.WebPushClient
import io.github.stream29.kodex.rpc.contract.http.WebPushRegistration
import kotlinx.coroutines.CoroutineScope

public enum class BrowserPushCheck { Unsupported, Updating, Denied, Ready, Matched, NotReady }

public interface BrowserPush : BrowserPushSettings {
    public fun requireUpgrade()

    /** Check the workspace binding even when notification settings are not being observed. */
    public fun refreshWorkspace()

    /** Returns a wait for this change's binding decision, or null if no change blocks selection. */
    public fun pendingChange(): (suspend () -> Unit)?

    /**
     * Read the root outside the selection lock. Recheck admission and [pendingChange] at commit.
     * @return A synchronous binding guard, or null if the target was rejected.
     */
    public suspend fun checkOpen(root: Int, binding: String, version: String): (() -> Boolean)?
}

public expect fun browserPush(
    scope: CoroutineScope,
    client: WebPushClient,
    acceptsCommands: () -> Boolean,
    pageVisible: () -> Boolean,
    onPageHidden: (onHidden: () -> Unit) -> AutoCloseable,
    inspect: suspend (publicKey: String, fingerprint: String?) -> BrowserPushCheck,
    subscribe: suspend (publicKey: String) -> WebPushRegistration,
): BrowserPush
