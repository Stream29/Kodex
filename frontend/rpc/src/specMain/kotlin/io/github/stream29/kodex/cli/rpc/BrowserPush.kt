package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.BrowserPushSettings
import io.github.stream29.kodex.rpc.client.http.WebPushClient
import io.github.stream29.kodex.rpc.contract.http.WebPushRegistration
import kotlinx.coroutines.CoroutineScope

public enum class BrowserPushCheck { Unsupported, Updating, Denied, Ready, Matched }

public interface BrowserPush : BrowserPushSettings {
    public suspend fun canOpen(root: Int, binding: String, version: String): Boolean
}

public expect fun browserPush(
    scope: CoroutineScope,
    client: WebPushClient,
    acceptsCommands: () -> Boolean,
    inspect: suspend (publicKey: String, fingerprint: String?) -> BrowserPushCheck,
    subscribe: suspend (publicKey: String) -> WebPushRegistration,
): BrowserPush
