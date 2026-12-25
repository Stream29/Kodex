package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.AuthBusiness

public expect fun httpAuthBusiness(client: BusinessHttpClient): AuthBusiness
