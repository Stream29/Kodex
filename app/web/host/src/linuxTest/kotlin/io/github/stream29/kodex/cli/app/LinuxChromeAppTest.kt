@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import platform.posix.chmod
import platform.posix.kill
import platform.posix.stat
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

val linuxChromeAppTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("default resolves to Chrome and system remains explicit") {
        assertEquals(LocalAppEngine.Chrome, resolveLocalAppEngine(LocalAppEngine.Default))
        assertEquals(LocalAppEngine.Chrome, resolveLocalAppEngine(LocalAppEngine.Chrome))
        assertEquals(LocalAppEngine.System, resolveLocalAppEngine(LocalAppEngine.System))
    }

    test("a Wayland-only environment receives a session hint without overriding explicit choices") {
        assertEquals(mapOf("XDG_SESSION_TYPE" to "wayland"), chromeSessionEnvironment("wayland-0", null, null))
        assertTrue(chromeSessionEnvironment("wayland-0", ":0", null).isEmpty())
        assertTrue(chromeSessionEnvironment("wayland-0", null, "x11").isEmpty())
        assertTrue(chromeSessionEnvironment(null, null, null).isEmpty())
    }

    test("Chrome app arguments use the same initial path for relay and sign-in without changing the ticket") {
        chromeFixture { root, executable ->
            val appArg = Path(root, "app-argument")
            writeExecutable(executable, """
                #!/bin/sh
                for arg in "${'$'}@"; do
                    case "${'$'}arg" in --app=*) printf '%s' "${'$'}arg" > "$appArg";; esac
                done
            """.trimIndent())

            val fixtureTicket = "a".repeat(64)
            val cases = listOf(
                "http://127.0.0.1:12345/launch?ticket=$fixtureTicket" to
                    "http://127.0.0.1:12345/kodex-launch?ticket=$fixtureTicket",
                "http://127.0.0.1:23456/_kodex/connect/launch?ticket=$fixtureTicket" to
                    "http://127.0.0.1:23456/kodex-launch?ticket=$fixtureTicket",
                "http://127.0.0.1:23456/_kodex/connect/relay?ticket=$fixtureTicket" to null,
                "http://127.0.0.1:23456/launch?ticket=not-a-ticket" to null,
                "http://example.invalid:23456/launch?ticket=$fixtureTicket" to null,
            )
            for ((input, rewritten) in cases) {
                assertEquals(0, runLinuxChromeApp(input, { false }, executable.toString(), Path(root, "chrome-profile")))
                assertTrue(
                    SystemCoroutineFileSystem.readString(appArg) == "--app=${rewritten ?: input}",
                    "Chrome app argument did not preserve the expected URL.",
                )
            }
        }
    }

    test("Chrome profile persists and its child is cleaned after the window exits") {
        chromeFixture { root, executable ->
            val profileMarker = Path(root, "profile")
            val release = Path(root, "release")
            val childMarker = Path(root, "child")
            writeExecutable(executable, """
                #!/bin/sh
                for arg in "${'$'}@"; do
                    case "${'$'}arg" in --user-data-dir=*) profile=${'$'}{arg#*=};; esac
                done
                printf '%s' "${'$'}profile" > "$profileMarker"
                count=0
                while [ ! -f "$release" ] && [ "${'$'}count" -lt 100 ]; do
                    count=${'$'}((count + 1))
                    sleep 0.05
                done
                sleep 30 &
                printf '%s' "${'$'}!" > "$childMarker"
                exit 0
            """.trimIndent())
            coroutineScope {
                val expected = Path(root, "chrome-profile")
                val running = async { runLinuxChromeApp("http://127.0.0.1/private", { false }, executable.toString(), expected) }
                waitForFile(profileMarker)
                val profile = SystemCoroutineFileSystem.readString(profileMarker)
                assertEquals(expected.toString(), profile)
                assertEquals(0x1c0, memScoped {
                    val attributes = alloc<stat>()
                    check(stat(profile, attributes.ptr) == 0)
                    attributes.st_mode.toInt() and 0x1ff
                })
                SystemCoroutineFileSystem.writeString(release, "continue")
                assertEquals(0, withTimeout(10_000) { running.await() })
                val child = SystemCoroutineFileSystem.readString(childMarker).toInt()
                assertTrue(SystemCoroutineFileSystem.exists(expected))
                assertTrue(kill(child, 0) != 0 || isZombie(child), "Owned Chrome descendant must not remain running.")
            }
        }
    }

    test("duplicate admission leaves the first instance alone and stop releases the persistent profile") {
        chromeFixture { root, executable ->
            val profileMarker = Path(root, "profile")
            writeExecutable(executable, """
                #!/bin/sh
                for arg in "${'$'}@"; do
                    case "${'$'}arg" in --user-data-dir=*) profile=${'$'}{arg#*=};; esac
                done
                printf '%s' "${'$'}profile" > "$profileMarker"
                printf 'started\n' >> "$root/starts"
                count=0
                while [ "${'$'}count" -lt 10 ]; do
                    count=${'$'}((count + 1))
                    sleep 1
                done
            """.trimIndent())
            val stop = MutableStateFlow(false)
            coroutineScope {
                val profile = Path(root, "chrome-profile")
                val running = async {
                    runLinuxChromeApp("http://127.0.0.1/private", { stop.value }, executable.toString(), profile)
                }
                waitForFile(profileMarker)
                assertEquals(0, withLinuxChromeApp({ false }, executable.toString(), profile) {
                    error("The duplicate must exit before setting up the host or starting Chrome.")
                })
                assertFalse(running.isCompleted)
                assertEquals("started\n", SystemCoroutineFileSystem.readString(Path(root, "starts")))
                stop.value = true
                assertEquals(130, withTimeout(10_000) { running.await() })
                assertTrue(SystemCoroutineFileSystem.exists(profile))
                val retained = Path(profile, "retained-profile-data")
                SystemCoroutineFileSystem.writeString(retained, "valid")
                assertEquals(42, withLinuxChromeApp({ false }, executable.toString(), profile) {
                    assertEquals("valid", SystemCoroutineFileSystem.readString(retained))
                    42
                })
                SystemCoroutineFileSystem.delete(retained)
            }
        }
    }

    test("missing Chrome is reported instead of falling back to a different engine") {
        chromeFixture { root, _ ->
            val failure = assertFailsWith<IllegalStateException> {
                runLinuxChromeApp(
                    "http://127.0.0.1/private", { false }, Path(root, "missing").toString(), Path(root, "chrome-profile"),
                )
            }
            assertTrue(failure.message.orEmpty().contains("not found"))
        }
    }
}

