package io.github.stream29.kodex.env.protocol

private val ForbiddenQuerySecretKeys: Set<String> = setOf(
    "token",
    "access_token",
    "auth_token",
    "device_token",
    "bearer",
    "api_key",
    "secret",
    "password",
)

public actual fun normalizePathForPlatform(path: String, platform: OsPlatform): String {
    require(path.isNotBlank()) { "Path must not be blank" }
    require('\u0000' !in path) { "Path must not contain NUL characters" }
    return when (platform) {
        OsPlatform.Linux, OsPlatform.Macos -> normalizePosixPath(path)
        OsPlatform.Windows -> normalizeWindowsPath(path)
    }
}

public actual fun validateRemoteBackendUrl(url: String, allowInsecureLoopback: Boolean): Unit {
    require(url.isNotBlank()) { "Remote backend URL must not be blank" }
    require(url.none { ch -> ch.isWhitespace() || ch.code < 0x20 || ch.code == 0x7F }) {
        "Remote backend URL must not contain whitespace or control characters"
    }

    val base = url.substringBefore('?').substringBefore('#')
    validateBackendEndpoint(base, allowInsecureLoopback)
    rejectSecretParamsInRemainder(url.substring(base.length))
}

public actual fun validateBackendEndpoint(
    rawUrl: String,
    allowInsecureLoopback: Boolean,
    stripAgentConnectSuffix: Boolean,
): NormalizedBackendEndpoint {
    val endpoint = parseNormalizedBackendEndpoint(rawUrl, stripAgentConnectSuffix)
    if (!endpoint.isSecure) {
        require(endpoint.host == "localhost" || endpoint.host == "127.0.0.1" || endpoint.host == "[::1]") {
            "Plain HTTP and WS are forbidden for non-loopback backends."
        }
        require(allowInsecureLoopback) {
            "Plain loopback connections require explicit development consent. Use HTTPS or WSS."
        }
    }
    return endpoint
}

private fun normalizePosixPath(path: String): String {
    val isAbsolute = path.startsWith("/")
    val segments = mutableListOf<String>()
    for (segment in path.split('/')) when (segment) {
        "", "." -> Unit
        ".." -> if (segments.isNotEmpty() && segments.last() != "..") segments.removeAt(segments.lastIndex)
                else if (!isAbsolute) segments.add(segment)
        else -> segments.add(segment)
    }
    return when {
        isAbsolute -> if (segments.isEmpty()) "/" else "/${segments.joinToString("/")}"
        segments.isEmpty() -> "."
        else -> segments.joinToString("/")
    }
}

private fun normalizeWindowsPath(path: String): String {
    val converted = path.replace('/', '\\')

    if (converted.startsWith("\\\\")) {
        val rawSegments = converted.substring(2).split('\\').filter { it.isNotEmpty() }
        if (rawSegments.isEmpty()) return "\\\\"
        val rootCount = minOf(2, rawSegments.size)
        val rootSegments = rawSegments.subList(0, rootCount)
        val tailSegments = rawSegments.subList(rootCount, rawSegments.size).filter { it != "." }
        val combined = rootSegments + tailSegments
        return "\\\\${combined.joinToString("\\")}"
    }

    if (converted.length >= 2 && isAsciiLetter(converted[0]) && converted[1] == ':') {
        val drive = "${converted[0].uppercaseChar()}:"
        val rest = converted.substring(2)
        if (rest.startsWith("\\")) {
            val segments = rest.split('\\').filter { it.isNotEmpty() && it != "." }
            return if (segments.isEmpty()) "$drive\\" else "$drive\\${segments.joinToString("\\")}"
        }
        if (rest.isEmpty()) return drive
        val segments = rest.split('\\').filter { it.isNotEmpty() && it != "." }
        return if (segments.isEmpty()) "$drive." else "$drive${segments.joinToString("\\")}"
    }

    if (converted.startsWith("\\")) {
        val segments = converted.split('\\').filter { it.isNotEmpty() && it != "." }
        return if (segments.isEmpty()) "\\" else "\\${segments.joinToString("\\")}"
    }

    val segments = converted.split('\\').filter { it.isNotEmpty() && it != "." }
    return if (segments.isEmpty()) "." else segments.joinToString("\\")
}

