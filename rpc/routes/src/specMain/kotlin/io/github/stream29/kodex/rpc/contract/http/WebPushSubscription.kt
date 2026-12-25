package io.github.stream29.kodex.rpc.contract.http

import kotlinx.serialization.Serializable

/** Browser cookie only. The scope is a canonical same-origin registration URL, not a caller identity. */
public const val WebPushSubscriptionPath: String = "/api/v1/web-push/subscription"
public const val WebPushScopeHeader: String = "X-Kodex-Push-Scope"

@Serializable
public class WebPushStatus(
    public val bindingId: String,
    public val version: String,
    public val enabled: Boolean,
    public val publicKey: String?,
    public val fingerprint: String?,
)

@Serializable
public class WebPushRegistration(
    public val endpoint: String,
    public val p256dh: String,
    public val auth: String,
    public val publicKey: String,
)

@Serializable
public class WebPushUpdate(
    public val bindingId: String,
    public val expectedVersion: String,
    /** Explicit null disables delivery and erases the server's subscription material. */
    public val registration: WebPushRegistration?,
)
