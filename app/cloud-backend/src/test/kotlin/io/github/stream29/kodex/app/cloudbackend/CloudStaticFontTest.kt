package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val cloudStaticFontTest by testSuite {
    test("packaged TrueType font is precompressed and served with font/ttf") {
        val path = "/composeResources/io.github.stream29.kodex.app.ui.browser.resources/font/jetbrains_mono_regular.ttf"
        val loader = Thread.currentThread().contextClassLoader
        fun packaged(extension: String): ByteArray =
            assertNotNull(loader.getResourceAsStream("static/web$path$extension")).use { it.readAllBytes() }
        val original = packaged("")
        val gzip = packaged(".gz")
        val brotli = packaged(".br")
        assertTrue(gzip.size < original.size)
        assertTrue(brotli.size < original.size)

        testApplication {
            application { routing { installCloudStaticWebRoutes(CloudBackendServerConfig()) } }
            for ((encoding, expected) in listOf("gzip" to gzip, "br" to brotli)) {
                val reply = client.get(path) { header(HttpHeaders.AcceptEncoding, encoding) }
                assertEquals(HttpStatusCode.OK, reply.status)
                assertEquals("font/ttf", reply.headers[HttpHeaders.ContentType])
                assertEquals(encoding, reply.headers[HttpHeaders.ContentEncoding])
                assertContentEquals(expected, reply.bodyAsBytes())
            }
            assertContentEquals(original, GZIPInputStream(ByteArrayInputStream(gzip)).use { it.readAllBytes() })
        }
    }
}
