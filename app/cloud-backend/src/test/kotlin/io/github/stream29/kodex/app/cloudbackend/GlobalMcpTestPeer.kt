package io.github.stream29.kodex.app.cloudbackend

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class GlobalMcpTestPeer(val url: String) {
    val slowArgument = buildJsonObject { put("slow", true) }
    val entered = CompletableDeferred<JsonElement>()
    val cancelled = CompletableDeferred<JsonElement>()
}

/** Local protocol peer for the Cloud's real shared Streamable HTTP SDK client. */
internal suspend fun withGlobalMcpTestPeer(block: suspend (GlobalMcpTestPeer) -> Unit) {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val threads = Executors.newFixedThreadPool(4)
    val release = CountDownLatch(1)
    val peer = GlobalMcpTestPeer("http://127.0.0.1:${server.address.port}/mcp")
    server.executor = threads
    server.createContext("/mcp") { exchange ->
        exchange.use {
            if (exchange.requestMethod != "POST") {
                exchange.sendResponseHeaders(405, -1)
                return@createContext
            }
            val request = Json.parseToJsonElement(exchange.requestBody.bufferedReader().readText()).jsonObject
            val method = request.getValue("method").jsonPrimitive.content
            val id = request["id"]
            if (id == null) {
                if (method == "notifications/cancelled") {
                    peer.cancelled.complete(request.getValue("params").jsonObject.getValue("requestId"))
                    release.countDown()
                }
                exchange.sendResponseHeaders(202, -1)
                return@createContext
            }
            val result = when (method) {
                "initialize" -> {
                    val version = request.getValue("params").jsonObject.getValue("protocolVersion")
                    """{"protocolVersion":$version,"capabilities":{"tools":{}},"serverInfo":{"name":"fhp-global-mcp","version":"1"}}"""
                }
                "tools/list" -> """{"tools":[{"name":"probe","inputSchema":{"type":"object"}}]}"""
                "tools/call" -> {
                    if (request.getValue("params").jsonObject["arguments"] == peer.slowArgument) {
                        peer.entered.complete(id)
                        release.await(20, TimeUnit.SECONDS)
                    }
                    """{"content":[{"type":"text","text":"fixture-ok"}]}"""
                }
                else -> error("Unexpected local MCP fixture method")
            }
            val bytes = """{"jsonrpc":"2.0","id":$id,"result":$result}""".encodeToByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            // Cancellation can close this particular HTTP request before the response.
            runCatching {
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
        }
    }
    try {
        server.start()
        block(peer)
    } finally {
        release.countDown()
        server.stop(0)
        threads.shutdownNow()
    }
}
