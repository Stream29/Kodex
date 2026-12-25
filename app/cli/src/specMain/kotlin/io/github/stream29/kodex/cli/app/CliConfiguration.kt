package io.github.stream29.kodex.cli.app

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

public const val KodexBackendUrlEnvironmentVariable: String = "KODEX_BACKEND_URL"
public const val KodexBackendTokenEnvironmentVariable: String = "KODEX_BACKEND_TOKEN"
public const val KodexAuthConfigEnvironmentVariable: String = "KODEX_AUTH_CONFIG"
public const val DefaultAuthConfigFileName: String = "auth.yml"

/** Validates and normalizes a Cloud Backend HTTP(S) base URL. */
public expect fun parseCloudBackendUrl(value: String): String

internal fun validateBackendTokenValue(value: String): String {
    require(value.isNotBlank() && value.none { it <= ' ' || it == '\u007f' }) {
        "Backend token must be non-blank and must not contain whitespace or control characters."
    }
    return value
}

/** JSON receipt printed by `kodex config login`. Never includes the Bearer token. */
@Serializable
public data class CliConfigLoginOutput(
    public val status: String,
    @SerialName("backend_url") public val backendUrl: String,
    @SerialName("config_path") public val configPath: String,
    public val verified: Boolean,
)

/** JSON receipt printed by `kodex config status`. Never includes the Bearer token. */
@Serializable
public data class CliConfigStatusOutput(
    public val configured: Boolean,
    @SerialName("backend_url") public val backendUrl: String? = null,
    public val source: String,
    @SerialName("config_path") public val configPath: String,
    @SerialName("file_present") public val filePresent: Boolean,
    @SerialName("user_id") public val userId: String? = null,
    @SerialName("tenant_id") public val tenantId: String? = null,
    @SerialName("tenant_name") public val tenantName: String? = null,
    public val role: String? = null,
)

/** JSON receipt printed by `kodex config logout`. */
@Serializable
public data class CliConfigLogoutOutput(
    public val status: String,
    public val removed: Boolean,
    @SerialName("config_path") public val configPath: String,
)
