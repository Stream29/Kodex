package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.github.stream29.kodex.env.protocol.DefaultTerminalReportChunkBytes
import io.github.stream29.kodex.env.protocol.DefaultTerminalReportHeartbeatMillis
import io.github.stream29.kodex.env.protocol.MaxTerminalReportDecodedBytes
import io.github.stream29.kodex.env.protocol.TerminalReportConflictResponse
import io.github.stream29.kodex.env.protocol.TerminalReportExitCodeHeader
import io.github.stream29.kodex.env.protocol.TerminalReportOffsetHeader
import io.github.stream29.kodex.env.protocol.TerminalReportResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlockIfBeneficialSuspending
import io.ktor.client.HttpClient
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private val ReporterLogger = KotlinLogging.logger {}
private val TerminalReportDecodeJson = Json { ignoreUnknownKeys = true }

private const val ReportRequestTimeoutMillis: Long = 15_000L
private const val InitialRetryDelayMillis: Long = 200L
private const val MaxRetryDelayMillis: Long = 5_000L

internal class TerminalReportPacket(
    val offset: ULong,
    val bytes: ByteArray,
    val exitCode: Int? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TerminalReportPacket) return false
        return offset == other.offset && exitCode == other.exitCode && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = offset.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + (exitCode ?: 0)
        return result
    }

    override fun toString(): String =
        "TerminalReportPacket(offset=$offset, byteCount=${bytes.size}, exitCode=$exitCode)"
}

internal sealed interface TerminalReportOutcome {
    data class Accepted(val acceptedOffset: ULong, val leaseSeconds: Long) : TerminalReportOutcome
    data class Conflict(val expectedOffset: ULong) : TerminalReportOutcome
    data object Gone : TerminalReportOutcome
    data class Forbidden(val message: String) : TerminalReportOutcome
    data class Rejected(
        val status: Int,
        val message: String = "Terminal report rejected with HTTP $status",
    ) : TerminalReportOutcome
    data class TransientError(val message: String) : TerminalReportOutcome
}

internal fun interface TerminalReportTransport {
    suspend fun report(
        terminalId: EnvironmentTerminalRef,
        packet: TerminalReportPacket,
    ): TerminalReportOutcome
}

