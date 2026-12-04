package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.clientagent.CloudDeviceLoginRole
import io.github.stream29.kodex.clientagent.CloudDeviceLoginTarget
import io.github.stream29.kodex.clientagent.loginCloudDeviceWithPassword
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

private fun smokeEnv(name: String): String = requireNotNull(environmentVariable(name)) { "Missing fixture input $name" }

val desktopRelaySmokeHost by testSuite {
    test("real Linux Chrome app and loopback Connect sign-in") {
        withContext(Dispatchers.Default) {
            withTimeout(3.minutes) {
                val scratch = smokeEnv("KODEX_FHP_DESKTOP_TMP")
                val cloud = SystemFileSystem.source(Path(smokeEnv("KODEX_FHP_FIXTURE_MANIFEST"))).buffered().use {
                    it.readString().lineSequence().first { line -> line.startsWith("url=") }.substringAfter('=')
                }
                check(Regex("http://127\\.0\\.0\\.1:[0-9]+").matches(cloud))
                val assets = smokeEnv("KODEX_FHP_DESKTOP_WEB")
                var saved = false
                val redirectToken = newDesktopSecret()
                val redirectArrival = MutableStateFlow(0)
                val redirectServer = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                    routing {
                        get("/api/v1/auth/session") {
                            call.respondText("""{"authenticated":true,"business_protocol":"$BackendBusinessProtocol"}""",
                                ContentType.Application.Json)
                        }
                        get("/api/agents/37/state") {
                            check(call.request.headers[HttpHeaders.Authorization] == "Bearer $redirectToken")
                            call.response.header(HttpHeaders.Location, "/redirect-destination")
                            call.response.header(HttpHeaders.SetCookie, "secret=$redirectToken")
                            call.respondText(redirectToken, status = HttpStatusCode.Found)
                        }
                        get("/redirect-destination") {
                            redirectArrival.value++
                            call.respondText("Unexpected follow")
                        }
                    }
                }
                withCloudDesktopConnectHost(
                    defaultBackendUrl = cloud,
                    login = DesktopConnectLogin(
                        withPassword = { url, username, password ->
                            check(url == cloud)
                            loginCloudDeviceWithPassword(
                                url, username, password,
                                CloudDeviceLoginTarget(CloudDeviceLoginRole.Frontend, "isolated desktop fixture"),
                                allowInsecureLoopback = true,
                            )
                        },
                        requestApproval = { error("Use isolated password sign-in for this smoke") },
                        save = { url, token -> saved = url == cloud && token.isNotBlank() },
                    ),
                    openResource = { path ->
                        if (path == "index.html") Buffer().apply { writeString("<!doctype html><title>Desktop relay smoke</title>") }
                        else if (path.startsWith("test/")) {
                            val file = Path("$assets/${path.removePrefix("test/")}")
                            if (SystemFileSystem.exists(file)) SystemFileSystem.source(file).buffered() else null
                        } else null
                    },
                    newSecret = ::newDesktopSecret,
                ) {
                    val connectLaunch = it
                    redirectServer.startSuspend()
                    try {
                        val port = redirectServer.engine.resolvedConnectors().single().port
                        withCloudDesktopFrontendHost(
                            "http://127.0.0.1:$port", redirectToken, "test redirect endpoint",
                            { path -> if (path == "index.html") Buffer().apply { writeString("<title>Redirect smoke</title>") } else null },
                            ::newDesktopSecret,
                        ) { redirectLaunch ->
                            SystemFileSystem.sink(Path("$scratch/redirect-launch")).buffered().use { out ->
                                out.writeString(redirectLaunch)
                            }
                            val result = runLinuxChromeApp(
                                connectLaunch, { SystemFileSystem.exists(Path("$scratch/browser-done")) }, "$scratch/chrome",
                            )
                            assertEquals(130, result, "Chrome closed before browser verification")
                        }
                    } finally {
                        withContext(NonCancellable) { redirectServer.stopSuspend() }
                    }
                    assertTrue(saved, "Cloud credential was not persisted by the native callback")
                    assertEquals(0, redirectArrival.value)
                }
            }
        }
    }
}
