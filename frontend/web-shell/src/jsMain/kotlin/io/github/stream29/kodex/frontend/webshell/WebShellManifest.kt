package io.github.stream29.kodex.frontend.webshell

private val hex64Regex = Regex("^[0-9a-f]{64}$")
private const val EMBEDDED_MANIFEST_MARKER = "<script id=\"kodex-shell-manifest\" type=\"application/json\">"
private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

public actual fun isHex64(value: String?): Boolean = value != null && hex64Regex.matches(value)

public actual fun compareUtf8(left: String, right: String): Int {
    val a = left.encodeToByteArray()
    val b = right.encodeToByteArray()
    val n = minOf(a.size, b.size)
    for (i in 0 until n) {
        val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
        if (diff != 0) return diff
    }
    return a.size - b.size
}

public actual fun isSafeRelativeAssetPath(path: String): Boolean {
    if (path.isEmpty() || path.startsWith('/') || path.endsWith('/')) return false
    if ('\\' in path || '?' in path || '#' in path) return false
    return path.split('/').all { seg -> seg.isNotEmpty() && seg != "." && seg != ".." }
}

public actual fun isStartupSwAsset(asset: WebAssetRecord): Boolean = asset.policy == "immutable-sw-startup"

public actual fun isLazySwAsset(asset: WebAssetRecord): Boolean = asset.policy == "immutable-sw-lazy"

public actual fun isSwCacheableAsset(asset: WebAssetRecord): Boolean =
    isStartupSwAsset(asset) || isLazySwAsset(asset)

public actual fun isValidMermaidEngineAsset(asset: WebAssetRecord): Boolean =
    isStartupSwAsset(asset) &&
        asset.role == "mermaid-engine" &&
        asset.path == "kodex-mermaid.js" &&
        asset.mime == "text/javascript" &&
        asset.url == "${asset.path}?h=${asset.sha256}"

public actual fun encodeCanonicalJsonString(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
    append('"')
}

public actual fun encodeCanonicalModel(model: WebShellModel): String = buildString {
    append("{\"schema\":").append(model.schema)
    append(",\"rendererVersion\":").append(encodeCanonicalJsonString(model.rendererVersion))
    append(",\"protocol\":").append(encodeCanonicalJsonString(model.protocol))
    append(",\"assets\":[")
    model.assets.forEachIndexed { index, asset ->
        if (index > 0) append(',')
        append("{\"role\":").append(encodeCanonicalJsonString(asset.role))
        append(",\"path\":").append(encodeCanonicalJsonString(asset.path))
        append(",\"url\":").append(encodeCanonicalJsonString(asset.url))
        append(",\"sha256\":").append(encodeCanonicalJsonString(asset.sha256))
        append(",\"bytes\":").append(asset.bytes)
        append(",\"mime\":").append(encodeCanonicalJsonString(asset.mime))
        append(",\"policy\":").append(encodeCanonicalJsonString(asset.policy))
        append('}')
    }
    append("],\"templateHash\":").append(encodeCanonicalJsonString(model.templateHash))
    append(",\"workerHash\":").append(encodeCanonicalJsonString(model.workerHash))
    append('}')
}