internal class HttpTerminalReportTransport(
    private val httpClient: HttpClient,
    private val httpBaseUrl: String,
    private val token: String,
    private val requestTimeoutMillis: Long = ReportRequestTimeoutMillis,
) : TerminalReportTransport {
    private val normalizedBase = httpBaseUrl.trimEnd('/')

    override suspend fun report(
        terminalId: EnvironmentTerminalRef,
        packet: TerminalReportPacket,
    ): TerminalReportOutcome {
        val url = "$normalizedBase$AgentTerminalReportPathPrefix/${terminalId.value}/report"
        val encoded = compressBlockIfBeneficialSuspending(
            input = packet.bytes,
            format = ZlibFormat.Gzip,
        )
        val bodyContent = ByteArrayContent(
            bytes = encoded.bytes,
            contentType = ContentType.Application.OctetStream,
        )
        val response: HttpResponse = try {
            withTimeout(requestTimeoutMillis) {
                httpClient.post(url) {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    header(TerminalReportOffsetHeader, packet.offset.toString())
                    packet.exitCode?.let { code ->
                        header(TerminalReportExitCodeHeader, code.toString())
                    }
                    if (encoded.compressed) {
                        header(HttpHeaders.ContentEncoding, "gzip")
                    }
                    setBody(bodyContent)
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            return TerminalReportOutcome.TransientError(
                "Terminal report timed out after ${requestTimeoutMillis}ms for ${terminalId.value}",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (responseFailure: ResponseException) {
            return classifyResponse(responseFailure.response)
        } catch (failure: Exception) {
            return TerminalReportOutcome.TransientError(failure.safeClientAgentCause(listOf(token)))
        }
        return classifyResponse(response)
    }

    internal suspend fun classifyResponse(response: HttpResponse): TerminalReportOutcome {
        val bodyText = try {
            response.bodyAsText()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ""
        }
        return when (response.status) {
            HttpStatusCode.OK -> try {
                val parsed = TerminalReportDecodeJson.decodeFromString(TerminalReportResponse.serializer(), bodyText)
                TerminalReportOutcome.Accepted(parsed.acceptedOffset, parsed.leaseSeconds)
            } catch (failure: Exception) {
                TerminalReportOutcome.TransientError(
                    "Invalid 200 terminal report response: ${failure.safeClientAgentCause(listOf(token))}",
                )
            }

            HttpStatusCode.Conflict -> try {
                val parsed = TerminalReportDecodeJson.decodeFromString(
                    TerminalReportConflictResponse.serializer(),
                    bodyText,
                )
                TerminalReportOutcome.Conflict(parsed.expectedOffset)
            } catch (failure: Exception) {
                TerminalReportOutcome.TransientError(
                    "Invalid 409 terminal report response: ${failure.safeClientAgentCause(listOf(token))}",
                )
            }

            HttpStatusCode.Gone -> TerminalReportOutcome.Gone

            HttpStatusCode.Unauthorized,
            HttpStatusCode.Forbidden,
            -> TerminalReportOutcome.Forbidden(
                "Terminal report rejected with HTTP ${response.status.value}",
            )

            HttpStatusCode.BadRequest,
            HttpStatusCode.PayloadTooLarge,
            HttpStatusCode.UnsupportedMediaType,
            -> TerminalReportOutcome.Rejected(response.status.value)

            else -> TerminalReportOutcome.TransientError(
                "Terminal report failed with HTTP ${response.status.value}",
            )
        }
    }
}

private sealed interface SendPacketResult {
    data class Accepted(val acceptedOffset: ULong) : SendPacketResult
    data class Conflict(val expectedOffset: ULong) : SendPacketResult
    data object RetryLoop : SendPacketResult
    data object Stop : SendPacketResult
}

private enum class DrainStatus {
    Drained,
    CompletedWithExit,
    Stop,
}

/**
 * Single-terminal ordered HTTP report loop.
 *
 * Streams raw output snapshots of up to [chunkBytes] uncompressed bytes in strict sequential
 * order, sends 0-byte idle heartbeats every [heartbeatMillis] while running, retries transient
 * network/5xx errors with exponential backoff reusing the same packet so short disconnects
 * never drop output, stops immediately without killing the process on 400/413/415 rejections,
 * kills the process tree via [onGone] upon `410 Gone`, and flushes all remaining output
 * before reporting the final exit code.
 */
internal suspend fun runTerminalReportLoop(
    terminalId: EnvironmentTerminalRef,
    process: ProcessSession,
    transport: TerminalReportTransport,
    isKilled: () -> Boolean,
    onGone: suspend () -> Unit,
    chunkBytes: UInt = DefaultTerminalReportChunkBytes.toUInt(),
    heartbeatMillis: Long = DefaultTerminalReportHeartbeatMillis,
    initialRetryDelayMillis: Long = InitialRetryDelayMillis,
    maxRetryDelayMillis: Long = MaxRetryDelayMillis,
) {
    require(chunkBytes in 1u..MaxTerminalReportDecodedBytes.toUInt()) {
        "chunkBytes must be in 1..$MaxTerminalReportDecodedBytes: $chunkBytes"
    }
    var confirmedOffset = 0uL
    var lastSentMark = TimeSource.Monotonic.markNow()

    suspend fun sendPacket(
        offset: ULong,
        bytes: ByteArray,
        exitCode: Int?,
        abortOnProcessExit: Boolean = false,
    ): SendPacketResult {
        val packet = TerminalReportPacket(
            offset = offset,
            bytes = bytes,
            exitCode = exitCode,
        )
        var backoffMillis = initialRetryDelayMillis
        var loggedFailure = false
        while (!isKilled()) {
            when (val outcome = transport.report(terminalId, packet)) {
                is TerminalReportOutcome.Accepted -> {
                    lastSentMark = TimeSource.Monotonic.markNow()
                    return SendPacketResult.Accepted(outcome.acceptedOffset)
                }

                is TerminalReportOutcome.Conflict -> {
                    lastSentMark = TimeSource.Monotonic.markNow()
                    return SendPacketResult.Conflict(outcome.expectedOffset)
                }

                TerminalReportOutcome.Gone -> {
                    // Let onGone register POSIX termination before backpressure is released;
                    // the finally block still releases backpressure when the loop returns.
                    onGone()
                    return SendPacketResult.Stop
                }

                is TerminalReportOutcome.Forbidden -> {
                    ReporterLogger.warn {
                        "Stopping HTTP reporting for terminal ${terminalId.value}: ${outcome.message}"
                    }
                    return SendPacketResult.Stop
                }

                is TerminalReportOutcome.Rejected -> {
                    ReporterLogger.warn {
                        "Stopping HTTP reporting for terminal ${terminalId.value} at offset $offset: " +
                            outcome.message.redactClientAgentCredentials()
                    }
                    return SendPacketResult.Stop
                }

                is TerminalReportOutcome.TransientError -> {
                    if (!loggedFailure) {
                        ReporterLogger.warn {
                            "Transient HTTP report failure for terminal ${terminalId.value} at offset $offset: ${outcome.message}"
                        }
                        loggedFailure = true
                    }
                    if (abortOnProcessExit && process.exitCode.isCompleted) {
                        return SendPacketResult.RetryLoop
                    }
                    delay(backoffMillis.milliseconds)
                    backoffMillis = (backoffMillis * 2L).coerceAtMost(maxRetryDelayMillis)
                    if (abortOnProcessExit && process.exitCode.isCompleted) {
                        return SendPacketResult.RetryLoop
                    }
                }
            }
        }
        return SendPacketResult.Stop
    }

    suspend fun acceptAck(packetEnd: ULong, acceptedOffset: ULong): Boolean {
        if (acceptedOffset < packetEnd) {
            ReporterLogger.warn {
                "Stopping HTTP reporting for terminal ${terminalId.value}: backend acceptedOffset=$acceptedOffset " +
                    "is behind packetEnd=$packetEnd (totalByteCount=${process.stdout.totalByteCount.value})."
            }
            return false
        }
        val acknowledged = try {
            process.stdout.acknowledgeOutput(acceptedOffset)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ReporterLogger.warn {
                "Stopping HTTP reporting for terminal ${terminalId.value}: could not acknowledge output up to " +
                    "acceptedOffset=$acceptedOffset (packetEnd=$packetEnd, totalByteCount=${process.stdout.totalByteCount.value}): " +
                    failure.safeClientAgentCause()
            }
            return false
        }
        if (!acknowledged) {
            ReporterLogger.warn {
                "Stopping HTTP reporting for terminal ${terminalId.value}: backend acceptedOffset=$acceptedOffset " +
                    "exceeds local totalByteCount=${process.stdout.totalByteCount.value} (packetEnd=$packetEnd)."
            }
            return false
        }
        confirmedOffset = acceptedOffset
        return true
    }

    suspend fun reconcileConflict(sentOffset: ULong, expectedOffset: ULong): Boolean {
        if (expectedOffset >= sentOffset) {
            ReporterLogger.warn {
                "Stopping HTTP reporting for terminal ${terminalId.value}: invalid 409 Conflict " +
                    "expectedOffset=$expectedOffset is not behind sentOffset=$sentOffset " +
                    "(totalByteCount=${process.stdout.totalByteCount.value})."
            }
            return false
        }
        val rewound = try {
            process.stdout.tryRewindAcknowledgedOutput(expectedOffset)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ReporterLogger.warn {
                "Stopping HTTP reporting for terminal ${terminalId.value}: could not rewind output buffer to " +
                    "expectedOffset=$expectedOffset (sentOffset=$sentOffset): ${failure.safeClientAgentCause()}"
            }
            return false
        }
        if (!rewound) {
            ReporterLogger.warn {
                "Stopping HTTP reporting for terminal ${terminalId.value}: unrecoverable 409 Conflict gap; " +
                    "expectedOffset=$expectedOffset is outside contiguous retained tail (sentOffset=$sentOffset, " +
                    "totalByteCount=${process.stdout.totalByteCount.value})."
            }
            return false
        }
        confirmedOffset = expectedOffset
        return true
    }

    suspend fun readCompletedExitCode(): Int = try {
        process.exitCode.await()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        ReporterLogger.warn {
            "Could not await exit code for terminal ${terminalId.value}: ${failure.safeClientAgentCause()}"
        }
        1
    }

    suspend fun drainOutput(): DrainStatus {
        while (!isKilled()) {
            // Only a snapshot taken after exit is guaranteed to include the last bytes.
            val exited = process.exitCode.isCompleted
            val slice = try {
                process.stdout.read(offset = confirmedOffset, limit = chunkBytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ReporterLogger.warn {
                    "Stopping HTTP reporting for terminal ${terminalId.value}: could not read stdout at offset " +
                        "$confirmedOffset: ${failure.safeClientAgentCause()}"
                }
                return DrainStatus.Stop
            }
            if (slice.offset != confirmedOffset || slice.omittedByteCount > 0uL) {
                ReporterLogger.warn {
                    "Stopping HTTP reporting for terminal ${terminalId.value}: non-contiguous stdout slice at " +
                        "confirmedOffset=$confirmedOffset (slice.offset=${slice.offset}, " +
                        "omittedByteCount=${slice.omittedByteCount}, totalByteCount=${slice.totalByteCount})."
                }
                return DrainStatus.Stop
            }
            if (slice.nextOffset <= confirmedOffset) {
                return DrainStatus.Drained
            }
            val bytes = if (slice.tail.isEmpty()) slice.head else slice.head + slice.tail
            val expectedBytes = slice.nextOffset - confirmedOffset
            if (bytes.size.toULong() != expectedBytes) {
                ReporterLogger.warn {
                    "Stopping HTTP reporting for terminal ${terminalId.value}: raw slice byte length mismatch " +
                        "(bytes=${bytes.size}, expected=$expectedBytes, confirmedOffset=$confirmedOffset, " +
                        "nextOffset=${slice.nextOffset})."
                }
                return DrainStatus.Stop
            }
            val attachExitCode = if (exited && slice.nextOffset >= slice.totalByteCount) {
                readCompletedExitCode()
            } else {
                null
            }
            val sentOffset = confirmedOffset
            when (val result = sendPacket(offset = sentOffset, bytes = bytes, exitCode = attachExitCode)) {
                is SendPacketResult.Accepted -> {
                    if (!acceptAck(packetEnd = slice.nextOffset, acceptedOffset = result.acceptedOffset)) {
                        return DrainStatus.Stop
                    }
                    if (attachExitCode != null) return DrainStatus.CompletedWithExit
                    if (confirmedOffset >= slice.totalByteCount) return DrainStatus.Drained
                }

                is SendPacketResult.Conflict -> {
                    if (!reconcileConflict(sentOffset = sentOffset, expectedOffset = result.expectedOffset)) {
                        return DrainStatus.Stop
                    }
                    continue
                }

                SendPacketResult.RetryLoop -> continue
                SendPacketResult.Stop -> return DrainStatus.Stop
            }
        }
        return DrainStatus.Stop
    }

    try {
        while (!isKilled()) {
            val exitedBeforeDrain = process.exitCode.isCompleted
            when (drainOutput()) {
                DrainStatus.Stop,
                DrainStatus.CompletedWithExit,
                -> return
                DrainStatus.Drained -> Unit
            }

            if (exitedBeforeDrain) {
                val finalExitCode = readCompletedExitCode()
                val sentOffset = confirmedOffset
                when (val res = sendPacket(offset = sentOffset, bytes = ByteArray(0), exitCode = finalExitCode)) {
                    is SendPacketResult.Accepted -> {
                        acceptAck(packetEnd = sentOffset, acceptedOffset = res.acceptedOffset)
                        return
                    }
                    is SendPacketResult.Conflict -> {
                        if (!reconcileConflict(sentOffset = sentOffset, expectedOffset = res.expectedOffset)) {
                            return
                        }
                        continue
                    }
                    SendPacketResult.RetryLoop -> continue
                    SendPacketResult.Stop -> return
                }
            }

            if (process.exitCode.isCompleted) continue
            val elapsedMillis = lastSentMark.elapsedNow().inWholeMilliseconds
            val remainingHeartbeatMillis = (heartbeatMillis - elapsedMillis).coerceAtLeast(0L)
            if (remainingHeartbeatMillis == 0L) {
                val sentOffset = confirmedOffset
                when (
                    val res = sendPacket(
                        offset = sentOffset,
                        bytes = ByteArray(0),
                        exitCode = null,
                        abortOnProcessExit = true,
                    )
                ) {
                    is SendPacketResult.Accepted -> {
                        if (!acceptAck(packetEnd = sentOffset, acceptedOffset = res.acceptedOffset)) {
                            return
                        }
                    }
                    is SendPacketResult.Conflict -> {
                        if (!reconcileConflict(sentOffset = sentOffset, expectedOffset = res.expectedOffset)) {
                            return
                        }
                    }
                    SendPacketResult.RetryLoop -> continue
                    SendPacketResult.Stop -> return
                }
                continue
            }

            val cursorSnapshot = confirmedOffset
            withTimeoutOrNull(remainingHeartbeatMillis.milliseconds) {
                coroutineScope {
                    val exitWaiter = async {
                        try {
                            process.exitCode.await()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Unit
                        }
                    }
                    val outputWaiter = async {
                        process.stdout.totalByteCount.first { it > cursorSnapshot }
                    }
                    try {
                        select<Unit> {
                            exitWaiter.onAwait { }
                            outputWaiter.onAwait { }
                        }
                    } finally {
                        exitWaiter.cancel()
                        outputWaiter.cancel()
                    }
                }
            }
        }
    } finally {
        process.stdout.releaseOutputBackpressure()
    }
}
