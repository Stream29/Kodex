package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.mcp.impl.remoteMcpService
import io.github.stream29.kodex.rpc.server.BackendMcpRuntime

internal fun CloudEnvironmentRuntimeBridge.cloudMcpRuntime(
    tokenStore: PostgresDeviceTokenStore,
    persistence: PostgresUnifiedSettingsPersistence? = null,
): BackendMcpRuntime =
    BackendMcpRuntime(
        createService = { settings, store, refresher ->
            remoteMcpService(settings, store, refresher, this@cloudMcpRuntime.stdio, persistence?.let(::PostgresMcpRefresh))
        },
        isStdioEnvironmentAvailable = tokenStore::isMcpStdioEnvironmentAvailable,
    )
