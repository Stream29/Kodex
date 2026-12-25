package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

/** Returns whether this ACP client and its host workspace environment are both online. */
public fun AcpClientConfig.isWorkspaceOnline(environments: List<EnvironmentDescriptor>): Boolean =
    online && environments.any { it.environmentId.value == environmentId && it.status == EnvironmentStatus.Online }

/** Projects each ACP client with effective online status for its host environment, preserving order and offline entries. */
public fun List<AcpClientConfig>.withWorkspaceOnlineStatus(
    environments: List<EnvironmentDescriptor>,
): List<AcpClientConfig> = map { client ->
    val effectiveOnline = client.isWorkspaceOnline(environments)
    if (client.online == effectiveOnline) client else client.copy(online = effectiveOnline)
}

/** Finds an online ACP client for [environmentId] and [clientConfigId] in an already-projected catalog. */
public fun List<AcpClientConfig>.findOnlineAcpClient(
    environmentId: String,
    clientConfigId: String,
): AcpClientConfig? = firstOrNull {
    it.id == clientConfigId && it.environmentId == environmentId && it.online
}

/** Returns whether an ACP client matching [environmentId] and [clientConfigId] is online on its host environment. */
public fun List<AcpClientConfig>.hasOnlineAcpClient(
    environments: List<EnvironmentDescriptor>,
    environmentId: String,
    clientConfigId: String,
): Boolean = any {
    it.id == clientConfigId && it.environmentId == environmentId && it.isWorkspaceOnline(environments)
}
