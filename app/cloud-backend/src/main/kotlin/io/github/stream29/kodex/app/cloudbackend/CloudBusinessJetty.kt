@file:OptIn(InternalAPI::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KLogger
import io.github.stream29.kodex.auth.loadPemKeyStore
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.Hook
import io.ktor.server.application.PipelineCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.engine.connector
import io.ktor.server.engine.sslConnector
import io.ktor.server.jetty.jakarta.JettyApplicationCall
import io.ktor.server.jetty.jakarta.JettyApplicationEngineBase
import io.ktor.server.plugins.callid.callId
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.RoutingPipelineCall
import io.ktor.util.AttributeKey
import io.ktor.util.pipeline.PipelineContext
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.ReaderJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import org.eclipse.jetty.http.MetaData
import org.eclipse.jetty.http.HttpVersion
import org.eclipse.jetty.http2.server.AbstractHTTP2ServerConnectionFactory
import org.eclipse.jetty.io.AbstractEndPoint
import org.eclipse.jetty.io.EofException
import org.eclipse.jetty.io.WindowRateControl
import org.eclipse.jetty.server.HttpStream
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.server.SslConnectionFactory
import org.eclipse.jetty.server.internal.HttpChannelState
import org.eclipse.jetty.util.BufferUtil
import org.eclipse.jetty.util.Callback
import java.io.IOException
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

private val JettyResponseField: Field = JettyApplicationCall.JettyApplicationResponse::class.java
    .getDeclaredField("response")
    .apply { isAccessible = true }

private val JettyResponseBodyJobField: Field = JettyApplicationCall.JettyApplicationResponse::class.java
    .getDeclaredField("responseBodyJob")
    .apply { isAccessible = true }

private val ChannelRequestHttpStreamMethod: Method = HttpChannelState.ChannelRequest::class.java
    .getDeclaredMethod("getHttpStream")
    .apply { isAccessible = true }

internal fun cloudBackendConnector(
    config: CloudBackendServerConfig,
    onServerConfigured: (Server) -> Unit = {},
): JettyApplicationEngineBase.Configuration.() -> Unit {
    val tls = config.tls?.let(::loadPemKeyStore)
    val ingress = config.ingressClientCertificatePath?.let(::loadIngressClientCertificate)
    return {
        configureCloudJetty(enableHttp2 = true, ingressClientCertificate = ingress, onServerConfigured = onServerConfigured)
        if (tls != null) {
            sslConnector(tls.keyStore, tls.keyAlias, { tls.keyStorePassword }, { tls.privateKeyPassword }) {
                host = config.host
                port = config.port
            }
        } else {
            connector {
                host = config.host
                port = config.port
            }
        }
    }
}

private const val ClientAuthExtendedKeyUsageOid = "1.3.6.1.5.5.7.3.2"

private fun loadIngressClientCertificate(path: String): X509Certificate {
    val peer = Files.newInputStream(Path.of(path)).use { input ->
        CertificateFactory.getInstance("X.509").generateCertificates(input).singleOrNull() as? X509Certificate
    }
    requireNotNull(peer) { "KODEX_INGRESS_CERT must contain exactly one X.509 certificate." }
    peer.checkValidity()
    require(peer.basicConstraints < 0 && peer.extendedKeyUsage?.contains(ClientAuthExtendedKeyUsageOid) == true) {
        "KODEX_INGRESS_CERT must be a non-CA leaf with clientAuth extended key usage."
    }
    return peer
}

internal fun JettyApplicationEngineBase.Configuration.configureCloudJetty(
    enableHttp2: Boolean = true,
    ingressClientCertificate: X509Certificate? = null,
    onServerConfigured: (Server) -> Unit = {},
) {
    idleTimeout = 120.seconds
    secureRequestCustomizer = {
        isSniHostCheck = false
    }
    configureServer = {
        for (connector in connectors.filterIsInstance<ServerConnector>()) {
            if (enableHttp2) {
                for (factory in connector.connectionFactories.filterIsInstance<AbstractHTTP2ServerConnectionFactory>()) {
                    // Leave room for short RPCs alongside a full credential's SSE streams.
                    factory.maxConcurrentStreams = 256
                    // Allow a whole connection to reset its streams at once, but bound sustained churn.
                    factory.rateControlFactory = WindowRateControl.Factory(320)
                }
            } else {
                val toRemove = connector.connectionFactories.filter { factory ->
                    val proto = factory.protocol.lowercase()
                    proto == "h2" || proto == "h2c" || proto == "alpn"
                }
                for (factory in toRemove) {
                    connector.removeConnectionFactory(factory.protocol)
                }
                val sslFactory = connector.connectionFactories.filterIsInstance<SslConnectionFactory>().singleOrNull()
                if (sslFactory != null) {
                    val http11 = connector.connectionFactories.firstOrNull { it.protocol.equals("http/1.1", ignoreCase = true) }
                    if (http11 != null) {
                        val replacement = SslConnectionFactory(sslFactory.sslContextFactory, http11.protocol)
                        connector.removeConnectionFactory(sslFactory.protocol)
                        connector.addFirstConnectionFactory(replacement)
                        connector.defaultProtocol = replacement.protocol
                    }
                } else {
                    connector.defaultProtocol = "http/1.1"
                }
            }
        }
        if (ingressClientCertificate != null) {
            val upstream = connectors.singleOrNull() as? ServerConnector
            require(upstream != null && upstream.host == "127.0.0.1") {
                "Private ingress requires exactly one Jetty connector on 127.0.0.1."
            }
            val tls = upstream.connectionFactories.filterIsInstance<SslConnectionFactory>().singleOrNull()
            require(tls != null && upstream.defaultConnectionFactory === tls) {
                "Private ingress requires a single TLS factory as the default protocol."
            }
            tls.sslContextFactory.trustStore = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setCertificateEntry("ingress", ingressClientCertificate)
            }
            tls.sslContextFactory.needClientAuth = true
        }
        onServerConfigured(this)
    }
}

