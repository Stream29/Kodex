package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.CliRequest
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.clientagent.KodexAuthConfigEnvironmentVariable
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.Job
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

private val mockBackend = CloudBackendConfig("https://example.test/edge", "mock-secret")
private val fs = SystemCoroutineFileSystem

val cliToolExecutorTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("short commands and help pass through POST /api/cli with exact text and authoritative exits") {
        val commands = listOf(
            listOf("tool", "list"),
            listOf("schedule", "list", "--agent", "42"),
            listOf("dynamic-server", "<tool>", "--json", """{"data":"--token"}""", "--", "--token"),
            listOf("-h"), listOf("--help"), listOf("config", "other"), listOf("daemon", "other"),
        )
        var requests = 0
        withMockClient(MockEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("${mockBackend.backendUrl}/api/cli", request.url.toString())
            val index = requests++
            assertEquals(CliRequest(commands[index], tty = false, stdin = "piped\n"), request.decodeCli())
            val success = index % 2 == 0
            respond(
                if (success) "{\"two\":2}\n" else "failing command\n",
                headers = headersOf(
                    HttpHeaders.ContentType to listOf(if (success) "application/json" else CliWireProtocol.TextContentType),
                    CliWireProtocol.ExitCodeHeader to listOf(if (success) "0" else "43"),
                ),
            )
        }) { client ->
            commands.forEachIndexed { index, args ->
                val collector = mutableListOf<Pair<String, Boolean>>()
                val exit = dispatchCli(args, { text, _ -> fail(text) }, forward = {
                    mockForward(client, it, output = { text, error -> collector += text to error })
                }) { fail("Forwarded command dispatched locally") }
                if (index % 2 == 0) {
                    assertEquals(0, exit)
                    assertEquals(listOf("{\"two\":2}\n" to false), collector)
                } else {
                    assertEquals(43, exit)
                    assertEquals(listOf("failing command\n" to true), collector)
                }
            }
        }
        assertEquals(commands.size, requests)
    }

    test("event await resumes with stateless remaining-timeout JSON args") {
        assertResumes(
            listOf("event", "await", "--stdin"),
            listOf("event", "await", "--json", """{"events":[{"type":"timeout","duration_ms":400}]}"""),
            remainingMs = 400,
        )
    }
    test("terminal read --follow resumes at the server's byte offset") {
        assertResumes(
            listOf("terminal", "read", "--follow", "term-ref"),
            listOf("terminal", "read", "--follow", "--offset", "4096", "term-ref"),
            remainingMs = null,
        )
    }
    test("ask create --wait resumes an existing ask without creating again") {
        assertResumes(
            listOf("ask", "create", "--wait", "--stdin"),
            listOf("ask", "wait", "--agent", "42", "--ask", "ask-7"),
            remainingMs = 0,
        )
    }
    test("both OAuth entry points resume the issued attempt instead of starting again") {
        for (args in listOf(listOf("provider", "login", "provider-7"), listOf("mcp", "add", "my-server"))) {
            assertResumes(args, args.take(1) + listOf("oauth-resume", "--attempt", "a-7"), remainingMs = 400)
        }
    }

    test("later reconnect frames cannot extend an existing wait deadline") {
        val clock = TestTimeSource()
        var calls = 0
        withMockClient(MockEngine {
            when (calls++) {
                0 -> respond(sse(CliStreamFrame.Reconnect(listOf("resume-1"), 500)), headers = sseHeaders)
                1 -> {
                    // Includes time that could be spent in transit or processing resume.
                    clock += 6.seconds
                    respond(sse(CliStreamFrame.Reconnect(listOf("resume-2"), 50_000)), headers = sseHeaders)
                }
                else -> fail("An expired wait was sent again")
            }
        }) { client ->
            assertFailsWith<CliOutcomeUnknown> {
                postCli(client, mockBackend, CliRequest(listOf("event", "await"), tty = true), CliContextHeaders { null },
                    output = { _, _ -> }, writeFile = { fail("Unexpected output file") }, clock = clock)
            }
        }
        assertEquals(2, calls)
    }

    test("stream EOF without a complete exit frame is nonzero and never replays argv") {
        val cases = listOf("", "event: exit\ndata: {\"code\":0}\n", "event: reconnect\ndata: {}")
        for (tail in cases) {
            var calls = 0
            val lines = mutableListOf<Pair<String, Boolean>>()
            withMockClient(MockEngine {
                calls++
                respond(
                    sse(CliStreamFrame.Stdout("partial")) + tail,
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf(CliWireProtocol.SseContentType),
                        "X-Request-Id" to listOf("stream-req"),
                    ),
                )
            }) { client ->
                val exit = runCliSafely(reportFailure = { assertIsUnknown(it) }, output = { lines += it to true }) {
                    mockForward(client, listOf("ask", "create", "--wait"), output = { text, error -> lines += text to error })
                }
                assertNotEquals(0, exit)
            }
            assertEquals(1, calls)
            assertEquals("partial" to false, lines.first())
            assertTrue(lines.last().second)
            assertContains(lines.last().first, "outcome is unknown")
            assertContains(lines.last().first, "HTTP 200")
            assertContains(lines.last().first, "stream-req")
            if (tail.isEmpty()) assertContains(lines.last().first, "CLI stream ended without an exit frame")
        }
    }

    test("a connection failure before HTTP headers keeps its nested cause without claiming a stream interrupted") {
        val root = IllegalArgumentException("DNS resolver returned NXDOMAIN for example.test")
        val connectionFailure = IllegalStateException("Could not resolve host: Bearer ${mockBackend.token}", root)
        var calls = 0
        withMockClient(MockEngine { calls++; throw connectionFailure }) { client ->
            var reported: Throwable? = null
            val errors = mutableListOf<String>()
            val exit = runCliSafely({ reported = it }, errors::add) { mockForward(client, listOf("tool", "list")) }
            assertEquals(1, exit)
            assertSame(connectionFailure, reported?.cause)
            val message = errors.single()
            for (expected in listOf("POST /api/cli", mockBackend.backendUrl, "before receiving HTTP response headers", "Could not resolve host", "NXDOMAIN")) {
                assertContains(message, expected)
            }
            assertFalse("outcome is unknown" in message || mockBackend.token in message)
        }
        assertEquals(1, calls)
    }

    test("no exit header reports HTTP status, correlation and non-credential response text on stderr") {
        for (status in listOf(400, 401, 403, 404, 429, 500, 502)) {
            val detail = "backend detail for HTTP $status"
            val reply = """{"error":"$detail (${mockBackend.token})","requestId":"req-body","refresh_token":"new-secret"}"""
            val messages = mutableListOf<Pair<String, Boolean>>()
            var reported: Throwable? = null
            var requests = 0
            withMockClient(MockEngine {
                requests++
                respond(reply, HttpStatusCode.fromValue(status), headersOf("X-Request-Id", "req-header"))
            }) { client ->
                val exit = runCliSafely({ reported = it }, { messages += it to true }) {
                    mockForward(client, listOf("tool", "list"), output = { text, error -> messages += text to error })
                }
                assertEquals(1, exit)
            }
            assertEquals(1, requests)
            val (message, error) = messages.single()
            assertTrue(error)
            for (expected in listOf("POST /api/cli", "HTTP $status", detail, "req-header", "req-body", CliWireProtocol.ExitCodeHeader)) {
                assertContains(message, expected)
            }
            assertFalse(mockBackend.token in message || "new-secret" in message)
            assertFalse("outcome is unknown" in message || reported is CliOutcomeUnknown)
        }
    }

    test("HTTP error replies carrying a command failure exit keep that exit and print status and body on stderr") {
        for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.InternalServerError)) {
            withMockClient(MockEngine {
                respond(
                    "operation rejected for ${mockBackend.token}\n",
                    status,
                    headersOf(CliWireProtocol.ExitCodeHeader to listOf("23"), "X-Request-Id" to listOf("cli-rejection")),
                )
            }) { client ->
                val messages = mutableListOf<Pair<String, Boolean>>()
                assertEquals(23, mockForward(client, listOf("tool", "list"), output = { text, error -> messages += text to error }))
                val (diagnostic, stderr) = messages.single()
                assertTrue(stderr)
                for (part in listOf("HTTP ${status.value}", "cli-rejection", "operation rejected")) {
                    assertContains(diagnostic, part)
                }
                assertFalse(mockBackend.token in diagnostic || "outcome is unknown" in diagnostic)
            }
        }
    }

    test("a diagnostic body read failure keeps HTTP status, cause and the authoritative nonzero exit") {
        val oversized = "non-displayable partial body".padEnd(64 * 1024 + 1, 'x')
        withMockClient(MockEngine {
            respond(oversized, HttpStatusCode.InternalServerError, headersOf(CliWireProtocol.ExitCodeHeader, "23"))
        }) { client ->
            val messages = mutableListOf<String>()
            assertEquals(23, mockForward(client, listOf("tool", "list"), output = { text, error ->
                assertTrue(error)
                messages += text
            }))
            val diagnostic = messages.single()
            assertContains(diagnostic, "HTTP 500")
            assertContains(diagnostic, "Caused by: IllegalStateException: Response body exceeds the 65536-byte diagnostic limit")
            assertFalse("non-displayable partial body" in diagnostic || "outcome is unknown" in diagnostic)
        }
    }

    test("a local output write failure in an open stream keeps its cause without blaming transport") {
        val outputFailure = IllegalStateException("Disk is full writing the generated file")
        withMockClient(MockEngine {
            respond(sse(CliStreamFrame.FileOutput("generated.png", "image/png", "AA=="), CliStreamFrame.Exit(0)), headers = sseHeaders)
        }) { client ->
            val failure = assertFailsWith<IllegalStateException> {
                postCli(
                    client, mockBackend, CliRequest(listOf("image"), tty = true), CliContextHeaders { null },
                    output = { _, _ -> fail("Output file path printed before write succeeded") },
                    writeFile = { throw outputFailure },
                )
            }
            assertSame(outputFailure, failure.cause)
            assertContains(failure.cliDiagnostic(), "Disk is full writing the generated file")
            assertContains(failure.cliDiagnostic(), "HTTP 200")
            assertFalse(failure is CliOutcomeUnknown)
        }
    }

    test("a resume HTTP failure is diagnosed without replaying the original command") {
        val original = listOf("ask", "create", "--wait")
        val resume = listOf("ask", "wait", "--ask", "ask-7")
        val requests = mutableListOf<List<String>>()
        withMockClient(MockEngine { request ->
            requests += request.decodeCli().args
            if (requests.size == 1) {
                respond(sse(CliStreamFrame.Reconnect(resume, null)), headers = sseHeaders)
            } else {
                respond("upstream unavailable while resuming", HttpStatusCode.BadGateway)
            }
        }) { client ->
            val failure = assertFailsWith<IllegalStateException> { mockForward(client, original) }
            assertFalse(failure is CliOutcomeUnknown)
            assertContains(failure.cliDiagnostic(), "HTTP 502")
            assertContains(failure.cliDiagnostic(), "upstream unavailable while resuming")
        }
        assertEquals(listOf(original, resume), requests)
    }

    test("an oversized response reports its status and body limit without echoing partial data") {
        val body = "private-partial-body-marker".padEnd(64 * 1024 + 1, 'x')
        withMockClient(MockEngine { respond(body, HttpStatusCode.BadGateway) }) { client ->
            val messages = mutableListOf<String>()
            val exit = runCliSafely({}, messages::add) { mockForward(client, listOf("tool", "list")) }
            assertEquals(1, exit)
            val diagnostic = messages.single()
            assertContains(diagnostic, "HTTP 502")
            assertContains(diagnostic, "65536-byte diagnostic limit")
            assertContains(diagnostic, "Caused by:")
            assertFalse("private-partial-body-marker" in diagnostic || "outcome is unknown" in diagnostic)
        }
    }

    test("image uploads ordered local bytes and writes returned files below the local output directory") {
        withCliSandbox { root ->
            val one = Path(root, "first.png")
            val two = Path(root, "second.png")
            val out = Path(root, "out")
            val originals = listOf(byteArrayOf(0, 1, 2), byteArrayOf(3, 4))
            fs.writeBytes(one, originals[0])
            fs.writeBytes(two, originals[1])
            val args = listOf("image", "-p", "a prompt", "-i", one.toString(), "--image=$two")
            val generated = byteArrayOf(11, 12, 13)
            val text = StringBuilder()
            withMockClient(MockEngine { request ->
                assertEquals(args, request.decodeCli().args)
                assertEquals(originals.map { Base64.encode(it) }, request.decodeCli().inputFiles.map { it.dataBase64 })
                respond(
                    sse(
                        CliStreamFrame.FileOutput("../../escape.png", "image/png", Base64.encode(generated)),
                        CliStreamFrame.Exit(0),
                    ), headers = sseHeaders,
                )
            }) { client ->
                assertEquals(0, mockForward(client, args, output = { chunk, error ->
                    assertFalse(error)
                    text.append(chunk)
                }, files = CliFileBridge { out }))
            }
            val local = Path(text.toString().trimEnd())
            assertEquals(out, local.parent)
            assertTrue(local.name.endsWith(".png"))
            assertContentEquals(generated, fs.readBytes(local))
        }
    }

    test("image forwards GIF flags alongside reference uploads and writes returned GIF locally") {
        withCliSandbox { root ->
            val sprite = Path(root, "sheet.png")
            val out = Path(root, "out")
            val spriteBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            val generatedGif = "GIF89a\u0001\u0000\u0001\u0000".encodeToByteArray()
            fs.writeBytes(sprite, spriteBytes)
            val args = listOf(
                "image",
                "-p", "animate sprite",
                "--gif",
                "--frame-count", "8",
                "--frame-duration-ms=150",
                "-i", sprite.toString(),
            )
            val text = StringBuilder()
            withMockClient(MockEngine { request ->
                assertEquals(args, request.decodeCli().args)
                assertEquals(listOf(Base64.encode(spriteBytes)), request.decodeCli().inputFiles.map { it.dataBase64 })
                respond(
                    sse(
                        CliStreamFrame.FileOutput("image.gif", "image/gif", Base64.encode(generatedGif)),
                        CliStreamFrame.Exit(0),
                    ),
                    headers = sseHeaders,
                )
            }) { client ->
                assertEquals(0, mockForward(client, args, output = { chunk, error ->
                    assertFalse(error)
                    text.append(chunk)
                }, files = CliFileBridge { out }))
            }
            val local = Path(text.toString().trimEnd())
            assertEquals(out, local.parent)
            assertTrue(local.name.endsWith(".gif"))
            assertContentEquals(generatedGif, fs.readBytes(local))
        }
    }

    test("image upload count and aggregate byte limits fail before opening HTTP") {
        withCliSandbox { root ->
            val file = Path(root, "too-much.png")
            // Each file alone fits, but both cannot fit in the same request.
            fs.writeBytes(file, ByteArray((CliWireProtocol.MaxInputFilesBase64Bytes / 4) * 3 / 2 + 1))
            val args = listOf("image", "-p", "p")
            suspend fun run(count: Int) = forwardCli(
                args + List(count) { listOf("-i", file.toString()) }.flatten(),
                env = { null }, tty = true, readStdin = { fail("TTY stdin read") },
                output = { _, _ -> fail("Unexpected output") }, resolveBackend = { mockBackend },
                withHttp = { fail("Opened HTTP despite rejected files") },
            )
            assertContains(assertFailsWith<IllegalArgumentException> { run(2) }.message.orEmpty(), "Base64")
            assertContains(assertFailsWith<IllegalArgumentException> { run(17) }.message.orEmpty(), "Too many")
        }
    }

    test("oversized UTF-8 stdin never reaches POST /api/cli") {
        withMockClient(MockEngine { fail("POST sent oversize stdin") }) { client ->
            assertFailsWith<IllegalArgumentException> {
                mockForward(client, listOf("dynamic", "tool"), readStdin = { "é".repeat(CliWireProtocol.MaxStdinBytes / 2 + 1) })
            }
        }
    }

    test("transport flags, environment and auth.yml resolve privately before the scoped request") {
        withCliSandbox { root ->
            val auth = Path(root, "auth.yml")
            ClientConfigStore.save(auth, "https://example.test/edge", "file-secret")
            val originalEnv = mapOf(
                KodexAuthConfigEnvironmentVariable to auth.toString(),
                CliWireProtocol.AgentIdHeader to "42",
                CliWireProtocol.InvocationIdHeader to "inv-x",
                "UNRELATED_SECRET" to "unrelated",
            )
            val env = originalEnv + mapOf(
                KodexBackendUrlEnvironmentVariable to "HTTPS://EXAMPLE.TEST:443/edge/",
                KodexBackendTokenEnvironmentVariable to "env-secret",
            )
            var calls = 0
            withMockClient(MockEngine { request ->
                val expected = listOf("file-secret", "env-secret", "explicit-secret", "env-secret")[calls++]
                assertEquals("https://example.test/edge/api/cli", request.url.toString())
                assertEquals("Bearer $expected", request.headers[HttpHeaders.Authorization])
                assertEquals("42", request.headers[CliWireProtocol.AgentIdHeader])
                assertEquals("inv-x", request.headers[CliWireProtocol.InvocationIdHeader])
                assertFalse("UNRELATED_SECRET" in request.headers.names())
                assertEquals(CliRequest(listOf("tool", "list"), tty = true), request.decodeCli())
                respond("", headers = headersOf(CliWireProtocol.ExitCodeHeader, "0"))
            }) { client ->
                suspend fun invoke(runEnv: Map<String, String>, extra: List<String> = emptyList()) = forwardCli(
                    listOf("tool", "list") + extra, runEnv::get, tty = true,
                    readStdin = { fail("Read terminal stdin") }, output = { _, _ -> fail("Unexpected text") },
                    withHttp = { block -> block(client) },
                )
                assertEquals(0, invoke(originalEnv))
                assertEquals(0, invoke(env))
                assertEquals(0, invoke(env, listOf("--backend-url", "https://example.test/edge", "--token=explicit-secret")))
                assertEquals(0, invoke(env - KodexBackendUrlEnvironmentVariable))
                for (scopedEnv in listOf(originalEnv, env, env - KodexBackendUrlEnvironmentVariable)) {
                    for (outsideScope in listOf("https://other.test/edge", "https://example.test/edge/child", "http://example.test/edge")) {
                        assertFailsWith<MissingCloudBackendConfigurationException> {
                            invoke(scopedEnv, listOf("--backend-url=$outsideScope"))
                        }
                    }
                }
            }
            assertEquals(4, calls)
        }
    }

    test("redirects, missing exit headers and HTTP errors with exit zero never indicate business success") {
        var calls = 0
        withMockClient(MockEngine {
            when (calls++) {
                0 -> respond("Unexpected gateway redirect.", HttpStatusCode.TemporaryRedirect,
                    headersOf(HttpHeaders.Location, "/wrong-base/api/cli"))
                1 -> respond("success-looking text", headers = headersOf(HttpHeaders.ContentType, "text/plain"))
                2 -> respond("contradictory exit", HttpStatusCode.InternalServerError, headersOf(CliWireProtocol.ExitCodeHeader, "0"))
                else -> fail("Unexpected additional request")
            }
        }) { client ->
            val failure = assertFailsWith<IllegalStateException> { mockForward(client, listOf("tool", "list")) }
            assertContains(failure.message.orEmpty(), "redirected")
            assertContains(failure.message.orEmpty(), "Unexpected gateway redirect.")
            val missingExit = assertFailsWith<IllegalStateException> { mockForward(client, listOf("tool", "list")) }
            assertFalse(missingExit is CliOutcomeUnknown)
            assertContains(missingExit.cliDiagnostic(), "Missing ${CliWireProtocol.ExitCodeHeader}")
            assertContains(missingExit.cliDiagnostic(), "success-looking text")
            val wrongExit = assertFailsWith<IllegalStateException> { mockForward(client, listOf("tool", "list")) }
            assertFalse(wrongExit is CliOutcomeUnknown)
            assertContains(wrongExit.cliDiagnostic(), "HTTP 500")
            assertContains(wrongExit.cliDiagnostic(), "contradictory exit")
        }
        assertEquals(3, calls)
    }
}

