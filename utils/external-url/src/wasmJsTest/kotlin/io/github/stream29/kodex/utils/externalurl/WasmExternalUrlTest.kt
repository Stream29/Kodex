package io.github.stream29.kodex.utils.externalurl

import de.infix.testBalloon.framework.core.testSuite
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

val wasmExternalUrlTest by testSuite {
    test("valid http and https URLs open blank tab, sever opener, and navigate without leaking") {
        for (url in listOf("https://auth.openai.com/codex/device?state=abc", "http://127.0.0.1:8080/callback")) {
            val host = RecordingBrowserHost(canonical = url)
            val result = openExternalUrlInBrowser(url, host)
            assertEquals(OpenExternalUrlResult.Started, result)
            assertEquals(listOf("openBlank", "clearOpener", "navigate:$url"), host.events)
            assertFalse(host.closed)
        }
    }

    test("popup blocked returns safe failure before clearing opener or navigating") {
        val host = RecordingBrowserHost(canonical = "https://auth.openai.com/codex/device", tabOpenAllowed = false)
        val result = assertIs<OpenExternalUrlResult.Failed>(
            openExternalUrlInBrowser("https://auth.openai.com/codex/device?secret=xyz", host),
        )
        assertFalse("secret" in result.message)
        assertFalse("auth.openai.com" in result.message)
        assertEquals(listOf("openBlank"), host.events)
    }

    test("opener clearing failure closes the blank tab and fails safely") {
        val host = RecordingBrowserHost(canonical = "https://auth.openai.com/codex/device", openerCleared = false)
        val result = assertIs<OpenExternalUrlResult.Failed>(
            openExternalUrlInBrowser("https://auth.openai.com/codex/device?secret=xyz", host),
        )
        assertTrue(host.closed)
        assertFalse("secret" in result.message)
        assertEquals(listOf("openBlank", "clearOpener", "close"), host.events)
    }

    test("navigation failure closes the blank tab and hides the URL") {
        val host = RecordingBrowserHost(canonical = "https://auth.openai.com/codex/device", throwOnNavigate = true)
        val result = assertIs<OpenExternalUrlResult.Failed>(
            openExternalUrlInBrowser("https://auth.openai.com/codex/device?secret=xyz", host),
        )
        assertTrue(host.closed)
        assertFalse("secret" in result.message)
        assertEquals(listOf("openBlank", "clearOpener", "close"), host.events)
    }

    test("browser rejects non-http schemes, invalid URLs, and whitespace-padded URLs without opening tabs") {
        val invalidInputs = listOf(
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "file:///etc/passwd",
            "/relative/path",
            " https://auth.openai.com/codex/device",
            "https://auth.openai.com/codex/device\n",
            "not a url",
        )
        for (input in invalidInputs) {
            val result = assertIs<OpenExternalUrlResult.Failed>(openExternalUrl(input))
            assertFalse(input.trim() in result.message, "Failure message must not echo input URL")
        }
    }

    test("openExternalUrl runs up to window.open synchronously on the caller stack without suspending") {
        val host = RecordingBrowserHost(canonical = "https://auth.openai.com/codex/device")
        var completedSynchronously = false
        var actual: OpenExternalUrlResult? = null
        val action: suspend () -> OpenExternalUrlResult = { openExternalUrlInBrowser("https://auth.openai.com/codex/device", host) }
        action.startCoroutine(
            Continuation(EmptyCoroutineContext) { outcome ->
                completedSynchronously = true
                actual = outcome.getOrThrow()
            },
        )
        assertTrue(completedSynchronously, "Browser open must run synchronously before any suspension")
        assertEquals(OpenExternalUrlResult.Started, actual)
    }

    test("cancelled caller propagates CancellationException without opening tabs") {
        val host = RecordingBrowserHost(canonical = "https://auth.openai.com/codex/device")
        val cancelledJob = Job().apply { cancel() }
        var thrown: Throwable? = null
        val action: suspend () -> OpenExternalUrlResult = { openExternalUrlInBrowser("https://auth.openai.com/codex/device", host) }
        action.startCoroutine(
            Continuation(cancelledJob) { outcome ->
                thrown = outcome.exceptionOrNull()
            },
        )
        assertIs<CancellationException>(thrown)
        assertTrue(host.events.isEmpty())
    }
}

private class RecordingBrowserHost(
    private val canonical: String?,
    private val tabOpenAllowed: Boolean = true,
    private val openerCleared: Boolean = true,
    private val throwOnNavigate: Boolean = false,
) : BrowserExternalUrlHost {
    val events = mutableListOf<String>()
    var closed = false

    override fun parseHttpOrHttps(url: String): String? = canonical

    override fun openBlankTab(): BrowserTabHandle? {
        events += "openBlank"
        if (!tabOpenAllowed) return null
        return object : BrowserTabHandle {
            override fun clearOpener(): Boolean {
                events += "clearOpener"
                return openerCleared
            }

            override fun navigate(url: String) {
                if (throwOnNavigate) error("navigation blocked")
                events += "navigate:$url"
            }

            override fun closeQuietly() {
                closed = true
                events += "close"
            }
        }
    }
}
