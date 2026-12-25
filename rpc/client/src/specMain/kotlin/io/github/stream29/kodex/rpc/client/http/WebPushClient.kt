package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.WebPushStatus
import io.github.stream29.kodex.rpc.contract.http.WebPushUpdate

public interface WebPushClient {
    /** Supplying a root additionally requires that this operator can still read that root. */
    public suspend fun current(root: Int? = null): WebPushStatus
    public suspend fun change(update: WebPushUpdate): WebPushStatus
}
