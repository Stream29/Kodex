package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness

/** Binds global routes, including OAuth attempts, to a borrowed HTTP client. */
public expect fun httpGlobalBusiness(client: BusinessHttpClient): GlobalBusiness