internal fun ApplicationCall.jettyCallOrNull(): JettyApplicationCall? = when (this) {
    is RoutingCall -> pipelineCall.engineCall
    is RoutingPipelineCall -> engineCall
    else -> this
} as? JettyApplicationCall

internal fun ApplicationCall.jettyResponseOrNull(): Response? {
    val engineCall = jettyCallOrNull() ?: return null
    return JettyResponseField.get(engineCall.response) as? Response
}

internal fun ApplicationCall.jettyRequestOrNull(): Request? = jettyResponseOrNull()?.request

internal fun ApplicationCall.businessHttpProtocol(): String =
    when (jettyRequestOrNull()?.connectionMetaData?.httpVersion) {
        HttpVersion.HTTP_2 -> "h2"
        HttpVersion.HTTP_1_0, HttpVersion.HTTP_1_1 -> "h1"
        else -> "unknown"
    }

private val PeerClosed = AttributeKey<AtomicBoolean>("BusinessPeerClosed")

// A decoder, file or database may also throw EOF. Only a transport callback for this request
// can establish that a failed response write belongs to a disconnected client.
internal fun ApplicationCall.trackBusinessDisconnect() {
    val request = jettyRequestOrNull() ?: return
    val closed = AtomicBoolean(false)
    attributes.put(PeerClosed, closed)
    request.addFailureListener { cause -> if (cause.isClosedBusinessTransport()) closed.set(true) }
}

internal fun Throwable.businessFailureCauses(): Sequence<Throwable> =
    generateSequence(this) { it.cause }.take(16)

// Use only at a transport boundary. An EOF from an application source is not this evidence.
internal fun Throwable.isClosedBusinessTransport(): Boolean = businessFailureCauses()
    .any { it is org.eclipse.jetty.io.EofException || it is java.nio.channels.ClosedChannelException ||
        it is java.io.EOFException || it is io.ktor.utils.io.ClosedByteChannelException }

internal fun ApplicationCall.peerClosed(): Boolean = attributes.getOrNull(PeerClosed)?.get() == true

internal fun ApplicationCall.isDisconnectedWrite(failure: Throwable): Boolean =
    peerClosed() && (failure.isClosedBusinessTransport() ||
        failure.businessFailureCauses().any { it is io.ktor.util.cio.ChannelWriteException })

internal fun ApplicationCall.isDisconnectedRead(failure: Throwable): Boolean =
    peerClosed() && (failure.isClosedBusinessTransport() ||
        failure.businessFailureCauses().any { it is io.ktor.util.cio.ChannelReadException })

internal fun ApplicationCall.isConfirmedRequestReadDisconnect(failure: Throwable): Boolean =
    isDisconnectedRead(failure) || failure.businessFailureCauses().any { it is EofException }

