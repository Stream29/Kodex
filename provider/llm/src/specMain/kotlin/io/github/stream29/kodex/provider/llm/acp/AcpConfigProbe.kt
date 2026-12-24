package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import kotlinx.coroutines.CoroutineScope

/** Probe a temporary session independently of the agent's resident attachment. */
public expect suspend fun probeAcpConfigOptions(
    scope: CoroutineScope,
    envProvider: AcpEnvironmentBridgeProvider,
    config: AcpClientConfig,
    cwd: String?,
): List<AcpConfigOption>
