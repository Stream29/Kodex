@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import com.github.luben.zstd.ZstdInputStream
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.app.backend.persistence.CloudEnvironmentAuth
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.env.protocol.EnvironmentConnectUnixScriptPath
import io.github.stream29.kodex.env.protocol.EnvironmentConnectWindowsScriptPath
import io.github.stream29.kodex.env.protocol.NormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.environment.host.RedeemEnrollmentResult
import io.github.stream29.kodex.environment.host.posixSingleQuote
import io.github.stream29.kodex.environment.host.psSingleQuote
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URISyntaxException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Duration as JavaDuration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import io.github.stream29.kodex.agentstorage.postgres.requireCanonicalPostgresAppVersion
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

internal object CloudBackendBuildInfo {
    val version: String by lazy {
        val fromResource = CloudBackendBuildInfo::class.java.classLoader
            ?.getResourceAsStream("kodex-cloud-version.txt")
            ?.bufferedReader()
            ?.use { it.readText().trim() }
            ?.takeIf { it.isNotBlank() }
        val fromPackage = CloudBackendServerConfig::class.java.`package`?.implementationVersion
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        val resolved = checkNotNull(fromResource ?: fromPackage) { "Kodex backend version metadata is missing." }
        requireCanonicalPostgresAppVersion(resolved, "kodex-cloud-version.txt")
    }
}

internal const val OfficialCliReleaseOrigin: String = "https://kodex.stream0.top"
internal const val OfficialCliStaticOrigin: String = "https://assets.kodex.stream0.top"
internal const val MaxCliBinaryBytes: Long = 256L * 1024 * 1024

private const val ExpectedCliManifestSchemaVersion: Int = 2
private const val MaxCliManifestBytes: Int = 64 * 1024
private const val BinaryHeaderCaptureBytes: Int = 64 * 1024
private const val UpstreamDownloadTimeoutSeconds: Long = 90L
private const val CliDownloadBudgetSeconds: Int = 90
private const val CliStaticDownloadTimeoutSeconds: Int = 30
private const val CliGzipOverheadAllowanceBytes: Long = 1024L * 1024L

private val environmentConnectLogger = KotlinLogging.logger {}

private val ReleaseDiagnosticUrl = Regex("""(?i)https?://[^\s<>"']+""")
private val ReleaseVersionPattern = Regex("[0-9A-Za-z][0-9A-Za-z._-]{0,63}")
private val Sha256LowerPattern = Regex("[0-9a-f]{64}")
private val HostLabelPattern = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val NumericHostSuffixPattern = Regex("[0-9]+|0x[0-9a-f]*")
private val Ipv6GroupPattern = Regex("0|[1-9a-f][0-9a-f]{0,3}")

private val StrictManifestJson = Json {
    ignoreUnknownKeys = false
    isLenient = false
    coerceInputValues = false
}

private val OrderedTargetLabels: List<String> = listOf(
    "linux-x64",
    "linux-arm64",
    "macos-arm64",
    "windows-x64",
)
private val RequiredTargetLabelSet: Set<String> = OrderedTargetLabels.toSet()

internal sealed interface CliAssetResolution {
    data class Binary(val asset: CloudCliAssetService.BinaryAsset) : CliAssetResolution
    data class Checksums(val bytes: ByteArray) : CliAssetResolution
    data class Missing(val assetName: String, val upstreamStatus: Int? = null) : CliAssetResolution
    data class Failed(
        val assetName: String,
        val responseStatus: HttpStatusCode,
        val details: String,
        val upstreamStatus: Int? = null,
    ) : CliAssetResolution
    data object InvalidName : CliAssetResolution
}

