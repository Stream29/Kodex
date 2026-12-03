package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.backend.BackendBusinessProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val CloudSessionPath: String = "/api/v1/auth/session"
internal const val CloudLoginPath: String = "/api/v1/auth/login"
internal const val CloudLogoutPath: String = "/api/v1/auth/logout"
internal const val CloudRpcPath: String = "/rpc/v1"
internal const val CloudResponseMaxBytes: Int = 65_536

internal const val CloudSessionRejectedMessage: String =
    "Cloud session is no longer valid. Sign in again."
internal const val CloudProtocolMismatchMessage: String =
    "Cloud backend business protocol is incompatible."

private val PortPattern = Regex("[1-9][0-9]{0,4}")
private val Ipv6AuthorityPattern = Regex("""^\[([0-9A-Fa-f:]+)\](?::([1-9][0-9]{0,4}))?$""")

internal fun canonicalCloudOrigin(origin: String): String {
    val scheme = when {
        origin.startsWith("https://") -> "https://"
        origin.startsWith("http://") -> "http://"
        else -> throw IllegalArgumentException("Cloud origin must use http:// or https://.")
    }
    val authority = origin.removePrefix(scheme)
    require(authority.isNotEmpty()) { "Cloud origin host is empty." }
    require(authority.none { it <= ' ' || it == '/' || it == '?' || it == '#' || it == '@' || it == '\\' }) {
        "Cloud origin must not contain path, query, fragment, credentials, or whitespace."
    }
    if (authority.startsWith("[")) {
        val match = requireNotNull(Ipv6AuthorityPattern.matchEntire(authority)) {
            "Invalid IPv6 cloud origin authority."
        }
        val portText = match.groupValues[2]
        if (portText.isNotEmpty()) {
            val port = requireNotNull(portText.toIntOrNull()) { "Invalid cloud origin port." }
            require(port in 1..65535) { "Invalid cloud origin port." }
        }
    } else {
        val colonIndex = authority.indexOf(':')
        if (colonIndex >= 0) {
            require(authority.indexOf(':', colonIndex + 1) < 0) { "Invalid cloud origin authority." }
            val host = authority.substring(0, colonIndex)
            val portText = authority.substring(colonIndex + 1)
            require(host.isNotEmpty()) { "Cloud origin host is empty." }
            require(PortPattern.matches(portText)) { "Invalid cloud origin port." }
            val port = requireNotNull(portText.toIntOrNull()) { "Invalid cloud origin port." }
            require(port in 1..65535) { "Invalid cloud origin port." }
        }
    }
    return origin
}

internal fun validateCloudBusinessProtocol(protocol: String) {
    require(protocol == BackendBusinessProtocol) { CloudProtocolMismatchMessage }
}

internal fun cloudWebSocketUrl(origin: String, protocol: String = BackendBusinessProtocol): String {
    val validatedOrigin = canonicalCloudOrigin(origin)
    validateCloudBusinessProtocol(protocol)
    val wsOrigin = when {
        validatedOrigin.startsWith("https://") -> "wss://" + validatedOrigin.removePrefix("https://")
        validatedOrigin.startsWith("http://") -> "ws://" + validatedOrigin.removePrefix("http://")
        else -> throw IllegalArgumentException("Cloud origin must use http:// or https://.")
    }
    return "$wsOrigin$CloudRpcPath?protocol=$protocol"
}

internal fun cloudBackendUrlForOnboarding(origin: String, session: CloudSessionStatus): String? =
    if (session.hostManagedAuth) session.backendUrl else origin

internal fun parseCloudSessionStatus(text: String): CloudSessionStatus {
    check(text.encodeToByteArray().size <= CloudResponseMaxBytes) { "Cloud session response is too large." }
    val root = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: error("Invalid cloud session response.")

    val authenticatedElement = root["authenticated"] as? JsonPrimitive
        ?: error("Invalid cloud session response: missing 'authenticated'.")
    val authenticated = authenticatedElement.takeUnless { it.isString }?.booleanOrNull
        ?: error("Invalid cloud session response: 'authenticated' must be a boolean.")

    val protocolElement = root["business_protocol"] as? JsonPrimitive
        ?: error("Invalid cloud session response: missing 'business_protocol'.")
    val businessProtocol = protocolElement.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        ?: error("Invalid cloud session response: 'business_protocol' must be a non-empty string.")

    val tokenLabel = parseOptionalString(root, "token_label")
    val hostManagedAuth = parseOptionalBoolean(root, "hostManagedAuth")
    val backendUrl = if (hostManagedAuth) {
        (root["backend_url"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::publicBackendBaseUrl)
    } else {
        null
    }

    return CloudSessionStatus(
        authenticated = authenticated,
        businessProtocol = businessProtocol,
        tokenLabel = tokenLabel,
        hostManagedAuth = hostManagedAuth,
        backendUrl = backendUrl,
    )
}

private fun publicBackendBaseUrl(value: String): String? {
    if (value.any { it <= ' ' || it == '\u007f' || it in "?#@\\" }) return null
    val authorityEnd = value.indexOf('/', startIndex = value.indexOf("://") + 3)
    val origin = if (authorityEnd < 0) value else value.substring(0, authorityEnd)
    return runCatching { canonicalCloudOrigin(origin) }.getOrNull()?.let { value }
}

internal data class CloudErrorDetails(
    val message: String?,
    val hostManagedAuth: Boolean,
)

internal fun parseCloudErrorDetails(text: String): CloudErrorDetails {
    if (text.isBlank()) return CloudErrorDetails(message = null, hostManagedAuth = false)
    val root = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: Exception) {
        return CloudErrorDetails(message = null, hostManagedAuth = false)
    } ?: return CloudErrorDetails(message = null, hostManagedAuth = false)
    val errorElement = root["error"] as? JsonPrimitive
    val message = errorElement?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    val hostManagedAuth = try {
        parseOptionalBoolean(root, "hostManagedAuth")
    } catch (_: Exception) {
        false
    }
    return CloudErrorDetails(message = message, hostManagedAuth = hostManagedAuth)
}

internal fun parseCloudErrorMessage(text: String): String? = parseCloudErrorDetails(text).message

internal fun encodeCloudLoginRequest(token: String): String =
    buildJsonObject { put("token", token) }.toString()

private fun parseOptionalString(root: JsonObject, key: String): String? {
    val element = root[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive
        ?: error("Invalid cloud session response: '$key' must be a string or null.")
    if (!primitive.isString) error("Invalid cloud session response: '$key' must be a string or null.")
    return primitive.content
}

private fun parseOptionalBoolean(root: JsonObject, key: String): Boolean {
    val element = root[key] ?: return false
    if (element is JsonNull) return false
    val primitive = element as? JsonPrimitive
        ?: error("Invalid cloud session response: '$key' must be a boolean.")
    return primitive.takeUnless { it.isString }?.booleanOrNull
        ?: error("Invalid cloud session response: '$key' must be a boolean.")
}
