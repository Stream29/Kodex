@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.contract

import io.github.stream29.kodex.identity.ResourceOwner
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/** Canonical JSON codec for ACP contract models and wire payloads. */
public val AcpContractJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** An operator-managed ACP executable and its last observed session options. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class AcpClientConfig(
    public val id: String,
    public val name: String,
    public val environmentId: String,
    public val environmentName: String = "",
    public val command: String,
    public val args: List<String> = emptyList(),
    public val defaults: Map<String, String> = emptyMap(),
    public val cachedConfigOptions: List<AcpConfigOption> = emptyList(),
    public val online: Boolean = false,
    public val updatedAt: Instant,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val owner: ResourceOwner? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val readOnly: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val candidateOptions: List<AcpConfigOptionCandidate> = emptyList(),
) {
    init {
        require(!(readOnly && cachedConfigOptions.isNotEmpty())) {
            "Read-only ACP client config must not carry cachedConfigOptions."
        }
        require(readOnly || candidateOptions.isEmpty()) {
            "Writable ACP client config must expose cachedConfigOptions rather than candidateOptions."
        }
    }
}

/** Shared identity fields for an ACP selectable choice. */
public interface AcpConfigChoiceMetadata {
    public val value: String
    public val name: String
}

/** Shared dimension metadata for an ACP option without an active value or choice descriptions. */
public interface AcpConfigOptionMetadata {
    public val id: String
    public val name: String
    public val category: String?
    public val type: String
    public val options: List<AcpConfigChoiceMetadata>
}

/** Selectable choice within an [AcpConfigOption]. */
@Serializable
public data class AcpConfigChoice(
    override val value: String,
    override val name: String,
    public val description: String? = null,
) : AcpConfigChoiceMetadata

/** Redacted selectable choice exposed to read-only callers without free-text descriptions. */
@Serializable
public data class AcpConfigChoiceCandidate(
    override val value: String,
    override val name: String,
) : AcpConfigChoiceMetadata

/** Dynamic ACP session config option (e.g. `model`, `thought_level`, `mode`). */
@Serializable
public data class AcpConfigOption(
    override val id: String,
    override val name: String,
    override val category: String? = null,
    override val type: String = "select",
    public val currentValue: String,
    override val options: List<AcpConfigChoice> = emptyList(),
) : AcpConfigOptionMetadata

/** Redacted ACP option dimension and choices exposed without `currentValue` or choice descriptions. */
@Serializable
public data class AcpConfigOptionCandidate(
    override val id: String,
    override val name: String,
    override val category: String? = null,
    override val type: String = "select",
    override val options: List<AcpConfigChoiceCandidate> = emptyList(),
) : AcpConfigOptionMetadata

/** Filters option dimensions hidden for the target client (currently `mode` on `agy`). */
public fun <T : AcpConfigOptionMetadata> filterVisibleAcpOptions(
    options: List<T>,
    isAgy: Boolean,
): List<T> =
    if (isAgy) options.filterNot { it.id == "mode" } else options

/** Strips free-text descriptions from a single choice. */
public fun AcpConfigChoice.toCandidate(): AcpConfigChoiceCandidate =
    AcpConfigChoiceCandidate(value = value, name = name)

/** Strips `currentValue` and choice descriptions from an option dimension. */
public fun AcpConfigOption.toCandidate(): AcpConfigOptionCandidate =
    AcpConfigOptionCandidate(
        id = id,
        name = name,
        category = category,
        type = type,
        options = options.map(AcpConfigChoice::toCandidate),
    )

/** Projects visible selectable options (`type == "select"` with non-empty choices) into candidate metadata. */
public fun projectAcpCandidateOptions(
    options: List<AcpConfigOption>,
    isAgy: Boolean,
): List<AcpConfigOptionCandidate> =
    filterVisibleAcpOptions(options, isAgy)
        .filter { it.type == "select" && it.options.isNotEmpty() }
        .map(AcpConfigOption::toCandidate)

/** Projects this profile into a read-only view retaining only selectable candidate metadata. */
public fun AcpClientConfig.toReadOnlyCandidateView(): AcpClientConfig = copy(
    command = "",
    args = emptyList(),
    defaults = emptyMap(),
    cachedConfigOptions = emptyList(),
    readOnly = true,
    candidateOptions = if (readOnly) {
        candidateOptions
    } else {
        projectAcpCandidateOptions(cachedConfigOptions, isAgyCommand(command))
    },
)

/** Reads selectable option candidates from whichever single list this profile carries. */
public fun AcpClientConfig.optionCandidates(): List<AcpConfigOptionCandidate> =
    if (readOnly) {
        candidateOptions
    } else {
        projectAcpCandidateOptions(cachedConfigOptions, isAgyCommand(command))
    }

/** Context window usage snapshot reported by ACP `usage_update` or turn result. */
@Serializable
public data class AcpContextUsage(
    public val used: Long,
    public val size: Long,
) {
    init {
        require(used >= 0L) { "used must be >= 0, got $used." }
        require(size >= 0L) { "size must be >= 0, got $size." }
    }

    /** Normalizes `size == 0` to `null` per the unified usage invariant. */
    public fun normalizedContextWindowTokens(): Long? = size.takeIf { it > 0L }
}

/** An environment that can be selected when registering an ACP client. */
@Serializable
public data class AcpEnvironmentSummary(
    public val environmentName: String,
    public val online: Boolean,
)