private fun isAsciiLetter(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

private fun rejectSecretParamsInRemainder(remainder: String) {
    val queryStart = remainder.indexOf('?')
    if (queryStart != -1) {
        val fragmentStart = remainder.indexOf('#', startIndex = queryStart + 1)
        val query = if (fragmentStart == -1) {
            remainder.substring(queryStart + 1)
        } else {
            remainder.substring(queryStart + 1, fragmentStart)
        }
        rejectSecretKeyValuePairs(query, "query string")
    }
    val fragmentIndex = remainder.indexOf('#')
    if (fragmentIndex != -1) {
        val fragment = remainder.substring(fragmentIndex + 1)
        rejectSecretKeyValuePairs(fragment, "URL fragment")
    }
}

private fun rejectSecretKeyValuePairs(encoded: String, location: String) {
    if (encoded.isEmpty()) return
    for (pair in encoded.split('&')) {
        if (pair.isEmpty()) continue
        val eqIndex = pair.indexOf('=')
        val rawKey = if (eqIndex == -1) pair else pair.substring(0, eqIndex)
        val key = rawKey.lowercase()
        require(key !in ForbiddenQuerySecretKeys) {
            "Remote backend URL must not carry credentials in $location parameter '$rawKey'"
        }
    }
}

public actual fun parseNormalizedBackendEndpoint(
    rawUrl: String,
    stripAgentConnectSuffix: Boolean,
): NormalizedBackendEndpoint {
    val trimmed = rawUrl.trim()
    require(trimmed.isNotEmpty()) { "Backend URL must not be blank." }
    require(trimmed.none { ch -> ch.isWhitespace() || ch.isISOControl() || ch == '?' || ch == '#' || ch == '@' || ch == '\\' }) {
        "Backend URL must not contain query, fragment, credentials, or whitespace."
    }
    val schemeIndex = trimmed.indexOf("://")
    require(schemeIndex > 0) { "Backend URL must include an explicit scheme (https:// or http://)." }
    val rawScheme = trimmed.substring(0, schemeIndex).lowercase()
    val scheme = when (rawScheme) {
        "https", "wss" -> "https"
        "http", "ws" -> "http"
        else -> throw IllegalArgumentException("Unsupported backend URL scheme '$rawScheme'.")
    }
    val remainder = trimmed.substring(schemeIndex + 3)
    require(remainder.isNotEmpty()) { "Backend URL host is empty." }
    val slashIndex = remainder.indexOf('/')
    val authority = if (slashIndex >= 0) remainder.substring(0, slashIndex) else remainder
    val rawPath = if (slashIndex >= 0) remainder.substring(slashIndex) else ""
    require(authority.isNotEmpty()) { "Backend URL host is empty." }

    val defaultPort = if (scheme == "https") 443 else 80
    val (host, port) = if (authority.startsWith("[")) {
        val closeIdx = authority.indexOf(']')
        require(closeIdx > 1) { "Invalid IPv6 host literal in backend URL authority '$authority'." }
        val parsedHost = authority.substring(0, closeIdx + 1).lowercase()
        val trailing = authority.substring(closeIdx + 1)
        val parsedPort = when {
            trailing.isEmpty() -> defaultPort
            trailing.startsWith(":") -> {
                val p = trailing.substring(1).toIntOrNull()
                require(p != null && p in 1..65535) { "Invalid backend URL port." }
                p
            }
            else -> throw IllegalArgumentException("Invalid IPv6 authority '$authority'.")
        }
        parsedHost to parsedPort
    } else {
        val colonIdx = authority.indexOf(':')
        if (colonIdx < 0) {
            authority.lowercase() to defaultPort
        } else {
            require(authority.indexOf(':', colonIdx + 1) < 0) { "Invalid backend URL authority '$authority'." }
            val parsedHost = authority.substring(0, colonIdx).lowercase()
            require(parsedHost.isNotEmpty()) { "Backend URL host is empty." }
            val portText = authority.substring(colonIdx + 1)
            val parsedPort = portText.toIntOrNull()
            require(parsedPort != null && parsedPort in 1..65535 && portText == parsedPort.toString()) {
                "Invalid backend URL port '$portText'."
            }
            parsedHost to parsedPort
        }
    }

    var basePath = rawPath.trimEnd('/')
    if (stripAgentConnectSuffix && basePath.endsWith(AgentConnectWebSocketPath)) {
        basePath = basePath.removeSuffix(AgentConnectWebSocketPath).trimEnd('/')
    }
    return NormalizedBackendEndpoint(
        scheme = scheme,
        host = host,
        port = port,
        basePath = basePath,
    )
}

public actual fun classifyHttpUpgradeStatus(statusCode: Int): HttpUpgradeRejection? = when (statusCode) {
    401 -> HttpUpgradeRejection.Unauthorized
    403 -> HttpUpgradeRejection.Forbidden
    426 -> HttpUpgradeRejection.UpgradeRequired
    else -> null
}

public actual fun classifyHttpUpgradeFailure(
    failure: Throwable,
    statusCodeExtractor: (Throwable) -> Int?,
): HttpUpgradeRejection? {
    var current: Throwable? = failure
    while (current != null) {
        statusCodeExtractor(current)?.let(::classifyHttpUpgradeStatus)?.let { return it }
        val text = current.message.orEmpty()
        when {
            "426" in text && (
                "Upgrade Required" in text ||
                    "status 426" in text ||
                    "code 426" in text ||
                    "received 426" in text ||
                    "was 426" in text
                ) -> return HttpUpgradeRejection.UpgradeRequired
            "401" in text && (
                "Unauthorized" in text ||
                    "status 401" in text ||
                    "code 401" in text ||
                    "received 401" in text ||
                    "was 401" in text
                ) -> return HttpUpgradeRejection.Unauthorized
            "403" in text && (
                "Forbidden" in text ||
                    "status 403" in text ||
                    "code 403" in text ||
                    "received 403" in text ||
                    "was 403" in text
                ) -> return HttpUpgradeRejection.Forbidden
        }
        current = current.cause?.takeIf { it !== current }
    }
    return null
}
