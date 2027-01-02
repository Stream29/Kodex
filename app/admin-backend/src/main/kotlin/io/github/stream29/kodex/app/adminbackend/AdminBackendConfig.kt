package io.github.stream29.kodex.app.adminbackend

import io.github.stream29.kodex.admin.contract.AdminRoutes
import io.github.stream29.kodex.agentstorage.postgres.requireCanonicalPostgresAppVersion
import io.github.stream29.kodex.app.backend.persistence.validatePresealConfiguration
import io.github.stream29.kodex.auth.CloudTlsConfig
import io.github.stream29.kodex.auth.TrustedProxyAllowlist
import io.github.stream29.kodex.auth.isLoopbackHost
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import java.io.File

internal object AdminBackendBuildInfo {
    val version: String by lazy {
        val fromResource = AdminBackendBuildInfo::class.java.classLoader
            ?.getResourceAsStream("kodex-admin-version.txt")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText().trim() }
            ?.takeIf(String::isNotEmpty)
            ?: error("Missing compiled version resource 'kodex-admin-version.txt'.")
        requireCanonicalPostgresAppVersion(fromResource, "kodex-admin-version.txt")
    }
}

public data class AdminBackendConfig(
    public val host: String = AdminRoutes.DefaultHost,
    public val port: Int = AdminRoutes.DefaultPort,
    public val tls: CloudTlsConfig? = null,
    public val trustedProxies: List<String> = emptyList(),
    public val insecureHttp: Boolean = false,
    public val publicBaseUrl: String? = null,
    public val staticDir: String? = null,
    public val sessionTtlSeconds: Long = AdminRoutes.DefaultSessionTtlSeconds,
    public val commandAdmissionNamespace: String = "default",
    public val turnKeyPrefix: String = "kodex:turn",
    public val turnLeaseTtlMs: Long = 5_000L,
    public val turnClaimTtlMs: Long = 10_000L,
    public val adminToken: String,
    /** Persistent read-only H3/maintenance pre-seal directive file path (HU39 L50). */
    public val presealFilePath: String? = null,
    /** Writable disk emptyDir path persisting highest pre-seal generation across restarts. */
    public val presealStateFilePath: String? = null,
    /** Optional local JSON status file path written atomically with pre-seal and in-flight join state. */
    public val presealStatusFilePath: String? = null,
    /** Pinned image digest or artifact SHA-256 verified against pre-seal directives (required when pre-seal is set). */
    public val presealImageDigest: String? = null,
    /** Optional one-time trusted bootstrap anchor file path consumed on first clean idle initialization. */
    public val presealBootstrapFilePath: String? = null,
) {
    init {
        require(host.isNotBlank()) { "Bind host must not be blank." }
        require(port in 0..65535) { "Bind port must be in 0..65535: $port" }
        require(sessionTtlSeconds in 60L..86_400L) {
            "sessionTtlSeconds must be between 60 and 86400: $sessionTtlSeconds"
        }
        require(commandAdmissionNamespace.matches(Regex("[A-Za-z0-9_-]{1,64}"))) {
            "Invalid command admission namespace."
        }
        require(turnKeyPrefix.trimEnd(':').isNotBlank()) { "turnKeyPrefix must not be blank." }
        require(adminToken.isNotBlank() && adminToken.length >= MinAdminTokenLength && '\u0000' !in adminToken) {
            "Admin bootstrap token must be at least $MinAdminTokenLength characters without NUL bytes."
        }
        if (publicBaseUrl != null) {
            parseNormalizedBackendEndpoint(publicBaseUrl.trim())
        }
        validatePresealConfiguration(
            directivePath = presealFilePath,
            statePath = presealStateFilePath,
            statusPath = presealStatusFilePath,
            imageDigest = presealImageDigest,
            bootstrapAnchorPath = presealBootstrapFilePath,
        )
    }

    override fun toString(): String =
        "AdminBackendConfig(host=$host, port=$port, tls=${tls != null}, insecureHttp=$insecureHttp, " +
            "trustedProxies=${trustedProxies.size}, sessionTtlSeconds=$sessionTtlSeconds, " +
            "presealConfigured=${presealFilePath != null}, adminToken=<redacted>)"

    public companion object {
        public const val MinAdminTokenLength: Int = 16
        public const val MaxJsonBodyBytes: Int = 16_384
    }
}

internal fun validateAdminTransport(config: AdminBackendConfig): TrustedProxyAllowlist {
    val allowlist = TrustedProxyAllowlist(config.trustedProxies)
    if (config.tls == null && allowlist.isEmpty && !config.insecureHttp) {
        if (!isLoopbackHost(config.host)) {
            throw IllegalArgumentException(
                "Refusing to bind plain HTTP admin backend on non-loopback host '${config.host}' without TLS, " +
                    "--trusted-proxies, or explicit --insecure-http.",
            )
        }
        throw IllegalArgumentException(
            "Plain HTTP admin backend on '${config.host}' requires --tls-cert/--tls-key, --trusted-proxies, or explicit --insecure-http.",
        )
    }
    return allowlist
}

internal fun loadAdminBootstrapToken(
    tokenFile: String?,
    envLookup: (String) -> String?,
): String {
    val filePath = tokenFile?.trim()?.takeIf(String::isNotEmpty)
        ?: envLookup("KODEX_ADMIN_TOKEN_FILE")?.trim()?.takeIf(String::isNotEmpty)
    val raw = when {
        filePath != null -> {
            val file = File(filePath)
            require(file.isFile) { "Admin token file does not exist: $filePath" }
            file.readText(Charsets.UTF_8).trim()
        }
        else -> envLookup("KODEX_ADMIN_TOKEN")?.trim()
            ?: throw IllegalArgumentException(
                "Admin bootstrap token is required via --admin-token-file, KODEX_ADMIN_TOKEN_FILE, or KODEX_ADMIN_TOKEN.",
            )
    }
    require(raw.length >= AdminBackendConfig.MinAdminTokenLength && '\u0000' !in raw && raw.none(Char::isWhitespace)) {
        "Admin bootstrap token must be at least ${AdminBackendConfig.MinAdminTokenLength} non-whitespace characters."
    }
    return raw
}
