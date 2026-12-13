package io.github.stream29.kodex.app.faketest

import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessUrl
import io.github.stream29.kodex.rpc.contract.http.TurnControlRoute
import io.github.stream29.kodex.rpc.contract.http.decode
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.inmemory.InMemoryBusinessHttpTransport.Response
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.utils.rpcexception.AgentCompleted
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionHasSchedules
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.ktor.http.decodeURLPart
import io.ktor.http.parseQueryString
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.KSerializer

internal fun rejectFakeRoute(code: BusinessErrorCode): Nothing = throw FakeRouteRejection(code)

private class FakeRouteRejection(val code: BusinessErrorCode) : Exception()

/** Only dispatch is fake; request and response codecs, SSE framing, and status codes come from the contracts. */
internal class FakeBusinessRoutes(private val protocolVersion: String) {
    private class Route(
        val method: BusinessHttpMethod,
        val segments: List<String>,
        val respond: suspend (BusinessHttpRequest, Map<String, List<String>>, Map<String, List<String>>) -> Response,
    )

    private val routes = mutableListOf<Route>()

    fun <P, B, R> unary(route: BusinessHttpRoute<P, B, R>, handler: suspend (P, B) -> R) {
        check(route.response.event == null) { "Expected unary route ${route.id}" }
        register(route) { request, parameters, body ->
            val value = handler(parameters, body)
            if (route.response == BusinessHttpResponse.NoContent) {
                Response(route.successStatus, null, request.requestId)
            } else {
                Response(
                    route.successStatus, BusinessJsonContentType, request.requestId,
                    flowOf(route.encodeValue(value).encodeToByteArray()),
                )
            }
        }
    }

    fun <P, B> unary(route: TurnControlRoute<P, B>, handler: suspend (P, B) -> TurnControlAccepted) {
        register(route.id, route.method, route.pathTemplate, route.url, route.requestSerializer) {
            request, parameters, body ->
            val receipt = handler(parameters, body)
            Response(
                route.status, BusinessJsonContentType, request.requestId,
                flowOf(BusinessJson.encode(route.responseSerializer, receipt).encodeToByteArray()),
            )
        }
    }

    fun <P, B, R> stream(route: BusinessHttpRoute<P, B, R>, handler: suspend (P, B) -> Flow<R>) {
        val event = checkNotNull(route.response.event) { "Expected SSE route ${route.id}" }
        register(route) { request, parameters, body ->
            val values = handler(parameters, body)
            val frames = flow {
                values.collect { value ->
                    emit(BusinessSse.frame(event, route.responseSerializer, value).encodeToByteArray())
                }
            }.catch { cause ->
                val error = rejection(cause, request) ?: throw cause
                emit(BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), error).encodeToByteArray())
            }
            Response(route.successStatus, BusinessSseContentType, request.requestId, frames)
        }
    }

    private fun <P, B, R> register(
        route: BusinessHttpRoute<P, B, R>,
        respond: suspend (BusinessHttpRequest, P, B) -> Response,
    ) = register(route.id, route.method, route.pathTemplate, route.url, route.requestSerializer, respond)

    private fun <P, B> register(
        id: String,
        method: BusinessHttpMethod,
        template: String,
        url: BusinessUrl<P>,
        serializer: KSerializer<B>?,
        respond: suspend (BusinessHttpRequest, P, B) -> Response,
    ) {
        val segments = template.split('/')
        check(routes.none { it.method == method && it.segments == segments }) { "Duplicate route $id" }
        routes += Route(method, segments) { request, path, query ->
            check(request.protocol == protocolVersion)
            val parameters = url.decode(path, query)
            // Bodyless descriptors bind Unit. The public route registry supplies the type.
            @Suppress("UNCHECKED_CAST")
            val body = if (serializer == null) Unit as B else BusinessJson.decode(serializer, checkNotNull(request.body))
            respond(request, parameters, body)
        }
    }

    suspend fun respond(request: BusinessHttpRequest): Response {
        val path = request.target.substringBefore('?').split('/')
        val query = parseQueryString(request.target.substringAfter('?', missingDelimiterValue = "")).entries()
            .associate { (key, values) -> key to values }
        for (route in routes) {
            if (route.method != request.method || route.segments.size != path.size) continue
            val parameters = mutableMapOf<String, List<String>>()
            var matches = true
            for ((pattern, value) in route.segments.zip(path)) {
                if (pattern.startsWith('{')) {
                    parameters[pattern.substring(1, pattern.lastIndex)] = listOf(value.decodeURLPart())
                } else if (pattern != value) {
                    matches = false
                    break
                }
            }
            if (matches) {
                return try {
                    route.respond(request, parameters, query)
                } catch (cause: Exception) {
                    errorResponse(rejection(cause, request) ?: throw cause)
                }
            }
        }
        error("No fake route for ${request.method} ${request.target.substringBefore('?')}")
    }

    private fun errorResponse(error: BusinessError): Response = Response(
        error.code.status, BusinessJsonContentType, error.requestId,
        flowOf(BusinessJson.encode(BusinessError.serializer(), error).encodeToByteArray()),
    )
}

private fun rejection(cause: Throwable, request: BusinessHttpRequest): BusinessError? {
    val code = when (cause) {
        is FakeRouteRejection -> cause.code
        is AgentNotFound -> BusinessErrorCode.AGENT_NOT_FOUND
        is SessionNotFound -> BusinessErrorCode.SESSION_NOT_FOUND
        is AgentCompleted -> BusinessErrorCode.AGENT_COMPLETED
        is SessionHasRunningSubagents -> BusinessErrorCode.SESSION_HAS_RUNNING_SUBAGENTS
        is SessionHasSchedules -> BusinessErrorCode.SESSION_HAS_SCHEDULES
        is CacheNonceMismatch -> BusinessErrorCode.CACHE_NONCE_MISMATCH
        is AskAnswerRejected -> if (cause.alreadyAnswered) BusinessErrorCode.ASK_ALREADY_ANSWERED else BusinessErrorCode.ASK_NOT_FOUND
        else -> return null
    }
    return BusinessError(code, request.requestId, BusinessEffect.NotApplied)
}