public actual fun validateManifestStructure(
    release: String?,
    indexSha256: String?,
    model: WebShellModel?,
    scopeHref: String,
    requireIndexSha: Boolean,
    requireProtocolVersion: Boolean,
): ValidatedWebManifest? {
    val normalizedScope = normalizeScopeHref(scopeHref) ?: return null
    val validRelease = release?.takeIf(::isHex64) ?: return null
    if (model == null) return null
    if (requireIndexSha && !isHex64(indexSha256)) return null
    if (indexSha256 != null && !isHex64(indexSha256)) return null
    if (model.schema != SHELL_SCHEMA_VERSION) return null
    if (model.rendererVersion.trim().isEmpty()) return null
    if (requireProtocolVersion) {
        if (!isValidProtocolVersion(model.protocol)) return null
    } else if (model.protocol.trim().isEmpty()) {
        return null
    }
    if (!isHex64(model.templateHash) || !isHex64(model.workerHash)) return null
    if (model.assets.isEmpty()) return null

    val seenPaths = mutableSetOf<String>()
    var prev: WebAssetRecord? = null
    for (asset in model.assets) {
        if (asset.role.isEmpty()) return null
        if (!isSafeRelativeAssetPath(asset.path) || !seenPaths.add(asset.path)) return null
        if (canonicalAssetUrl(asset.url, normalizedScope) == null) return null
        if (!isHex64(asset.sha256)) return null
        if (asset.bytes <= 0L) return null
        if (asset.mime.isEmpty() || asset.policy.isEmpty()) return null
        if ((asset.role == "mermaid-engine" || asset.path == "kodex-mermaid.js") && !isValidMermaidEngineAsset(asset)) {
            return null
        }
        if (prev != null) {
            val roleCmp = compareUtf8(prev.role, asset.role)
            val cmp = if (roleCmp != 0) roleCmp else compareUtf8(prev.path, asset.path)
            if (cmp >= 0) return null
        }
        prev = asset
    }
    val startup = model.assets.filter(::isStartupSwAsset)
    if (startup.isEmpty()) return null
    return ValidatedWebManifest(
        release = validRelease,
        indexSha256 = indexSha256,
        model = model,
        startupAssets = startup,
    )
}

public actual fun verifyManifestReleaseDigest(
    manifest: ValidatedWebManifest,
    computedReleaseHex: String,
): Boolean = isHex64(computedReleaseHex) && computedReleaseHex == manifest.release

public actual fun extractEmbeddedManifestRelease(htmlText: String): String? {
    val start = htmlText.indexOf(EMBEDDED_MANIFEST_MARKER)
    if (start < 0) return null
    val bodyStart = start + EMBEDDED_MANIFEST_MARKER.length
    val end = htmlText.indexOf("</script>", bodyStart)
    if (end <= bodyStart) return null
    val raw = htmlText.substring(bodyStart, end).trim()
    if (raw.isEmpty() || raw == "{}") return null
    val match = Regex(""""release"\s*:\s*"([0-9a-f]{64})"""").find(raw) ?: return null
    return match.groupValues[1]
}

public actual fun hasExactFingerprintQuery(assetUrl: String, expectedSha256: String, scopeHref: String): Boolean {
    if (!isHex64(expectedSha256)) return false
    val resolved = canonicalAssetUrl(assetUrl, scopeHref) ?: return false
    val qIdx = resolved.indexOf('?')
    if (qIdx < 0 || resolved.indexOf('#') >= 0) return false
    return resolved.substring(qIdx + 1) == "h=$expectedSha256"
}

private fun encodeBase64Standard(bytes: ByteArray): String = buildString(((bytes.size + 2) / 3) * 4) {
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i++].toInt() and 0xFF
        val has1 = i < bytes.size
        val b1 = if (has1) bytes[i++].toInt() and 0xFF else 0
        val has2 = i < bytes.size
        val b2 = if (has2) bytes[i++].toInt() and 0xFF else 0
        append(BASE64_ALPHABET[b0 ushr 2])
        append(BASE64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
        append(if (has1) BASE64_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
        append(if (has2) BASE64_ALPHABET[b2 and 0x3F] else '=')
    }
}

public actual fun formatSriSha256(digestBytes: ByteArray): String {
    require(digestBytes.size == 32) { "Expected 32-byte SHA-256 digest, got ${digestBytes.size}" }
    return "sha256-${encodeBase64Standard(digestBytes)}"
}

public actual fun matchesSriSha256(actualSri: String?, expectedDigestBytes: ByteArray): Boolean =
    actualSri != null && expectedDigestBytes.size == 32 && actualSri == formatSriSha256(expectedDigestBytes)
