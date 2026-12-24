package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption

/** Whether this select option belongs to the model display scope. */
public fun AcpConfigOption.isAcpModelOption(): Boolean = id == "model" || category == "model"

/**
 * Projects one ACP select option into ordered display choices.
 *
 * Model options merge exact equal values in first-appearance order, keep the first name (falling
 * back to the value, then to a quoted single-line value), fold display line breaks, reserve fixed
 * action labels in their columns, and disambiguate final menu and button text with the shared
 * allocator. Non-model options keep every source row with the existing blank-name fallback.
 * [AcpConfigChoice.value] is always the original option value; names and descriptions are
 * display-only copies.
 *
 * [extraValues] appends out-of-table display values (for example a saved client default) before
 * allocation. [menuText] and [buttonText] map a display label to the final text in that column;
 * [fixedMenuLabels] and [fixedButtonLabels] reserve fixed action labels in those columns without
 * adding them to the returned choices.
 */
public expect fun AcpConfigOption.displayChoices(
    extraValues: List<String> = emptyList(),
    fixedMenuLabels: List<String> = emptyList(),
    fixedButtonLabels: List<String> = emptyList(),
    menuText: (String) -> String = { it },
    buttonText: ((String) -> String)? = null,
): List<AcpConfigChoice>

internal fun foldAcpLineBreaks(text: String): String =
    text.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ')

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

public fun AcpConfigOption.displayValue(value: String): String {
    val display = options.firstOrNull { it.value == value }?.name?.ifBlank { value } ?: value
    return if (isAcpModelOption()) foldAcpLineBreaks(display) else display
}