private suspend fun chromeFixture(block: suspend (Path, Path) -> Unit) {
    val root = Path(SystemTemporaryDirectory, "kodex-chrome-test-${Random.nextLong().toULong()}")
    SystemCoroutineFileSystem.createDirectories(root, mustCreate = true)
    check(chmod(root.toString(), 0x1c0.convert()) == 0)
    try {
        block(root, Path(root, "fake-chrome"))
    } finally {
        SystemCoroutineFileSystem.list(root).forEach { SystemCoroutineFileSystem.delete(it, mustExist = false) }
        SystemCoroutineFileSystem.delete(root, mustExist = false)
    }
}

private suspend fun writeExecutable(path: Path, script: String) {
    SystemCoroutineFileSystem.writeString(path, script + "\n", mustCreate = true)
    check(chmod(path.toString(), 0x1c0.convert()) == 0)
}

private suspend fun waitForFile(path: Path) {
    withTimeout(10_000) {
        while (!SystemCoroutineFileSystem.exists(path) || SystemCoroutineFileSystem.readString(path).isEmpty()) delay(20)
    }
}

private suspend fun isZombie(pid: Int): Boolean =
    runCatching { SystemCoroutineFileSystem.readString(Path("/proc/$pid/stat")).substringAfterLast(") ").startsWith("Z ") }
        .getOrDefault(false)
