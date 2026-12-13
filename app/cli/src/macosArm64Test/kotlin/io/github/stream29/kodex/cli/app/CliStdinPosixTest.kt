@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.withContext
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.STDIN_FILENO
import platform.posix.close
import platform.posix.dup
import platform.posix.dup2
import platform.posix.fcntl
import platform.posix.pipe
import platform.posix.read
import platform.posix.write
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

val cliStdinPosixTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("normal commands leave an open upstream pipeline intact, including across a launcher handoff") {
        withOpenStdinPipe("next-id\n") {
            val remote = CliRemote(
                TestCliProtocolVersion,
                env = { null },
                resolveBackend = { CloudBackendConfig("https://example.test", "fixture") },
                newHttpClient = {
                    HttpClient(MockEngine) {
                        engine {
                            addHandler { respond("", headers = headersOf(CliWireProtocol.ExitCodeHeader, "0")) }
                        }
                    }
                },
            )
            assertEquals(0, dispatchCli(listOf("agent", "status", "--agent", "1"), { text, _ -> fail(text) }, remote) { _, _ ->
                fail("Remote status dispatched locally")
            })

            val argv = listOf("agent", "commit", "--stdin")
            val payload = "  replayed text\r\n"
            var posts = 0
            val outdated = CliRemote(
                TestCliProtocolVersion, env = { null },
                resolveBackend = { CloudBackendConfig("https://example.test", "fixture") },
                newHttpClient = {
                    HttpClient(MockEngine) {
                        engine {
                            addHandler { request ->
                                posts++
                                assertEquals(
                                    CliInvocation.Command(argv, tty = true, stdin = payload),
                                    CliWireProtocol.decodeRequest((request.body as OutgoingContent.ByteArrayContent).bytes()),
                                )
                                respond("", HttpStatusCode.UpgradeRequired)
                            }
                        }
                    }
                },
                isTerminal = { true },
            )
            val recovery = CliLauncherRecovery(argv, { if (it == "KODEX_LAUNCHER_BIN") "/test/kodex" else null }) { _, args, env ->
                assertEquals(argv, args)
                assertEquals("1", env[CliRetryStdinTty])
                assertEquals(payload, readCliStdinTextStrict(18, tty = false))
                9
            }
            withContext(recovery) {
                assertEquals(9, dispatchCli(argv, { text, _ -> fail(text) }, outdated, readStdin = { payload }) { _, _ ->
                    fail("Remote commit dispatched locally")
                })
            }
            assertEquals(1, posts)
            withCliReplayStdin("") { assertEquals("", readCliStdinTextStrict(1, tty = false)) }
            assertEquals("next-id\n", readRawStdin(8))
        }
    }
}

private suspend fun withOpenStdinPipe(text: String, block: suspend () -> Unit) {
    val (reader, writer) = memScoped {
        val fds = allocArray<IntVar>(2)
        check(pipe(fds) == 0)
        fds[0] to fds[1]
    }
    val saved = dup(STDIN_FILENO)
    try {
        check(saved >= 0)
        // A mistaken read still fails the assertion without hanging a test on the open write end.
        assertEquals(0, fcntl(reader, F_SETFL, O_NONBLOCK))
        val bytes = text.encodeToByteArray()
        assertEquals(bytes.size, bytes.usePinned { write(writer, it.addressOf(0), bytes.size.convert()).toInt() })
        assertEquals(STDIN_FILENO, dup2(reader, STDIN_FILENO))
        block()
    } finally {
        if (saved >= 0) {
            assertEquals(STDIN_FILENO, dup2(saved, STDIN_FILENO))
            close(saved)
        }
        close(reader)
        close(writer)
    }
}

private fun readRawStdin(length: Int): String {
    val bytes = ByteArray(length)
    val count = bytes.usePinned { read(STDIN_FILENO, it.addressOf(0), length.convert()).toInt() }
    assertTrue(count >= 0, "CLI consumed the upstream pipe")
    return bytes.decodeToString(endIndex = count)
}