private fun assertIsUnknown(failure: Throwable) {
    assertTrue(failure is CliOutcomeUnknown, failure.toString())
}

private fun HttpRequestData.decodeCli(): CliRequest = CliWireProtocol.decodeRequest(
    (body as OutgoingContent.ByteArrayContent).bytes(),
)

private val sseHeaders = headersOf(HttpHeaders.ContentType, CliWireProtocol.SseContentType)

private fun sse(vararg frames: CliStreamFrame): String = frames.joinToString("", transform = CliWireProtocol::encodeSseFrame)

private suspend fun <T> withMockClient(engine: MockEngine, block: suspend (HttpClient) -> T): T {
    val client = HttpClient(engine) { followRedirects = false }
    try {
        return block(client)
    } finally {
        client.close()
        engine.close()
        engine.coroutineContext[Job]?.join()
    }
}

private suspend fun mockForward(
    client: HttpClient,
    args: List<String>,
    output: (String, Boolean) -> Unit = { _, _ -> },
    readStdin: () -> String = { "piped\n" },
    files: CliFileBridge = CliFileBridge { fail("Unexpected file output") },
): Int = forwardCli(
    args, env = { null }, tty = false, readStdin = readStdin, output = output,
    resolveBackend = { mockBackend }, files = files, withHttp = { block -> block(client) },
)

