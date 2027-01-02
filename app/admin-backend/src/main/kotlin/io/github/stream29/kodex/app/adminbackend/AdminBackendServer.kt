package io.github.stream29.kodex.app.adminbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.admin.contract.AdminErrorCode
import io.github.stream29.kodex.admin.contract.AdminErrorResponse
import io.github.stream29.kodex.app.backend.persistence.AdminOperationException
import io.github.stream29.kodex.auth.loadPemKeyStore
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.jetty.jakarta.JettyApplicationEngine
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.calllogging.processingTimeMillis
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.CompressionConfig
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.matchContentType
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json

private val serverLogger = KotlinLogging.logger {}

@OptIn(ExperimentalSerializationApi::class)
internal val AdminWireJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

internal fun Application.configureAdminApplication(deps: AdminBackendDependencies) {
    install(DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
        header("X-Frame-Options", "DENY")
        header("Referrer-Policy", "no-referrer")
    }
    if (!deps.trustedProxies.isEmpty) {
        install(XForwardedHeaders) {
            extractEdgeProxy { connectionPoint, headers ->
                if (!deps.trustedProxies.isTrustedPeer(connectionPoint)) return@extractEdgeProxy
                val proto = headers.protoHeader?.substringBefore(',')?.trim()
                if (proto.equals("https", ignoreCase = true) || proto.equals("http", ignoreCase = true)) {
                    connectionPoint.scheme = proto!!.lowercase()
                }
                val host = headers.hostHeader?.substringBefore(',')?.trim()?.takeIf(String::isNotEmpty)
                if (host != null) {
                    val hostOnly = host.substringBefore(':')
                    val port = host.substringAfter(':', "").toIntOrNull()?.takeIf { it in 1..65535 }
                    connectionPoint.serverHost = hostOnly
                    if (port != null) connectionPoint.serverPort = port
                }
            }
        }
    }
    install(RequestBodyLimit) {
        bodyLimit { AdminBackendConfig.MaxJsonBodyBytes.toLong() }
    }
    install(CallId) {
        retrieveFromHeader(HttpHeaders.XRequestId)
        replyToHeader(HttpHeaders.XRequestId)
        generate { UUID.randomUUID().toString() }
        verify { id -> id.length in 1..128 && id.all { it.isLetterOrDigit() || it == '-' || it == '_' } }
    }
    install(CallLogging) {
        disableDefaultColors()
        callIdMdc("requestId")
        format { call ->
            "${call.request.httpMethod.value} ${call.request.path()} -> ${call.response.status()?.value ?: 0} (${call.processingTimeMillis()}ms)"
        }
    }
    install(Compression) {
        mode = CompressionConfig.Mode.CompressResponse
        matchContentType(ContentType.Application.Json)
        gzip { priority = 1.0 }
    }
    install(ContentNegotiation) { json(AdminWireJson) }
    install(StatusPages) {
        exception<StorageHandoff> { call, _ ->
            if (!call.response.isCommitted) {
                call.respondNoStore(
                    HttpStatusCode.UpgradeRequired,
                    AdminErrorResponse(AdminErrorCode.InternalError, "Upgrade required", call.callId),
                )
            }
        }
        exception<AdminOperationException> { call, cause ->
            call.respondNoStore(
                cause.httpStatus(),
                AdminErrorResponse(cause.code, cause.message, call.callId),
            )
        }
        exception<PayloadTooLargeException> { call, _ ->
            call.respondNoStore(
                HttpStatusCode.PayloadTooLarge,
                AdminErrorResponse(AdminErrorCode.InvalidRequest, "Request body exceeds ${AdminBackendConfig.MaxJsonBodyBytes} bytes.", call.callId),
            )
        }
        exception<BadRequestException> { call, _ ->
            call.respondNoStore(
                HttpStatusCode.BadRequest,
                AdminErrorResponse(AdminErrorCode.InvalidRequest, "Invalid JSON request body.", call.callId),
            )
        }
        exception<ContentTransformationException> { call, _ ->
            call.respondNoStore(
                HttpStatusCode.BadRequest,
                AdminErrorResponse(AdminErrorCode.InvalidRequest, "Invalid JSON request body.", call.callId),
            )
        }
        exception<IllegalArgumentException> { call, cause ->
            call.respondNoStore(
                HttpStatusCode.BadRequest,
                AdminErrorResponse(AdminErrorCode.InvalidRequest, cause.message ?: "Invalid request.", call.callId),
            )
        }
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            serverLogger.error(cause) {
                "Unhandled admin error on ${call.request.httpMethod.value} ${call.request.path()} (requestId=${call.callId})"
            }
            call.respondNoStore(
                HttpStatusCode.InternalServerError,
                AdminErrorResponse(AdminErrorCode.InternalError, "Internal server error.", call.callId),
            )
        }
    }
    installAdminRoutes(deps)
}

internal fun createAdminEngine(
    config: AdminBackendConfig,
    deps: AdminBackendDependencies,
): EmbeddedServer<JettyApplicationEngine, *> =
    embeddedServer(
        factory = Jetty,
        configure = {
            val tls = config.tls
            if (tls != null) {
                val loaded = loadPemKeyStore(tls)
                sslConnector(
                    keyStore = loaded.keyStore,
                    keyAlias = loaded.keyAlias,
                    keyStorePassword = { loaded.keyStorePassword },
                    privateKeyPassword = { loaded.privateKeyPassword },
                ) {
                    host = config.host
                    port = config.port
                }
            } else {
                connector {
                    host = config.host
                    port = config.port
                }
            }
        },
        module = { configureAdminApplication(deps) },
    )
