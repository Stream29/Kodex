@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.utils.ktorclientext.kodexcurl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.url
import io.ktor.utils.io.readFully
import io.ktor.utils.io.readLineStrict
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import libcurl.CURL_HTTP_VERSION_2_0
import libcurl.curl_version
import platform.posix.F_OK
import platform.posix.SIGTERM
import platform.posix.access
import platform.posix.fgets
import platform.posix.kill
import platform.posix.pclose
import platform.posix.popen
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

// Linux CI (Node 22, openssl): NO_PROXY=127.0.0.1 no_proxy=127.0.0.1 \
// ./gradlew :utils-ktor-client-ext:linuxX64Test --tests '*kodexCurlHttp2Test*' --rerun
val kodexCurlHttp2Test by testSuite(compartment = { TestCompartment.RealTime }) {
    test("one TLS session carries a live sibling through receive pause and both cancellation phases") {
        println("KodexCurl: ${curl_version()?.toKString()}")
        withH2Server { endpoint, config ->
            val owner = Job()
            val processor = KodexCurlProcessor(owner + Dispatchers.Default)
            suspend fun open(path: String, call: Job): KodexCurlHttpResponseBody {
                val request = HttpRequestBuilder().apply { url(endpoint + path) }.build()
                    .toKodexCurlRequest(config, call)
                val response = processor.executeRequest(request)
                assertEquals(CURL_HTTP_VERSION_2_0, response.version, path)
                assertEquals(200, response.status, path)
                return assertIs<KodexCurlHttpResponseBody>(response.responseBody)
            }
            try {
                withTimeout(15.seconds) {
                    val slowCall = Job(owner)
                    val sibling = async(start = CoroutineStart.UNDISPATCHED) { open("/sibling", Job(owner)) }
                    val slow = open("/slow", slowCall)
                    val live = sibling.await().bodyChannel
                    assertEquals("ready", live.readLineStrict())
                    while (slow.receivePauseCount == 0) delay(1)
                    open("/checkpoint", Job(owner))
                    assertEquals("paused", live.readLineStrict())
                    assertTrue(slow.isPausedForBackpressure)

                    // Drain more than a full channel, then cancel during a second native pause.
                    val firstPause = slow.receivePauseCount
                    val data = ByteArray(1536 * 1024)
                    slow.bodyChannel.readFully(data)
                    assertTrue(data.all { it == 'a'.code.toByte() })
                    while (slow.receivePauseCount == firstPause || !slow.isPausedForBackpressure) delay(1)
                    slowCall.cancelAndJoin()
                    assertNotNull(slow.bodyChannel.closedCause)
                    assertEquals("/slow reset", live.readLineStrict())

                    val pending = launch {
                        open("/pending", coroutineContext.job)
                        fail("unexpected headers")
                    }
                    assertEquals("pending", live.readLineStrict())
                    pending.cancelAndJoin()
                    assertEquals("/pending reset", live.readLineStrict())
                    open("/finish", Job(owner))
                    assertEquals("done", live.readLineStrict())
                    assertNull(live.readLineStrict())
                }
            } finally {
                processor.close()
                withContext(NonCancellable) {
                    withTimeout(5.seconds) { owner.cancelAndJoin(); processor.cleanupCompleted.await() }
                }
            }
        }
    }
}

private suspend fun withH2Server(block: suspend (String, KodexCurlEngineConfig) -> Unit) {
    val script = "scripts/f0-curl-h2.mjs"
    val path = if (access(script, F_OK) == 0) script else "../../$script"
    val server = checkNotNull(popen("exec node $path", "r"))
    var pid: Int? = null
    try {
        val (process, port, certificate) = memScoped {
            val line = allocArray<ByteVar>(4096)
            checkNotNull(fgets(line, 4096, server)) { "Failed to start $path (requires node and openssl)" }
            line.toKString().trimEnd().split(' ', limit = 3)
        }
        pid = process.toInt()
        block("https://127.0.0.1:${port.toInt()}", KodexCurlEngineConfig().apply { caInfo = certificate })
    } finally {
        pid?.let { kill(it, SIGTERM) }
        pclose(server)
    }
}