internal fun ApplicationCall.observeJettyWriteFailure(observe: (Throwable) -> Unit) {
    jettyRequestOrNull()?.addHttpStreamWrapper { stream ->
        object : HttpStream.Wrapper(stream) {
            // Jetty may fail the socket write after the content producer has already returned.
            private fun observeFailure(callback: Callback): Callback = object : Callback.Nested(callback) {
                override fun failed(failure: Throwable) {
                    if (failure.isClosedBusinessTransport()) attributes.getOrNull(PeerClosed)?.set(true)
                    observe(failure)
                    super.failed(failure)
                }
            }

            override fun send(
                request: MetaData.Request?, response: MetaData.Response?, last: Boolean,
                content: ByteBuffer?, callback: Callback,
            ) = super.send(request, response, last, content, observeFailure(callback))

            override fun cancelSend(cause: Throwable, appCallback: Callback): Runnable? =
                super.cancelSend(cause, observeFailure(appCallback))
        }
    }
}

/**
 * Isolates a pure response-write boundary after payload construction and serialization have completed.
 *
 * Returns `true` when [send] completed normally, or `false` when a post-commit client disconnect was
 * logged and swallowed so pipeline interceptors can explicitly finish without re-entering downstream phases.
 */
internal suspend fun ApplicationCall.respondPureWrite(
    routeLabel: String,
    status: HttpStatusCode,
    logger: KLogger,
    send: suspend () -> Unit,
): Boolean {
    val requestId = callId ?: "none"
    val interrupted = AtomicBoolean(false)
    val active = AtomicBoolean(true)
    fun logTransportInterruption(failure: Throwable?) {
        if (!interrupted.compareAndSet(false, true)) return
        val detail = failure?.businessDiagnostic()?.singleLineDiagnostic() ?: "peer closed before write"
        logger.info {
            "$routeLabel response write interrupted " +
                "(requestId=$requestId, status=${status.value}, committed=${response.isCommitted}, cause=$detail)"
        }
    }

    observeJettyWriteFailure { failure ->
        if (active.get() && isDisconnectedWrite(failure)) {
            logTransportInterruption(failure)
        }
    }

    if (peerClosed()) {
        logTransportInterruption(null)
        if (response.isCommitted) return false
        throw pureResponseWriteDisconnect()
    }

    try {
        send()
        return true
    } catch (failure: CancellationException) {
        active.set(false)
        throw failure
    } catch (failure: Exception) {
        val committed = response.isCommitted
        // After headers commit inside this pure write boundary, only Jetty's response write runs.
        // If RST_STREAM arrived before trackBusinessDisconnect(), Jetty short-circuits HttpStream.send
        // and fails write directly with EofException without flipping PeerClosed.
        val disconnected = if (committed) {
            isDisconnectedWrite(failure) || failure.isClosedBusinessTransport()
        } else {
            isDisconnectedWrite(failure)
        }
        if (!disconnected) {
            active.set(false)
            throw failure
        }
        logTransportInterruption(failure)
        if (committed) return false
        throw pureResponseWriteDisconnect(failure)
    }
}

private val PureResponseWriteScopeKey = AttributeKey<PureResponseWriteScope>("PureResponseWriteScope")

private class PureResponseWriteScope(
    val routeLabel: String,
    val expectedStatus: HttpStatusCode,
    val logger: KLogger,
)

private object PureResponseWriteHook : Hook<suspend PipelineContext<Any, PipelineCall>.(Any) -> Unit> {
    override fun install(
        pipeline: ApplicationCallPipeline,
        handler: suspend PipelineContext<Any, PipelineCall>.(Any) -> Unit,
    ) {
        pipeline.sendPipeline.intercept(ApplicationSendPipeline.After, handler)
    }
}

internal val PureResponseWritePlugin = createRouteScopedPlugin("PureResponseWrite") {
    on(PureResponseWriteHook) { subject ->
        val scope = context.attributes.getOrNull(PureResponseWriteScopeKey) ?: return@on
        if (subject !is OutgoingContent) return@on
        context.attributes.remove(PureResponseWriteScopeKey)
        val status = subject.status ?: context.response.status() ?: scope.expectedStatus
        val completed = context.respondPureWrite(
            routeLabel = scope.routeLabel,
            status = status,
            logger = scope.logger,
        ) {
            proceed()
        }
        if (!completed) finish()
    }
}

