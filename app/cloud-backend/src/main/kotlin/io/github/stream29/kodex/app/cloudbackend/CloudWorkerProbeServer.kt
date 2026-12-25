package io.github.stream29.kodex.app.cloudbackend

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/** Private worker listener. No business routes, public assets or HTTP request instrumentation. */
internal class CloudWorkerProbeServer(
    private val readiness: suspend () -> ReadyzResponse,
) : AutoCloseable {
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val server = HttpServer.create().apply {
        this.executor = this@CloudWorkerProbeServer.executor
        createContext("/") { exchange -> exchange.use { it.respond() } }
    }

    fun start(host: String, port: Int): Int {
        server.bind(InetSocketAddress(host, port), 0)
        server.start()
        return server.address.port
    }

    private fun HttpExchange.respond() {
        responseHeaders.set("Cache-Control", "no-store")
        if (requestMethod != "GET") return sendResponseHeaders(405, -1)
        when (requestURI.rawPath) {
            "/healthz" -> json(200, """{"status":"ok"}""")
            "/readyz" -> {
                val result = runBlocking { readiness() }
                json(if (result.ready) 200 else 503, Json.encodeToString(ReadyzResponse.serializer(), result))
            }
            else -> sendResponseHeaders(404, -1)
        }
    }

    private fun HttpExchange.json(status: Int, body: String) {
        val bytes = body.encodeToByteArray()
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }

    override fun close() {
        server.stop(0)
        executor.close()
    }
}
