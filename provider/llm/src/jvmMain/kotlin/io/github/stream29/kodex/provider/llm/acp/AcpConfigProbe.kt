package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.isAgyCommand
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.MaxAcpLocalProbeTimeoutMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

public actual suspend fun probeAcpConfigOptions(
    scope: CoroutineScope,
    envProvider: AcpEnvironmentBridgeProvider,
    config: AcpClientConfig,
    cwd: String?,
): List<AcpConfigOption> {
    val isAgy = isAgyCommand(config.command)
    val outcome = withTimeoutOrNull(MaxAcpLocalProbeTimeoutMillis) {
        envProvider.probe(
            environmentId = config.environmentId,
            command = config.command,
            args = config.args,
            cwd = cwd ?: "/tmp",
            timeoutMs = MaxAcpLocalProbeTimeoutMillis,
        )
    } ?: run {
        currentCoroutineContext().ensureActive()
        error("ACP client probe timed out for client '${config.id}' on environment '${config.environmentId}'.")
    }
    return when (outcome) {
        is AcpLocalProbeOutcome.Succeeded -> {
            if (isAgy) {
                checkAgyCatalogForProbe(config, "probe", outcome.configOptions)?.let { throw it }
            }
            outcome.configOptions
        }
        is AcpLocalProbeOutcome.EmptyAgyCatalog ->
            throw buildEmptyModelCatalogFailure(
                operation = "probe",
                client = config,
                externalSessionId = null,
                catalog = listModels(null),
                retryable = false,
            )
        is AcpLocalProbeOutcome.Failed ->
            throw buildAttachFailure(
                operation = "probe",
                stage = outcome.stage,
                client = config,
                detail = outcome.message,
                retryable = outcome.retryable,
            )
        AcpLocalProbeOutcome.TimedOut ->
            error("ACP client probe timed out for client '${config.id}' on environment '${config.environmentId}'.")
        AcpLocalProbeOutcome.Disconnected ->
            error("ACP client environment '${config.environmentId}' disconnected during probe.")
    }
}
