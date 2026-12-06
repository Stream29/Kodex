package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.ConsoleAppender
import ch.qos.logback.core.status.Status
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
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val CompressionLogger = "io.ktor.server.plugins.compression.Compression"
private const val WarningPrefix = "Compressing a WriteChannelContent response for "
private const val ProbePath = "/api/compression-warning-probe"

val ktorWriteChannelCompressionWarningFilterTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("production STDOUT drops only the exact formatted Ktor warning") {
        val context = LoggerContext().apply { mdcAdapter = LogbackMDCAdapter() }
        try {
            val stdout = context.loadProductionStdout()
            val output = ByteArrayOutputStream()
            stdout.outputStream = output
            val compression = context.getLogger(CompressionLogger)
            compression.warn("Compressing {} response for {}", "a WriteChannelContent", "/filtered")
            compression.warn("Another compression warning")
            compression.error("${WarningPrefix}/error")
            context.getLogger("$CompressionLogger.child").warn("${WarningPrefix}/child")
            context.getLogger("cloud.test.business").warn("${WarningPrefix}/other-logger")
            compression.warn(WarningPrefix.trimEnd())
            compression.warn("Not selected: ${WarningPrefix}/near-match")
            context.getLogger("cloud.test.business").info("Business request completed")

            assertEquals(
                listOf(
                    "Another compression warning",
                    "${WarningPrefix}/error",
                    "${WarningPrefix}/child",
                    "${WarningPrefix}/other-logger",
                    WarningPrefix.trimEnd(),
                    "Not selected: ${WarningPrefix}/near-match",
                    "Business request completed",
                ),
                output.toString(Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }
                    .map { it.substringAfter(" - ") }.toList(),
            )
        } finally {
            context.stop()
        }
    }

    test("filter suppresses actual Ktor WARNs without changing gzip, deflate or identity responses") {
        // Ktor Compression uses a static SLF4J logger. Keep its Logback changes out of the test worker.
        val process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-XX:ActiveProcessorCount=2", "-cp", checkNotNull(System.getProperty("kodex.test.backend-classpath")),
            CompressionWarningHttpProbe::class.java.name,
        ).redirectOutput(ProcessBuilder.Redirect.INHERIT)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        try {
            process.outputStream.close()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Ktor compression probe timed out")
            assertEquals(0, process.exitValue(), "Ktor compression probe failed; see process output")
        } finally {
            if (process.isAlive) {
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
        }
    }
}

private fun LoggerContext.loadProductionStdout(): ConsoleAppender<ILoggingEvent> {
    putProperty("KODEX_LOG_LEVEL", "INFO")
    JoranConfigurator().apply { context = this@loadProductionStdout }.doConfigure(
        checkNotNull(CompressionWarningHttpProbe::class.java.getResource("/logback.xml")),
    )
    val errors = statusManager.copyOfStatusList.filter { it.effectiveLevel >= Status.ERROR }
    assertTrue(errors.isEmpty(), "Logback configuration errors: $errors")
    val stdout = assertIs<ConsoleAppender<ILoggingEvent>>(getLogger(Logger.ROOT_LOGGER_NAME).getAppender("STDOUT"))
    assertEquals("System.out", stdout.target)
    assertTrue(stdout.isStarted)
    assertIs<KtorWriteChannelCompressionWarningFilter>(stdout.copyOfAttachedFiltersList.single())
    return stdout
}

internal object CompressionWarningHttpProbe {
    private val body = """{"payload":"${"流式 payload ".repeat(2048)}"}"""
    private val payload = body.toByteArray(Charsets.UTF_8)
    private val comparedHeaders = listOf(
        HttpHeaders.ContentType, HttpHeaders.ContentEncoding, HttpHeaders.ContentLength,
        HttpHeaders.TransferEncoding, HttpHeaders.Vary,
    )

    @JvmStatic
    fun main(args: Array<String>) {
        val context = assertIs<LoggerContext>(LoggerFactory.getILoggerFactory())
        try {
            context.reset()
            val stdout = context.loadProductionStdout()
            val output = ByteArrayOutputStream()
            stdout.outputStream = output
            val filters = stdout.copyOfAttachedFiltersList
            stdout.clearAllFilters()
            val baseline = responses(output, filtered = false)
            filters.forEach(stdout::addFilter)
            assertEquals(baseline, responses(output, filtered = true))
        } finally {
            context.stop()
        }
    }

    private fun responses(output: ByteArrayOutputStream, filtered: Boolean): List<Response> {
        val responses = mutableListOf<Response>()
        testApplication {
            application {
                installCloudCallObservabilityAndCompression()
                routing {
                    get(ProbePath) {
                        call.respond(object : OutgoingContent.WriteChannelContent() {
                            override val contentType = ContentType.Application.Json
                            override val contentLength = payload.size.toLong()
                            override val status = HttpStatusCode.OK
                            override suspend fun writeTo(channel: ByteWriteChannel) = channel.writeBusinessBytes(payload)
                        })
                    }
                }
            }
            startApplication()
            for (encoding in listOf("gzip", "deflate", null)) {
                output.reset()
                val response = client.get(ProbePath) {
                    encoding?.let { header(HttpHeaders.AcceptEncoding, it) }
                }
                val actualEncoding = response.headers[HttpHeaders.ContentEncoding]
                val decoded = decode(response.bodyAsBytes(), actualEncoding)
                assertEquals(HttpStatusCode.OK, response.status, "Accept-Encoding: $encoding")
                assertEquals(encoding, actualEncoding)
                assertEquals(ContentType.Application.Json.toString(), response.headers[HttpHeaders.ContentType])
                assertEquals(body, decoded)
                val expectedWarnings = if (!filtered && encoding != null) 1 else 0
                val warnings = output.toString(Charsets.UTF_8).lineSequence()
                    .count { it.contains(" WARN ") && it.substringAfter(" - ").startsWith(WarningPrefix) }
                assertEquals(expectedWarnings, warnings, "Accept-Encoding: $encoding, filtered: $filtered")
                responses += Response(response.status, comparedHeaders.associateWith(response.headers::getAll), decoded)
            }
        }
        return responses
    }

    private fun decode(bytes: ByteArray, encoding: String?): String = when (encoding) {
        "gzip" -> GZIPInputStream(bytes.inputStream()).bufferedReader(Charsets.UTF_8).use { it.readText() }
        "deflate" -> Inflater(true).use { inflater ->
            InflaterInputStream(bytes.inputStream(), inflater).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        null -> bytes.toString(Charsets.UTF_8)
        else -> error("Unexpected Content-Encoding: $encoding")
    }

    private data class Response(val status: HttpStatusCode, val headers: Map<String, List<String>?>, val body: String)
}
