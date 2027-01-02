package io.github.stream29.kodex.frontend.webshell

@JsName("URL")
private external class JsUrl(url: String, base: String = definedExternally) {
    val href: String
    val origin: String
    val protocol: String
    val hostname: String
    val port: String
    val pathname: String
    val search: String
    val hash: String
}

private val hostLabelRegex = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
private const val URI_UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()"

private fun parseUrlOrNull(url: String, base: String? = null): JsUrl? = try {
    if (base == null) JsUrl(url) else JsUrl(url, base)
} catch (_: Throwable) {
    null
}

public actual fun encodeUriComponentUtf8(value: String): String = buildString(value.length) {
    val bytes = value.encodeToByteArray()
    for (b in bytes) {
        val code = b.toInt() and 0xFF
        val ch = Char(code)
        if (code < 0x80 && ch in URI_UNRESERVED) {
            append(ch)
        } else {
            append('%')
            append(code.toString(16).uppercase().padStart(2, '0'))
        }
    }
}

public actual fun normalizeScopeHref(rawHref: String): String? {
    val u = parseUrlOrNull("./", rawHref) ?: return null
    if (u.protocol != "http:" && u.protocol != "https:") return null
    if (u.origin == "null" || u.search.isNotEmpty() || u.hash.isNotEmpty()) return null
    return u.href
}

public actual fun normalizeBaseUrl(rawHref: String): String? {
    val scope = normalizeScopeHref(rawHref) ?: return null
    return scope.trimEnd('/')
}

public actual fun shellCacheNames(scopePathname: String): ShellCacheNames {
    val encoded = encodeUriComponentUtf8(scopePathname)
    return ShellCacheNames(
        objects = "kodex-shell-v$SHELL_SCHEMA_VERSION-obj:$encoded",
        meta = "kodex-shell-v$SHELL_SCHEMA_VERSION-meta:$encoded",
    )
}

public actual fun isUrlInScope(candidateUrl: String, scopeHref: String): Boolean {
    val scope = parseUrlOrNull(scopeHref) ?: return false
    val candidate = parseUrlOrNull(candidateUrl) ?: return false
    return candidate.origin == scope.origin && candidate.href.startsWith(scope.href)
}

public actual fun canonicalAssetUrl(relativeUrl: String, scopeHref: String): String? {
    if (relativeUrl.isEmpty()) return null
    val scope = parseUrlOrNull(scopeHref) ?: return null
    val resolved = parseUrlOrNull(relativeUrl, scope.href) ?: return null
    if (resolved.origin != scope.origin || !resolved.href.startsWith(scope.href)) return null
    return resolved.href
}

public actual fun canonicalStaticOrigin(value: String?): String? {
    if (value.isNullOrEmpty()) return null
    val u = parseUrlOrNull(value) ?: return null
    val host = u.hostname
    val validHost = host.startsWith('[') || (host.length <= 253 && host.split('.').all(hostLabelRegex::matches))
    return if (validHost && u.protocol == "https:" && u.origin == value && u.port != "0") value else null
}

public actual fun mimeMatches(contentTypeHeader: String?, expectedMime: String): Boolean {
    val actual = contentTypeHeader?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    val expected = expectedMime.lowercase()
    if (actual.isEmpty()) return false
    if (actual == expected) return true
    if (expected == "text/javascript" && actual == "application/javascript") return true
    if (expected == "font/ttf" && (actual == "application/font-sfnt" || actual == "application/x-font-ttf")) return true
    return false
}

public actual fun shouldInterceptNavigationPath(requestUrl: String, scopeHref: String): Boolean {
    val scope = parseUrlOrNull(scopeHref) ?: return false
    val req = parseUrlOrNull(requestUrl) ?: return false
    if (req.origin != scope.origin || !req.href.startsWith(scope.href)) return false
    if (req.search.isNotEmpty()) return false
    val relPath = req.pathname.removePrefix(scope.pathname)
    return relPath.isEmpty() || relPath == "index.html"
}
