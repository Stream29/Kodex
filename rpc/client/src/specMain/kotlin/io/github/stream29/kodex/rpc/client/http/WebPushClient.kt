package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.WebPushStatus
import io.github.stream29.kodex.rpc.contract.http.WebPushUpdate

/**
 * Only the status and a fixed reason are safe to expose, never the response or underlying exception.
 * @property httpStatus Null if no HTTP status was received. A success status can precede a read or decoding failure.
 */
public class WebPushRequestException(
    public val httpStatus: Int?,
    public val reason: Reason,
) : Exception("Web Push: $reason") {
    public enum class Reason { Http, Timeout, Request, Read, TooLarge, InvalidUtf8, InvalidJson }
}

public interface WebPushClient {
    /**
     * @param root Null for settings. Supplying a root additionally requires that this operator can still read it.
     * @throws WebPushRequestException if the request fails or the status cannot be read or decoded.
     */
    public suspend fun current(root: Int? = null): WebPushStatus

    /**
     * @throws WebPushRequestException if the update request fails or its reply cannot be read or decoded.
     * Failure does not establish whether the update took effect.
     */
    public suspend fun change(update: WebPushUpdate): WebPushStatus
}
