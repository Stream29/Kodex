package io.github.stream29.kodex.agentstorage.contract

/**
 * Sanitizes a complete, already business-allowlisted text field for A68 context inspection
 * and A73 current-source reads.
 *
 * Applies the fixed sanitization order required before UTF-8 measurement or UTF-16 block slicing:
 * 1. Strips terminal control sequences (CSI/OSC/DCS/SOS/PM/APC/ESC) and C0/DEL/C1 control
 *    characters while preserving readable whitespace (`\t`, `\n`, spaces) and original order/repetition,
 *    and replaces unpaired UTF-16 surrogates with `U+FFFD` without fusing surrogates across stripped
 *    controls.
 * 2. Rejects inline media `data:` URI payloads in place with a safe constant placeholder.
 * 3. Redacts credential diagnostics via `redactMcpDiagnostic` followed by
 *    `protectDiagnosticCredentials` in that exact order.
 *
 * Callers must pass only complete, authorized/allowlisted fields. Performs no authorization checks,
 * logging, business projection, length measurement, or block slicing.
 */
public expect fun sanitizeContextInspectionText(text: String): String
