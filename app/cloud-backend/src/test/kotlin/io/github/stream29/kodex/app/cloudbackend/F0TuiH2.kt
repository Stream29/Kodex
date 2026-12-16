package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/** TUI startup opens a separate business client after preflight, before Mosaic takes the TTY. */
internal object F0TuiH2 {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking<Unit> {
        check(System.getenv("RUNNER_ENVIRONMENT") == "github-hosted" &&
            System.getenv("GITHUB_EVENT_NAME") == "push" &&
            System.getenv("GITHUB_REF") == "refs/heads/feat/f0-h2-2020-3357")
        check(Runtime.version().feature() == 25)
        val cli = Path.of(args.single())
        check(Files.isExecutable(cli)) { "Missing native CLI: $cli" }
        val temp = Files.createTempDirectory(Path.of(System.getenv("RUNNER_TEMP")), "f0-tui-")
        try {
            val tls = loadPemKeyStore(createF0Tls(temp))
            val token = UUID.randomUUID().toString()
            val version = TestBusinessProtocolVersion
            val identity = CloudBusinessIdentity(BusinessCaller.OperatorBearer, sseTestCredential("f0"))
            val result = CompletableDeferred<BusinessObservationEvent>()
            val preflight = CompletableDeferred<Unit>()
            fun RoutingCall.authorized(): Boolean =
                request.headers.getAll(BusinessProtocolHeader) == listOf(version) &&
                    request.headers.getAll(HttpHeaders.Authorization) == listOf("Bearer $token")

            val subscriptions = CloudBusinessSubscriptions(this, CloudBackendServerConfig())
            val server = embeddedServer(Jetty, configure = {
                configureCloudJetty(enableHttp2 = true)
                sslConnector(tls.keyStore, tls.keyAlias, { tls.keyStorePassword }, { tls.privateKeyPassword }) {
                    host = "127.0.0.1"
                    port = 0
                }
            }) {
                routing {
                    get("/api/v1/auth/session") {
                        if (!call.authorized()) return@get call.respond(HttpStatusCode.Unauthorized)
                        println("F0 TUI preflight: ${call.businessHttpProtocol()}")
                        preflight.complete(Unit)
                        call.respondText(
                            """{"authenticated":true,"business_protocol":"$version"}""",
                            ContentType.Application.Json,
                        )
                    }
                    installCloudBusinessRoutes(
                        authentication = { call ->
                            if (!preflight.isCompleted || !call.authorized()) rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                            val protocol = call.businessHttpProtocol()
                            if (protocol != "h2") {
                                result.completeExceptionally(IllegalStateException("TUI business client negotiated $protocol instead of h2"))
                            }
                            identity
                        },
                        subscriptions = subscriptions,
                        commandAdmission = { error("Read-only F0 fixture") },
                        access = { error("No access operations in F0") },
                        observe = { event ->
                            if (event.operation == G.listSessionGroupHeads.id && event.stage == BusinessStage.End) {
                                result.complete(event)
                            }
                        },
                    ) {
                        unary(G.listSessionGroupHeads) { _, _ -> emptyList() }
                        // These reads race G84 during cold startup; a 404 would cancel the startup scope.
                        unary(G.getFrontendSettings) { _, _ -> CliFrontendSettings() }
                        unary(G.getSettings) { _, _ -> defaultBackendSettings() }
                        unary(G.listProviders) { _, _ -> emptyList() }
                        unary(G.getProviderCatalogs) { _, _ -> emptyList() }
                        unary(G.getMcpServers) { _, _ -> emptyList() }
                        unary(G.getEnvironments) { _, _ -> emptyList() }
                    }
                }
            }
            try {
                server.startSuspend(wait = false)
                val port = server.engine.resolvedConnectors().single().port
                withF0Trust(temp, cli) { command ->
                    val process = ProcessBuilder(command).directory(temp.toFile()).apply {
                        environment().apply {
                            this.keys.removeIf { it.startsWith("KODEX_") }
                            put("KODEX_BACKEND_URL", "https://127.0.0.1:$port")
                            put("KODEX_BACKEND_TOKEN", token)
                            put("USERPROFILE", temp.toString())
                            put("HOME", temp.toString())
                        }
                        redirectErrorStream(true)
                        redirectOutput(temp.resolve("tui.log").toFile())
                    }.start()
                    try {
                        process.onExit().thenAccept {
                            result.completeExceptionally(IllegalStateException("TUI exited before G84: ${it.exitValue()}"))
                        }
                        val event = withTimeout(45.seconds) { result.await() }
                        println("F0 TUI ${event.operation} ${event.route}: ${event.status} ${event.outcome} proto=${event.proto}")
                        check(event.outcome == BusinessOutcome.Ok && event.status == 200 && event.proto == "h2")
                    } catch (failure: Throwable) {
                        println(Files.readAllBytes(temp.resolve("tui.log")).decodeToString().replace(token, "[redacted]"))
                        throw failure
                    } finally {
                        process.destroy()
                        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    subscriptions.stop()
                    server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
                }
            }
        } finally {
            check(temp.toFile().deleteRecursively()) { "Failed to remove F0 fixture directory" }
        }
    }

}
