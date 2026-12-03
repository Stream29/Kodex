package io.github.stream29.kodex.utils.redis

/**
 * TLS configuration for `rediss://` connections.
 *
 * @property caCertificatePath Optional path to a PEM-encoded CA certificate file used to trust the Redis server.
 * @property trustStorePath Optional path to a JKS/PKCS12 truststore file.
 * @property trustStorePassword Optional password for [trustStorePath]. Redacted from [toString].
 * @property verifyPeer Whether to verify server certificates and hostname (`true` by default).
 *   Set to `false` only for local development/testing with untrusted certificates.
 */
public data class RedisTlsConfig(
    public val caCertificatePath: String? = null,
    public val trustStorePath: String? = null,
    public val trustStorePassword: String? = null,
    public val verifyPeer: Boolean = true,
) {
    override fun toString(): String =
        "RedisTlsConfig(caCertificatePath=$caCertificatePath, trustStorePath=$trustStorePath, " +
            "trustStorePassword=${if (trustStorePassword != null) "***" else "null"}, verifyPeer=$verifyPeer)"
}

/**
 * Shared Redis connection configuration supporting `redis://` and TLS `rediss://` URIs.
 *
 * Credentials supplied via [username]/[password] or embedded in [uri] are redacted from [toString].
 */
public data class RedisConnectionConfig(
    public val uri: String,
    public val username: String? = null,
    public val password: String? = null,
    public val tls: RedisTlsConfig = RedisTlsConfig(),
) {
    init {
        require(uri.isNotBlank()) { "Redis URI must not be blank." }
    }

    override fun toString(): String =
        "RedisConnectionConfig(uri=${redactRedisUri(uri)}, " +
            "username=${if (username != null) "***" else "null"}, " +
            "password=${if (password != null) "***" else "null"}, tls=$tls)"
}

/** Redacts userinfo and `password=` query parameters from a Redis connection URI. */
public fun redactRedisUri(uri: String): String {
    val schemeEnd = uri.indexOf("://")
    var sanitized = if (schemeEnd >= 0) {
        val authorityStart = schemeEnd + 3
        val authorityEnd = uri.indexOfAny(charArrayOf('/', '?', '#'), startIndex = authorityStart)
            .let { if (it < 0) uri.length else it }
        val authority = uri.substring(authorityStart, authorityEnd)
        val atIndex = authority.lastIndexOf('@')
        if (atIndex >= 0) {
            uri.substring(0, authorityStart) + "***@" + authority.substring(atIndex + 1) + uri.substring(authorityEnd)
        } else {
            uri
        }
    } else {
        uri
    }
    val queryStart = sanitized.indexOf('?')
    if (queryStart >= 0) {
        val fragmentStart = sanitized.indexOf('#', startIndex = queryStart)
            .let { if (it < 0) sanitized.length else it }
        val query = sanitized.substring(queryStart + 1, fragmentStart)
        val redactedQuery = query.split('&').joinToString("&") { param ->
            val eq = param.indexOf('=')
            if (eq > 0 && param.substring(0, eq).equals("password", ignoreCase = true)) {
                param.substring(0, eq + 1) + "***"
            } else {
                param
            }
        }
        sanitized = sanitized.substring(0, queryStart + 1) + redactedQuery + sanitized.substring(fragmentStart)
    }
    return sanitized
}
