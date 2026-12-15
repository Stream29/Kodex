package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.businessProtocolVersion

internal val TestApplicationVersion = CloudBackendBuildInfo.version
internal val TestBusinessProtocolVersion = businessProtocolVersion(TestApplicationVersion)
