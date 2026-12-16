package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliDynamicCommand
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliOAuthResumeTarget
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.cli.contract.StdinSpec
import io.github.stream29.kodex.clientagent.KodexAuthConfigEnvironmentVariable
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

private val mockBackend = CloudBackendConfig("https://example.test/edge", "mock-secret")
private val requestContext = mapOf(CliWireProtocol.AgentIdHeader to "42", CliWireProtocol.InvocationIdHeader to "inv-x")
private val textHeaders = headersOf(CliWireProtocol.ExitCodeHeader, "0")
private val sseHeaders = headersOf(HttpHeaders.ContentType, CliWireProtocol.SseContentType)

val cliToolExecutorTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("one command request per invocation preserves option-like values and never reads unrequested stdin") {
        val cases = listOf(
            listOf("agent", "commit", "-m", "--token") to listOf("agent", "commit", "--message=--token"),
            listOf("terminal", "read", "--", "-ref") to listOf("terminal", "read", "--", "-ref"),
            listOf("tool", "list") to listOf("tool", "list"),
        )
        var requests = 0
        val client = mockCli {
            val expected = cases[requests++].second
            assertEquals(CliInvocation.Command(expected, tty = false), checkedInvocation(it))
            respond("unchanged output", headers = textHeaders)
        }
        for ((argv, _) in cases) {
            val chunks = mutableListOf<String>()
            assertEquals(0, runRemote(argv, client) { text, error ->
                assertFalse(error)
                chunks += text
            })
            assertEquals(listOf("unchanged output"), chunks)
        }
        assertEquals(cases.size, requests)
    }

    test("explicit stdin is read once for pipe or terminal; EOF with zero bytes is not null") {
        for ((tty, input) in listOf(false to "", false to "line\r\n", true to "typed\n")) {
            var reads = 0
            val remote = mockCli(tty = tty) {
                assertEquals(1, reads)
                assertEquals(
                    CliInvocation.Command(listOf("terminal", "write", "--stdin", "--eof", "--", "ref"), tty, input),
                    checkedInvocation(it),
                )
                respond("", headers = textHeaders)
            }
            assertEquals(0, runRemote(listOf("terminal", "write", "--stdin", "--eof", "ref"), remote, read = { spec ->
                assertFalse(spec.secret)
                reads++
                input
            }))
            assertEquals(1, reads)
        }
    }

    test("root help uses authenticated discovery; static help does not use HTTP") {
        var posts = 0
        val remote = mockCli {
            posts++
            assertEquals(CliInvocation.DiscoverDynamicCommands, checkedInvocation(it))
            respond(CliWireProtocol.encodeDynamicCommands(listOf(CliDynamicCommand("fixture-mcp", "Fixture summary"))), headers = textHeaders)
        }
        suspend fun help(argv: List<String>): String {
            val chunks = mutableListOf<String>()
            assertEquals(0, runRemote(argv, remote) { text, error -> assertFalse(error); chunks += text })
            return chunks.single()
        }
        val bare = help(emptyList())
        assertEquals(bare, help(listOf("--help")))
        assertContains(bare, "MCP Servers")
        assertContains(bare, "fixture-mcp")
        assertContains(bare, "Fixture summary")
        assertContains(help(listOf("agent", "commit", "--stdin", "--help")), "--stdin")
        assertEquals(2, posts)
    }

    test("unreachable discovery degrades root help but does not fail") {
        val remote = mockCli {
            assertEquals(CliInvocation.DiscoverDynamicCommands, checkedInvocation(it))
            throw IllegalStateException("Mock network unavailable")
        }
        val output = mutableListOf<String>()
        assertEquals(0, runRemote(listOf("--help"), remote) { text, error -> assertFalse(error); output += text })
        assertContains(output.single(), "offline")
    }

    test("dynamic MCP help forwards only canonical help arguments and prints the live schema") {
        val requests = mutableListOf<CliInvocation>()
        val remote = mockCli {
            requests += checkedInvocation(it)
            respond("live schema", headers = textHeaders)
        }
        for (argv in listOf(
            listOf("example-mcp", "--help"),
            listOf("example-mcp", "tool", "--help"),
            listOf("example-mcp", "--help", "--", "-tool"),
        )) {
            assertEquals(0, runRemote(argv, remote) { text, error ->
                assertFalse(error)
                assertEquals("live schema", text)
            })
        }
        assertEquals<List<CliInvocation>>(listOf(
            CliInvocation.Command(listOf("example-mcp", "--help"), false),
            CliInvocation.Command(listOf("example-mcp", "tool", "--help"), false),
            CliInvocation.Command(listOf("example-mcp", "--help", "--", "-tool"), false),
        ), requests)
    }

    test("EOF resumes each cursor at its last checkpoint with unchanged identity and version, without tty or stdin") {
        val cases = listOf(
            listOf("event", "await", "--timeout", "60") to CliResumeCursor.EventAwait(42, 1),
            listOf("terminal", "read", "--follow", "ref") to CliResumeCursor.TerminalFollow("ref", 4096uL),
            listOf("ask", "create", "--wait", "--stdin") to CliResumeCursor.EventAwait(43, 1),
            listOf("ask", "wait", "7") to CliResumeCursor.EventAwait(44, 1),
            listOf("provider", "login") to CliResumeCursor.OAuthAttempt("attempt-1", CliOAuthResumeTarget.ProviderLogin()),
        )
        for ((args, cursor) in cases) {
            var requests = 0
            val chunks = mutableListOf<Pair<String, Boolean>>()
            val checkpoint = if (cursor is CliResumeCursor.TerminalFollow) cursor.copy(offset = 9000uL) else cursor
            val client = mockCli(tty = true) { request ->
                val invocation = checkedInvocation(request)
                val frames = when (requests++) {
                    0 -> {
                        assertTrue(invocation is CliInvocation.Command)
                        assertTrue(invocation.tty)
                        assertEquals("input\n".takeIf { "--stdin" in args }, invocation.stdin)
                        buildList {
                            add(CliStreamFrame.Cursor(cursor))
                            if (checkpoint is CliResumeCursor.TerminalFollow) {
                                add(CliStreamFrame.TerminalOutput("first", checkpoint.offset))
                            }
                            add(CliStreamFrame.Stderr("warning\n"))
                        }
                    }
                    1 -> {
                        assertEquals(CliInvocation.Resume(checkpoint), invocation)
                        if (checkpoint is CliResumeCursor.TerminalFollow) {
                            listOf(CliStreamFrame.Cursor(checkpoint), CliStreamFrame.Stdout("second\n"), CliStreamFrame.Exit(27))
                        } else {
                            listOf(CliStreamFrame.Cursor(checkpoint), CliStreamFrame.TerminalResult("", "failed\n", 27))
                        }
                    }
                    else -> fail("Original invocation replayed")
                }
                respond(": keep-alive\r\n\r\n" + sse(*frames.toTypedArray()).replace("\n", "\r\n"), headers = sseHeaders)
            }
            assertEquals(27, runRemote(args, client, read = { "input\n" }) { text, error -> chunks += text to error })
            assertEquals(2, requests)
            val expected = if (cursor is CliResumeCursor.TerminalFollow) {
                listOf("first" to false, "warning\n" to true, "second\n" to false)
            } else listOf("warning\n" to true, "failed\n" to true)
            assertEquals(expected, chunks)
        }
    }

    test("two lost receipts resend only the same wait cursor and publish one confirmed JSON result") {
        val cursor = CliResumeCursor.EventAwait(9_007_199_254_740_993L, 1)
        val receipt = sse(CliStreamFrame.TerminalResult("{\"ok\":true}\n", "", 0))
        var requests = 0
        val remote = mockCli {
            val invocation = checkedInvocation(it)
            val body = when (requests++) {
                0 -> {
                    assertTrue(invocation is CliInvocation.Command)
                    sse(CliStreamFrame.Cursor(cursor))
                }
                1, 2 -> {
                    assertEquals(CliInvocation.Resume(cursor), invocation)
                    sse(CliStreamFrame.Cursor(cursor)) + receipt.dropLast(1)
                }
                3 -> {
                    assertEquals(CliInvocation.Resume(cursor), invocation)
                    return@mockCli respond("UNAVAILABLE", HttpStatusCode.ServiceUnavailable,
                        headersOf(CliWireProtocol.ExitCodeHeader, "1"))
                }
                4 -> {
                    assertEquals(CliInvocation.Resume(cursor), invocation)
                    sse(CliStreamFrame.Cursor(cursor)) + receipt + receipt
                }
                else -> fail("Replayed after exit")
            }
            respond(body, headers = sseHeaders)
        }
        val chunks = mutableListOf<String>()
        assertEquals(0, runRemote(listOf("event", "await", "--timeout", "60"), remote) { text, error ->
            assertFalse(error)
            chunks += text
        })
        assertEquals(listOf("{\"ok\":true}\n"), chunks)
        assertEquals(5, requests)
    }

    test("pre-header interruption is unknown without a cursor and bounded with a cursor") {
        val cursor = CliResumeCursor.EventAwait(1, 0)
        for (resume in listOf(false, true)) {
            var calls = 0
            val clock = TestTimeSource()
            val client = mockCliHttp {
                val invocation = checkedInvocation(it)
                if (calls++ == 0) {
                    assertTrue(invocation is CliInvocation.Command)
                    if (resume) return@mockCliHttp respond(sse(CliStreamFrame.Cursor(cursor)), headers = sseHeaders)
                } else {
                    assertEquals(CliInvocation.Resume(cursor), invocation)
                    clock += 3.seconds
                }
                throw kotlinx.io.IOException("connection reset")
            }
            try {
                assertFailsWith<CliOutcomeUnknown> {
                    postCli(client, mockBackend, CliInvocation.Command(listOf("ask", "wait", "7"), false),
                        CliContextHeaders(requestContext::get), TestCliProtocolVersion, output = { _, _ -> fail("Unexpected output") },
                        clock = clock)
                }
            } finally {
                client.close()
            }
            assertEquals(if (resume) 5 else 1, calls)
        }
    }

    test("business rejection on a wait cursor is final") {
        var calls = 0
        val remote = mockCli {
            when (calls++) {
                0 -> respond(sse(CliStreamFrame.Cursor(CliResumeCursor.EventAwait(1, 1))), headers = sseHeaders)
                1 -> respond("CURSOR_EXPIRED", HttpStatusCode.Gone, headersOf(CliWireProtocol.ExitCodeHeader, "23"))
                else -> fail("Retried a rejected cursor")
            }
        }
        assertEquals(23, runRemote(listOf("ask", "wait", "7"), remote) { text, error ->
            assertTrue(error)
            assertContains(text, "CURSOR_EXPIRED")
        })
        assertEquals(2, calls)
    }

    test("repeated cursors followed by EOF cannot extend the resume window") {
        val clock = TestTimeSource()
        var calls = 0
        val cursor = CliResumeCursor.EventAwait(42, 1)
        val client = mockCliHttp {
            when (calls++) {
                0 -> Unit
                1, 2 -> clock += 6.seconds
                else -> fail("An expired resume was sent again")
            }
            respond(sse(CliStreamFrame.Cursor(cursor)), headers = sseHeaders)
        }
        try {
            assertFailsWith<CliOutcomeUnknown> {
                postCli(client, mockBackend, CliInvocation.Command(listOf("event", "await"), true), CliContextHeaders { null },
                    TestCliProtocolVersion, output = { _, _ -> }, clock = clock)
            }
        } finally {
            client.close()
        }
        assertEquals(3, calls)
    }

    test("EOF or a 426 during resume cannot replay the original operation") {
        for (reconnect in listOf(false, true)) {
            var requests = 0
            val cursor = CliResumeCursor.EventAwait(42, 1)
            val remote = mockCli {
                when (requests++) {
                    0 -> {
                        val prefix = if (reconnect) sse(CliStreamFrame.Cursor(cursor)) else ": keepalive\n\n"
                        val partial = sse(CliStreamFrame.TerminalResult("partial", "", 0)).dropLast(1)
                        respond(prefix + partial, headers = sseHeaders)
                    }
                    1 -> {
                        assertTrue(reconnect)
                        assertEquals(CliInvocation.Resume(cursor), checkedInvocation(it))
                        respond("", HttpStatusCode.UpgradeRequired)
                    }
                    else -> fail("Original command replayed")
                }
            }
            withContext(CliLauncherRecovery(listOf("ask", "create"), { "/test/kodex" }) { _, _, _ ->
                fail("Attempted to replay an existing operation")
            }) {
                val messages = mutableListOf<String>()
                val failure = assertFailsWith<CliOutcomeUnknown> {
                    runRemote(listOf("ask", "create", "--wait", "--stdin"), remote, read = { "{}" }) { text, _ -> messages += text }
                }
                assertTrue(messages.isEmpty())
                assertContains(failure.cliDiagnostic(), "outcome is unknown")
            }
            assertEquals(if (reconnect) 2 else 1, requests)
        }
    }

    test("initial 426 and stale nonlocal usage each trigger exactly one launcher reentry") {
        for ((argv, invocation) in listOf(
            listOf("tool", "list") to CliInvocation.Command(listOf("tool", "list"), false),
            listOf("example-mcp", "tool", "--help") to CliInvocation.Command(listOf("example-mcp", "tool", "--help"), false),
            listOf("agent", "commit", "--new-server-option") to CliInvocation.DiscoverDynamicCommands,
            listOf("example-mcp", "tool", "--new-server-option") to CliInvocation.DiscoverDynamicCommands,
            listOf("--new-global-option") to CliInvocation.DiscoverDynamicCommands,
        )) {
            var requests = 0
            var handoffs = 0
            val env = mutableMapOf("KODEX_LAUNCHER_BIN" to "/test/kodex")
            val remote = mockCli {
                requests++
                assertEquals(invocation, checkedInvocation(it))
                respond("", HttpStatusCode.UpgradeRequired)
            }
            val recovery = CliLauncherRecovery(argv, env::get) { launcher, args, overrides ->
                handoffs++
                assertEquals("/test/kodex", launcher)
                assertEquals(argv, args)
                assertEquals(mockBackend.backendUrl, overrides["KODEX_LAUNCHER_RETRY_BACKEND_URL"])
                assertEquals("1", overrides["KODEX_LAUNCHER_FORCE_UPDATE"])
                assertEquals("1", overrides["KODEX_LAUNCHER_RETRIED"])
                env["KODEX_LAUNCHER_RETRIED"] = "1"
                19
            }
            withContext(recovery) {
                assertEquals(19, runRemote(argv, remote))
                assertEquals(1, requests)
                if (invocation is CliInvocation.Command) {
                    assertContains(assertFailsWith<CliCredentialFailure> { runRemote(argv, remote) }.cliDiagnostic(), "HTTP 426")
                } else {
                    val output = mutableListOf<String>()
                    assertEquals(2, runRemote(argv, remote) { text, error -> assertTrue(error); output += text })
                    assertEquals(1, output.size)
                }
            }
            assertEquals(2, requests)
            assertEquals(1, handoffs)
        }
    }

    test("version-compatible usage probe prints Clikt's error without reading or posting command stdin") {
        var calls = 0
        val remote = mockCli {
            calls++
            assertEquals(CliInvocation.DiscoverDynamicCommands, checkedInvocation(it))
            respond("[]", headers = textHeaders)
        }
        val messages = mutableListOf<String>()
        assertEquals(2, runRemote(listOf("agent", "commit", "--stdin", "--not-an-option"), remote) { text, error ->
            assertTrue(error)
            messages += text
        })
        assertContains(messages.single(), "--not-an-option")
        assertEquals(1, calls)
    }

    test("short errors retain authoritative nonzero exits and redacted diagnostics") {
        val remote = mockCli {
            respond("operation rejected for ${mockBackend.token}", HttpStatusCode.BadRequest,
                headersOf(CliWireProtocol.ExitCodeHeader to listOf("23"), "X-Request-Id" to listOf("cli-rejection")))
        }
        val messages = mutableListOf<String>()
        assertEquals(23, runRemote(listOf("tool", "list"), remote) { text, error ->
            assertTrue(error)
            messages += text
        })
        for (part in listOf("HTTP 400", "cli-rejection", "operation rejected")) assertContains(messages.single(), part)
        assertFalse(mockBackend.token in messages.single())
    }

    test("explicit transport options and stored credentials never enter argv or cross backend scopes") {
        withCliSandbox { root ->
            val auth = Path(root, "auth.yml")
            ClientConfigStore.save(auth, mockBackend.backendUrl, mockBackend.token)
            val env = requestContext + (KodexAuthConfigEnvironmentVariable to auth.toString())
            var calls = 0
            val remote = CliRemote(TestCliProtocolVersion, env::get, newHttpClient = {
                mockCliHttp {
                    val invocation = checkedInvocation(it)
                    assertEquals(CliInvocation.Command(listOf("tool", "list"), false), invocation)
                    calls++
                    respond("", headers = textHeaders)
                }
            }, isTerminal = { false })
            assertEquals(0, runRemote(listOf("tool", "list"), remote))
            assertEquals(0, runRemote(listOf("--backend-url", mockBackend.backendUrl, "tool", "list",
                "--token=${mockBackend.token}"), remote))
            assertFailsWith<MissingCloudBackendConfigurationException> {
                runRemote(listOf("tool", "list", "--backend-url=https://other.test/edge"), remote)
            }
            assertEquals(2, calls)
        }
    }

    test("oversize HTTP error diagnostics preserve the authoritative exit without displaying partial text") {
        val oversized = "non-displayable body".padEnd(64 * 1024 + 1, 'x')
        val remote = mockCli {
            respond(oversized, HttpStatusCode.InternalServerError, headersOf(CliWireProtocol.ExitCodeHeader, "23"))
        }
        val messages = mutableListOf<String>()
        assertEquals(23, runRemote(listOf("tool", "list"), remote) { text, error ->
            assertTrue(error)
            messages += text
        })
        assertContains(messages.single(), "Response body exceeds the 65536-byte diagnostic limit")
        assertFalse("non-displayable body" in messages.single())
    }

    test("redirects, missing receipts and HTTP errors with exit zero cannot indicate success") {
        val cases = listOf(
            Triple(HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "/wrong-base/api/cli"), "redirected"),
            Triple(HttpStatusCode.OK, Headers.Empty, "Missing ${CliWireProtocol.ExitCodeHeader}"),
            Triple(HttpStatusCode.InternalServerError, textHeaders, "cannot carry a successful command exit"),
        )
        for ((status, headers, expected) in cases) {
            val remote = mockCli { respond("backend diagnostic", status, headers) }
            val diagnostic = assertFailsWith<CliCredentialFailure> { runRemote(listOf("tool", "list"), remote) }.cliDiagnostic()
            assertContains(diagnostic, expected)
            assertContains(diagnostic, "backend diagnostic")
        }
    }
}

