@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Instant

public fun isAgyCommand(command: String): Boolean =
    command.trim().substringAfterLast('/').substringAfterLast('\\').lowercase() in agyExecutables

private val agyExecutables = setOf("agy", "agy.exe", "agy.cmd", "agy.bat")
private val isolatedProfileFlags = setOf(
    "--app-data-dir", "--app_data_dir", "--gemini-dir", "--gemini_dir",
    "--cli_dir_name", "--cloud_code_endpoint", "--use_stubby_auth",
)

public sealed interface AcpUsageEligibility {
    public data object SupportedAgyCli : AcpUsageEligibility
    public data class Unsupported(public val reason: AcpAccountUsageUnavailableReason) : AcpUsageEligibility
}

public fun classifyAcpUsageEligibility(command: String, args: List<String>): AcpUsageEligibility = when {
    !isAgyCommand(command) -> AcpUsageEligibility.Unsupported(AcpAccountUsageUnavailableReason.UnsupportedClient)
    args.any { it.substringBefore('=') in isolatedProfileFlags } ->
        AcpUsageEligibility.Unsupported(AcpAccountUsageUnavailableReason.UnsupportedProfileArgs)
    else -> AcpUsageEligibility.SupportedAgyCli
}

@Serializable
public sealed interface AcpQuotaRemaining {
    @Serializable
    @SerialName("fraction")
    public data class Fraction(public val remainingFraction: Double) : AcpQuotaRemaining {
        init {
            require(remainingFraction in 0.0..1.0) { "remainingFraction must be finite and in 0.0..1.0." }
        }
    }

    @Serializable
    @SerialName("count")
    public data class Count(
        public val remainingAmount: Long,
        public val remainingFraction: Double? = null,
    ) : AcpQuotaRemaining {
        init {
            require(remainingAmount >= 0) { "remainingAmount must be non-negative." }
            require(remainingFraction == null || remainingFraction in 0.0..1.0) {
                "remainingFraction must be null or finite and in 0.0..1.0."
            }
        }
    }

    @Serializable
    @SerialName("unavailable")
    public data object Unavailable : AcpQuotaRemaining
}

public fun Double.toRemainingPercentRounded(): Int = (this * 100).roundToInt().coerceIn(0, 100)

@Serializable
public data class AcpQuotaBucket(
    public val id: String,
    public val name: String,
    public val window: String? = null,
    public val remaining: AcpQuotaRemaining,
    public val resetsAt: Instant? = null,
) {
    init {
        require(id.isNotBlank()) { "Quota bucket id must not be blank." }
        require(name.isNotBlank()) { "Quota bucket name must not be blank." }
        require(window == null || window.isNotBlank()) { "Quota bucket window must not be blank." }
    }
}

@Serializable
public data class AcpQuotaGroup(
    public val name: String,
    public val description: String? = null,
    public val buckets: List<AcpQuotaBucket>,
) {
    init {
        require(name.isNotBlank()) { "Quota group name must not be blank." }
        require(description == null || description.isNotBlank()) { "Quota group description must not be blank." }
    }
}

@Serializable
public data class AcpAccountUsageSnapshot(
    public val fetchedAt: Instant,
    public val description: String? = null,
    public val groups: List<AcpQuotaGroup>,
) {
    init {
        require(description == null || description.isNotBlank()) { "Usage description must not be blank." }
    }

    public fun isStaleAt(now: Instant, maxAge: Duration): Boolean = now - fetchedAt >= maxAge
}

@Serializable
public enum class AcpAccountUsageUnavailableReason {
    @SerialName("unsupported_client") UnsupportedClient,
    @SerialName("unsupported_profile_args") UnsupportedProfileArgs,
    @SerialName("environment_offline") EnvironmentOffline,
    @SerialName("not_authenticated") NotAuthenticated,
    @SerialName("unsupported_cli_version") UnsupportedCliVersion,
}

@Serializable
public sealed interface AcpAccountUsageState {
    @Serializable
    @SerialName("unavailable")
    public data class Unavailable(
        public val reason: AcpAccountUsageUnavailableReason,
        public val message: String? = null,
        public val previous: AcpAccountUsageSnapshot? = null,
    ) : AcpAccountUsageState {
        init {
            require(message == null || message.isNotBlank()) { "Unavailable message must not be blank." }
            require(previous == null || reason == AcpAccountUsageUnavailableReason.EnvironmentOffline) {
                "Unavailable($reason) must not retain a previous usage snapshot."
            }
        }
    }

    @Serializable
    @SerialName("idle")
    public data object Idle : AcpAccountUsageState

    @Serializable
    @SerialName("loading")
    public data class Loading(public val previous: AcpAccountUsageSnapshot? = null) : AcpAccountUsageState

    @Serializable
    @SerialName("available")
    public data class Available(public val snapshot: AcpAccountUsageSnapshot) : AcpAccountUsageState

    @Serializable
    @SerialName("failed")
    public data class Failed(
        public val message: String,
        public val previous: AcpAccountUsageSnapshot? = null,
    ) : AcpAccountUsageState {
        init {
            require(message.isNotBlank()) { "Failed message must not be blank." }
        }
    }
}

public fun AcpAccountUsageState.snapshotOrNull(): AcpAccountUsageSnapshot? = when (this) {
    is AcpAccountUsageState.Available -> snapshot
    is AcpAccountUsageState.Loading -> previous
    is AcpAccountUsageState.Failed -> previous
    is AcpAccountUsageState.Unavailable -> previous
    AcpAccountUsageState.Idle -> null
}

public fun AcpAccountUsageState.canRefresh(): Boolean = when (this) {
    AcpAccountUsageState.Idle, is AcpAccountUsageState.Available, is AcpAccountUsageState.Failed -> true
    is AcpAccountUsageState.Loading -> false
    is AcpAccountUsageState.Unavailable -> when (reason) {
        AcpAccountUsageUnavailableReason.NotAuthenticated, AcpAccountUsageUnavailableReason.UnsupportedCliVersion -> true
        AcpAccountUsageUnavailableReason.UnsupportedClient, AcpAccountUsageUnavailableReason.UnsupportedProfileArgs,
        AcpAccountUsageUnavailableReason.EnvironmentOffline -> false
    }
}

public fun AcpAccountUsageState.isStaticallyUnsupported(): Boolean =
    this is AcpAccountUsageState.Unavailable &&
        (reason == AcpAccountUsageUnavailableReason.UnsupportedClient ||
            reason == AcpAccountUsageUnavailableReason.UnsupportedProfileArgs)
