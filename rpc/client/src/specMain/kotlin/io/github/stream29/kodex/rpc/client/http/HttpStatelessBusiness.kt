package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.StatelessSessionBusiness

public expect fun httpStatelessSessionBusiness(client: BusinessHttpClient): StatelessSessionBusiness
