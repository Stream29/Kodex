package io.github.stream29.kodex.cli.app

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

public const val KodexBackendUrlEnvironmentVariable: String = "KODEX_BACKEND_URL"
public const val KodexBackendTokenEnvironmentVariable: String = "KODEX_BACKEND_TOKEN"
public const val KodexAuthConfigEnvironmentVariable: String = "KODEX_AUTH_CONFIG"
public const val DefaultAuthConfigFileName: String = "auth.yml"

/** Explicit Cloud Backend connection overrides (`--backend-url` / `--token`). */
public data class CliBackendTarget(
    public val backendUrl: String? = null,
    public val token: String? = null,
) {
    init {
        require(backendUrl != null || token != null)
        if (backendUrl != null) parseCloudBackendUrl(backendUrl)
        if (token != null) validateBackendTokenValue(token)
    }

    override fun toString(): String =
        "CliBackendTarget(backendUrl=$backendUrl, token=${if (token != null) "<redacted>" else "null"})"
}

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
)

/** JSON receipt printed by `kodex config logout`. */
@Serializable
public data class CliConfigLogoutOutput(
    public val status: String,
    public val removed: Boolean,
    @SerialName("config_path") public val configPath: String,
)