internal suspend fun ApplicationCall.withPureResponseWriteScope(
    routeLabel: String,
    status: HttpStatusCode,
    logger: KLogger,
    block: suspend () -> Unit,
) {
    attributes.remove(PureResponseWriteScopeKey)
    attributes.put(PureResponseWriteScopeKey, PureResponseWriteScope(routeLabel, status, logger))
    try {
        block()
    } finally {
        attributes.remove(PureResponseWriteScopeKey)
    }
}

internal suspend inline fun <reified T : Any> ApplicationCall.respondWithPureWrite(
    routeLabel: String,
    status: HttpStatusCode,
    logger: KLogger,
    payload: T,
) {
    withPureResponseWriteScope(routeLabel, status, logger) {
        respond(status, payload)
    }
}

// Omit the inbound transport cause because Ktor HttpClient unwraps CancellationException causes.
internal fun Job.cancelForClientDisconnect() = cancel("Client disconnected")

internal suspend fun <T> ApplicationCall.withClientDisconnectCancellation(
    block: suspend () -> T,
): T = coroutineScope {
    val scopeJob = coroutineContext.job
    val response = jettyResponseOrNull()
    if (response == null) return@coroutineScope block()
    val request = response.request
    request.addFailureListener { _ ->
        scopeJob.cancelForClientDisconnect()
    }
    if (request.connectionMetaData.httpVersion == HttpVersion.HTTP_2) {
        return@coroutineScope block()
    }
    val endPoint = request.connectionMetaData.connection.endPoint
    // Jetty EndPoint.fill expects a buffer in flush mode (position == 0, limit == 0).
    val probe = BufferUtil.allocate(1)
    val armed = AtomicBoolean(true)
    val watcherPending = AtomicBoolean(false)
    val watcher = object : Callback {
        override fun succeeded() {
            watcherPending.set(false)
            if (!armed.get() || !scopeJob.isActive) return
            BufferUtil.clear(probe)
            val read = try {
                endPoint.fill(probe)
            } catch (failure: Exception) {
                failed(failure)
                return
            }
            if (read < 0 || endPoint.isInputShutdown || !endPoint.isOpen) {
                armed.set(false)
                scopeJob.cancelForClientDisconnect()
            } else if (armed.get() && scopeJob.isActive) {
                if (endPoint.tryFillInterested(this)) {
                    watcherPending.set(true)
                }
            }
        }

        override fun failed(x: Throwable) {
            watcherPending.set(false)
            if (armed.compareAndSet(true, false) && scopeJob.isActive) {
                scopeJob.cancelForClientDisconnect()
            }
        }
    }
    if (endPoint.tryFillInterested(watcher)) {
        watcherPending.set(true)
    }
    try {
        block()
    } finally {
        armed.set(false)
        if (watcherPending.compareAndSet(true, false)) {
            (endPoint as? AbstractEndPoint)?.fillInterest?.let { fi ->
                if (fi.isInterested) fi.fillable()
            }
        }
    }
}

internal fun RoutingCall.businessHttp2Authority(): String? {
    val request = jettyRequestOrNull() ?: return null
    if (request.connectionMetaData.httpVersion != HttpVersion.HTTP_2) return null
    return request.httpURI?.authority
}

internal fun ApplicationCall.abortBusinessTransport(cause: Throwable? = null) {
    val engineCall = jettyCallOrNull() ?: return
    val response = JettyResponseField.get(engineCall.response) as? Response ?: return
    val originalRequest = Request.unWrap(response.request)
    val failure = IOException("Business transport aborted", cause?.forDiagnosticLog())
    if (originalRequest.connectionMetaData.httpVersion == HttpVersion.HTTP_2) {
        // HTTP/2 owns one HttpStream per stream; reset only this stream and never close the shared connection.
        originalRequest.fail(failure)
        val stream = (originalRequest as? HttpChannelState.ChannelRequest)?.let {
            ChannelRequestHttpStreamMethod.invoke(it) as? HttpStream
        }
        if (stream != null) {
            stream.failed(failure)
        }
        (Response.getOriginalResponse(response) as? Callback)?.failed(failure)
    } else {
        originalRequest.connectionMetaData.connection.endPoint.close()
        originalRequest.fail(failure)
        (Response.getOriginalResponse(response) as? Callback)?.failed(failure)
    }
    @Suppress("UNCHECKED_CAST")
    val bodyJobLazy = JettyResponseBodyJobField.get(engineCall.response) as? Lazy<ReaderJob>
    if (bodyJobLazy != null && bodyJobLazy.isInitialized()) {
        bodyJobLazy.value.job.cancel(CancellationException("Business transport aborted", failure))
    }
}
