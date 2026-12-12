@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpAccountUsageSnapshot
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpQuotaBucket
import io.github.stream29.kodex.acp.contract.AcpQuotaGroup
import io.github.stream29.kodex.acp.contract.AcpQuotaRemaining
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

internal sealed interface AgyUsageParseOutcome {
    data class Parsed(val snapshot: AcpAccountUsageSnapshot) : AgyUsageParseOutcome
    data class NotAuthenticated(val message: String) : AgyUsageParseOutcome
    data class UnsupportedCliVersion(val message: String) : AgyUsageParseOutcome
    data class Failed(val message: String) : AgyUsageParseOutcome
}

internal fun parseAgyUsageShellOutput(
    result: AcpShellCommandResult,
    command: String,
    fetchedAt: Instant,
): AgyUsageParseOutcome {
    if (result.timedOut) return AgyUsageParseOutcome.Failed("Timed out waiting for agy usage.")
    if (result.outputTruncated) return AgyUsageParseOutcome.Failed("agy usage output exceeded the 256 KiB capture limit.")
    if (result.exitCode != 0) {
        val diagnostic = usageDiagnostic(result.output)
        return when {
            authenticationMarkers.any { diagnostic.contains(it, ignoreCase = true) } ->
                AgyUsageParseOutcome.NotAuthenticated(diagnostic)
            oldCliMarkers.any { diagnostic.contains(it, ignoreCase = true) } ||
                (diagnostic.contains("Usage of agy:", ignoreCase = true) &&
                    diagnostic.lineSequence().none { it.trimStart().substringBefore(' ').substringBefore('\t') == "usage" }) ->
                AgyUsageParseOutcome.UnsupportedCliVersion(
                    "Upgrade agy to 1.5.22 or newer to query account usage.\n$diagnostic",
                )
            else -> AgyUsageParseOutcome.Failed("agy usage exited with code ${result.exitCode ?: "unknown"}: $diagnostic")
        }
    }
    return try {
        val envelope = decodeEnvelope(result.output)
        require(envelope.status == null || envelope.status.equals("SUCCESS", ignoreCase = true)) {
            "Expected SUCCESS status, got ${envelope.status}."
        }
        val usage = requireNotNull(envelope.command) { "Missing command in usage JSON." }
        require(usage.name == "usage") { "Expected command.name to be usage." }
        val data = requireNotNull(usage.data) { "Missing command.data." }
        val groups = requireNotNull(data.groups) { "Missing command.data.groups." }
        AgyUsageParseOutcome.Parsed(AcpAccountUsageSnapshot(
            fetchedAt,
            data.description.nonBlank(),
            groups.map(RawGroup::toQuotaGroup),
        ))
    } catch (failure: IllegalArgumentException) {
        AgyUsageParseOutcome.Failed(usageDiagnostic("Could not decode agy usage from '$command': ${failure.message}"))
    }
}

private val authenticationMarkers = listOf(
    "Please sign in to view account usage", "no account quota", "GEMINI_API_KEY",
    "not signed in", "Authentication required",
)
private val oldCliMarkers = listOf(
    "unknown command", "flag provided but not defined: -json", "flags provided but not defined: -json",
)

internal fun usageDiagnostic(text: String): String {
    val diagnostic = redactMcpDiagnostic(text).trim()
    return when {
        diagnostic.isEmpty() -> "No diagnostic output."
        diagnostic.length <= 8192 -> diagnostic
        else -> diagnostic.take(4096) + "\n[diagnostic output omitted]\n" + diagnostic.takeLast(4096)
    }
}

private fun decodeEnvelope(output: String): RawEnvelope = try {
    AcpContractJson.decodeFromString<RawEnvelope>(output.trim())
} catch (failure: IllegalArgumentException) {
    val candidates = output.lineSequence().mapNotNull { line ->
        if (!line.trimStart().startsWith('{')) return@mapNotNull null
        runCatching { AcpContractJson.decodeFromString<RawEnvelope>(line) }.getOrNull()
            ?.takeIf { it.command?.name == "usage" }
    }.take(2).toList()
    when (candidates.size) {
        1 -> candidates.single()
        0 -> throw failure
        else -> throw IllegalArgumentException("Found multiple usage JSON objects in command output.")
    }
}

@Serializable
private data class RawEnvelope(val status: String? = null, val command: RawCommand? = null)

@Serializable
private data class RawCommand(val name: String? = null, val data: RawData? = null)

@Serializable
private data class RawData(val description: String? = null, val groups: List<RawGroup>? = null)

@Serializable
private data class RawGroup(
    val name: String? = null,
    val description: String? = null,
    val buckets: List<RawBucket>? = null,
) {
    fun toQuotaGroup(): AcpQuotaGroup = AcpQuotaGroup(
        requireNotNull(name) { "Missing quota group name." },
        description.nonBlank(),
        requireNotNull(buckets) { "Missing buckets for quota group '$name'." }.map(RawBucket::toQuotaBucket),
    )
}

@Serializable
private data class RawBucket(
    val id: String? = null,
    val name: String? = null,
    val window: String? = null,
    @SerialName("remaining_fraction") val fraction: Double? = null,
    @SerialName("remaining_amount") val amount: Long? = null,
    @SerialName("reset_time") val resetTime: String? = null,
) {
    fun toQuotaBucket(): AcpQuotaBucket {
        require(fraction == null || fraction in -1e-6..(1.0 + 1e-6)) {
            "Invalid remaining_fraction for quota bucket '$id': $fraction."
        }
        require(amount == null || amount >= 0) { "Invalid remaining_amount for quota bucket '$id': $amount." }
        val normalized = fraction?.coerceIn(0.0, 1.0)?.let { if (it == 0.0) 0.0 else it }
        val remaining = when {
            amount != null -> AcpQuotaRemaining.Count(amount, normalized)
            normalized != null -> AcpQuotaRemaining.Fraction(normalized)
            else -> AcpQuotaRemaining.Unavailable
        }
        return AcpQuotaBucket(
            requireNotNull(id) { "Missing quota bucket id." },
            requireNotNull(name) { "Missing name for quota bucket '$id'." },
            window.nonBlank(),
            remaining,
            resetTime.nonBlank()?.let(Instant::parse),
        )
    }
}

private fun String?.nonBlank(): String? = this?.trim()?.takeIf(String::isNotEmpty)
