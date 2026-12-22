package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpConfigOption

/** Resolve one option without treating another session's cached current value as live state. */
public fun resolveAcpOptionValue(
    option: AcpConfigOption,
    overrides: Map<String, String>,
    defaults: Map<String, String>,
    sessionLastKnown: List<AcpConfigOption>,
    live: List<AcpConfigOption>,
    frozenDefaultModel: String? = null,
): String = overrides[option.id]
    ?: live.firstOrNull { it.id == option.id }?.currentValue
    ?: sessionLastKnown.firstOrNull { it.id == option.id }?.currentValue
    ?: frozenDefaultModel?.takeIf { option.id == "model" }
    ?: defaults[option.id]
    ?: option.currentValue

/** The bridge supplies metadata when attached; otherwise use this session's own snapshot first. */
public fun acpOptionMetadata(
    cached: List<AcpConfigOption>,
    sessionLastKnown: List<AcpConfigOption>,
    live: List<AcpConfigOption>,
): List<AcpConfigOption> = live.ifEmpty { sessionLastKnown.ifEmpty { cached } }

public fun AcpConfigOption.displayValue(value: String): String =
    options.firstOrNull { it.value == value }?.name?.ifBlank { value } ?: value
