package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.opentelemetry.api.trace.SpanContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class DiagnosticLocation(val agentId: AgentId, val turnId: String) {
    @Volatile var lastFailure: String? = null
}

/** Local only: bounded async writer, independent from both business I/O and OTLP. */
internal class CloudTelemetryDiagnostics(private val directory: Path) : AutoCloseable {
    private val lane = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(256),
        { worker -> Thread(worker, "kodex-otel-diagnostics").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy())
    private val name = "failure-${UUID.randomUUID()}.jsonl"

    fun emit(
        span: SpanContext,
        location: DiagnosticLocation?,
        operation: String,
        outcome: String,
        failureMessage: String? = null,
        exceptionType: String? = null,
        cause: String? = null,
    ): String? {
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        val line = buildJsonObject {
            put("time", Instant.now().toString())
            put("diagnostic_id", id)
            if (span.isValid) {
                put("trace_id", span.traceId)
                put("span_id", span.spanId)
            }
            put("sampled", span.isSampled)
            put("operation", operation)
            put("outcome", outcome)
            failureMessage?.let { put("message", it.protectDiagnosticCredentials().boundDiagnostic()) }
            exceptionType?.let { put("exception_type", it) }
            cause?.let { put("cause", it.protectDiagnosticCredentials().boundDiagnostic()) }
            location?.let {
                put("agent_id", it.agentId.value)
                put("turn_id", it.turnId)
            }
        }.toString() + "\n"
        return runCatching {
            lane.execute {
                runCatching { append(line) }.onFailure {
                    if (!writeFailureReported) {
                        writeFailureReported = true
                        logger.warn("Local diagnostic write failed at ${directory.resolve(name)}", it.forDiagnosticLog())
                    }
                }
            }
            location?.lastFailure = id
            id
        }.onFailure { failure ->
            if (submissionFailureReported.compareAndSet(false, true)) {
                logger.warn("Could not enqueue local diagnostic at ${directory.resolve(name)}", failure.forDiagnosticLog())
            }
        }.getOrNull()
    }

    private var writeFailureReported = false
    private val submissionFailureReported = java.util.concurrent.atomic.AtomicBoolean()
    private val logger = org.slf4j.LoggerFactory.getLogger("kodex.telemetry")

    private fun append(line: String) {
        val ownerDirectory = PosixFilePermissions.fromString("rwx------")
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(ownerDirectory))
        }
        check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "Not a diagnostic directory: $directory" }
        check(Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS) == ownerDirectory) {
            "Diagnostic directory must have mode 0700: $directory"
        }
        val path = directory.resolve(name)
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) >= 4 * 1024 * 1024) {
            Files.move(path, directory.resolve("$name.previous"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        }
        Files.writeString(path, line, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
    }

    override fun close() {
        lane.shutdown()
        if (!lane.awaitTermination(1, TimeUnit.SECONDS)) lane.shutdownNow()
    }
}