private fun mockCliHttp(handler: MockRequestHandler): HttpClient = HttpClient(MockEngine) {
    followRedirects = false
    install(HttpTimeout)
    engine { addHandler(handler) }
}

private fun mockCli(tty: Boolean = false, handler: MockRequestHandler): CliRemote = CliRemote(
    TestCliProtocolVersion, requestContext::get, resolveBackend = { mockBackend },
    newHttpClient = { mockCliHttp(handler) }, isTerminal = { tty },
)

private suspend fun runRemote(
    args: List<String>,
    remote: CliRemote,
    read: suspend (StdinSpec) -> String = { fail("Unexpected stdin read") },
    output: (String, Boolean) -> Unit = { text, _ -> fail("Unexpected output: $text") },
): Int = dispatchCli(args, output, remote, readStdin = read) { _, _ -> fail("Unexpected local command") }

private fun checkedInvocation(request: HttpRequestData): CliInvocation {
    assertEquals(HttpMethod.Post, request.method)
    assertEquals("${mockBackend.backendUrl}/api/cli", request.url.toString())
    assertEquals("Bearer ${mockBackend.token}", request.headers[HttpHeaders.Authorization])
    assertEquals(TestCliProtocolVersion, request.headers[BusinessProtocolHeader])
    for ((header, value) in requestContext) assertEquals(value, request.headers[header])
    return CliWireProtocol.decodeRequest((request.body as OutgoingContent.ByteArrayContent).bytes())
}

private fun sse(vararg frames: CliStreamFrame): String = frames.joinToString("", transform = CliWireProtocol::encodeSseFrame)

internal suspend fun withCliSandbox(block: suspend (Path) -> Unit) {
    val fs = SystemCoroutineFileSystem
    val root = Path(SystemTemporaryDirectory, "kodex-cli-wire-${Random.nextLong().toULong()}")
    fs.createDirectories(root, mustCreate = true)
    try {
        block(root)
    } finally {
        // Logout may already have removed the only file. Avoid enumerating an empty directory on Windows.
        fs.delete(Path(root, DefaultAuthConfigFileName), mustExist = false)
        fs.delete(root)
    }
}
