package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.backend.http.BusinessErrorCode

// T20 still owns the legacy descriptors. This does not register or decode the removed wire code.
internal val AGENT_NOT_ACTIVE: BusinessErrorCode get() = BusinessErrorCode.AGENT_NOT_FOUND
