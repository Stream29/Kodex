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
)

/** Selectable choice within an [AcpConfigOption]. */
@Serializable
public data class AcpConfigChoice(
    public val value: String,
    public val name: String,
    public val description: String? = null,
)

/** Dynamic ACP session config option (e.g. `model`, `thought_level`, `mode`). */
@Serializable
public data class AcpConfigOption(
    public val id: String,
    public val name: String,
    public val category: String? = null,
    public val type: String = "select",
    public val currentValue: String,
    public val options: List<AcpConfigChoice> = emptyList(),
)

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
