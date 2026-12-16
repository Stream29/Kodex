package io.github.stream29.kodex.app.cloudbackend

import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.eclipse.jetty.http2.server.AbstractHTTP2ServerConnectionFactory
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.server.SslConnectionFactory
import java.security.MessageDigest
import java.util.HexFormat

/** Run on the test runtime classpath with the three public/server PEM paths. A line or EOF stops Jetty. */
internal object IngressTlsFixture {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking<Unit> {
        val config = CloudBackendServerConfig(
            host = "127.0.0.1",
            port = 0,
            tls = CloudTlsConfig(
                certificatePath = requireNotNull(System.getenv("KODEX_TLS_CERT")),
                privateKeyPath = requireNotNull(System.getenv("KODEX_TLS_KEY")),
            ),
        )
        requireNotNull(config.ingressClientCertificatePath) { "Set KODEX_INGRESS_CERT to the approved public leaf." }
        val configure = cloudBackendConnector(config) { server ->
            val connector = server.connectors.single() as ServerConnector
            val context = (connector.defaultConnectionFactory as SslConnectionFactory).sslContextFactory
            val pins = context.trustStore
            val leaf = pins.getCertificate(pins.aliases().asSequence().single())
            val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(leaf.encoded))
            val h2 = connector.connectionFactories.filterIsInstance<AbstractHTTP2ServerConnectionFactory>().single()
            println("needClientAuth=${context.needClientAuth} clientSha256=$sha256 maxConcurrentStreams=${h2.maxConcurrentStreams}")
        }
        val engine = embeddedServer(Jetty, configure = configure) {
            routing {
                get("/ingress-tls") { call.respondText(call.businessHttpProtocol()) }
            }
        }
        try {
            engine.startSuspend(wait = false)
            val port = engine.engine.resolvedConnectors().single().port
            println("url=https://${config.host}:$port/ingress-tls")
            readlnOrNull()
        } finally {
            engine.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
        }
    }
}
