package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.call.replaceResponse
import io.ktor.client.plugins.api.ClientPlugin
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.statement.HttpReceivePipeline
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.util.AttributeKey
import io.ktor.utils.io.InternalAPI

@OptIn(InternalAPI::class)
public actual val SseCompatibility: ClientPlugin<Unit> = createClientPlugin("SseCompatibility") {
    client.receivePipeline.intercept(HttpReceivePipeline.After) { response ->
        val request = response.call.request
        if (
            !request.attributes.contains(SseCompatibilityRequestAttribute) ||
            response.status != HttpStatusCode.OK ||
            response.headers[HttpHeaders.ContentType] != null
        ) {
            return@intercept
        }

        val headers = Headers.build {
            appendAll(response.headers)
            append(HttpHeaders.ContentType, ContentType.Text.EventStream.toString())
        }
        proceedWith(response.call.replaceResponse(headers) { rawContent }.response)
    }
}

internal val SseCompatibilityRequestAttribute: AttributeKey<Unit> =
    AttributeKey("SseCompatibilityRequest")
