package io.github.stream29.kodex.frontend.webshell

/** Scoped CacheStorage bucket names for objects `O[u]` and metadata `C[r]`. */
public data class ShellCacheNames(
    public val objects: String,
    public val meta: String,
)

public expect fun normalizeScopeHref(rawHref: String): String?
public expect fun normalizeBaseUrl(rawHref: String): String?
public expect fun shellCacheNames(scopePathname: String): ShellCacheNames
public expect fun isUrlInScope(candidateUrl: String, scopeHref: String): Boolean
public expect fun canonicalAssetUrl(relativeUrl: String, scopeHref: String): String?
public expect fun canonicalStaticOrigin(value: String?): String?
public expect fun mimeMatches(contentTypeHeader: String?, expectedMime: String): Boolean
public expect fun shouldInterceptNavigationPath(requestUrl: String, scopeHref: String): Boolean
public expect fun encodeUriComponentUtf8(value: String): String
