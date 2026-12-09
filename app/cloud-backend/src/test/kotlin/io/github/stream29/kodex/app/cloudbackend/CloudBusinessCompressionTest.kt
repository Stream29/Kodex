package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import kotlin.test.assertEquals

private const val CompressionPath = "/api/compression-response"
private val compressionText = """{"payload":"${"streamed response ".repeat(1024)}"}"""
private val compressionPayload = compressionText.encodeToByteArray()

val cloudBusinessCompressionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("business JSON WriteChannelContent retains gzip, deflate, and identity responses") {
        testApplication {
            application {
                installCloudCallObservabilityAndCompression()
                routing {
                    get(CompressionPath) {
                        call.respond(object : OutgoingContent.WriteChannelContent() {
                            override val contentType = ContentType.Application.Json
                            override val contentLength = compressionPayload.size.toLong()
                            override val status = HttpStatusCode.OK
                            override suspend fun writeTo(channel: ByteWriteChannel) {
                                channel.writeBusinessBytes(compressionPayload)
                            }
                        })
                    }
                }
            }
            startApplication()
            for (encoding in listOf("gzip", "deflate", null)) {
                val response = client.get(CompressionPath) {
                    encoding?.let { header(HttpHeaders.AcceptEncoding, it) }
                }
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals(encoding, response.headers[HttpHeaders.ContentEncoding])
                val compressed = response.bodyAsBytes()
                val decoded = when (encoding) {
                    "gzip" -> GZIPInputStream(compressed.inputStream()).readBytes()
                    "deflate" -> InflaterInputStream(compressed.inputStream(), java.util.zip.Inflater(true)).readBytes()
                    null -> compressed
                    else -> error("Unexpected response encoding")
                }
                assertEquals(compressionText, decoded.decodeToString())
            }
        }
    }
}
