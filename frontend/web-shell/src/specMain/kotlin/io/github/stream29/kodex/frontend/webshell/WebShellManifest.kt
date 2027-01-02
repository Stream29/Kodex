package io.github.stream29.kodex.frontend.webshell

public const val SHELL_SCHEMA_VERSION: Int = 1
public const val CURRENT_RENDERER_VERSION: String = "2"
public const val MAX_MANIFEST_BYTES: Int = 262_144
public const val MAX_INDEX_HTML_BYTES: Int = 262_144
public const val MAX_AUTH_RESPONSE_BYTES: Int = 65_536
public const val MAX_VERSION_TEXT_BYTES: Int = 256
public const val CLIENT_QUERY_TIMEOUT_MS: Int = 1_500

/** Canonical static web asset record shared by Gate and Service Worker. */
public data class WebAssetRecord(
    public val role: String,
    public val path: String,
    public val url: String,
    public val sha256: String,
    public val bytes: Long,
    public val mime: String,
    public val policy: String,
)

/** Canonical web shell release model hashed to produce release digest `R`. */
public data class WebShellModel(
    public val schema: Int,
    public val rendererVersion: String,
    public val protocol: String,
    public val assets: List<WebAssetRecord>,
    public val templateHash: String,
    public val workerHash: String,
)

/** Structurally validated web shell manifest record prior to or after `R` digest verification. */
public data class ValidatedWebManifest(
    public val release: String,
    public val indexSha256: String?,
    public val model: WebShellModel,
    public val startupAssets: List<WebAssetRecord>,
)

public expect fun isHex64(value: String?): Boolean
public expect fun compareUtf8(left: String, right: String): Int
public expect fun isSafeRelativeAssetPath(path: String): Boolean
public expect fun isStartupSwAsset(asset: WebAssetRecord): Boolean
public expect fun isLazySwAsset(asset: WebAssetRecord): Boolean
public expect fun isSwCacheableAsset(asset: WebAssetRecord): Boolean
public expect fun isValidMermaidEngineAsset(asset: WebAssetRecord): Boolean
public expect fun encodeCanonicalJsonString(value: String): String
public expect fun encodeCanonicalModel(model: WebShellModel): String

public expect fun validateManifestStructure(
    release: String?,
    indexSha256: String?,
    model: WebShellModel?,
    scopeHref: String,
    requireIndexSha: Boolean = true,
    requireProtocolVersion: Boolean = false,
): ValidatedWebManifest?

public expect fun verifyManifestReleaseDigest(
    manifest: ValidatedWebManifest,
    computedReleaseHex: String,
): Boolean

public expect fun extractEmbeddedManifestRelease(htmlText: String): String?
public expect fun hasExactFingerprintQuery(assetUrl: String, expectedSha256: String, scopeHref: String): Boolean
public expect fun formatSriSha256(digestBytes: ByteArray): String
public expect fun matchesSriSha256(actualSri: String?, expectedDigestBytes: ByteArray): Boolean
