@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.clientagent

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemPath
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemResponse
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val EnrollTestJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

val clientAgentEnrollTest by testSuite(compartment = { TestCompartment.RealTime }) {
    fun mockRedeemClient(
        expectedPlatform: OsPlatform,
        expectedDisplayName: String? = "Lab Box",
        status: HttpStatusCode = HttpStatusCode.OK,
    ): HttpClient = HttpClient(MockEngine { request ->
        assertEquals(HttpMethod.Post, request.method)
        assertTrue(request.url.encodedPath.endsWith(EnvironmentEnrollmentRedeemPath))
        val parsed = EnrollTestJson.decodeFromString(
            EnvironmentEnrollmentRedeemRequest.serializer(),
            (request.body as TextContent).text,
        )
        assertEquals("enr_single_use_tok", parsed.enrollmentToken)
        assertEquals(expectedPlatform, parsed.osPlatform)
        assertEquals(expectedDisplayName, parsed.displayName)
        if (status != HttpStatusCode.OK) {
            respond("""{"error":"invalid_or_expired"}""", status)
        } else {
            val reply = EnvironmentEnrollmentRedeemResponse(
                backendUrl = "https://kodex.example/base",
                environmentId = EnvironmentId("env-enrolled-1"),
                displayName = expectedDisplayName ?: parsed.hostname ?: "fallback",
                agentToken = "kdx_agent_secret_token",
                clientToken = "kdx_client_1to1_secret_token",
            )
            respond(
                content = EnrollTestJson.encodeToString(EnvironmentEnrollmentRedeemResponse.serializer(), reply),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
    })

    test("linux enroll writes daemon config, installs systemd user unit, and falls back to nohup") {
        val tempRoot = createTempTestDirectory("kodex-enroll-linux")
        try {
            val homeDir = Path(tempRoot, "home")
            val binPath = Path(homeDir, ".local/bin/kodex")
            val commands = mutableListOf<String>()
            val outputs = mutableListOf<Pair<String, Boolean>>()
            mockRedeemClient(OsPlatform.Linux).use { client ->
                val exit = executeClientAgentEnrollInternal(
                    options = ClientAgentEnrollOptions(
                        backendUrl = "https://kodex.example/base",
                        enrollmentToken = "enr_single_use_tok",
                        displayName = "Lab Box",
                        hostname = "lab-linux",
                    ),
                    output = { msg, err -> outputs += msg to err },
                    env = mapOf("HOME" to homeDir.toString(), "KODEX_LAUNCHER_BIN" to binPath.toString()).let { it::get },
                    httpClient = client,
                    osPlatform = OsPlatform.Linux,
                    shellRunner = { _, cmd ->
                        commands += cmd
                        EnrollShellOutcome(exitCode = 0, output = "")
                    },
                )
                assertEquals(0, exit)
            }
            val savedAuth = ClientAgentConfigStore.loadAuth(Path(homeDir, ".kodex/auth.yml"))
            val savedConfig = savedAuth?.daemon!!
            assertEquals("https://kodex.example/base", savedConfig.backendUrl)
            assertEquals(EnvironmentId("env-enrolled-1"), savedConfig.environmentId)
            assertEquals("Lab Box", savedConfig.displayName)
            assertEquals("kdx_agent_secret_token", savedConfig.token)
            assertEquals("kdx_client_1to1_secret_token", savedAuth.clientToken)
            assertFalse(SystemCoroutineFileSystem.exists(Path(homeDir, ".kodex/daemon.yml")))
            val unitText = SystemCoroutineFileSystem.readString(Path(homeDir, ".config/systemd/user/kodex-daemon.service"))
            assertTrue(binPath.toString() in unitText)
            assertTrue("daemon run" in unitText)
            assertTrue(commands.any { "systemctl --user restart kodex-daemon.service" in it })
            assertTrue(outputs.any { !it.second && "systemd user service" in it.first })

            // Fallback to nohup when systemd is absent
            val fallbackHome = Path(tempRoot, "home-nohup")
            val fallbackCommands = mutableListOf<String>()
            mockRedeemClient(OsPlatform.Linux).use { client ->
                val exit = executeClientAgentEnrollInternal(
                    options = ClientAgentEnrollOptions(
                        backendUrl = "https://kodex.example/base",
                        enrollmentToken = "enr_single_use_tok",
                        displayName = "Lab Box",
                        hostname = "lab-linux",
                        kodexBin = binPath.toString(),
                    ),
                    output = { _, _ -> },
                    env = mapOf("HOME" to fallbackHome.toString(), "KODEX_LAUNCHER_BIN" to "/not-the-explicit-kodex").let { it::get },
                    httpClient = client,
                    osPlatform = OsPlatform.Linux,
                    shellRunner = { _, cmd ->
                        fallbackCommands += cmd
                        if ("systemctl" in cmd) EnrollShellOutcome(1, "") else EnrollShellOutcome(0, "4242")
                    },
                )
                assertEquals(0, exit)
            }
            assertTrue(fallbackCommands.any { "nohup" in it && "daemon run" in it && binPath.toString() in it })
            assertFalse(fallbackCommands.any { "/not-the-explicit-kodex" in it })
            assertTrue(SystemCoroutineFileSystem.exists(Path(fallbackHome, ".kodex/log")))
        } finally {
            deleteRecursively(tempRoot)
        }
    }

    test("macos LaunchAgent and windows schtasks configure daemon service properly") {
        val tempRoot = createTempTestDirectory("kodex-enroll-cross")
        try {
            val macHome = Path(tempRoot, "mac-home")
            val macLauncherDir = Path(macHome, ".local", "bin").toString()
            val macLauncher = Path(macHome, ".local", "bin", "kodex").toString()
            val macCommands = mutableListOf<String>()
            mockRedeemClient(OsPlatform.Macos, expectedDisplayName = null).use { client ->
                val exit = executeClientAgentEnrollInternal(
                    options = ClientAgentEnrollOptions(
                        backendUrl = "https://kodex.example/base",
                        enrollmentToken = "enr_single_use_tok",
                        hostname = "mac-mini",
                    ),
                    output = { _, _ -> },
                    env = mapOf("HOME" to macHome.toString(), "KODEX_LAUNCHER_BIN" to macLauncher).let { it::get },
                    httpClient = client,
                    osPlatform = OsPlatform.Macos,
                    shellRunner = { _, cmd ->
                        macCommands += cmd
                        EnrollShellOutcome(0, "")
                    },
                )
                assertEquals(0, exit)
            }
            val plist = SystemCoroutineFileSystem.readString(Path(macHome, "Library/LaunchAgents/io.github.stream29.kodex.daemon.plist"))
            assertTrue("<string>/bin/zsh</string>" in plist)
            assertTrue("<string>-lc</string>" in plist)
            assertTrue(
                "<string>case &quot;:\$PATH:&quot; in *:&apos;$macLauncherDir&apos;:*) ;; *) export PATH=&apos;$macLauncherDir&apos;&quot;\${PATH:+:\$PATH}&quot; ;; esac; exec &apos;$macLauncher&apos; daemon run</string>" in plist,
                plist,
            )
            assertTrue(macCommands.any { "launchctl bootstrap" in it })

            val bashMacHome = Path(tempRoot, "mac-bash-home")
            val bashConfigPath = Path(bashMacHome, "custom config", "auth.yml").toString()
            mockRedeemClient(OsPlatform.Macos, expectedDisplayName = null).use { client ->
                val exit = executeClientAgentEnrollInternal(
                    options = ClientAgentEnrollOptions(
                        backendUrl = "https://kodex.example/base",
                        enrollmentToken = "enr_single_use_tok",
                        hostname = "mac-bash",
                        configPath = bashConfigPath,
                    ),
                    output = { _, _ -> },
                    env = mapOf(
                        "HOME" to bashMacHome.toString(),
                        "KODEX_LAUNCHER_BIN" to macLauncher,
                        "SHELL" to "/opt/homebrew/bin/bash",
                    ).let { it::get },
                    httpClient = client,
                    osPlatform = OsPlatform.Macos,
                    shellRunner = { _, _ -> EnrollShellOutcome(0, "") },
                )
                assertEquals(0, exit)
            }
            val bashPlist = SystemCoroutineFileSystem.readString(Path(bashMacHome, "Library/LaunchAgents/io.github.stream29.kodex.daemon.plist"))
            assertTrue("<string>/bin/bash</string>" in bashPlist)
            assertTrue("<string>-lc</string>" in bashPlist)
            assertTrue("exec &apos;$macLauncher&apos; daemon run --config &apos;$bashConfigPath&apos;</string>" in bashPlist, bashPlist)
            assertEquals("/bin/sh", resolveMacosDaemonLoginShell { key -> if (key == "SHELL") "/bin/sh" else null })
            assertEquals("/bin/zsh", resolveMacosDaemonLoginShell { key -> if (key == "SHELL") "/opt/homebrew/bin/fish" else null })
            assertEquals("/bin/zsh", resolveMacosDaemonLoginShell { null })

            val winHome = Path(tempRoot, "win-home")
            val winCommands = mutableListOf<String>()
            mockRedeemClient(OsPlatform.Windows).use { client ->
                val exit = executeClientAgentEnrollInternal(
                    options = ClientAgentEnrollOptions(
                        backendUrl = "https://kodex.example/base",
                        enrollmentToken = "enr_single_use_tok",
                        displayName = "Lab Box",
                        hostname = "win-box",
                    ),
                    output = { _, _ -> },
                    env = { key -> if (key == "USERPROFILE") winHome.toString() else null },
                    httpClient = client,
                    osPlatform = OsPlatform.Windows,
                    shellRunner = { _, cmd ->
                        winCommands += cmd
                        EnrollShellOutcome(0, "")
                    },
                )
                assertEquals(0, exit)
            }
            assertTrue(winCommands.any { "schtasks /Create /F /SC ONLOGON /TN KodexDaemon" in it })
        } finally {
            deleteRecursively(tempRoot)
        }
    }

    test("foreground flag runs daemon directly and rejected redeem writes no config") {
        val tempRoot = createTempTestDirectory("kodex-enroll-fg")
        try {
            val homeDir = Path(tempRoot, "home")
            var foregroundOpts: ClientAgentDaemonOptions? = null
            mockRedeemClient(OsPlatform.Linux).use { client ->
                val exit = executeClientAgentEnrollInternal(
                    options = ClientAgentEnrollOptions(
                        backendUrl = "https://kodex.example/base",
                        enrollmentToken = "enr_single_use_tok",
                        displayName = "Lab Box",
                        hostname = "fg-box",
                        foreground = true,
                    ),
                    output = { _, _ -> },
                    env = { key -> if (key == "HOME") homeDir.toString() else null },
                    httpClient = client,
                    osPlatform = OsPlatform.Linux,
                    shellRunner = { _, _ -> error("Foreground mode must not install background service") },
                    runForeground = { daemonOpts, _, _ ->
                        foregroundOpts = daemonOpts
                        0
                    },
                )
                assertEquals(0, exit)
            }
            assertEquals(Path(homeDir, ".kodex/auth.yml").toString(), foregroundOpts?.configPath)

            val failHome = Path(tempRoot, "fail-home")
            val errOut = mutableListOf<Pair<String, Boolean>>()
            mockRedeemClient(OsPlatform.Linux, status = HttpStatusCode.Unauthorized).use { client ->
                val exit = executeClientAgentEnrollInternal(
                    options = ClientAgentEnrollOptions(
                        backendUrl = "https://kodex.example/base",
                        enrollmentToken = "enr_single_use_tok",
                        displayName = "Lab Box",
                        hostname = "fail-box",
                    ),
                    output = { msg, err -> errOut += msg to err },
                    env = { key -> if (key == "HOME") failHome.toString() else null },
                    httpClient = client,
                    osPlatform = OsPlatform.Linux,
                )
                assertEquals(1, exit)
            }
            assertFalse(SystemCoroutineFileSystem.exists(Path(failHome, ".kodex/auth.yml")))
            assertTrue(errOut.any { it.second && "401" in it.first })
        } finally {
            deleteRecursively(tempRoot)
        }
    }
}
