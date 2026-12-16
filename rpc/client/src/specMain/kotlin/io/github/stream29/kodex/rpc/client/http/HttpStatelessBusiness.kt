package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessSessionBusiness

public expect fun httpStatelessAgentBusiness(client: BusinessHttpClient): StatelessAgentBusiness

public expect fun httpStatelessSessionBusiness(client: BusinessHttpClient): StatelessSessionBusiness