internal class CloudCliAssetService(
    parentScope: CoroutineScope,
    private val cliAssetsDir: File?,
    private val releaseBaseUrl: String?,
    private val version: String,
    httpClient: HttpClient? = null,
    private val assetClassLoader: ClassLoader = CloudCliAssetService::class.java.classLoader,
    private val businessProtocol: String = version,
) {
    internal enum class BinarySourceEncoding { Raw, Gzip, Zstd }

    internal data class BinaryAsset(
        val open: () -> InputStream,
        val sourceEncoding: BinarySourceEncoding,
        val responseGzip: Boolean,
        val decodedSize: Long,
    )

    internal data class Manifest(
        val model: EnvironmentCliManifest,
        val bytes: ByteArray,
    ) {
        val etag: String = "\"${MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()}\""

        fun withStaticOrigin(origin: String?): Manifest {
            if (origin != null) {
                require(isCanonicalStaticOrigin(origin)) { "Static origin must be a canonical HTTPS origin." }
            }
            if (model.staticBaseUrl == origin) return this
            val updated = model.copy(staticBaseUrl = origin)
            return Manifest(updated, StrictManifestJson.encodeToString(updated).encodeToByteArray())
        }

        fun renderPublicChecksums(): ByteArray =
            model.targets.entries
                .sortedBy { it.value.path }
                .joinToString("\n", postfix = "\n") { (_, target) ->
                    "${target.sha256}  ${target.path.substringAfterLast('/')}"
                }
                .encodeToByteArray()
    }

    private data class TargetSpec(
        val label: String,
        val canonicalName: String,
        val aliasName: String,
    )

    private sealed interface RequestedAsset {
        data object Checksums : RequestedAsset
        data class TargetBinary(val spec: TargetSpec) : RequestedAsset
    }

    private data class FileStamp(val key: Any?, val size: Long, val modified: FileTime)

    private data class CachedManifestState(
        val stamps: Map<String, FileStamp>,
        val effective: Manifest?,
        val trustedBase: Manifest?,
    )

    private class FetchSlot {
        var inFlight: Deferred<CliAssetResolution>? = null
    }

    private val ownsHttpClient: Boolean = httpClient == null
    private val httpClientClosed = AtomicBoolean(false)
    private val httpClient: HttpClient = httpClient ?: HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(JavaDuration.ofSeconds(15))
        .build()
    private val fetchScope: CoroutineScope = CoroutineScope(
        parentScope.coroutineContext +
            SupervisorJob(parentScope.coroutineContext[Job]) +
            CoroutineName("cloud-cli-asset-fetch"),
    )

    private val targetSpecs: List<TargetSpec> = OrderedTargetLabels.map { label ->
        TargetSpec(
            label = label,
            canonicalName = canonicalBinaryName(version, label),
            aliasName = aliasBinaryName(label),
        )
    }
    private val checksumCanonicalName: String = "kodex-$version-SHA256SUMS.txt"
    private val assetsByRequestName: Map<String, RequestedAsset> = buildMap {
        put(checksumCanonicalName, RequestedAsset.Checksums)
        put("SHA256SUMS.txt", RequestedAsset.Checksums)
        for (spec in targetSpecs) {
            put(spec.canonicalName, RequestedAsset.TargetBinary(spec))
            put(spec.aliasName, RequestedAsset.TargetBinary(spec))
        }
    }
    private val fetchSlots: Map<String, FetchSlot> =
        targetSpecs.associate { it.canonicalName to FetchSlot() }
    private val manifestLock = Mutex()
    private var cachedLocalState: CachedManifestState? = null
    private val embeddedManifest: Manifest? by lazy {
        loadEmbeddedManifest()
    }

    suspend fun close() {
        try {
            fetchScope.cancelAndJoin()
        } finally {
            if (ownsHttpClient && httpClientClosed.compareAndSet(false, true)) {
                withContext(NonCancellable + Dispatchers.IO) {
                    httpClient.close()
                }
            }
        }
    }

    suspend fun resolveManifest(): Manifest? = withContext(Dispatchers.IO) {
        resolveManifestState().effective
    }

    suspend fun resolveAsset(requestedName: String, acceptGzip: Boolean): CliAssetResolution =
        withContext(Dispatchers.IO) {
            val requested = assetsByRequestName[requestedName]
                ?: return@withContext CliAssetResolution.InvalidName
            try {
                when (requested) {
                    RequestedAsset.Checksums -> resolveChecksums()
                    is RequestedAsset.TargetBinary -> resolveBinary(requested.spec, acceptGzip)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val diagnosticName = when (requested) {
                    RequestedAsset.Checksums -> checksumCanonicalName
                    is RequestedAsset.TargetBinary -> requested.spec.canonicalName
                }
                CliAssetResolution.Failed(
                    diagnosticName,
                    HttpStatusCode.InternalServerError,
                    "Could not read staged CLI asset: ${failure.assetDiagnostic()}",
                )
            }
        }

    private suspend fun resolveChecksums(): CliAssetResolution {
        val manifest = resolveManifestState().effective
            ?: return CliAssetResolution.Missing(checksumCanonicalName)
        return CliAssetResolution.Checksums(manifest.renderPublicChecksums())
    }

    private suspend fun resolveBinary(spec: TargetSpec, acceptGzip: Boolean): CliAssetResolution {
        val state = resolveManifestState()
        val effective = state.effective ?: return CliAssetResolution.Missing(spec.canonicalName)
        val effectiveTarget = effective.model.targets[spec.label]
            ?: return CliAssetResolution.Missing(spec.canonicalName)

        fun select(
            has: (String) -> Boolean,
            open: (String) -> InputStream,
        ): BinaryAsset? {
            val name = spec.canonicalName
            return when {
                has("$name.gz") -> BinaryAsset(
                    open = { open("$name.gz") },
                    sourceEncoding = BinarySourceEncoding.Gzip,
                    responseGzip = acceptGzip,
                    decodedSize = effectiveTarget.size,
                )
                has("$name.zst") -> BinaryAsset(
                    open = { open("$name.zst") },
                    sourceEncoding = BinarySourceEncoding.Zstd,
                    responseGzip = acceptGzip,
                    decodedSize = effectiveTarget.size,
                )
                has(name) -> BinaryAsset(
                    open = { open(name) },
                    sourceEncoding = BinarySourceEncoding.Raw,
                    responseGzip = false,
                    decodedSize = effectiveTarget.size,
                )
                else -> null
            }
        }

        val local = cliAssetsDir?.let { dir ->
            select({ File(dir, it).isStagedFile() }, { File(dir, it).inputStream().buffered() })
        }
        if (local != null) return CliAssetResolution.Binary(local)

        val embedded = select({ resourceUrl(it) != null }, { checkNotNull(resource(it)).buffered() })
        if (embedded != null) return CliAssetResolution.Binary(embedded)

        val remoteBase = releaseBaseUrl?.trim()?.takeIf { it.isNotEmpty() }
        val cacheDir = cliAssetsDir
        if (remoteBase != null && cacheDir != null) {
            val trustedTarget = state.trustedBase?.model?.targets?.get(spec.label)
                ?: return CliAssetResolution.Missing(spec.canonicalName)
            return fetchOrJoin(spec, remoteBase, cacheDir, trustedTarget)
        }

        return CliAssetResolution.Missing(spec.canonicalName)
    }

    private suspend fun resolveManifestState(): CachedManifestState {
        val dir = cliAssetsDir ?: return CachedManifestState(emptyMap(), embeddedManifest, embeddedManifest)
        return manifestLock.withLock {
            val watchedNames = buildList {
                if (embeddedManifest == null) add("manifest.json")
                for (spec in targetSpecs) {
                    add(spec.canonicalName)
                    add("${spec.canonicalName}.gz")
                    add("${spec.canonicalName}.zst")
                }
            }
            val stamps = watchedNames.mapNotNull { name ->
                val file = File(dir, name)
                val attrs = try {
                    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                } catch (_: java.nio.file.NoSuchFileException) {
                    return@mapNotNull null
                }
                if (!attrs.isRegularFile) return@mapNotNull null
                name to FileStamp(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime())
            }.toMap()

            cachedLocalState?.takeIf { it.stamps == stamps }?.let { return@withLock it }

            val trustedBase = embeddedManifest ?: loadStagedManifestFile(dir, stamps)
            val overrides = linkedMapOf<String, EnvironmentCliTarget>()
            var invalidOverride = false
            for (spec in targetSpecs) {
                val name = spec.canonicalName
                val selected = when {
                    "$name.gz" in stamps -> File(dir, "$name.gz") to BinarySourceEncoding.Gzip
                    "$name.zst" in stamps -> File(dir, "$name.zst") to BinarySourceEncoding.Zstd
                    name in stamps -> File(dir, name) to BinarySourceEncoding.Raw
                    else -> null
                } ?: continue
                val (file, encoding) = selected
                val inspected = inspectStagedBinary(file, encoding, spec.label)
                if (inspected == null) {
                    environmentConnectLogger.error {
                        "Rejecting invalid staged CLI binary '${file.name}' for target '${spec.label}' in $dir."
                    }
                    invalidOverride = true
                    break
                }
                overrides[spec.label] = EnvironmentCliTarget(
                    path = "$EnvironmentCliDownloadPrefix/$name",
                    size = inspected.size,
                    sha256 = inspected.sha256,
                    gzipAvailable = encoding != BinarySourceEncoding.Raw,
                )
            }

            val effective = when {
                invalidOverride -> null
                overrides.isEmpty() -> trustedBase
                else -> {
                    val baseTargets = trustedBase?.model?.targets.orEmpty()
                    val mergedTargets = linkedMapOf<String, EnvironmentCliTarget>()
                    for (label in OrderedTargetLabels) {
                        val target = overrides[label] ?: baseTargets[label] ?: continue
                        mergedTargets[label] = target
                    }
                    val candidate = EnvironmentCliManifest(
                        schemaVersion = EnvironmentCliManifestSchemaVersion,
                        version = version,
                        businessProtocol = businessProtocol,
                        targets = mergedTargets,
                    )
                    validateManifest(candidate)?.let { validated ->
                        Manifest(validated, StrictManifestJson.encodeToString(validated).encodeToByteArray())
                    }
                }
            }

            CachedManifestState(stamps = stamps, effective = effective, trustedBase = trustedBase)
                .also { cachedLocalState = it }
        }
    }

    private fun loadEmbeddedManifest(): Manifest? {
        val rawBytes = resource("manifest.json")?.use { readBoundedBytes(it, MaxCliManifestBytes) }
            ?: return null
        return parseAndValidateManifestBytes(rawBytes, "embedded static/cli/manifest.json")
    }

    private fun loadStagedManifestFile(dir: File, stamps: Map<String, FileStamp>): Manifest? {
        if ("manifest.json" !in stamps) return null
        val file = File(dir, "manifest.json")
        val rawBytes = try {
            file.inputStream().buffered().use { readBoundedBytes(it, MaxCliManifestBytes) }
        } catch (failure: Exception) {
            environmentConnectLogger.error {
                "Could not read staged CLI manifest.json: ${failure.assetDiagnostic()}"
            }
            return null
        } ?: run {
            environmentConnectLogger.error {
                "Rejecting staged CLI manifest.json exceeding $MaxCliManifestBytes bytes."
            }
            return null
        }
        return parseAndValidateManifestBytes(rawBytes, "staged ${file.path}")
    }

    private fun parseAndValidateManifestBytes(rawBytes: ByteArray, sourceLabel: String): Manifest? {
        val parsed = try {
            StrictManifestJson.decodeFromString<EnvironmentCliManifest>(rawBytes.decodeToString())
        } catch (failure: Exception) {
            environmentConnectLogger.error {
                "Rejecting invalid CLI manifest from $sourceLabel: ${failure.assetDiagnostic()}"
            }
            return null
        }
        val validated = validateManifest(parsed) ?: run {
            environmentConnectLogger.error {
                "CLI manifest from $sourceLabel failed strict v2 validation."
            }
            return null
        }
        val normalized = validated.copy(staticBaseUrl = null)
        return Manifest(normalized, StrictManifestJson.encodeToString(normalized).encodeToByteArray())
    }

    private fun validateManifest(manifest: EnvironmentCliManifest): EnvironmentCliManifest? {
        if (manifest.schemaVersion != EnvironmentCliManifestSchemaVersion ||
            manifest.schemaVersion != ExpectedCliManifestSchemaVersion
        ) return null
        if (manifest.version != version ||
            !ReleaseVersionPattern.matches(manifest.version) ||
            ".." in manifest.version
        ) return null
        if (manifest.businessProtocol != businessProtocol ||
            !ReleaseVersionPattern.matches(manifest.businessProtocol) ||
            ".." in manifest.businessProtocol
        ) return null
        val staticBase = manifest.staticBaseUrl
        if (staticBase != null && !isCanonicalStaticOrigin(staticBase)) return null
        if (manifest.targets.keys != RequiredTargetLabelSet) return null

        val orderedTargets = linkedMapOf<String, EnvironmentCliTarget>()
        for (label in OrderedTargetLabels) {
            val target = manifest.targets[label] ?: return null
            val expectedPath = "$EnvironmentCliDownloadPrefix/${canonicalBinaryName(version, label)}"
            if (target.path != expectedPath) return null
            if (target.size !in 1L..MaxCliBinaryBytes) return null
            if (!Sha256LowerPattern.matches(target.sha256)) return null
            orderedTargets[label] = target
        }
        return manifest.copy(targets = orderedTargets)
    }

    private suspend fun fetchOrJoin(
        spec: TargetSpec,
        remoteBase: String,
        dir: File,
        trustedTarget: EnvironmentCliTarget,
    ): CliAssetResolution {
        val slot = checkNotNull(fetchSlots[spec.canonicalName]) {
            "Missing fetch slot for ${spec.canonicalName}"
        }
        val task = synchronized(slot) {
            slot.inFlight?.takeIf { !it.isCompleted } ?: fetchScope.async(
                context = Dispatchers.IO,
                start = CoroutineStart.LAZY,
            ) {
                try {
                    val cached = File(dir, spec.canonicalName)
                    if (cached.isStagedFile()) {
                        val inspected = inspectStagedBinary(cached, BinarySourceEncoding.Raw, spec.label)
                        if (inspected != null &&
                            inspected.size == trustedTarget.size &&
                            inspected.sha256 == trustedTarget.sha256
                        ) {
                            return@async CliAssetResolution.Binary(
                                BinaryAsset(
                                    open = { cached.inputStream().buffered() },
                                    sourceEncoding = BinarySourceEncoding.Raw,
                                    responseGzip = false,
                                    decodedSize = trustedTarget.size,
                                ),
                            )
                        }
                    }
                    runInterruptible {
                        downloadAndCache(spec, remoteBase, dir, trustedTarget)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    CliAssetResolution.Failed(
                        spec.canonicalName,
                        HttpStatusCode.InternalServerError,
                        "CLI asset cache failed: ${failure.assetDiagnostic()}",
                    )
                }
            }.also { created ->
                slot.inFlight = created
                created.invokeOnCompletion {
                    synchronized(slot) {
                        if (slot.inFlight === created) {
                            slot.inFlight = null
                        }
                    }
                }
                created.start()
            }
        }
        return task.await()
    }

    private fun downloadAndCache(
        spec: TargetSpec,
        rawBaseUrl: String,
        targetDir: File,
        trustedTarget: EnvironmentCliTarget,
    ): CliAssetResolution {
        val fileName = spec.canonicalName
        val normalizedBase = validateUpstreamReleaseBaseUrl(rawBaseUrl)
            ?: return CliAssetResolution.Failed(
                fileName,
                HttpStatusCode.InternalServerError,
                "CLI release base URL must use HTTPS (or explicit loopback HTTP) without credentials, query, or fragment.",
            )
        val requestUri = try {
            URI("$normalizedBase/$fileName")
        } catch (failure: URISyntaxException) {
            return CliAssetResolution.Failed(
                fileName,
                HttpStatusCode.InternalServerError,
                "Invalid CLI release URL: ${failure.reason} at index ${failure.index}.",
            )
        }
        val request = try {
            HttpRequest.newBuilder(requestUri)
                .timeout(JavaDuration.ofSeconds(UpstreamDownloadTimeoutSeconds))
                .header(HttpHeaders.AcceptEncoding, "identity")
                .GET()
                .build()
        } catch (_: IllegalArgumentException) {
            return CliAssetResolution.Failed(
                fileName,
                HttpStatusCode.InternalServerError,
                "CLI release URL must use HTTP(S) and contain a valid host.",
            )
        }

        var status: Int? = null
        var cacheStage = false
        var tempFile: Path? = null
        var failure: Exception? = null
        var cleanupFailure: Exception? = null
        var verificationFailure: String? = null
        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
            val upstreamStatus = response.statusCode()
            status = upstreamStatus
            response.body().use { bodyStream ->
                when {
                    upstreamStatus in 300..399 || response.uri() != requestUri -> {
                        verificationFailure = "CLI release server attempted a redirect, which is forbidden."
                    }
                    upstreamStatus != 200 -> Unit
                    else -> {
                        val contentEncodings = response.headers().allValues(HttpHeaders.ContentEncoding)
                            .map { it.trim().lowercase() }
                            .filter { it.isNotEmpty() && it != "identity" }
                        if (contentEncodings.isNotEmpty()) {
                            verificationFailure =
                                "CLI release server returned unexpected Content-Encoding; raw executable required."
                            return@use
                        }
                        val declaredLength = response.headers().firstValueAsLong(HttpHeaders.ContentLength)
                        if (declaredLength.isPresent && declaredLength.asLong != trustedTarget.size) {
                            verificationFailure =
                                "CLI release server returned Content-Length ${declaredLength.asLong} (expected ${trustedTarget.size})."
                            return@use
                        }

                        cacheStage = true
                        Files.createDirectories(targetDir.toPath())
                        val temp = Files.createTempFile(targetDir.toPath(), ".dl-", ".tmp")
                        tempFile = temp
                        cacheStage = false

                        val streamed = Files.newOutputStream(temp).buffered().use { output ->
                            verifyAndCopyExecutableStream(
                                input = bodyStream,
                                output = output,
                                maxBytes = minOf(trustedTarget.size, MaxCliBinaryBytes),
                            )
                        }
                        when {
                            streamed == null -> {
                                verificationFailure = "Upstream CLI binary exceeded trusted manifest size."
                            }
                            streamed.size != trustedTarget.size -> {
                                verificationFailure =
                                    "Upstream CLI binary size ${streamed.size} does not match trusted manifest size ${trustedTarget.size}."
                            }
                            streamed.sha256 != trustedTarget.sha256 -> {
                                verificationFailure = "Upstream CLI binary SHA-256 does not match trusted manifest."
                            }
                            !isValidExecutableHeader(
                                target = spec.label,
                                header = streamed.headerPrefix,
                                headerLength = streamed.headerPrefixLength,
                                totalSize = streamed.size,
                            ) -> {
                                verificationFailure =
                                    "Upstream CLI binary header does not match executable architecture '${spec.label}'."
                            }
                            else -> {
                                cacheStage = true
                                val dest = File(targetDir, fileName).toPath()
                                Files.move(
                                    temp,
                                    dest,
                                    StandardCopyOption.REPLACE_EXISTING,
                                    StandardCopyOption.ATOMIC_MOVE,
                                )
                                tempFile = null
                                return CliAssetResolution.Binary(
                                    BinaryAsset(
                                        open = { dest.toFile().inputStream().buffered() },
                                        sourceEncoding = BinarySourceEncoding.Raw,
                                        responseGzip = false,
                                        decodedSize = trustedTarget.size,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        } catch (error: InterruptedException) {
            failure = error
            throw error
        } catch (error: Exception) {
            failure = error
        } finally {
            try {
                tempFile?.let { Files.deleteIfExists(it) }
            } catch (error: Exception) {
                if (failure != null) failure.addSuppressed(error) else cleanupFailure = error
            }
        }

        val error = failure ?: cleanupFailure
        if (error != null) {
            val cacheFailure = cacheStage || cleanupFailure != null ||
                generateSequence<Throwable>(error) { it.cause }.take(8).any { it is FileSystemException }
            val responseStatus = when {
                cacheFailure -> HttpStatusCode.InternalServerError
                error is HttpTimeoutException -> HttpStatusCode.GatewayTimeout
                else -> HttpStatusCode.BadGateway
            }
            val stage = if (cacheFailure) "CLI asset cache failed" else "CLI asset download failed"
            return CliAssetResolution.Failed(fileName, responseStatus, "$stage: ${error.assetDiagnostic()}", status)
        }
        verificationFailure?.let { reason ->
            return CliAssetResolution.Failed(fileName, HttpStatusCode.BadGateway, reason, status)
        }
        return when (val upstream = checkNotNull(status)) {
            404, 410 -> CliAssetResolution.Missing(fileName, upstream)
            else -> CliAssetResolution.Failed(
                fileName,
                HttpStatusCode.BadGateway,
                "CLI release server rejected the download.",
                upstream,
            )
        }
    }

    private fun Throwable.assetDiagnostic(): String =
        businessDiagnostic().replace(ReleaseDiagnosticUrl, "[release URL omitted]")

    private fun File.isStagedFile(): Boolean = try {
        Files.readAttributes(toPath(), BasicFileAttributes::class.java).isRegularFile
    } catch (_: java.nio.file.NoSuchFileException) {
        false
    }

    private fun resourceUrl(name: String) = assetClassLoader.getResource("static/cli/$name")
    private fun resource(name: String) = resourceUrl(name)?.openStream()
}

private data class StreamedExecutableDigest(
    val sha256: String,
    val size: Long,
    val headerPrefix: ByteArray,
    val headerPrefixLength: Int,
)

private fun inspectStagedBinary(
    file: File,
    encoding: CloudCliAssetService.BinarySourceEncoding,
    targetLabel: String,
): StreamedExecutableDigest? = try {
    file.inputStream().buffered().use { raw ->
        val decoded: InputStream = when (encoding) {
            CloudCliAssetService.BinarySourceEncoding.Raw -> raw
            CloudCliAssetService.BinarySourceEncoding.Gzip -> GZIPInputStream(raw)
            CloudCliAssetService.BinarySourceEncoding.Zstd -> ZstdInputStream(raw)
        }
        decoded.use { input ->
            verifyAndCopyExecutableStream(input, output = null, maxBytes = MaxCliBinaryBytes)
        }
    }?.takeIf { inspected ->
        inspected.size in 1L..MaxCliBinaryBytes &&
            isValidExecutableHeader(
                target = targetLabel,
                header = inspected.headerPrefix,
                headerLength = inspected.headerPrefixLength,
                totalSize = inspected.size,
            )
    }
} catch (_: Exception) {
    null
}

private fun verifyAndCopyExecutableStream(
    input: InputStream,
    output: OutputStream?,
    maxBytes: Long,
): StreamedExecutableDigest? {
    val digest = MessageDigest.getInstance("SHA-256")
    val headerPrefix = ByteArray(BinaryHeaderCaptureBytes)
    var headerLength = 0
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (count == 0) continue
        total += count
        if (total > maxBytes) return null
        digest.update(buffer, 0, count)
        if (headerLength < headerPrefix.size) {
            val copyCount = minOf(count, headerPrefix.size - headerLength)
            System.arraycopy(buffer, 0, headerPrefix, headerLength, copyCount)
            headerLength += copyCount
        }
        output?.write(buffer, 0, count)
    }
    output?.flush()
    return StreamedExecutableDigest(
        sha256 = digest.digest().toHexString(),
        size = total,
        headerPrefix = headerPrefix,
        headerPrefixLength = headerLength,
    )
}

private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    var total = 0
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        if (total > maxBytes) return null
        out.write(buffer, 0, count)
    }
    return out.toByteArray()
}

internal fun canonicalBinaryName(version: String, target: String): String =
    "kodex-$version-$target" + if (target == "windows-x64") ".exe" else ""

internal fun aliasBinaryName(target: String): String =
    "kodex-$target" + if (target == "windows-x64") ".exe" else ""

internal fun effectiveCliStaticOrigin(backendBaseUrl: String, configuredStaticBaseUrl: String?): String? {
    val endpoint = runCatching { parseNormalizedBackendEndpoint(backendBaseUrl) }.getOrNull() ?: return null
    if (endpoint.httpBaseUrl != OfficialCliReleaseOrigin) return null
    return configuredStaticBaseUrl?.takeIf { it == OfficialCliStaticOrigin }
}

private fun validateUpstreamReleaseBaseUrl(raw: String): String? {
    val endpoint = runCatching { parseNormalizedBackendEndpoint(raw) }.getOrNull() ?: return null
    if (!endpoint.isSecure && !isLoopbackEndpoint(endpoint)) return null
    return endpoint.httpBaseUrl
}

private fun isLoopbackEndpoint(endpoint: NormalizedBackendEndpoint): Boolean =
    endpoint.host == "localhost" || endpoint.host == "127.0.0.1" || endpoint.host == "[::1]"

private fun isCanonicalStaticOrigin(value: String): Boolean {
    val endpoint = runCatching { parseNormalizedBackendEndpoint(value) }.getOrNull() ?: return false
    if (!endpoint.isSecure || endpoint.origin != value) return false
    val host = endpoint.host
    if (host.startsWith('[')) return isCanonicalIpv6(host.substring(1, host.lastIndex))
    val labels = host.split('.')
    if (host.length > 253 || !labels.all(HostLabelPattern::matches)) return false
    if (!NumericHostSuffixPattern.matches(labels.last())) return true
    return labels.size == 4 && labels.all { label ->
        val octet = label.toIntOrNull()
        octet != null && octet in 0..255 && octet.toString() == label
    }
}

private fun isCanonicalIpv6(address: String): Boolean {
    val sides = address.split("::")
    if (sides.size > 2) return false
    fun groups(side: String) = if (side.isEmpty()) emptyList() else side.split(':')
    val left = groups(sides.first())
    val right = groups(sides.getOrNull(1).orEmpty())
    if (!(left + right).all(Ipv6GroupPattern::matches)) return false
    fun longestRun(groups: List<String>): Int {
        var longest = 0
        var run = 0
        for (group in groups) {
            run = if (group == "0") run + 1 else 0
            longest = maxOf(longest, run)
        }
        return longest
    }
    if (sides.size == 1) return left.size == 8 && longestRun(left) < 2
    val omitted = 8 - left.size - right.size
    return omitted >= 2 && left.lastOrNull() != "0" && right.firstOrNull() != "0" &&
        longestRun(left) < omitted && longestRun(right) <= omitted
}

internal fun isValidExecutableHeader(
    target: String,
    header: ByteArray,
    headerLength: Int,
    totalSize: Long,
): Boolean = when (target) {
    "linux-x64" -> isValidElf64Le(header, headerLength, totalSize, expectedMachine = 0x003E)
    "linux-arm64" -> isValidElf64Le(header, headerLength, totalSize, expectedMachine = 0x00B7)
    "macos-arm64" -> isValidMachO64Arm64(header, headerLength, totalSize)
    "windows-x64" -> isValidPe32PlusAmd64(header, headerLength, totalSize)
    else -> false
}

private fun isValidElf64Le(
    header: ByteArray,
    headerLength: Int,
    totalSize: Long,
    expectedMachine: Int,
): Boolean {
    if (totalSize < 64L || headerLength < 20) return false
    if (header[0] != 0x7F.toByte() || header[1] != 0x45.toByte() ||
        header[2] != 0x4C.toByte() || header[3] != 0x46.toByte()
    ) return false
    if (header[4] != 0x02.toByte() || header[5] != 0x01.toByte() || header[6] != 0x01.toByte()) return false
    val eType = readUInt16Le(header, 16)
    if (eType != 0x0002 && eType != 0x0003) return false
    val eMachine = readUInt16Le(header, 18)
    return eMachine == expectedMachine
}

private fun isValidMachO64Arm64(header: ByteArray, headerLength: Int, totalSize: Long): Boolean {
    if (totalSize < 32L || headerLength < 16) return false
    if (readUInt32Le(header, 0) != 0xFEEDFACFL) return false
    if (readUInt32Le(header, 4) != 0x0100000CL) return false
    return readUInt32Le(header, 12) == 0x00000002L
}

private fun isValidPe32PlusAmd64(header: ByteArray, headerLength: Int, totalSize: Long): Boolean {
    if (totalSize < 64L || headerLength < 64) return false
    if (header[0] != 0x4D.toByte() || header[1] != 0x5A.toByte()) return false
    val peOffsetLong = readUInt32Le(header, 0x3C)
    if (peOffsetLong < 0x40L || peOffsetLong + 26L > headerLength.toLong() || peOffsetLong + 26L > totalSize) {
        return false
    }
    val peOffset = peOffsetLong.toInt()
    if (header[peOffset] != 0x50.toByte() || header[peOffset + 1] != 0x45.toByte() ||
        header[peOffset + 2] != 0x00.toByte() || header[peOffset + 3] != 0x00.toByte()
    ) return false
    val machine = readUInt16Le(header, peOffset + 4)
    if (machine != 0x8664) return false
    val optionalHeaderSize = readUInt16Le(header, peOffset + 20)
    if (optionalHeaderSize < 2 || peOffsetLong + 24L + optionalHeaderSize.toLong() > totalSize) return false
    val characteristics = readUInt16Le(header, peOffset + 22)
    if ((characteristics and 0x0002) == 0 || (characteristics and 0x2000) != 0) return false
    val optionalMagic = readUInt16Le(header, peOffset + 24)
    return optionalMagic == 0x020B
}

private fun readUInt16Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun readUInt32Le(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFFL) or
        ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

private val cliGzipTranscodes = Semaphore(6)
private const val CliGzipTranscodeWaitMs = 15_000L

private suspend fun ApplicationCall.respondCliBinary(
    routeLabel: String,
    binary: CloudCliAssetService.BinaryAsset,
) {
    val transcode = binary.sourceEncoding == CloudCliAssetService.BinarySourceEncoding.Zstd && binary.responseGzip
    val acquired = !transcode || (withTimeoutOrNull(CliGzipTranscodeWaitMs) {
        cliGzipTranscodes.acquire()
        true
    } == true)
    if (!acquired) {
        return respondNoStore(HttpStatusCode.TooManyRequests, CloudErrorResponse("CLI download busy. Try again later."))
    }
    try {
        respondAssetStream(
            routeLabel,
            environmentConnectLogger,
            ContentType.Application.OctetStream,
            binary.open,
            lengthOf = { if (binary.responseGzip) null else binary.decodedSize },
            decode = { input ->
                when (binary.sourceEncoding) {
                    CloudCliAssetService.BinarySourceEncoding.Raw -> input
                    CloudCliAssetService.BinarySourceEncoding.Gzip ->
                        if (binary.responseGzip) input else GZIPInputStream(input)
                    CloudCliAssetService.BinarySourceEncoding.Zstd -> ZstdInputStream(input)
                }
            },
            gzipTranscode = transcode,
        ) {
            response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
            if (binary.responseGzip) response.header(HttpHeaders.ContentEncoding, "gzip")
        }
    } finally {
        if (transcode) cliGzipTranscodes.release()
    }
}

internal fun Routing.installCloudEnvironmentConnectRoutes(
    protocolVersion: String,
    config: CloudBackendServerConfig,
    trustedProxies: TrustedProxyAllowlist,
    connectStore: EnvironmentInventory,
    environmentAuth: CloudEnvironmentAuth,
    cliAssets: CloudCliAssetService,
) {
    route(EnvironmentConnectUnixScriptPath) {
        install(NoStoreHeadersPlugin)
        get {
            val manifest = cliAssets.resolveManifest()
            if (manifest == null) {
                return@get call.respondNoStore(
                    HttpStatusCode.NotFound,
                    CloudErrorResponse("CLI manifest is not staged on this backend."),
                )
            }
            val baseUrl = resolveEffectiveOrigin(call, config, trustedProxies).effectivePublicBaseUrl
            val endpoint = parseConnectEndpointOrNull(baseUrl)
                ?: return@get call.respondNoStore(
                    HttpStatusCode.BadRequest,
                    CloudErrorResponse("Connect script requires HTTPS or an explicit loopback backend origin."),
                )
            val staticOrigin = effectiveCliStaticOrigin(endpoint.httpBaseUrl, config.publicStaticBaseUrl)
            val script = renderUnixConnectScript(endpoint.httpBaseUrl, manifest.model, staticOrigin)
            call.respondText(script, ContentType.Text.Plain.withParameter("charset", "utf-8"))
        }
    }

    route(EnvironmentConnectWindowsScriptPath) {
        install(NoStoreHeadersPlugin)
        get {
            val manifest = cliAssets.resolveManifest()
            if (manifest == null) {
                return@get call.respondNoStore(
                    HttpStatusCode.NotFound,
                    CloudErrorResponse("CLI manifest is not staged on this backend."),
                )
            }
            val baseUrl = resolveEffectiveOrigin(call, config, trustedProxies).effectivePublicBaseUrl
            val endpoint = parseConnectEndpointOrNull(baseUrl)
                ?: return@get call.respondNoStore(
                    HttpStatusCode.BadRequest,
                    CloudErrorResponse("Connect script requires HTTPS or an explicit loopback backend origin."),
                )
            val staticOrigin = effectiveCliStaticOrigin(endpoint.httpBaseUrl, config.publicStaticBaseUrl)
            val script = renderWindowsConnectScript(endpoint.httpBaseUrl, manifest.model, staticOrigin)
            call.respondText(script, ContentType.Text.Plain.withParameter("charset", "utf-8"))
        }
    }

    get(EnvironmentCliManifestPath) {
        call.trackBusinessDisconnect()
        val routeLabel = "GET $EnvironmentCliManifestPath"
        val baseUrl = resolveEffectiveOrigin(call, config, trustedProxies).effectivePublicBaseUrl
        val staticOrigin = effectiveCliStaticOrigin(baseUrl, config.publicStaticBaseUrl)
        val manifest = cliAssets.resolveManifest()?.withStaticOrigin(staticOrigin)
        if (manifest == null) {
            call.respondPureWrite(routeLabel, HttpStatusCode.NotFound, environmentConnectLogger) {
                call.respond(HttpStatusCode.NotFound, CloudErrorResponse("CLI manifest is not staged on this backend."))
            }
            return@get
        }
        val validators = call.request.headers.getAll(HttpHeaders.IfNoneMatch).orEmpty()
            .flatMap { it.split(',') }
        val notModified = validators.any {
            it.trim().let { tag -> tag == "*" || tag.removePrefix("W/") == manifest.etag }
        }
        if (notModified) {
            call.respondPureWrite(routeLabel, HttpStatusCode.NotModified, environmentConnectLogger) {
                call.response.header(HttpHeaders.CacheControl, "no-cache")
                call.response.header(HttpHeaders.ETag, manifest.etag)
                call.respond(HttpStatusCode.NotModified)
            }
        } else {
            call.respondPureWrite(routeLabel, HttpStatusCode.OK, environmentConnectLogger) {
                call.response.header(HttpHeaders.CacheControl, "no-cache")
                call.response.header(HttpHeaders.ETag, manifest.etag)
                call.respondBytes(manifest.bytes, ContentType.Application.Json.withParameter("charset", "utf-8"))
            }
        }
    }

    route("$EnvironmentCliDownloadPrefix/{asset}") {
        install(NoStoreHeadersPlugin)
        install(PureResponseWritePlugin)
        get {
            call.trackBusinessDisconnect()
            val routeLabel = "GET $EnvironmentCliDownloadPrefix/{asset}"
            val asset = call.parameters["asset"].orEmpty()
            val acceptGzip = acceptsCliGzip(call.request.headers.getAll(HttpHeaders.AcceptEncoding).orEmpty())
            when (val resolved = cliAssets.resolveAsset(asset, acceptGzip)) {
                CliAssetResolution.InvalidName ->
                    call.respondWithPureWrite(
                        routeLabel, HttpStatusCode.BadRequest, environmentConnectLogger,
                        CloudErrorResponse("Unsupported CLI asset name."),
                    )
                is CliAssetResolution.Missing ->
                    call.respondWithPureWrite(
                        routeLabel, HttpStatusCode.NotFound, environmentConnectLogger,
                        CloudErrorResponse(
                            "CLI asset '${resolved.assetName}' is not staged on this backend." +
                                resolved.upstreamStatus?.let { " Release server returned HTTP $it." }.orEmpty(),
                        ),
                    )
                is CliAssetResolution.Failed -> {
                    val failure = call.publicFailure()
                    environmentConnectLogger.error {
                        "CLI asset ${resolved.assetName} failed (requestId=${failure.requestId}, " +
                            "upstreamStatus=${resolved.upstreamStatus}): ${resolved.details.singleLineDiagnostic()}"
                    }
                    call.respondWithPureWrite(routeLabel, resolved.responseStatus, environmentConnectLogger, failure)
                }
                is CliAssetResolution.Checksums ->
                    call.withPureResponseWriteScope(routeLabel, HttpStatusCode.OK, environmentConnectLogger) {
                        call.respondBytes(resolved.bytes, ContentType.Text.Plain.withParameter("charset", "utf-8"))
                    }
                is CliAssetResolution.Binary ->
                    call.respondCliBinary(routeLabel, resolved.asset)
            }
        }
    }

    authEndpoint(protocolVersion, AuthRoutes.redeemEnvironment) { input ->
        if (request.headers[HttpHeaders.Authorization] != null) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        val ip = clientIpRateLimitKey(this, trustedProxies)
        when (val result = environmentAuth.redeem(connectStore, ip, input)) {
            RedeemEnrollmentResult.RateLimited -> rejectBusiness(BusinessErrorCode.RATE_LIMITED)
            RedeemEnrollmentResult.InvalidOrExpired -> rejectBusiness(BusinessErrorCode.INVALID_ACCESS_TARGET)
            is RedeemEnrollmentResult.Redeemed -> result.response
        }
    }
}

private fun parseConnectEndpointOrNull(rawUrl: String): NormalizedBackendEndpoint? {
    val endpoint = runCatching { parseNormalizedBackendEndpoint(rawUrl) }.getOrNull() ?: return null
    if (!endpoint.isSecure && !isLoopbackEndpoint(endpoint)) return null
    return endpoint
}

private fun acceptsCliGzip(values: List<String>): Boolean {
    val qualities = values.flatMap { it.split(',') }.associate { item ->
        val fields = item.split(';')
        val q = fields.drop(1).firstOrNull { it.substringBefore('=').trim().equals("q", ignoreCase = true) }
        fields.first().trim().lowercase() to if (q == null) 1.0 else q.substringAfter('=', "").trim()
            .toDoubleOrNull()?.takeIf { it in 0.0..1.0 }.let { it ?: 0.0 }
    }
    return (qualities["gzip"] ?: qualities["*"] ?: 0.0) > 0.0
}

private fun requireConnectManifestTarget(
    manifest: EnvironmentCliManifest,
    label: String,
): EnvironmentCliTarget {
    require(
        manifest.schemaVersion == EnvironmentCliManifestSchemaVersion &&
            manifest.schemaVersion == ExpectedCliManifestSchemaVersion,
    ) { "Connect script requires CLI manifest schema_version=$ExpectedCliManifestSchemaVersion." }
    require(ReleaseVersionPattern.matches(manifest.version) && ".." !in manifest.version) {
        "Invalid CLI manifest version '${manifest.version}'."
    }
    require(ReleaseVersionPattern.matches(manifest.businessProtocol) && ".." !in manifest.businessProtocol) {
        "Invalid CLI manifest business_protocol '${manifest.businessProtocol}'."
    }
    val target = requireNotNull(manifest.targets[label]) {
        "CLI manifest is missing target '$label'."
    }
    val expectedPath = "$EnvironmentCliDownloadPrefix/${canonicalBinaryName(manifest.version, label)}"
    require(target.path == expectedPath) { "Invalid CLI manifest path for '$label'." }
    require(target.size in 1L..MaxCliBinaryBytes) { "Invalid CLI manifest size for '$label'." }
    require(Sha256LowerPattern.matches(target.sha256)) { "Invalid CLI manifest SHA-256 for '$label'." }
    return target
}

internal fun renderUnixConnectScript(
    backendUrl: String,
    manifest: EnvironmentCliManifest,
    publicStaticBaseUrl: String?,
): String {
    val endpoint = requireNotNull(parseConnectEndpointOrNull(backendUrl)) {
        "Connect script requires HTTPS or an explicit loopback backend origin."
    }
    val safeUrl = endpoint.httpBaseUrl
    val safeVer = manifest.version
    val linuxX64 = requireConnectManifestTarget(manifest, "linux-x64")
    val linuxArm64 = requireConnectManifestTarget(manifest, "linux-arm64")
    val macosArm64 = requireConnectManifestTarget(manifest, "macos-arm64")
    val effectiveStatic = effectiveCliStaticOrigin(safeUrl, publicStaticBaseUrl)
    val isOfficialFlag = if (safeUrl == OfficialCliReleaseOrigin) "1" else "0"
    val needsLoopbackConsentFlag = if (!endpoint.isSecure) "1" else "0"
    val usageCurlProto = if (endpoint.isSecure) "=https" else "=http"

    fun targetCaseBranch(label: String, target: EnvironmentCliTarget): String {
        val fileName = canonicalBinaryName(safeVer, label)
        val gzipFlag = if (target.gzipAvailable) "1" else "0"
        return """
            $label)
              EXPECTED_NAME=${posixSingleQuote(fileName)}
              EXPECTED_PATH=${posixSingleQuote(target.path)}
              EXPECTED_SIZE=${target.size}
              EXPECTED_SHA256=${posixSingleQuote(target.sha256)}
              EXPECTED_GZIP_AVAILABLE=$gzipFlag
              ;;
        """.trimIndent().prependIndent("          ")
    }

    val targetBranches = listOf(
        targetCaseBranch("linux-x64", linuxX64),
        targetCaseBranch("linux-arm64", linuxArm64),
        targetCaseBranch("macos-arm64", macosArm64),
    ).joinToString("\n")

    return """
        #!/usr/bin/env sh
        set -eu

        SNAPSHOT_BACKEND_URL=${posixSingleQuote(safeUrl)}
        SNAPSHOT_CLI_VERSION=${posixSingleQuote(safeVer)}
        SNAPSHOT_PROTOCOL=${posixSingleQuote(manifest.businessProtocol)}
        OFFICIAL_BACKEND_URL=${posixSingleQuote(OfficialCliReleaseOrigin)}
        STATIC_ORIGIN=${posixSingleQuote(effectiveStatic.orEmpty())}
        IS_OFFICIAL_ORIGIN=$isOfficialFlag
        NEEDS_LOOPBACK_CONSENT=$needsLoopbackConsentFlag
        USAGE_CURL_PROTO=${posixSingleQuote(usageCurlProto)}
        BACKEND_CURL_PROTO="=https"
        LOOPBACK_CONSENT="0"
        MAX_BINARY_BYTES=$MaxCliBinaryBytes
        GZIP_OVERHEAD_BYTES=$CliGzipOverheadAllowanceBytes
        DOWNLOAD_BUDGET_SEC=$CliDownloadBudgetSeconds
        STATIC_TIMEOUT_SEC=$CliStaticDownloadTimeoutSeconds

        TOKEN=""
        ENV_NAME=""
        SCOPE=""
        INSTALL_DIR=""
        FOREGROUND=0

        require_opt_arg() {
          if [ "${'$'}#" -lt 2 ] || [ -z "${'$'}2" ]; then
            echo "Missing value for ${'$'}1." >&2
            exit 1
          fi
        }

        strip_trailing_slashes() {
          v="${'$'}1"
          while [ "${'$'}{v%/}" != "${'$'}v" ]; do
            v="${'$'}{v%/}"
          done
          printf '%s' "${'$'}v"
        }

        while [ "${'$'}#" -gt 0 ]; do
          case "${'$'}1" in
            --token)
              require_opt_arg "${'$'}@"
              TOKEN="${'$'}2"
              shift 2
              ;;
            --name)
              require_opt_arg "${'$'}@"
              ENV_NAME="${'$'}2"
              shift 2
              ;;
            --scope)
              require_opt_arg "${'$'}@"
              case "${'$'}2" in
                user|tenant) SCOPE="${'$'}2"; shift 2 ;;
                *) echo "Expected --scope user|tenant." >&2; exit 1 ;;
              esac
              ;;
            --install-dir)
              require_opt_arg "${'$'}@"
              INSTALL_DIR="${'$'}2"
              shift 2
              ;;
            --foreground)
              FOREGROUND=1
              shift 1
              ;;
            --backend-url)
              require_opt_arg "${'$'}@"
              REQ_URL=${'$'}(strip_trailing_slashes "${'$'}2")
              if [ "${'$'}REQ_URL" != "${'$'}SNAPSHOT_BACKEND_URL" ]; then
                echo "Refusing --backend-url override outside this script's trusted snapshot (${'$'}SNAPSHOT_BACKEND_URL)." >&2
                exit 1
              fi
              shift 2
              ;;
            --version)
              require_opt_arg "${'$'}@"
              if [ "${'$'}2" != "${'$'}SNAPSHOT_CLI_VERSION" ]; then
                echo "Refusing --version override outside this script's trusted snapshot (${'$'}SNAPSHOT_CLI_VERSION)." >&2
                exit 1
              fi
              shift 2
              ;;
            -h|--help)
              echo "Usage: curl -qfsS --proto '${'$'}USAGE_CURL_PROTO' ${'$'}SNAPSHOT_BACKEND_URL/connect.sh | sh -s -- --token <TOKEN> [--install-dir <DIR>] [--name <NAME>] [--scope user|tenant] [--foreground]"
              exit 0
              ;;
            *)
              echo "Unknown option: ${'$'}1" >&2
              exit 1
              ;;
          esac
        done

        if [ -z "${'$'}TOKEN" ]; then
          echo "Missing required --token <enrollment-token>." >&2
          exit 1
        fi

        if [ "${'$'}NEEDS_LOOPBACK_CONSENT" -eq 1 ]; then
          if [ "${'$'}{${AllowInsecureLoopbackEnvironmentVariable}:-}" != "1" ]; then
            echo "Plain HTTP loopback backend (${'$'}SNAPSHOT_BACKEND_URL) requires explicit consent via ${AllowInsecureLoopbackEnvironmentVariable}=1." >&2
            exit 1
          fi
          LOOPBACK_CONSENT="1"
          BACKEND_CURL_PROTO="=http"
        else
          LOOPBACK_CONSENT="0"
          BACKEND_CURL_PROTO="=https"
          unset ${AllowInsecureLoopbackEnvironmentVariable}
        fi

        if [ -z "${'$'}{HOME:-}" ]; then
          echo "HOME is not set." >&2
          exit 1
        fi

        normalize_abs_dir() {
          raw_dir="${'$'}1"
          nl=${'$'}(printf '\n_')
          nl="${'$'}{nl%_}"
          cr=${'$'}(printf '\r')
          case "${'$'}raw_dir" in
            *"${'$'}nl"*|*"${'$'}cr"*)
              echo "Install directory must not contain control characters." >&2
              return 1
              ;;
            /*) ;;
            *)
              echo "Install directory must be an absolute path: ${'$'}raw_dir" >&2
              return 1
              ;;
          esac
          case "/${'$'}raw_dir/" in
            */../*)
              echo "Install directory must not contain '..' segments: ${'$'}raw_dir" >&2
              return 1
              ;;
          esac
          printf '%s\n' "${'$'}raw_dir" | awk '
            {
              gsub(/\/+/, "/")
              while (sub(/\/\.(\/|$)/, "/")) {}
              if (length(${'$'}0) > 1) sub(/\/${'$'}/, "")
              print
            }
          '
        }

        OFFICIAL_INSTALL_DIR=${'$'}(normalize_abs_dir "${'$'}HOME/.local/bin")
        if [ "${'$'}IS_OFFICIAL_ORIGIN" -eq 1 ]; then
          if [ -z "${'$'}INSTALL_DIR" ]; then
            RESOLVED_INSTALL_DIR="${'$'}OFFICIAL_INSTALL_DIR"
          else
            RESOLVED_INSTALL_DIR=${'$'}(normalize_abs_dir "${'$'}INSTALL_DIR")
          fi
        else
          if [ -z "${'$'}INSTALL_DIR" ]; then
            echo "Self-hosted backend (${'$'}SNAPSHOT_BACKEND_URL) requires an explicit --install-dir <private-directory> separate from ${'$'}OFFICIAL_INSTALL_DIR." >&2
            exit 1
          fi
          RESOLVED_INSTALL_DIR=${'$'}(normalize_abs_dir "${'$'}INSTALL_DIR")
          if [ "${'$'}RESOLVED_INSTALL_DIR" = "${'$'}OFFICIAL_INSTALL_DIR" ]; then
            echo "Self-hosted installation must not occupy the official default directory (${'$'}OFFICIAL_INSTALL_DIR)." >&2
            exit 1
          fi
          if [ -d "${'$'}RESOLVED_INSTALL_DIR" ] && [ -d "${'$'}OFFICIAL_INSTALL_DIR" ]; then
            phys_install=${'$'}(cd -P -- "${'$'}RESOLVED_INSTALL_DIR" 2>/dev/null && pwd -P || true)
            phys_official=${'$'}(cd -P -- "${'$'}OFFICIAL_INSTALL_DIR" 2>/dev/null && pwd -P || true)
            if [ -n "${'$'}phys_install" ] && [ "${'$'}phys_install" = "${'$'}phys_official" ]; then
              echo "Self-hosted installation must not resolve to the official default directory (${'$'}OFFICIAL_INSTALL_DIR)." >&2
              exit 1
            fi
          fi
        fi

        if [ "${'$'}RESOLVED_INSTALL_DIR" = "/" ]; then
          echo "Install directory must not be '/'." >&2
          exit 1
        fi

        if ! printf 'x' | head -c 1 >/dev/null 2>&1; then
          echo "Cannot enforce bounded binary downloads: missing byte-capable head (-c)." >&2
          exit 1
        fi

        OS=${'$'}(uname -s)
        ARCH=${'$'}(uname -m)
        case "${'$'}OS/${'$'}ARCH" in
          Linux/x86_64|Linux/amd64) TARGET="linux-x64" ;;
          Linux/aarch64|Linux/arm64) TARGET="linux-arm64" ;;
          Darwin/arm64|Darwin/aarch64) TARGET="macos-arm64" ;;
          *)
            echo "Unsupported platform: ${'$'}OS/${'$'}ARCH" >&2
            exit 1
            ;;
        esac

        case "${'$'}TARGET" in
$targetBranches
          *)
            echo "No snapshot metadata for platform: ${'$'}TARGET" >&2
            exit 1
            ;;
        esac

        if [ "${'$'}EXPECTED_SIZE" -lt 1 ] || [ "${'$'}EXPECTED_SIZE" -gt "${'$'}MAX_BINARY_BYTES" ]; then
          echo "Invalid expected binary size in script snapshot." >&2
          exit 1
        fi

        umask 077
        TMP_DIR=${'$'}(mktemp -d)
        cleanup() {
          rm -rf "${'$'}TMP_DIR"
        }
        trap cleanup EXIT INT TERM

        sha256_file() {
          if command -v sha256sum >/dev/null 2>&1; then
            raw=${'$'}(sha256sum < "${'$'}1") || return 1
            printf '%s' "${'$'}{raw%% *}" | tr 'A-F' 'a-f'
          elif command -v shasum >/dev/null 2>&1; then
            raw=${'$'}(shasum -a 256 < "${'$'}1") || return 1
            printf '%s' "${'$'}{raw%% *}" | tr 'A-F' 'a-f'
          elif command -v openssl >/dev/null 2>&1; then
            raw=${'$'}(openssl dgst -sha256 < "${'$'}1") || return 1
            printf '%s' "${'$'}{raw##* }" | tr 'A-F' 'a-f'
          else
            echo "Cannot verify SHA-256 checksum: missing sha256sum/shasum/openssl." >&2
            return 1
          fi
        }

        verify_arch_header() {
          hdr_hex=${'$'}(head -c 32 "${'$'}1" | od -An -tx1 | tr 'A-F' 'a-f' | tr -d ' \n\r\t')
          [ "${'$'}{#hdr_hex}" -eq 64 ] || return 1
          case "${'$'}TARGET" in
            linux-x64)
              case "${'$'}hdr_hex" in
                7f454c46020101??????????????????02003e00*|7f454c46020101??????????????????03003e00*) return 0 ;;
                *) return 1 ;;
              esac
              ;;
            linux-arm64)
              case "${'$'}hdr_hex" in
                7f454c46020101??????????????????0200b700*|7f454c46020101??????????????????0300b700*) return 0 ;;
                *) return 1 ;;
              esac
              ;;
            macos-arm64)
              case "${'$'}hdr_hex" in
                cffaedfe0c000001????????02000000*) return 0 ;;
                *) return 1 ;;
              esac
              ;;
            *)
              return 1
              ;;
          esac
        }

        verify_binary() {
          actual_size=${'$'}(wc -c < "${'$'}1" | tr -d ' \t\r\n')
          [ "${'$'}actual_size" = "${'$'}EXPECTED_SIZE" ] || return 1
          actual_sha=${'$'}(sha256_file "${'$'}1") || return 1
          [ "${'$'}actual_sha" = "${'$'}EXPECTED_SHA256" ] || return 1
          verify_arch_header "${'$'}1" || return 1
          return 0
        }

        download_bounded() {
          dl_url="${'$'}1"
          dl_dest="${'$'}2"
          dl_hdr="${'$'}3"
          dl_proto="${'$'}4"
          dl_timeout="${'$'}5"
          dl_max="${'$'}6"
          dl_accept_enc="${'$'}7"
          dl_limit=${'$'}((dl_max + 1))
          rm -f "${'$'}dl_dest" "${'$'}dl_hdr"
          curl -q -fsS --proto "${'$'}dl_proto" --max-redirs 0 --globoff \
            --max-filesize "${'$'}dl_max" --max-time "${'$'}dl_timeout" \
            -H "Accept-Encoding: ${'$'}dl_accept_enc" \
            -D "${'$'}dl_hdr" -- "${'$'}dl_url" | head -c "${'$'}dl_limit" > "${'$'}dl_dest" || return 1
          [ -f "${'$'}dl_hdr" ] || return 1
          status_info=${'$'}(awk '
            /^HTTP\// {
              if (${'$'}2 == "200" && tolower(${'$'}0) ~ /connection established/) next
              c++
              code = ${'$'}2
            }
            END { printf "%d %s\n", c + 0, code }
          ' "${'$'}dl_hdr")
          [ "${'$'}status_info" = "1 200" ] || return 1
          dl_size=${'$'}(wc -c < "${'$'}dl_dest" | tr -d ' \t\r\n')
          [ "${'$'}dl_size" -ge 1 ] && [ "${'$'}dl_size" -le "${'$'}dl_max" ] || return 1
          return 0
        }

        decompress_bounded() {
          src_gz="${'$'}1"
          dst_bin="${'$'}2"
          rm -f "${'$'}dst_bin"
          gzip -dc "${'$'}src_gz" | head -c "${'$'}((EXPECTED_SIZE + 1))" > "${'$'}dst_bin" || true
          [ -f "${'$'}dst_bin" ] || return 1
        }

        START_EPOCH=${'$'}(date +%s)
        WIRE_PATH="${'$'}TMP_DIR/download.part"
        HDR_PATH="${'$'}TMP_DIR/response.headers"
        BIN_PATH="${'$'}TMP_DIR/kodex.verified"
        VERIFIED=0
        MAX_GZIP_WIRE=${'$'}((EXPECTED_SIZE + GZIP_OVERHEAD_BYTES))

        echo "Downloading Kodex ${'$'}SNAPSHOT_CLI_VERSION (${'$'}TARGET)..."

        if [ -n "${'$'}STATIC_ORIGIN" ] && [ "${'$'}EXPECTED_GZIP_AVAILABLE" -eq 1 ] && command -v gzip >/dev/null 2>&1; then
          oss_url="${'$'}STATIC_ORIGIN/cli/${'$'}SNAPSHOT_CLI_VERSION/${'$'}EXPECTED_NAME.gz"
          if download_bounded "${'$'}oss_url" "${'$'}WIRE_PATH" "${'$'}HDR_PATH" "=https" "${'$'}STATIC_TIMEOUT_SEC" "${'$'}MAX_GZIP_WIRE" "identity" \
            && ! grep -qi '^content-encoding:' "${'$'}HDR_PATH" \
            && decompress_bounded "${'$'}WIRE_PATH" "${'$'}BIN_PATH" \
            && verify_binary "${'$'}BIN_PATH"; then
            VERIFIED=1
          fi
          rm -f "${'$'}WIRE_PATH" "${'$'}HDR_PATH"
          if [ "${'$'}VERIFIED" -ne 1 ]; then
            rm -f "${'$'}BIN_PATH"
            echo "Static download or verification failed; retrying once from backend." >&2
          fi
        fi

        if [ "${'$'}VERIFIED" -ne 1 ]; then
          now_epoch=${'$'}(date +%s)
          elapsed=${'$'}((now_epoch - START_EPOCH))
          if [ "${'$'}elapsed" -lt 0 ]; then
            elapsed=0
          fi
          remaining=${'$'}((DOWNLOAD_BUDGET_SEC - elapsed))
          if [ "${'$'}remaining" -le 0 ]; then
            echo "Download budget (${'$'}DOWNLOAD_BUDGET_SEC s) exhausted before backend fallback." >&2
            exit 1
          fi
          backend_accept="identity"
          backend_max_wire="${'$'}EXPECTED_SIZE"
          if [ "${'$'}EXPECTED_GZIP_AVAILABLE" -eq 1 ] && command -v gzip >/dev/null 2>&1; then
            backend_accept="gzip"
            backend_max_wire="${'$'}MAX_GZIP_WIRE"
          fi
          backend_url="${'$'}SNAPSHOT_BACKEND_URL${'$'}EXPECTED_PATH"
          if download_bounded "${'$'}backend_url" "${'$'}WIRE_PATH" "${'$'}HDR_PATH" "${'$'}BACKEND_CURL_PROTO" "${'$'}remaining" "${'$'}backend_max_wire" "${'$'}backend_accept"; then
            ce_count=${'$'}(awk '{ l = tolower(${'$'}0); if (l ~ /^content-encoding:[ \t]*/) c++ } END { print c + 0 }' "${'$'}HDR_PATH")
            ce_val=${'$'}(awk '{
              l = ${'$'}0
              sub(/\r${'$'}/, "", l)
              l = tolower(l)
              if (l ~ /^content-encoding:[ \t]*/) {
                sub(/^content-encoding:[ \t]*/, "", l)
                sub(/[ \t]+${'$'}/, "", l)
                print l
                exit
              }
            }' "${'$'}HDR_PATH")
            if [ "${'$'}ce_count" -eq 0 ] || { [ "${'$'}ce_count" -eq 1 ] && [ "${'$'}ce_val" = "identity" ]; }; then
              mv -f "${'$'}WIRE_PATH" "${'$'}BIN_PATH"
              if verify_binary "${'$'}BIN_PATH"; then
                VERIFIED=1
              fi
            elif [ "${'$'}ce_count" -eq 1 ] && [ "${'$'}ce_val" = "gzip" ] && [ "${'$'}backend_accept" = "gzip" ]; then
              if decompress_bounded "${'$'}WIRE_PATH" "${'$'}BIN_PATH" && verify_binary "${'$'}BIN_PATH"; then
                VERIFIED=1
              fi
            fi
          fi
          rm -f "${'$'}WIRE_PATH" "${'$'}HDR_PATH"
          if [ "${'$'}VERIFIED" -ne 1 ]; then
            rm -f "${'$'}BIN_PATH"
            echo "Download or verification failed for ${'$'}EXPECTED_NAME." >&2
            exit 1
          fi
        fi

        chmod 0700 "${'$'}BIN_PATH"

        validate_binding_field() {
          f="${'$'}1"
          [ -n "${'$'}f" ] || return 1
          nl=${'$'}(printf '\n_')
          nl="${'$'}{nl%_}"
          cr=${'$'}(printf '\r')
          case "${'$'}f" in
            *"${'$'}nl"*|*"${'$'}cr"*) return 1 ;;
          esac
          return 0
        }

        for binding_field in \
          "${'$'}RESOLVED_INSTALL_DIR" \
          "${'$'}SNAPSHOT_BACKEND_URL" \
          "${'$'}SNAPSHOT_CLI_VERSION" \
          "${'$'}EXPECTED_SHA256" \
          "${'$'}LOOPBACK_CONSENT"; do
          validate_binding_field "${'$'}binding_field" || {
            echo "Invalid install-only binding parameter." >&2
            exit 1
          }
        done

        BINDING_INPUT_PATH="${'$'}TMP_DIR/install.binding"
        EXPECTED_RECEIPT_PATH="${'$'}TMP_DIR/install.expected"
        ACTUAL_RECEIPT_PATH="${'$'}TMP_DIR/install.actual"
        printf 'KODEX-INSTALLED-V1\n%s\n%s\n%s\n%s\n%s\n' \
          "${'$'}RESOLVED_INSTALL_DIR" \
          "${'$'}SNAPSHOT_BACKEND_URL" \
          "${'$'}SNAPSHOT_CLI_VERSION" \
          "${'$'}EXPECTED_SHA256" \
          "${'$'}LOOPBACK_CONSENT" > "${'$'}BINDING_INPUT_PATH"
        EXPECTED_BINDING_SHA=${'$'}(sha256_file "${'$'}BINDING_INPUT_PATH")
        rm -f "${'$'}BINDING_INPUT_PATH"
        if ! printf '%s\n' "${'$'}EXPECTED_BINDING_SHA" | grep -Eq '^[0-9a-f]{64}${'$'}'; then
          echo "Failed to compute expected install binding SHA-256." >&2
          exit 1
        fi
        printf 'KODEX-INSTALLED-V1 %s\n' "${'$'}EXPECTED_BINDING_SHA" > "${'$'}EXPECTED_RECEIPT_PATH"

        set +e
        "${'$'}BIN_PATH" launcher --install-only-v1 \
          "${'$'}RESOLVED_INSTALL_DIR" \
          "${'$'}SNAPSHOT_BACKEND_URL" \
          "${'$'}SNAPSHOT_CLI_VERSION" \
          "${'$'}EXPECTED_SHA256" \
          "${'$'}LOOPBACK_CONSENT" </dev/null > "${'$'}ACTUAL_RECEIPT_PATH"
        INSTALL_EXIT=${'$'}?
        set -e
        if [ "${'$'}INSTALL_EXIT" -ne 0 ]; then
          echo "Kodex install-only mode failed (exit ${'$'}INSTALL_EXIT)." >&2
          exit 1
        fi

        expected_receipt_len=${'$'}(wc -c < "${'$'}EXPECTED_RECEIPT_PATH" | tr -d ' \t\r\n')
        actual_receipt_len=${'$'}(wc -c < "${'$'}ACTUAL_RECEIPT_PATH" | tr -d ' \t\r\n')
        if [ "${'$'}actual_receipt_len" != "${'$'}expected_receipt_len" ]; then
          echo "Kodex install-only mode returned unexpected stdout receipt." >&2
          exit 1
        fi
        if command -v cmp >/dev/null 2>&1; then
          cmp -s "${'$'}ACTUAL_RECEIPT_PATH" "${'$'}EXPECTED_RECEIPT_PATH" || {
            echo "Kodex install-only mode receipt mismatch; refusing enroll." >&2
            exit 1
          }
        else
          expected_receipt_sha=${'$'}(sha256_file "${'$'}EXPECTED_RECEIPT_PATH")
          actual_receipt_sha=${'$'}(sha256_file "${'$'}ACTUAL_RECEIPT_PATH")
          if [ "${'$'}actual_receipt_sha" != "${'$'}expected_receipt_sha" ]; then
            echo "Kodex install-only mode receipt mismatch; refusing enroll." >&2
            exit 1
          fi
        fi
        rm -f "${'$'}EXPECTED_RECEIPT_PATH" "${'$'}ACTUAL_RECEIPT_PATH"

        INSTALLED_BIN="${'$'}{RESOLVED_INSTALL_DIR}/kodex"
        if [ ! -f "${'$'}INSTALLED_BIN" ] || [ ! -x "${'$'}INSTALLED_BIN" ]; then
          echo "Installed Kodex entry not executable at ${'$'}INSTALLED_BIN after install receipt." >&2
          exit 1
        fi

        set -- "${'$'}INSTALLED_BIN" daemon enroll \
          --backend-url "${'$'}SNAPSHOT_BACKEND_URL" \
          --token "${'$'}TOKEN" \
          --kodex-bin "${'$'}INSTALLED_BIN"
        if [ -n "${'$'}ENV_NAME" ]; then
          set -- "${'$'}@" --name "${'$'}ENV_NAME"
        fi
        if [ -n "${'$'}SCOPE" ]; then
          set -- "${'$'}@" --scope "${'$'}SCOPE"
        fi
        if [ "${'$'}FOREGROUND" -eq 1 ]; then
          set -- "${'$'}@" --foreground
        fi
        if [ "${'$'}LOOPBACK_CONSENT" = "1" ]; then
          set -- "${'$'}@" --allow-insecure-local
        fi
        echo "Installed Kodex ${'$'}SNAPSHOT_CLI_VERSION to ${'$'}INSTALLED_BIN"
        cleanup
        trap - EXIT INT TERM
        exec "${'$'}@" </dev/null
    """.trimIndent() + "\n"
}

internal fun renderWindowsConnectScript(
    backendUrl: String,
    manifest: EnvironmentCliManifest,
    publicStaticBaseUrl: String?,
): String {
    val endpoint = requireNotNull(parseConnectEndpointOrNull(backendUrl)) {
        "Connect script requires HTTPS or an explicit loopback backend origin."
    }
    val safeUrl = endpoint.httpBaseUrl
    val safeVer = manifest.version
    val target = requireConnectManifestTarget(manifest, "windows-x64")
    val expectedName = canonicalBinaryName(safeVer, "windows-x64")
    val effectiveStatic = effectiveCliStaticOrigin(safeUrl, publicStaticBaseUrl)
    val isOfficialLiteral = if (safeUrl == OfficialCliReleaseOrigin) "\$true" else "\$false"
    val needsLoopbackConsentLiteral = if (!endpoint.isSecure) "\$true" else "\$false"
    val gzipAvailableLiteral = if (target.gzipAvailable) "\$true" else "\$false"

    return """
        param(
            [Parameter(Mandatory=${'$'}true)][string]${'$'}Token,
            [switch]${'$'}Foreground,
            [string]${'$'}Name = "",
            [ValidateSet('user','tenant')][string]${'$'}Scope,
            [string]${'$'}InstallDir = "",
            [string]${'$'}BackendUrl = ${psSingleQuote(safeUrl)},
            [string]${'$'}Version = ${psSingleQuote(safeVer)}
        )
        ${'$'}ErrorActionPreference = "Stop"

        ${'$'}snapshotBackendUrl = ${psSingleQuote(safeUrl)}
        ${'$'}snapshotVersion = ${psSingleQuote(safeVer)}
        ${'$'}snapshotProtocol = ${psSingleQuote(manifest.businessProtocol)}
        ${'$'}officialBackendUrl = ${psSingleQuote(OfficialCliReleaseOrigin)}
        ${'$'}staticOrigin = ${psSingleQuote(effectiveStatic.orEmpty())}
        ${'$'}isOfficialOrigin = $isOfficialLiteral
        ${'$'}needsLoopbackConsent = $needsLoopbackConsentLiteral
        ${'$'}loopbackConsent = "0"
        ${'$'}allowLoopbackHttp = ${'$'}false
        ${'$'}expectedName = ${psSingleQuote(expectedName)}
        ${'$'}expectedPath = ${psSingleQuote(target.path)}
        ${'$'}expectedSize = [long]${target.size}
        ${'$'}expectedHash = ${psSingleQuote(target.sha256)}
        ${'$'}gzipAvailable = $gzipAvailableLiteral
        ${'$'}maxBinaryBytes = [long]$MaxCliBinaryBytes
        ${'$'}gzipOverheadBytes = [long]$CliGzipOverheadAllowanceBytes
        ${'$'}downloadBudgetSec = $CliDownloadBudgetSeconds
        ${'$'}staticTimeoutSec = $CliStaticDownloadTimeoutSeconds

        if ([string]::IsNullOrWhiteSpace(${'$'}Token)) {
            throw "Missing required -Token <enrollment-token>."
        }
        ${'$'}normalizedBackendUrl = ${'$'}BackendUrl.TrimEnd('/')
        if (${'$'}normalizedBackendUrl -cne ${'$'}snapshotBackendUrl) {
            throw "Refusing -BackendUrl override outside this script's trusted snapshot (${'$'}snapshotBackendUrl)."
        }
        if (${'$'}Version -cne ${'$'}snapshotVersion) {
            throw "Refusing -Version override outside this script's trusted snapshot (${'$'}snapshotVersion)."
        }
        if (${'$'}expectedSize -lt 1 -or ${'$'}expectedSize -gt ${'$'}maxBinaryBytes) {
            throw "Invalid expected binary size in script snapshot."
        }

        if (${'$'}needsLoopbackConsent) {
            if ([System.Environment]::GetEnvironmentVariable("${AllowInsecureLoopbackEnvironmentVariable}") -cne "1") {
                throw "Plain HTTP loopback backend (${'$'}snapshotBackendUrl) requires explicit consent via ${AllowInsecureLoopbackEnvironmentVariable}=1."
            }
            ${'$'}loopbackConsent = "1"
            ${'$'}allowLoopbackHttp = ${'$'}true
        } else {
            ${'$'}loopbackConsent = "0"
            ${'$'}allowLoopbackHttp = ${'$'}false
        }

        ${'$'}arch = [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString().ToLowerInvariant()
        if (${'$'}arch -ne "x64") {
            throw "Unsupported Windows architecture: ${'$'}arch (expected x64)."
        }

        if ([string]::IsNullOrWhiteSpace(${'$'}env:LOCALAPPDATA)) {
            throw "LOCALAPPDATA is not set."
        }

        function Resolve-KodexInstallDir([string]${'$'}RawDir) {
            if (${'$'}RawDir -match '[\x00-\x1F\x7F]') {
                throw "InstallDir must not contain control characters."
            }
            if (${'$'}RawDir -notmatch '^[A-Za-z]:\\') {
                throw "InstallDir must be a local absolute drive path: ${'$'}RawDir"
            }
            if (${'$'}RawDir -match '(^|[\\/])\.\.([\\/]|${'$'})') {
                throw "InstallDir must not contain '..' segments: ${'$'}RawDir"
            }
            ${'$'}fullDir = [System.IO.Path]::GetFullPath(${'$'}RawDir)
            if (${'$'}fullDir -match '^[A-Za-z]:\\?${'$'}') {
                throw "InstallDir must not be a drive root: ${'$'}RawDir"
            }
            return ${'$'}fullDir.TrimEnd('\')
        }

        ${'$'}officialInstallDir = [System.IO.Path]::GetFullPath((Join-Path ${'$'}env:LOCALAPPDATA "kodex\bin")).TrimEnd('\')
        if (${'$'}isOfficialOrigin) {
            if ([string]::IsNullOrWhiteSpace(${'$'}InstallDir)) {
                ${'$'}resolvedInstallDir = ${'$'}officialInstallDir
            } else {
                ${'$'}resolvedInstallDir = Resolve-KodexInstallDir ${'$'}InstallDir
            }
        } else {
            if ([string]::IsNullOrWhiteSpace(${'$'}InstallDir)) {
                throw "Self-hosted backend (${'$'}snapshotBackendUrl) requires an explicit -InstallDir separate from ${'$'}officialInstallDir."
            }
            ${'$'}resolvedInstallDir = Resolve-KodexInstallDir ${'$'}InstallDir
            if ([string]::Equals(${'$'}resolvedInstallDir, ${'$'}officialInstallDir, [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "Self-hosted installation must not occupy the official default directory (${'$'}officialInstallDir)."
            }
        }

        Add-Type -AssemblyName System.Net.Http
        try {
            [System.Net.ServicePointManager]::SecurityProtocol = [System.Net.ServicePointManager]::SecurityProtocol -bor [System.Net.SecurityProtocolType]::Tls12
        } catch {}

        function Test-KodexPe32PlusAmd64([string]${'$'}Path, [long]${'$'}ExpectedLen) {
            ${'$'}fs = [System.IO.File]::OpenRead(${'$'}Path)
            try {
                if (${'$'}fs.Length -ne ${'$'}ExpectedLen -or ${'$'}fs.Length -lt 64) { return ${'$'}false }
                ${'$'}dos = New-Object byte[] 64
                if (${'$'}fs.Read(${'$'}dos, 0, 64) -ne 64) { return ${'$'}false }
                if (${'$'}dos[0] -ne 0x4D -or ${'$'}dos[1] -ne 0x5A) { return ${'$'}false }
                ${'$'}peOffset = [long][System.BitConverter]::ToUInt32(${'$'}dos, 0x3C)
                if (${'$'}peOffset -lt 0x40 -or ${'$'}peOffset -gt 65536 -or (${'$'}peOffset + 26) -gt ${'$'}fs.Length) { return ${'$'}false }
                ${'$'}fs.Seek(${'$'}peOffset, [System.IO.SeekOrigin]::Begin) | Out-Null
                ${'$'}pe = New-Object byte[] 26
                if (${'$'}fs.Read(${'$'}pe, 0, 26) -ne 26) { return ${'$'}false }
                if (${'$'}pe[0] -ne 0x50 -or ${'$'}pe[1] -ne 0x45 -or ${'$'}pe[2] -ne 0x00 -or ${'$'}pe[3] -ne 0x00) { return ${'$'}false }
                ${'$'}machine = [System.BitConverter]::ToUInt16(${'$'}pe, 4)
                if (${'$'}machine -ne 0x8664) { return ${'$'}false }
                ${'$'}optSize = [System.BitConverter]::ToUInt16(${'$'}pe, 20)
                if (${'$'}optSize -lt 2 -or (${'$'}peOffset + 24 + ${'$'}optSize) -gt ${'$'}fs.Length) { return ${'$'}false }
                ${'$'}chars = [System.BitConverter]::ToUInt16(${'$'}pe, 22)
                if (((${'$'}chars -band 0x0002) -eq 0) -or ((${'$'}chars -band 0x2000) -ne 0)) { return ${'$'}false }
                ${'$'}optMagic = [System.BitConverter]::ToUInt16(${'$'}pe, 24)
                return (${'$'}optMagic -eq 0x020B)
            } finally {
                ${'$'}fs.Dispose()
            }
        }

        function Invoke-KodexVerifiedDownload(
            [string]${'$'}Url,
            [string]${'$'}Destination,
            [int]${'$'}TimeoutSec,
            [bool]${'$'}RequireBareGzip,
            [bool]${'$'}AllowHttpLoopback
        ) {
            ${'$'}uri = [System.Uri]${'$'}Url
            if (${'$'}uri.UserInfo) { throw "Download URL must not contain credentials." }
            if (${'$'}uri.Scheme -eq 'https') {
            } elseif (${'$'}AllowHttpLoopback -and ${'$'}uri.Scheme -eq 'http' -and (${'$'}uri.Host -eq 'localhost' -or ${'$'}uri.Host -eq '127.0.0.1' -or ${'$'}uri.Host -eq '[::1]' -or ${'$'}uri.Host -eq '::1')) {
            } else {
                throw "HTTPS is required for download URL: ${'$'}Url"
            }

            ${'$'}handler = New-Object System.Net.Http.HttpClientHandler
            ${'$'}handler.AllowAutoRedirect = ${'$'}false
            ${'$'}handler.UseCookies = ${'$'}false
            ${'$'}handler.UseDefaultCredentials = ${'$'}false
            ${'$'}handler.PreAuthenticate = ${'$'}false
            ${'$'}handler.AutomaticDecompression = [System.Net.DecompressionMethods]::None
            ${'$'}client = New-Object System.Net.Http.HttpClient(${'$'}handler)
            ${'$'}client.Timeout = [System.TimeSpan]::FromSeconds(${'$'}TimeoutSec)
            ${'$'}cts = New-Object System.Threading.CancellationTokenSource([System.TimeSpan]::FromSeconds(${'$'}TimeoutSec))
            ${'$'}request = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Get, ${'$'}uri)
            try {
                if (${'$'}RequireBareGzip -or -not ${'$'}gzipAvailable) {
                    ${'$'}request.Headers.TryAddWithoutValidation("Accept-Encoding", "identity") | Out-Null
                } else {
                    ${'$'}request.Headers.TryAddWithoutValidation("Accept-Encoding", "gzip") | Out-Null
                }
                ${'$'}response = ${'$'}client.SendAsync(${'$'}request, [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead, ${'$'}cts.Token).GetAwaiter().GetResult()
                try {
                    if ([int]${'$'}response.StatusCode -ne 200) {
                        throw "Expected HTTP 200, received HTTP ${'$'}([int]${'$'}response.StatusCode)."
                    }
                    ${'$'}encodings = @(${'$'}response.Content.Headers.ContentEncoding | ForEach-Object { ${'$'}_.Trim().ToLowerInvariant() } | Where-Object { ${'$'}_ -and ${'$'}_ -ne 'identity' })
                    ${'$'}decompressGzip = ${'$'}false
                    if (${'$'}RequireBareGzip) {
                        if (${'$'}encodings.Count -gt 0) {
                            throw "Static object must be a bare gzip file without Content-Encoding."
                        }
                        ${'$'}decompressGzip = ${'$'}true
                    } else {
                        if (${'$'}encodings.Count -eq 0) {
                            ${'$'}decompressGzip = ${'$'}false
                        } elseif (${'$'}encodings.Count -eq 1 -and ${'$'}encodings[0] -eq 'gzip' -and ${'$'}gzipAvailable) {
                            ${'$'}decompressGzip = ${'$'}true
                        } else {
                            throw "Unexpected Content-Encoding on backend response."
                        }
                    }

                    ${'$'}maxWireBytes = if (${'$'}decompressGzip) { ${'$'}expectedSize + ${'$'}gzipOverheadBytes } else { ${'$'}expectedSize }
                    ${'$'}declaredLen = ${'$'}response.Content.Headers.ContentLength
                    if (${'$'}null -ne ${'$'}declaredLen -and ${'$'}declaredLen -gt ${'$'}maxWireBytes) {
                        throw "Download Content-Length (${'$'}declaredLen) exceeds allowed limit (${'$'}maxWireBytes)."
                    }
                    if (-not ${'$'}decompressGzip -and ${'$'}null -ne ${'$'}declaredLen -and ${'$'}declaredLen -ne ${'$'}expectedSize) {
                        throw "Download Content-Length (${'$'}declaredLen) does not match expected size (${'$'}expectedSize)."
                    }

                    ${'$'}wirePath = "${'$'}Destination.wire"
                    ${'$'}sha = [System.Security.Cryptography.SHA256]::Create()
                    try {
                        ${'$'}netStream = ${'$'}response.Content.ReadAsStreamAsync().GetAwaiter().GetResult()
                        try {
                            ${'$'}wireOut = [System.IO.File]::Create(${'$'}wirePath)
                            try {
                                ${'$'}buf = New-Object byte[] 16384
                                [long]${'$'}wireTotal = 0
                                while (${'$'}true) {
                                    ${'$'}cts.Token.ThrowIfCancellationRequested()
                                    ${'$'}n = ${'$'}netStream.ReadAsync(${'$'}buf, 0, ${'$'}buf.Length, ${'$'}cts.Token).GetAwaiter().GetResult()
                                    if (${'$'}n -le 0) { break }
                                    ${'$'}wireTotal += ${'$'}n
                                    if (${'$'}wireTotal -gt ${'$'}maxWireBytes) {
                                        throw "Download exceeded wire size limit (${'$'}maxWireBytes)."
                                    }
                                    ${'$'}wireOut.Write(${'$'}buf, 0, ${'$'}n)
                                }
                            } finally {
                                ${'$'}wireOut.Dispose()
                            }
                        } finally {
                            ${'$'}netStream.Dispose()
                        }

                        ${'$'}wireIn = [System.IO.File]::OpenRead(${'$'}wirePath)
                        try {
                            ${'$'}srcStream = if (${'$'}decompressGzip) {
                                New-Object System.IO.Compression.GZipStream(${'$'}wireIn, [System.IO.Compression.CompressionMode]::Decompress)
                            } else {
                                ${'$'}wireIn
                            }
                            try {
                                ${'$'}binOut = [System.IO.File]::Create(${'$'}Destination)
                                try {
                                    ${'$'}buf = New-Object byte[] 16384
                                    [long]${'$'}decodedTotal = 0
                                    while (${'$'}true) {
                                        ${'$'}cts.Token.ThrowIfCancellationRequested()
                                        ${'$'}n = ${'$'}srcStream.Read(${'$'}buf, 0, ${'$'}buf.Length)
                                        if (${'$'}n -le 0) { break }
                                        ${'$'}decodedTotal += ${'$'}n
                                        if (${'$'}decodedTotal -gt ${'$'}expectedSize) {
                                            throw "Decoded binary exceeded expected size (${'$'}expectedSize)."
                                        }
                                        ${'$'}sha.TransformBlock(${'$'}buf, 0, ${'$'}n, ${'$'}null, 0) | Out-Null
                                        ${'$'}binOut.Write(${'$'}buf, 0, ${'$'}n)
                                    }
                                    if (${'$'}decodedTotal -ne ${'$'}expectedSize) {
                                        throw "Decoded binary size (${'$'}decodedTotal) does not match expected size (${'$'}expectedSize)."
                                    }
                                } finally {
                                    ${'$'}binOut.Dispose()
                                }
                            } finally {
                                if (${'$'}decompressGzip) { ${'$'}srcStream.Dispose() }
                            }
                        } finally {
                            ${'$'}wireIn.Dispose()
                            Remove-Item -LiteralPath ${'$'}wirePath -Force -ErrorAction SilentlyContinue
                        }

                        ${'$'}sha.TransformFinalBlock([byte[]]@(), 0, 0) | Out-Null
                        ${'$'}actualHash = [System.BitConverter]::ToString(${'$'}sha.Hash).Replace('-', '').ToLowerInvariant()
                        if (${'$'}actualHash -cne ${'$'}expectedHash) {
                            throw "SHA-256 mismatch for ${'$'}expectedName."
                        }
                        if (-not (Test-KodexPe32PlusAmd64 ${'$'}Destination ${'$'}expectedSize)) {
                            throw "Executable header does not match PE32+ x64 for ${'$'}expectedName."
                        }
                    } finally {
                        ${'$'}sha.Dispose()
                        Remove-Item -LiteralPath ${'$'}wirePath -Force -ErrorAction SilentlyContinue
                    }
                } finally {
                    ${'$'}response.Dispose()
                }
            } finally {
                ${'$'}request.Dispose()
                ${'$'}cts.Dispose()
                ${'$'}client.Dispose()
                ${'$'}handler.Dispose()
            }
        }

        ${'$'}tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("kodex-connect-" + [guid]::NewGuid().ToString("N"))
        New-Item -ItemType Directory -Force -Path ${'$'}tmp | Out-Null
        try {
            ${'$'}binPath = Join-Path ${'$'}tmp "kodex.verified.exe"
            ${'$'}stopwatch = [System.Diagnostics.Stopwatch]::StartNew()
            ${'$'}verified = ${'$'}false
            Write-Host "Downloading Kodex ${'$'}snapshotVersion (windows-x64)..."

            if (${'$'}staticOrigin -and ${'$'}gzipAvailable) {
                try {
                    Invoke-KodexVerifiedDownload "${'$'}staticOrigin/cli/${'$'}snapshotVersion/${'$'}expectedName.gz" ${'$'}binPath ${'$'}staticTimeoutSec ${'$'}true ${'$'}false
                    ${'$'}verified = ${'$'}true
                } catch {
                    Remove-Item -LiteralPath ${'$'}binPath -Force -ErrorAction SilentlyContinue
                    Remove-Item -LiteralPath "${'$'}binPath.wire" -Force -ErrorAction SilentlyContinue
                    Write-Warning "Static download or verification failed; retrying once from backend."
                }
            }

            if (-not ${'$'}verified) {
                ${'$'}remainingSec = ${'$'}downloadBudgetSec - [int][System.Math]::Floor(${'$'}stopwatch.Elapsed.TotalSeconds)
                if (${'$'}remainingSec -le 0) {
                    throw "Download budget (${'$'}downloadBudgetSec s) exhausted before backend fallback."
                }
                try {
                    Invoke-KodexVerifiedDownload "${'$'}snapshotBackendUrl${'$'}expectedPath" ${'$'}binPath ${'$'}remainingSec ${'$'}false ${'$'}allowLoopbackHttp
                    ${'$'}verified = ${'$'}true
                } catch {
                    Remove-Item -LiteralPath ${'$'}binPath -Force -ErrorAction SilentlyContinue
                    Remove-Item -LiteralPath "${'$'}binPath.wire" -Force -ErrorAction SilentlyContinue
                    throw
                }
            }

            function Format-KodexWinArg([string]${'$'}Arg) {
                if (${'$'}null -eq ${'$'}Arg -or ${'$'}Arg.Length -eq 0) { return '""' }
                if (${'$'}Arg -notmatch '[\s"]') { return ${'$'}Arg }
                ${'$'}sb = New-Object System.Text.StringBuilder
                [void]${'$'}sb.Append('"')
                ${'$'}backslashes = 0
                for (${'$'}i = 0; ${'$'}i -lt ${'$'}Arg.Length; ${'$'}i++) {
                    ${'$'}ch = ${'$'}Arg[${'$'}i]
                    if (${'$'}ch -eq [char]'\') {
                        ${'$'}backslashes++
                    } elseif (${'$'}ch -eq [char]'"') {
                        [void]${'$'}sb.Append([char]'\', ${'$'}backslashes * 2 + 1)
                        [void]${'$'}sb.Append([char]'"')
                        ${'$'}backslashes = 0
                    } else {
                        if (${'$'}backslashes -gt 0) {
                            [void]${'$'}sb.Append([char]'\', ${'$'}backslashes)
                            ${'$'}backslashes = 0
                        }
                        [void]${'$'}sb.Append(${'$'}ch)
                    }
                }
                if (${'$'}backslashes -gt 0) {
                    [void]${'$'}sb.Append([char]'\', ${'$'}backslashes * 2)
                }
                [void]${'$'}sb.Append('"')
                return ${'$'}sb.ToString()
            }

            ${'$'}utf8NoBom = New-Object System.Text.UTF8Encoding(${'$'}false)
            ${'$'}lf = [string][char]10
            ${'$'}bindingFields = @(
                "KODEX-INSTALLED-V1",
                ${'$'}resolvedInstallDir,
                ${'$'}snapshotBackendUrl,
                ${'$'}snapshotVersion,
                ${'$'}expectedHash,
                ${'$'}loopbackConsent
            )
            foreach (${'$'}field in ${'$'}bindingFields) {
                if (${'$'}null -eq ${'$'}field -or ${'$'}field.Length -eq 0 -or ${'$'}field.IndexOf([char]0) -ge 0 -or ${'$'}field.IndexOf([char]10) -ge 0 -or ${'$'}field.IndexOf([char]13) -ge 0) {
                    throw "Invalid control character in install-only binding parameter."
                }
            }
            ${'$'}bindingPayload = (${'$'}bindingFields -join ${'$'}lf) + ${'$'}lf
            ${'$'}bindingBytes = ${'$'}utf8NoBom.GetBytes(${'$'}bindingPayload)
            ${'$'}bindingShaAlg = [System.Security.Cryptography.SHA256]::Create()
            try {
                ${'$'}expectedBindingSha = [System.BitConverter]::ToString(${'$'}bindingShaAlg.ComputeHash(${'$'}bindingBytes)).Replace('-', '').ToLowerInvariant()
            } finally {
                ${'$'}bindingShaAlg.Dispose()
            }
            if (${'$'}expectedBindingSha -notmatch '^[0-9a-f]{64}${'$'}') {
                throw "Failed to compute expected install binding SHA-256."
            }
            ${'$'}expectedReceiptBytes = ${'$'}utf8NoBom.GetBytes("KODEX-INSTALLED-V1 " + ${'$'}expectedBindingSha + ${'$'}lf)

            ${'$'}installArgv = @(
                "launcher",
                "--install-only-v1",
                ${'$'}resolvedInstallDir,
                ${'$'}snapshotBackendUrl,
                ${'$'}snapshotVersion,
                ${'$'}expectedHash,
                ${'$'}loopbackConsent
            )
            ${'$'}psi = New-Object System.Diagnostics.ProcessStartInfo
            ${'$'}psi.FileName = ${'$'}binPath
            ${'$'}psi.Arguments = ((${'$'}installArgv | ForEach-Object { Format-KodexWinArg ${'$'}_ }) -join ' ')
            ${'$'}psi.UseShellExecute = ${'$'}false
            ${'$'}psi.RedirectStandardInput = ${'$'}true
            ${'$'}psi.RedirectStandardOutput = ${'$'}true
            ${'$'}psi.RedirectStandardError = ${'$'}false
            if (${'$'}loopbackConsent -cne "1") {
                ${'$'}psi.EnvironmentVariables.Remove("$AllowInsecureLoopbackEnvironmentVariable")
            }
            ${'$'}proc = New-Object System.Diagnostics.Process
            ${'$'}proc.StartInfo = ${'$'}psi
            ${'$'}overflow = ${'$'}false
            try {
                if (-not ${'$'}proc.Start()) {
                    throw "Failed to start verified Kodex binary for install-only mode."
                }
                ${'$'}proc.StandardInput.Close()
                ${'$'}stdoutStream = ${'$'}proc.StandardOutput.BaseStream
                ${'$'}captured = New-Object System.IO.MemoryStream
                try {
                    ${'$'}readBuf = New-Object byte[] 256
                    ${'$'}maxCapture = ${'$'}expectedReceiptBytes.Length + 1
                    while (${'$'}true) {
                        ${'$'}n = ${'$'}stdoutStream.Read(${'$'}readBuf, 0, ${'$'}readBuf.Length)
                        if (${'$'}n -le 0) { break }
                        if (-not ${'$'}overflow) {
                            ${'$'}room = ${'$'}maxCapture - [int]${'$'}captured.Length
                            if (${'$'}n -le ${'$'}room) {
                                ${'$'}captured.Write(${'$'}readBuf, 0, ${'$'}n)
                            } else {
                                if (${'$'}room -gt 0) { ${'$'}captured.Write(${'$'}readBuf, 0, ${'$'}room) }
                                ${'$'}overflow = ${'$'}true
                            }
                        }
                    }
                    ${'$'}proc.WaitForExit()
                    ${'$'}installExit = ${'$'}proc.ExitCode
                    ${'$'}actualReceiptBytes = ${'$'}captured.ToArray()
                } finally {
                    ${'$'}captured.Dispose()
                }
            } finally {
                ${'$'}proc.Dispose()
            }

            if (${'$'}installExit -ne 0) {
                throw "Kodex install-only mode failed (exit ${'$'}installExit)."
            }
            if (${'$'}overflow -or ${'$'}actualReceiptBytes.Length -ne ${'$'}expectedReceiptBytes.Length) {
                throw "Kodex install-only mode returned unexpected stdout receipt."
            }
            for (${'$'}i = 0; ${'$'}i -lt ${'$'}expectedReceiptBytes.Length; ${'$'}i++) {
                if (${'$'}actualReceiptBytes[${'$'}i] -ne ${'$'}expectedReceiptBytes[${'$'}i]) {
                    throw "Kodex install-only mode receipt mismatch; refusing enroll."
                }
            }

            ${'$'}installedBin = Join-Path ${'$'}resolvedInstallDir "kodex.exe"
            if (-not (Test-Path -LiteralPath ${'$'}installedBin -PathType Leaf)) {
                throw "Installed Kodex entry not found at ${'$'}installedBin after install receipt."
            }

            ${'$'}enrollArgs = @(
                "daemon", "enroll",
                "--backend-url", ${'$'}snapshotBackendUrl,
                "--token", ${'$'}Token,
                "--kodex-bin", ${'$'}installedBin
            )
            if (${'$'}Name) { ${'$'}enrollArgs += @("--name", ${'$'}Name) }
            if (${'$'}Scope) { ${'$'}enrollArgs += @("--scope", ${'$'}Scope.ToLowerInvariant()) }
            if (${'$'}Foreground) { ${'$'}enrollArgs += "--foreground" }
            if (${'$'}loopbackConsent -ceq "1") { ${'$'}enrollArgs += "--allow-insecure-local" }

            Write-Host "Installed Kodex ${'$'}snapshotVersion to ${'$'}installedBin"
            Remove-Item -Recurse -Force ${'$'}tmp -ErrorAction SilentlyContinue

            ${'$'}hadLoopbackEnv = Test-Path "Env:$AllowInsecureLoopbackEnvironmentVariable"
            ${'$'}prevLoopbackEnv = ${'$'}env:$AllowInsecureLoopbackEnvironmentVariable
            try {
                if (${'$'}loopbackConsent -cne "1") {
                    Remove-Item "Env:$AllowInsecureLoopbackEnvironmentVariable" -ErrorAction SilentlyContinue
                }
                & ${'$'}installedBin @enrollArgs
                ${'$'}enrollExit = ${'$'}LASTEXITCODE
            } finally {
                if (${'$'}hadLoopbackEnv) {
                    ${'$'}env:$AllowInsecureLoopbackEnvironmentVariable = ${'$'}prevLoopbackEnv
                } else {
                    Remove-Item "Env:$AllowInsecureLoopbackEnvironmentVariable" -ErrorAction SilentlyContinue
                }
            }
            exit ${'$'}enrollExit
        } finally {
            Remove-Item -Recurse -Force ${'$'}tmp -ErrorAction SilentlyContinue
        }
    """.trimIndent() + "\n"
}
