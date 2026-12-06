package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.AcpBusiness

/** Binds the ACP routes to a borrowed HTTP client. */
public expect fun httpAcpBusiness(client: BusinessHttpClient): AcpBusiness
