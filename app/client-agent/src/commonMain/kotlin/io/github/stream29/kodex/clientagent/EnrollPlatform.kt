package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateHandoffFlag
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.io.files.Path

internal expect fun resolveEnrollExecutablePath(path: Path, osPlatform: OsPlatform): Path

/**
 * Adapts a pre-validated Windows `schtasks.exe /TR` action for the active platform runtime.
 * Returns `null` when the runtime quoting mode cannot be proven compatible.
 */
internal expect fun encodeWindowsSchtasksTrArgument(action: String): String?

internal sealed interface WindowsTaskActionValidation {
    data class Valid(val action: String, val encodedTrArgument: String) : WindowsTaskActionValidation
    data class Invalid(val reason: String) : WindowsTaskActionValidation
}

private const val WindowsSchtasksTrMaxLength = 261
private val PairedEnvVarExpansion = Regex("%[^%]+%")
private val TaskActionArgPlaceholder = Regex("""\$\(Arg(?:[0-9]|[12][0-9]|3[0-2])\)""", RegexOption.IGNORE_CASE)

internal fun validateWindowsTaskAction(
    kodexBin: Path,
    configPath: Path,
): WindowsTaskActionValidation {
    val exe = kodexBin.toString()
    val cfg = configPath.toString()
    for ((label, value) in listOf("executable path" to exe, "config path" to cfg)) {
        if (value.isBlank()) return WindowsTaskActionValidation.Invalid("$label is blank")
        if (value.any { it.isISOControl() || it == '\u0000' || it == '\u007F' }) {
            return WindowsTaskActionValidation.Invalid("$label contains control characters")
        }
        if ('"' in value) return WindowsTaskActionValidation.Invalid("$label contains double quotes")
        if (value.endsWith('\\')) return WindowsTaskActionValidation.Invalid("$label ends with a backslash")
        if (PairedEnvVarExpansion.containsMatchIn(value)) {
            return WindowsTaskActionValidation.Invalid("$label contains a percent-delimited expansion expression")
        }
        if (TaskActionArgPlaceholder.containsMatchIn(value)) {
            return WindowsTaskActionValidation.Invalid("$label contains a task argument placeholder")
        }
    }
    val action = "\"$exe\" daemon run --config \"$cfg\" $DaemonAutoUpdateHandoffFlag"
    if (action.length > WindowsSchtasksTrMaxLength) {
        return WindowsTaskActionValidation.Invalid(
            "action exceeds the $WindowsSchtasksTrMaxLength-character schtasks /TR limit",
        )
    }
    val encoded = encodeWindowsSchtasksTrArgument(action)
        ?: return WindowsTaskActionValidation.Invalid(
            "JVM jdk.lang.Process.allowAmbiguousCommands setting is not recognized",
        )
    return WindowsTaskActionValidation.Valid(action = action, encodedTrArgument = encoded)
}
