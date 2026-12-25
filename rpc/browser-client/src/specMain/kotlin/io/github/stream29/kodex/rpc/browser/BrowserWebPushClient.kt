package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.rpc.client.http.WebPushClient

public expect fun browserWebPushClient(protocolVersion: String): WebPushClient
