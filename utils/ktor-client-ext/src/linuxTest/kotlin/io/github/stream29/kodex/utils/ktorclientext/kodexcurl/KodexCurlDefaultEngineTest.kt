@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.utils.ktorclientext.kodexcurl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSocketCapability
import io.ktor.client.request.get
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.io.IOException
import platform.posix.SEEK_SET
import platform.posix.STDOUT_FILENO
import platform.posix.close
import platform.posix.dup
import platform.posix.dup2
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fileno
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.stdout
import platform.posix.tmpfile
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

val kodexCurlDefaultEngineTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("defaultHttpClientUsesKodexCurl") {
        val client = HttpClient()
        try {
            assertIs<KodexCurlClientEngine>(client.engine)
            assertTrue(WebSocketCapability in client.engine.supportedCapabilities)
        } finally {
            client.close()
        }
    }

    test("platformHttpClientUsesKodexCurlWithoutPrintingAnEngineWarning") {
        val output = captureStdout {
            val client = createPlatformHttpClient()
            try {
                assertIs<KodexCurlClientEngine>(client.engine)
            } finally {
                client.close()
            }
        }
        assertFalse("Multiple engines found" in output, output)
    }

    test("connectionFailureIsAnIoException") {
        val client = HttpClient(KodexCurl) {
            install(HttpTimeout) {
                connectTimeoutMillis = 1_000
            }
        }
        try {
            assertFailsWith<IOException> {
                client.get("http://127.0.0.1:1/")
            }
        } finally {
            client.close()
        }
    }
}

// Redirect only during synchronous client construction; restore the runner's stdout before inspecting it.
private inline fun captureStdout(block: () -> Unit): String {
    val capture = checkNotNull(tmpfile())
    try {
        val original = dup(STDOUT_FILENO)
        check(original >= 0)
        try {
            check(fflush(stdout) == 0)
            check(dup2(fileno(capture), STDOUT_FILENO) >= 0)
            try {
                block()
                check(fflush(stdout) == 0)
            } finally {
                check(dup2(original, STDOUT_FILENO) >= 0)
            }
        } finally {
            close(original)
        }
        val size = ftell(capture)
        check(size in 0..Int.MAX_VALUE.toLong())
        if (size == 0L) return ""
        check(fseek(capture, 0, SEEK_SET) == 0)
        val bytes = ByteArray(size.toInt())
        bytes.usePinned { check(fread(it.addressOf(0), 1u, size.toULong(), capture) == size.toULong()) }
        return bytes.decodeToString()
    } finally {
        fclose(capture)
    }
}
