package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.path
import io.ktor.server.response.respond
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** One serve invocation per JVM and per private directory. No reopen or reuse after a crash. */
internal object DrainV9 {
    private val root = Path.of(checkNotNull(System.getenv("KODEX_V9_DRAIN_DIR")))
    private val instance = UUID.randomUUID().toString().replace("-", "")
    private val request = root.resolve("request")
    private val sealed = CompletableDeferred<Unit>()
    private var freeze: String? = null
    private var owners = 0
    private var stopped = false
    private var uncertain = false

    fun start() {
        check(root.isAbsolute && !Files.isSymbolicLink(root))
        check(Files.getPosixFilePermissions(root) == PosixFilePermissions.fromString("rwx------"))
        check(Files.notExists(request))
        Files.writeString(root.resolve("instance"), "$instance ${ProcessHandle.current().pid()}\n", CREATE_NEW)
    }

    @Synchronized
    private fun enter(http: Boolean = false, completion: Boolean = false): Boolean {
        if (stopped || (http && !completion && freeze != null)) return false
        owners++
        return true
    }

    @Synchronized
    private fun leave() {
        check(--owners >= 0)
    }

    @Synchronized
    fun unknownOutcome() {
        uncertain = true
    }

    // A queued hook owns a permit before a worker can dequeue it. Replacement on
    // overflow inherits the displaced item's permit; the worker releases it.
    fun admitHook(): Boolean = enter()
    fun finishHook() = leave()

    // Account before the first possible suspension, including dispatch waiting for capacity.
    // A pre-fence request or turn may need nested calls to finish.
    suspend inline fun <T> owned(block: () -> T): T {
        check(enter()) { "Backend has drained." }
        return try { block() } finally { leave() }
    }

    fun install(app: Application) {
        app.intercept(ApplicationCallPipeline.Setup) {
            val path = call.request.path()
            // Leave the v9 authenticated slot/report handlers in charge of validating ownership.
            val completion = path.startsWith("$AgentFileTransferPathPrefix/") ||
                path.startsWith("$AgentTerminalReportPathPrefix/")
            if (!enter(http = true, completion = completion)) {
                call.respond(HttpStatusCode.ServiceUnavailable)
                finish()
                return@intercept
            }
            try { proceed() } finally { leave() }
        }
    }

    suspend fun awaitRequest() {
        while (Files.notExists(request)) delay(100)
        val id = Files.readString(request)
        check(id.matches(Regex("[0-9a-f]{32}")))
        synchronized(this) { freeze = id }
    }

    suspend fun seal(hub: EnvironmentConnectionHub) {
        // Do not detach an environment to manufacture an empty pending map. Wait for
        // voluntary retirement, including the last inbound frame and disconnect cleanup.
        while (true) {
            val quiet = synchronized(hub.stateLock) {
                synchronized(this) {
                    if (uncertain) null
                    else if (owners == 0 && hub.liveSessions.isEmpty()) {
                        stopped = true
                        true
                    } else false
                }
            }
            if (quiet == null) {
                // Do not propagate failure through the server's parent Job: bootout is
                // the supervisor's decision, and an ambiguous dispatch is not a drain.
                Files.writeString(root.resolve("unresolved"), instance, CREATE_NEW)
                awaitCancellation()
            }
            if (quiet) break
            delay(100)
        }
        sealed.complete(Unit)
    }

    suspend fun awaitStop(shutdown: CompletableDeferred<Unit>) {
        select<Unit> {
            shutdown.onAwait { }
            sealed.onAwait { shutdown.complete(Unit) }
        }
    }

    // Only normal unwinding of *all* service, DB, Redis and listener owners can reach this.
    // The JVM remains the launchd writer until bootout, but cannot run serve again.
    fun hold() {
        if (!sealed.isCompleted) return
        check(!uncertain && stopped && owners == 0)
        val proof = "v9-drained $instance ${ProcessHandle.current().pid()} $freeze\n".toByteArray()
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
            server.bind(UnixDomainSocketAddress.of(root.resolve("proof.sock")))
            while (true) {
                server.accept().use { peer ->
                    try {
                        val bytes = ByteBuffer.wrap(proof)
                        while (bytes.hasRemaining()) peer.write(bytes)
                    } catch (_: java.io.IOException) {
                        // A disconnected reader cannot release the fence.
                    }
                }
            }
        }
    }
}
