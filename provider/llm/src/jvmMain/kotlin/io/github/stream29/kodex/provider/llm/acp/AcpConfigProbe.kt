package io.github.stream29.kodex.provider.llm.acp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.isAgyCommand
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

private val AcpClientConfigLogger = KotlinLogging.logger {}
private const val ProbeTotalTimeoutMs = 25_000L
private const val ProbeCloseSessionTimeoutMs = 2_000L

public actual suspend fun probeAcpConfigOptions(
    scope: CoroutineScope,
    envProvider: AcpEnvironmentBridgeProvider,
    config: AcpClientConfig,
    cwd: String?,
): List<AcpConfigOption> {
    val isAgy = isAgyCommand(config.command)
    return try {
        withTimeoutOrNull(ProbeTotalTimeoutMs) {
            val (_, transport) = envProvider.openTransport(config.environmentId, config.command, config.args)
            AcpV1Bridge(scope, transport).use { bridge ->
                val opened = bridge.newSession(cwd ?: "/tmp")
                val catalogFailure = if (isAgy) {
                    checkAgyCatalogForProbe(config, opened.externalSessionId, bridge.observedConfigOptions(opened.externalSessionId))
                } else {
                    null
                }
                if (catalogFailure != null) {
                    try {
                        val closed = withTimeoutOrNull(ProbeCloseSessionTimeoutMs) {
                            bridge.closeSession(opened.externalSessionId)
                            true
                        }
                        if (closed == null) {
                            AcpClientConfigLogger.debug {
                                "Timed out closing probe ACP session '${opened.externalSessionId}' after empty catalog."
                            }
                            bridge.closeWithCause(urgent = true)
                        }
                    } catch (cancelled: CancellationException) {
                        if (!currentCoroutineContext().isActive) {
                            cancelled.addSuppressed(catalogFailure)
                            throw cancelled
                        }
                        catalogFailure.addSuppressed(cancelled)
                    } catch (cleanup: Throwable) {
                        if (cleanup !== catalogFailure) catalogFailure.addSuppressed(cleanup)
                    }
                    throw catalogFailure
                }
                try {
                    val closed = withTimeoutOrNull(ProbeCloseSessionTimeoutMs) {
                        bridge.closeSession(opened.externalSessionId)
                        true
                    }
                    if (closed == null) {
                        AcpClientConfigLogger.warn {
                            "Timed out closing probe ACP session '${opened.externalSessionId}' after $ProbeCloseSessionTimeoutMs ms; returning observed config options."
                        }
                        bridge.closeWithCause(urgent = true)
                    }
                } catch (cancelled: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw cancelled
                    AcpClientConfigLogger.debug(cancelled) {
                        "Probe closeSession cancelled for '${opened.externalSessionId}'; returning observed config options."
                    }
                } catch (cleanup: Throwable) {
                    AcpClientConfigLogger.debug(cleanup) {
                        "Probe closeSession failed for '${opened.externalSessionId}'; returning observed config options."
                    }
                }
                opened.configOptions
            }
        }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw IllegalStateException(
            "ACP client probe timed out for client '${config.id}' on environment '${config.environmentId}': " +
                formatMcpDiagnostic(timeout).withoutNul(),
            timeout,
        )
    } ?: run {
        currentCoroutineContext().ensureActive()
        error("ACP client probe timed out for client '${config.id}' on environment '${config.environmentId}'.")
    }
}
