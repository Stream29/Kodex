package io.github.stream29.kodex.clientagent

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.github.stream29.kodex.env.protocol.TerminalMetadataReport
import io.github.stream29.kodex.env.protocol.TerminalMetadataReportSuffix
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.ByteArrayContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private val MetadataTransportLogger = KotlinLogging.logger {}

/** Uses the daemon's non-redirecting client. The reporter owns timeout and retry. */
internal class HttpTerminalMetadataTransport(
    private val httpClient: HttpClient,
    httpBaseUrl: String,
    private val token: String,
) : TerminalMetadataTransport {
    private val prefix = httpBaseUrl.trimEnd('/') + AgentTerminalReportPathPrefix

    override suspend fun report(
        dispatch: TerminalDispatch,
        terminalId: EnvironmentTerminalRef,
        totalByteCount: ULong,
        exitCode: Int?,
    ): TerminalMetadataOutcome {
        val bytes = TerminalMetadataReport(dispatch.dispatchTicket, totalByteCount, exitCode).encode()
            ?: return TerminalMetadataOutcome.Rejected
        return try {
            httpClient.preparePost("$prefix/${terminalId.value}$TerminalMetadataReportSuffix") {
                expectSuccess = false
                header(HttpHeaders.Authorization, "Bearer $token")
                setBody(ByteArrayContent(bytes, ContentType.Application.Json))
            }.execute { response ->
                when (val status = response.status.value) {
                    204 -> TerminalMetadataOutcome.Accepted
                    410 -> TerminalMetadataOutcome.Gone
                    408, 429, in 500..599 -> TerminalMetadataOutcome.Retry
                    404 -> {
                        MetadataTransportLogger.warn {
                            "Terminal metadata report endpoint returned 404 for ${terminalId.value}; stopping metadata reports."
                        }
                        TerminalMetadataOutcome.Rejected
                    }
                    else -> {
                        MetadataTransportLogger.warn {
                            "Terminal metadata report rejected with HTTP $status for ${terminalId.value}; stopping metadata reports."
                        }
                        TerminalMetadataOutcome.Rejected
                    }
                }
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            TerminalMetadataOutcome.Retry
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            TerminalMetadataOutcome.Retry
        }
    }
}
