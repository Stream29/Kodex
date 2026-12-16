package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.businessProtocolVersion
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header

internal val TestApplicationVersion = CloudBackendBuildInfo.version
internal val TestBusinessProtocolVersion = businessProtocolVersion(TestApplicationVersion)

internal fun HttpRequestBuilder.testBusinessProtocol() {
    header(BusinessProtocolHeader, TestBusinessProtocolVersion)
}
