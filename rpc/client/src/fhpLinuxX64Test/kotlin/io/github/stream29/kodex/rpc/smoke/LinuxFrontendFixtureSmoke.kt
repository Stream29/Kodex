package io.github.stream29.kodex.rpc.smoke

import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinuxFrontendFixtureSmoke {
    private fun scenario(run: suspend FrontendFixtureSmoke.() -> Unit): Unit = runBlocking {
        val file = checkNotNull(environmentVariable("KODEX_FHP_FIXTURE_MANIFEST")) { "Missing standalone fixture manifest" }
        val manifest = SystemFileSystem.source(Path(file)).buffered().use { it.readString() }
            .lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        val baseUrl = manifest.getValue("url")
        require(Regex("http://127\\.0\\.0\\.1:[0-9]+").matches(baseUrl))
        val token = manifest.getValue("operator")
        createPlatformHttpClient { followRedirects = false }.use { control ->
            withBearerBusinessHttpClient(baseUrl, token, manifest.getValue("business_protocol"), { config ->
                createPlatformHttpClient(config).also {
                    assertTrue(it.engine::class.simpleName?.contains("KodexCurl") == true, "Expected existing Linux engine")
                }
            }, allowInsecureLoopback = true) { client ->
                val smoke = FrontendFixtureSmoke(client) { command ->
                    val observe = command == "status"
                    val reply = control.request("$baseUrl/__fixture/${if (observe) command else "control/$command"}") {
                        method = if (observe) HttpMethod.Get else HttpMethod.Post
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                    assertEquals(if (observe) 200 else 204, reply.status.value)
                    reply.bodyAsText()
                }
                smoke.run()
            }
        }
    }

    @Test fun directoriesAndCatalogSse() = scenario { directoriesAndCatalogSse() }
    @Test fun droppedCommandReceipt() = scenario { droppedCommandReceipt(expectTransparentReplay = false) }
    @Test fun explicitCommands() = scenario { explicitCommands() }
    @Test fun stateRecoveryAndIsolation() = scenario { stateRecoveryAndIsolation() }
    @Test fun halfFrameAndOwnership() = scenario { halfFrameAndOwnership() }
    @Test fun structuredFailures() = scenario { structuredFailures() }
}
