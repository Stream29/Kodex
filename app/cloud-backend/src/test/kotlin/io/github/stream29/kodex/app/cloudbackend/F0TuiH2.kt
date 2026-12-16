package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.SubscriptionStreamFrame
import io.github.stream29.kodex.rpc.models.SubscriptionStreamRef
import io.github.stream29.kodex.rpc.models.UpdateSubscriptionStreamRequest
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

/** TUI startup opens a separate business client after preflight, before Mosaic takes the TTY. */
internal object F0TuiH2 {
    private inline fun runAndClose(block: () -> Unit, close: () -> Unit) {
        val result = runCatching(block)
        val cleanup = runCatching(close)
        result.exceptionOrNull()?.let { failure ->
            cleanup.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        cleanup.getOrThrow()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // JavaExec owns this JVM. Finish all structured cleanup before reporting its status.
        val failure = runCatching { runBlocking { runFixture(args) } }.exceptionOrNull()
        if (failure != null) {
            failure.printStackTrace()
            System.out.flush()
            System.err.flush()
            // The fixture owns this JavaExec process. Its cleanup has run; a stalled shutdown
            // hook must not turn a reported failure into a 45-minute hosted-runner timeout.
            Runtime.getRuntime().halt(1)
        }
        exitProcess(0)
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.runFixture(args: Array<String>) {
        check(System.getenv("RUNNER_ENVIRONMENT") == "github-hosted" &&
            System.getenv("GITHUB_EVENT_NAME") == "push" &&
            System.getenv("GITHUB_REF") == "refs/heads/feat/f0-h2-2020-3357")
        check(Runtime.version().feature() == 25)
        val cli = Path.of(args.single())
        check(Files.isExecutable(cli)) { "Missing native CLI: $cli" }
        val temp = Files.createTempDirectory(Path.of(System.getenv("RUNNER_TEMP")), "f0-tui-")
        runAndClose({
            val tls = loadPemKeyStore(createF0Tls(temp))
            val token = UUID.randomUUID().toString()
            val version = TestBusinessProtocolVersion
            val identity = CloudBusinessIdentity(BusinessCaller.OperatorBearer, sseTestCredential("f0"))
            val result = CompletableDeferred<BusinessObservationEvent>()
            val settingsReady = CompletableDeferred<Unit>()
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
                        unary(G.listAcpClientConfigs) { _, _ -> emptyList() }
                        startupSubscriptions(settingsReady)
                    }
                }
            }
            runAndClose({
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
                    runAndClose({
                        process.onExit().thenAccept {
                            val failure = IllegalStateException("TUI exited before G84 and settings were ready: ${it.exitValue()}")
                            result.completeExceptionally(failure)
                            settingsReady.completeExceptionally(failure)
                        }
                        try {
                            withTimeout(45.seconds) {
                            val event = result.await()
                            println("F0 TUI ${event.operation} ${event.route}: ${event.status} ${event.outcome} proto=${event.proto}")
                            check(event.outcome == BusinessOutcome.Ok && event.status == 200 && event.proto == "h2")
                            settingsReady.await()
                                println("F0 TUI startup settings: all six subscription snapshots produced")
                            }
                        } catch (failure: Throwable) {
                            runCatching { println(Files.readString(temp.resolve("tui.log")).replace(token, "[redacted]")) }
                                .exceptionOrNull()?.let(failure::addSuppressed)
                            throw failure
                        }
                    }) {
                        println("F0 TUI stopping native process; alive=${process.isAlive}")
                        if (process.isAlive) {
                            process.destroy()
                            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                                process.destroyForcibly()
                                check(process.waitFor(5, TimeUnit.SECONDS)) { "F0 TUI native process did not exit" }
                            }
                        }
                        println("F0 TUI native process exited: ${process.exitValue()}")
                    }
                }
            }) {
                withContext(NonCancellable) {
                    runAndClose({
                        println("F0 TUI stopping subscriptions")
                        subscriptions.stop()
                    }) {
                        println("F0 TUI stopping Jetty")
                        server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
                        println("F0 TUI Jetty stopped")
                    }
                }
            }
        }) {
            check(temp.toFile().deleteRecursively() && Files.notExists(temp)) { "Failed to remove F0 fixture directory" }
            println("F0 TUI removed fixture directory")
        }
    }

    // RpcGlobalSettings opens six watches concurrently with G84. The client may add some
    // via G83 after receiving Opened. Keep the real SSE and per-subscription codecs.
    private fun CloudBusinessRoutes.startupSubscriptions(ready: CompletableDeferred<Unit>) {
        fun <T> watch(route: BusinessHttpRoute<Unit, Unit, T>, value: T) =
            RegisteredBusinessStream(route) { _, _ -> MutableStateFlow(value) }
        val watches = listOf(
            watch(G.getFrontendSettingsFlow, CliFrontendSettings()),
            watch(G.getSettingsFlow, defaultBackendSettings()),
            watch(G.getProvidersFlow, emptyList()),
            watch(G.getProviderCatalogsFlow, emptyList()),
            watch(G.getMcpServersFlow, emptyList()),
            watch(G.getEnvironmentsFlow, emptyList()),
        ).associateBy { it.spec.id }
        val pending = ConcurrentHashMap.newKeySet<String>().apply { addAll(watches.keys) }
        val streams = watches + (G.unifiedSessionCatalogNonce.id to watch(G.unifiedSessionCatalogNonce, 0L))
        val updates = ConcurrentHashMap<SubscriptionStreamRef, Channel<UpdateSubscriptionStreamRequest>>()
        stream(G.openSubscriptionStream) { _, request ->
            val context = this
            channelFlow {
                val ref = SubscriptionStreamRef(Base64.getUrlEncoder().withoutPadding().encodeToString(SecureRandom().generateSeed(16)))
                val changes = Channel<UpdateSubscriptionStreamRequest>()
                val items = request.subscriptions.associateByTo(ConcurrentHashMap()) { it.subId }
                require(items.size == request.subscriptions.size)
                val session = LocalMultiplexedSession(
                    ref, "device:f0", this, context, streams::get,
                    sendFrame = { frame ->
                        send(frame)
                        if (frame is SubscriptionStreamFrame.Snapshot) {
                            items[frame.subId]?.let { pending.remove(it.target.routeId) }
                            if (pending.isEmpty()) ready.complete(Unit)
                        }
                    },
                    onSubCompletedInRedis = null,
                )
                updates[ref] = changes
                try {
                    send(SubscriptionStreamFrame.Opened(ref))
                    var highest = items.keys.maxOrNull() ?: 0L
                    suspend fun applyRevision(revision: Long) {
                        session.reconcileFromRedis { RedisDesiredSnapshot(revision, items, highest) }
                    }
                    applyRevision(0L)
                    for (update in changes) {
                        update.unsubscribe.forEach { items.remove(it) }
                        update.subscribe.associateByTo(items) { it.subId }
                        highest = maxOf(highest, items.keys.maxOrNull() ?: 0L)
                        applyRevision(update.revision)
                    }
                } finally {
                    updates.remove(ref)
                    changes.cancel()
                }
            }
        }
        unary(G.updateSubscriptionStream) { params, update ->
            val changes = updates[params.ref] ?: rejectBusiness(BusinessErrorCode.SUBSCRIPTION_STREAM_NOT_FOUND)
            changes.send(update)
        }
    }
}