private suspend fun assertResumes(original: List<String>, resume: List<String>, remainingMs: Long?) {
    val received = mutableListOf<CliRequest>()
    val chunks = mutableListOf<Pair<String, Boolean>>()
    withMockClient(MockEngine { request ->
        received += request.decodeCli()
        val body = when (received.size) {
            1 -> ": keep-alive\r\n\r\n" + sse(
                CliStreamFrame.Stdout("first"),
                CliStreamFrame.Stderr("stderr\n"),
                CliStreamFrame.Reconnect(resume, remainingMs),
            ).replace("\n", "\r\n")
            2 -> sse(CliStreamFrame.Stdout("second\n"), CliStreamFrame.Exit(27))
            else -> fail("Unexpected replay: $received")
        }
        respond(body, headers = sseHeaders)
    }) { client ->
        assertEquals(27, mockForward(client, original, output = { text, error -> chunks += text to error }))
    }
    assertEquals(
        listOf(CliRequest(original, tty = false, stdin = "piped\n"), CliRequest(resume, tty = false)),
        received,
    )
    assertEquals(listOf("first" to false, "stderr\n" to true, "second\n" to false), chunks)
}

internal suspend fun withCliSandbox(block: suspend (Path) -> Unit) {
    val root = Path(SystemTemporaryDirectory, "kodex-cli-wire-${Random.nextLong().toULong()}")
    fs.createDirectories(root)
    suspend fun delete(path: Path) {
        val meta = fs.metadataOrNull(path) ?: return
        if (meta.isDirectory) fs.list(path).forEach { delete(it) }
        fs.delete(path)
    }
    try {
        block(root)
    } finally {
        delete(root)
    }
}
