package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.github.stream29.kodex.env.protocol.DefaultTerminalReportChunkBytes
import io.github.stream29.kodex.env.protocol.DefaultTerminalReportHeartbeatMillis
import io.github.stream29.kodex.env.protocol.TerminalReportConflictResponse
import io.github.stream29.kodex.env.protocol.TerminalReportExitCodeHeader
import io.github.stream29.kodex.env.protocol.TerminalReportOffsetHeader
import io.github.stream29.kodex.env.protocol.TerminalReportResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.renderedBytes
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
    startupFailureProvider: () -> String?,
    awaitStartupSettled: suspend () -> Unit = {},
    isKilled: () -> Boolean,
    onGone: suspend () -> Unit,
    chunkBytes: UInt = DefaultTerminalReportChunkBytes.toUInt(),
    heartbeatMillis: Long = DefaultTerminalReportHeartbeatMillis,
    initialRetryDelayMillis: Long = InitialRetryDelayMillis,
    maxRetryDelayMillis: Long = MaxRetryDelayMillis,
) {
    var localReadCursor = 0uL
    var remoteOffset = 0uL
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

    fun reconcileConflict(expectedOffset: ULong) {
        remoteOffset = expectedOffset
        localReadCursor = expectedOffset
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

    suspend fun drainOutput(allowFinalExitAttach: Boolean): DrainStatus {
        while (!isKilled()) {
            val slice = try {
                process.stdout.read(offset = localReadCursor, limit = chunkBytes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ReporterLogger.warn {
                    "Could not read stdout at offset $localReadCursor for terminal ${terminalId.value}: " +
                        failure.safeClientAgentCause()
                }
                return DrainStatus.Drained
            }
            if (slice.nextOffset <= localReadCursor) {
                return DrainStatus.Drained
            }
            val bytes = if (slice.omittedByteCount > 0uL) {
                slice.renderedBytes()
            } else if (slice.tail.isEmpty()) {
                slice.head
            } else {
                slice.head + slice.tail
            }
            if (bytes.isEmpty()) {
                localReadCursor = slice.nextOffset
                if (slice.nextOffset >= slice.totalByteCount) return DrainStatus.Drained
                continue
            }
            val attachExitCode = if (
                allowFinalExitAttach &&
                process.exitCode.isCompleted &&
                slice.nextOffset >= slice.totalByteCount
            ) {
                readCompletedExitCode()
            } else {
                null
            }
            when (val result = sendPacket(offset = remoteOffset, bytes = bytes, exitCode = attachExitCode)) {
                is SendPacketResult.Accepted -> {
                    localReadCursor = slice.nextOffset
                    remoteOffset = result.acceptedOffset
                    if (attachExitCode != null) return DrainStatus.CompletedWithExit
                    if (slice.nextOffset >= slice.totalByteCount) return DrainStatus.Drained
                }

                is SendPacketResult.Conflict -> {
                    reconcileConflict(result.expectedOffset)
                    continue
                }

                SendPacketResult.RetryLoop -> continue
                SendPacketResult.Stop -> return DrainStatus.Stop
            }
        }
        return DrainStatus.Stop
    }

    while (!isKilled()) {
        when (drainOutput(allowFinalExitAttach = true)) {
            DrainStatus.Stop,
            DrainStatus.CompletedWithExit,
            -> return
            DrainStatus.Drained -> Unit
        }

        if (process.exitCode.isCompleted) {
            val finalExitCode = readCompletedExitCode()
            withTimeoutOrNull(1_000.milliseconds) { awaitStartupSettled() }
            // Re-drain after exitCode completes to guarantee every buffered stdout byte precedes exit.
            when (drainOutput(allowFinalExitAttach = true)) {
                DrainStatus.Stop,
                DrainStatus.CompletedWithExit,
                -> return
                DrainStatus.Drained -> Unit
            }

            // Preserve pre-start handshake diagnostics even if the shell produced zero stdout (e.g. timeout).
            val startupError = startupFailureProvider()?.takeIf { it.isNotBlank() }
            val finalBytes = if (startupError != null && remoteOffset == 0uL) {
                "[shell startup failed] $startupError\n".encodeToByteArray()
            } else {
                ByteArray(0)
            }
            when (val res = sendPacket(offset = remoteOffset, bytes = finalBytes, exitCode = finalExitCode)) {
                is SendPacketResult.Accepted -> return
                is SendPacketResult.Conflict -> {
                    reconcileConflict(res.expectedOffset)
                    continue
                }
                SendPacketResult.RetryLoop -> continue
                SendPacketResult.Stop -> return
            }
        }

        val elapsedMillis = lastSentMark.elapsedNow().inWholeMilliseconds
        val remainingHeartbeatMillis = (heartbeatMillis - elapsedMillis).coerceAtLeast(0L)
        if (remainingHeartbeatMillis == 0L) {
            when (
                val res = sendPacket(
                    offset = remoteOffset,
                    bytes = ByteArray(0),
                    exitCode = null,
                    abortOnProcessExit = true,
                )
            ) {
                is SendPacketResult.Accepted -> remoteOffset = maxOf(remoteOffset, res.acceptedOffset)
                is SendPacketResult.Conflict -> reconcileConflict(res.expectedOffset)
                SendPacketResult.RetryLoop -> continue
                SendPacketResult.Stop -> return
            }
            continue
        }

        val cursorSnapshot = localReadCursor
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
}
