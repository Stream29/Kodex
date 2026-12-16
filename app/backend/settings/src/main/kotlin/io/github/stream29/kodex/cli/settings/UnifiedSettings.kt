package io.github.stream29.kodex.cli.settings

import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings

/** Revision zero is reserved for defaults before the first durable write. */
public data class UnifiedSettings(
    public val backend: BackendSettings,
    public val frontend: CliFrontendSettings,
    public val revision: Long = 0L,
)
