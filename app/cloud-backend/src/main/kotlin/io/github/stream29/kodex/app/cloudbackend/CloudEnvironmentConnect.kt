@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import com.github.luben.zstd.ZstdInputStream
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.EnvironmentCliCore
import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliLauncher
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.env.protocol.EnvironmentConnectUnixScriptPath
import io.github.stream29.kodex.env.protocol.EnvironmentConnectWindowsScriptPath
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemPath
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.environment.host.RedeemEnrollmentResult
import io.github.stream29.kodex.environment.host.posixSingleQuote
import io.github.stream29.kodex.environment.host.psSingleQuote
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.defaultForFile
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.io.File
import java.io.InputStream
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
import java.security.MessageDigest
import java.time.Duration as JavaDuration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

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
        checkNotNull(fromResource ?: fromPackage) { "Kodex backend version metadata is missing." }
    }
}

internal fun defaultCliReleaseBaseUrl(): String =
    "https://github.com/Stream29/Kodex/releases/download/v${CloudBackendBuildInfo.version}"

private val environmentConnectLogger = KotlinLogging.logger {}

private val ReleaseDiagnosticUrl = Regex("""(?i)https?://[^\s<>"']+""")

internal sealed interface CliAssetResolution {
    data class LocalFile(val file: File, val contentType: ContentType) : CliAssetResolution
    data class Bytes(val bytes: ByteArray, val contentType: ContentType) : CliAssetResolution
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
) {
    internal enum class CoreSourceEncoding { Raw, Gzip, Zstd }
    internal data class CoreAsset(
        val open: () -> InputStream,
        val sourceEncoding: CoreSourceEncoding,
        val responseGzip: Boolean,
    )
    internal data class Manifest(val bytes: ByteArray) {
        val etag: String = "\"${MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()}\""

        fun withStaticOrigin(origin: String?): Manifest {
            if (origin == null) return this
            val fields = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            val response = JsonObject(fields + ("static_base_url" to JsonPrimitive(origin)))
            return Manifest(Json.encodeToString(response).encodeToByteArray())
        }
    }

    private class FetchSlot {
        var inFlight: Deferred<CliAssetResolution>? = null
    }

    private val ownsHttpClient: Boolean = httpClient == null
    private val httpClientClosed = AtomicBoolean(false)
    private val httpClient: HttpClient = httpClient ?: HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(JavaDuration.ofSeconds(15))
        .build()
    private val fetchScope: CoroutineScope = CoroutineScope(
        parentScope.coroutineContext +
            SupervisorJob(parentScope.coroutineContext[Job]) +
            CoroutineName("cloud-cli-asset-fetch"),
    )

    private val archiveSpecs: List<AssetSpec> = ArchiveSuffixes.values.map { suffix ->
        AssetSpec(
            canonicalName = archiveCanonicalName(suffix),
            aliasName = archiveAliasName(suffix),
            isChecksums = false,
        )
    }
    private val checksumSpec = AssetSpec(
        canonicalName = "kodex-$version-SHA256SUMS.txt",
        aliasName = "SHA256SUMS.txt",
        isChecksums = true,
    )
    private val canonicalSpecs: List<AssetSpec> = archiveSpecs + checksumSpec
    private val assetsByRequestName: Map<String, AssetSpec> = buildMap {
        for (spec in canonicalSpecs) {
            put(spec.canonicalName, spec)
            put(spec.aliasName, spec)
        }
    }
    private val allowedCoreNames: Set<String> = ArchiveSuffixes.keys.mapTo(linkedSetOf(), ::coreName)
    private val fetchSlots: Map<String, FetchSlot> =
        canonicalSpecs.associate { it.canonicalName to FetchSlot() }
    private val manifestLock = Mutex()
    private var localManifest: Pair<Map<String, FileStamp>, Manifest?>? = null
    private val embeddedManifest by lazy {
        resource("manifest.json")?.use { Manifest(it.readBytes()) }
    }
    private val embeddedTargets by lazy {
        embeddedManifest?.let { Json.decodeFromString<EnvironmentCliManifest>(it.bytes.decodeToString()).targets }.orEmpty()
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
        val dir = cliAssetsDir ?: return@withContext embeddedManifest
        manifestLock.withLock {
            val files = ArchiveSuffixes.flatMap { (target, suffix) ->
                val core = coreName(target)
                listOf(core, "$core.gz", "$core.zst") + archiveCandidateNames(suffix)
            }.mapNotNull { name ->
                val file = File(dir, name)
                val attrs = try {
                    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                } catch (_: java.nio.file.NoSuchFileException) {
                    return@mapNotNull null
                }
                if (!attrs.isRegularFile) return@mapNotNull null
                name to FileStamp(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime())
            }.toMap()
            if (localManifest?.first == files) return@withLock localManifest?.second ?: embeddedManifest
            val overrides = buildMap {
                for ((target, suffix) in ArchiveSuffixes) {
                    val name = coreName(target)
                    val gzip = "$name.gz" in files
                    val zstd = "$name.zst" in files
                    val stagedCore = name in files || gzip || zstd
                    val archive = archiveCanonicalName(suffix)
                    val stagedArchive = archiveCandidateNames(suffix).firstOrNull { it in files }
                    if (!stagedCore && stagedArchive == null) continue
                    val embedded = embeddedTargets[target]
                    if (embedded == null && (!stagedCore || stagedArchive == null)) continue
                    val core = if (stagedCore) {
                        val (sha, size) = when {
                            gzip -> File(dir, "$name.gz").inputStream().buffered().use { input ->
                                GZIPInputStream(input).use(::sha256Stream)
                            }
                            zstd -> File(dir, "$name.zst").inputStream().buffered().use { input ->
                                ZstdInputStream(input).use(::sha256Stream)
                            }
                            else -> File(dir, name).inputStream().buffered().use(::sha256Stream)
                        }
                        EnvironmentCliCore("$EnvironmentCliDownloadPrefix/$name", sha, size, gzipAvailable = gzip || zstd)
                    } else checkNotNull(embedded).core
                    val launcher = if (stagedArchive != null) {
                        EnvironmentCliLauncher("$EnvironmentCliDownloadPrefix/$archive", sha256File(File(dir, stagedArchive)))
                    } else checkNotNull(embedded).launcher
                    put(target, EnvironmentCliTarget(core, launcher))
                }
            }
            val result = overrides.takeIf { it.isNotEmpty() }?.let {
                val value = EnvironmentCliManifest(
                    EnvironmentCliManifestSchemaVersion, version, version, embeddedTargets + it,
                )
                Manifest(Json.encodeToString(value).encodeToByteArray())
            }
            localManifest = files to result
            result ?: embeddedManifest
        }
    }

    fun isCoreName(name: String): Boolean = name in allowedCoreNames

    fun resolveCore(name: String, acceptGzip: Boolean): CoreAsset? {
        if (!isCoreName(name)) return null
        // Compressed representations take priority over raw when staged alongside it.
        fun select(has: (String) -> Boolean, open: (String) -> InputStream): CoreAsset? =
            when {
                has("$name.gz") -> CoreAsset({ open("$name.gz") }, CoreSourceEncoding.Gzip, responseGzip = acceptGzip)
                has("$name.zst") -> CoreAsset({ open("$name.zst") }, CoreSourceEncoding.Zstd, responseGzip = acceptGzip)
                has(name) -> CoreAsset({ open(name) }, CoreSourceEncoding.Raw, responseGzip = false)
                else -> null
            }
        val local = cliAssetsDir?.let { dir ->
            select({ File(dir, it).isStagedFile() }, { File(dir, it).inputStream().buffered() })
        }
        return local ?: select({ resourceUrl(it) != null }, { checkNotNull(resource(it)).buffered() })
    }

    private data class FileStamp(val key: Any?, val size: Long, val modified: java.nio.file.attribute.FileTime)

    private fun coreName(target: String): String =
        "kodex-core-$version-$target" + if (target == "windows-x64") ".exe" else ""

    private fun resourceUrl(name: String) = assetClassLoader.getResource("static/cli/$name")
    private fun resource(name: String) = resourceUrl(name)?.openStream()

    suspend fun resolveAsset(requestedName: String): CliAssetResolution = withContext(Dispatchers.IO) {
        val spec = parseAssetSpec(requestedName) ?: return@withContext CliAssetResolution.InvalidName
        try {
            resolveAsset(spec)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            CliAssetResolution.Failed(
                spec.canonicalName, HttpStatusCode.InternalServerError,
                "Could not read staged CLI asset: ${failure.assetDiagnostic()}",
            )
        }
    }

    private suspend fun resolveAsset(spec: AssetSpec): CliAssetResolution {
        val contentType = if (spec.isChecksums) ContentType.Text.Plain else ContentType.Application.OctetStream
        val candidateNames = listOf(spec.canonicalName, spec.aliasName).distinct()

        cliAssetsDir?.let { dir ->
            for (name in candidateNames) {
                val file = File(dir, name)
                if (file.isStagedFile()) return CliAssetResolution.LocalFile(file, contentType)
            }
        }

        if (spec.isChecksums) {
            val embeddedBytes = candidateNames.firstNotNullOfOrNull { name ->
                resource(name)?.use { it.readBytes() }
            }
            val localOverrides = cliAssetsDir?.let { dir ->
                ArchiveSuffixes.values.mapNotNull { suffix ->
                    val file = selectLocalArchive(dir, suffix) ?: return@mapNotNull null
                    LocalArchiveOverride(
                        canonicalName = archiveCanonicalName(suffix),
                        aliasName = archiveAliasName(suffix),
                        sha256 = sha256File(file),
                    )
                }
            }.orEmpty()
            when {
                embeddedBytes != null && localOverrides.isEmpty() ->
                    return CliAssetResolution.Bytes(embeddedBytes, ContentType.Text.Plain)
                embeddedBytes != null ->
                    return CliAssetResolution.Bytes(
                        mergeChecksums(embeddedBytes.decodeToString(), localOverrides).encodeToByteArray(),
                        ContentType.Text.Plain,
                    )
                localOverrides.isNotEmpty() ->
                    return CliAssetResolution.Bytes(
                        mergeChecksums(null, localOverrides).encodeToByteArray(),
                        ContentType.Text.Plain,
                    )
            }
        } else {
            for (name in candidateNames) {
                val resourceBytes = resource(name)?.use { it.readBytes() }
                if (resourceBytes != null) return CliAssetResolution.Bytes(resourceBytes, contentType)
            }
        }

        val remoteBase = releaseBaseUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        if (remoteBase != null && cliAssetsDir != null) {
            return fetchOrJoin(spec, remoteBase, cliAssetsDir, contentType)
        }

        return CliAssetResolution.Missing(spec.canonicalName)
    }

    private suspend fun fetchOrJoin(
        spec: AssetSpec,
        remoteBase: String,
        dir: File,
        contentType: ContentType,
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
                        CliAssetResolution.LocalFile(cached, contentType)
                    } else {
                        runInterruptible {
                            downloadAndCache(remoteBase, spec.canonicalName, dir, contentType)
                        }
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
        baseUrl: String,
        fileName: String,
        targetDir: File,
        contentType: ContentType,
    ): CliAssetResolution {
        val request = try {
            HttpRequest.newBuilder(URI("$baseUrl/$fileName"))
                .timeout(JavaDuration.ofSeconds(90)).GET().build()
        } catch (failure: URISyntaxException) {
            return CliAssetResolution.Failed(
                fileName, HttpStatusCode.InternalServerError,
                "Invalid CLI release URL: ${failure.reason} at index ${failure.index}.",
            )
        } catch (_: IllegalArgumentException) {
            return CliAssetResolution.Failed(
                fileName, HttpStatusCode.InternalServerError,
                "CLI release URL must use HTTP(S) and contain a valid host.",
            )
        }

        var status: Int? = null
        var cacheStage = true
        var tempFile: Path? = null
        var failure: Exception? = null
        var cleanupFailure: Exception? = null
        try {
            Files.createDirectories(targetDir.toPath())
            val temp = Files.createTempFile(targetDir.toPath(), ".dl-", ".tmp")
            tempFile = temp
            cacheStage = false
            val response = httpClient.send(request) { info ->
                if (info.statusCode() in 200..299) HttpResponse.BodySubscribers.ofFile(temp)
                else HttpResponse.BodySubscribers.replacing(temp)
            }
            val upstreamStatus = response.statusCode()
            status = upstreamStatus
            if (upstreamStatus in 200..299) {
                cacheStage = true
                val dest = File(targetDir, fileName).toPath()
                Files.move(temp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                tempFile = null
                return CliAssetResolution.LocalFile(dest.toFile(), contentType)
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
        return when (val upstream = checkNotNull(status)) {
            404, 410 -> CliAssetResolution.Missing(fileName, upstream)
            else -> CliAssetResolution.Failed(fileName, HttpStatusCode.BadGateway, "CLI release server rejected the download.", upstream)
        }
    }

    private fun Throwable.assetDiagnostic(): String =
        // Release redirects may carry signed download URLs with arbitrary credential parameter names.
        businessDiagnostic().replace(ReleaseDiagnosticUrl, "[release URL omitted]")

    private fun File.isStagedFile(): Boolean = try {
        Files.readAttributes(toPath(), BasicFileAttributes::class.java).isRegularFile
    } catch (_: java.nio.file.NoSuchFileException) {
        false
    }

    private fun archiveCanonicalName(suffix: String): String = "kodex-$version-$suffix"

    private fun archiveAliasName(suffix: String): String = "kodex-$suffix"

    private fun archiveCandidateNames(suffix: String): List<String> =
        listOf(archiveCanonicalName(suffix), archiveAliasName(suffix))

    private fun selectLocalArchive(dir: File, suffix: String): File? =
        archiveCandidateNames(suffix).firstNotNullOfOrNull { name ->
            File(dir, name).takeIf { it.isStagedFile() }
        }

    private data class LocalArchiveOverride(
        val canonicalName: String,
        val aliasName: String,
        val sha256: String,
    )

    private fun mergeChecksums(embeddedText: String?, overrides: List<LocalArchiveOverride>): String {
        val byName = buildMap {
            for (item in overrides) {
                put(item.canonicalName, item)
                put(item.aliasName, item)
            }
        }
        val emitted = mutableSetOf<String>()
        val lines = buildList {
            for (line in embeddedText.orEmpty().lineSequence()) {
                if (line.isBlank()) continue
                val match = ChecksumEntryPattern.matchEntire(line)
                val override = match?.let { byName[it.groupValues[2]] }
                if (override != null) {
                    if (emitted.add(override.canonicalName)) {
                        add("${override.sha256}  ${override.canonicalName}")
                    }
                } else {
                    add(line)
                }
            }
            for (item in overrides.sortedBy { it.canonicalName }) {
                if (emitted.add(item.canonicalName)) {
                    add("${item.sha256}  ${item.canonicalName}")
                }
            }
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    private data class AssetSpec(
        val canonicalName: String,
        val aliasName: String,
        val isChecksums: Boolean,
    )

    private fun parseAssetSpec(raw: String): AssetSpec? = assetsByRequestName[raw]

    private companion object {
        val ArchiveSuffixes = linkedMapOf(
            "linux-x64" to "linux-x64.tar.gz",
            "linux-arm64" to "linux-arm64.tar.gz",
            "macos-arm64" to "macos-arm64.tar.gz",
            "windows-x64" to "windows-x64.zip",
        )
        val ChecksumEntryPattern = Regex("""^([0-9A-Fa-f]{64})[ \t]+\*?(\S+)\s*$""")
    }
}

private val cliGzipTranscodes = Semaphore(6)
private const val CliGzipTranscodeWaitMs = 15_000L

private suspend fun ApplicationCall.respondCliCore(routeLabel: String, core: CloudCliAssetService.CoreAsset) {
    val transcode = core.sourceEncoding == CloudCliAssetService.CoreSourceEncoding.Zstd && core.responseGzip
    val acquired = !transcode || (kotlinx.coroutines.withTimeoutOrNull(CliGzipTranscodeWaitMs) {
        cliGzipTranscodes.acquire()
        true
    } == true)
    if (!acquired) {
        return respondNoStore(HttpStatusCode.TooManyRequests, CloudErrorResponse("CLI download busy. Try again later."))
    }
    try {
        respondAssetStream(
            routeLabel, environmentConnectLogger, ContentType.Application.OctetStream, core.open,
            decode = { input ->
                when (core.sourceEncoding) {
                    CloudCliAssetService.CoreSourceEncoding.Raw -> input
                    CloudCliAssetService.CoreSourceEncoding.Gzip -> if (core.responseGzip) input else GZIPInputStream(input)
                    CloudCliAssetService.CoreSourceEncoding.Zstd -> ZstdInputStream(input)
                }
            },
            gzipTranscode = transcode,
        ) {
            response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
            if (core.responseGzip) response.header(HttpHeaders.ContentEncoding, "gzip")
        }
    } finally {
        if (transcode) cliGzipTranscodes.release()
    }
}

internal fun Routing.installCloudEnvironmentConnectRoutes(
    config: CloudBackendServerConfig,
    trustedProxies: TrustedProxyAllowlist,
    connectStore: EnvironmentInventory?,
    cliAssets: CloudCliAssetService,
) {
    route(EnvironmentConnectUnixScriptPath) {
        install(NoStoreHeadersPlugin)
        get {
            val baseUrl = resolveEffectiveOrigin(call, config, trustedProxies).effectivePublicBaseUrl
            val script = renderUnixConnectScript(baseUrl, CloudBackendBuildInfo.version, config.publicStaticBaseUrl)
            call.respondText(script, ContentType.Text.Plain.withParameter("charset", "utf-8"))
        }
    }

    route(EnvironmentConnectWindowsScriptPath) {
        install(NoStoreHeadersPlugin)
        get {
            val baseUrl = resolveEffectiveOrigin(call, config, trustedProxies).effectivePublicBaseUrl
            val script = renderWindowsConnectScript(baseUrl, CloudBackendBuildInfo.version, config.publicStaticBaseUrl)
            call.respondText(script, ContentType.Text.Plain.withParameter("charset", "utf-8"))
        }
    }

    get(EnvironmentCliManifestPath) {
        call.trackBusinessDisconnect()
        val routeLabel = "GET $EnvironmentCliManifestPath"
        val manifest = cliAssets.resolveManifest()?.withStaticOrigin(config.publicStaticBaseUrl)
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
            if (cliAssets.isCoreName(asset)) {
                val acceptGzip = acceptsCliGzip(call.request.headers.getAll(HttpHeaders.AcceptEncoding).orEmpty())
                val core = runInterruptibleIo { cliAssets.resolveCore(asset, acceptGzip) }
                    ?: return@get call.respondWithPureWrite(
                        routeLabel, HttpStatusCode.NotFound, environmentConnectLogger,
                        CloudErrorResponse("CLI core '$asset' is not staged on this backend."),
                    )
                return@get call.respondCliCore(routeLabel, core)
            }
            when (val resolved = cliAssets.resolveAsset(asset)) {
                CliAssetResolution.InvalidName ->
                    call.respondWithPureWrite(
                        routeLabel, HttpStatusCode.BadRequest, environmentConnectLogger,
                        CloudErrorResponse("Unsupported CLI asset name."),
                    )
                is CliAssetResolution.Missing ->
                    call.respondWithPureWrite(
                        routeLabel, HttpStatusCode.NotFound, environmentConnectLogger,
                        CloudErrorResponse(
                            "CLI archive '${resolved.assetName}' is not staged on this backend." +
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
                is CliAssetResolution.LocalFile ->
                    call.respondAssetStream(
                        routeLabel, environmentConnectLogger, ContentType.defaultForFile(resolved.file), resolved.file::inputStream,
                        lengthOf = { it.channel.size() },
                    ) {
                        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${resolved.file.name}\"")
                    }
                is CliAssetResolution.Bytes ->
                    call.withPureResponseWriteScope(routeLabel, HttpStatusCode.OK, environmentConnectLogger) {
                        call.respondBytes(resolved.bytes, resolved.contentType)
                    }
            }
        }
    }

    if (connectStore != null) {
        route(EnvironmentEnrollmentRedeemPath) {
            install(NoStoreHeadersPlugin)
            install(RequestBodyLimit) {
                bodyLimit { MaxJsonBodyBytes.toLong() }
            }
            post {
                val request = call.receive<EnvironmentEnrollmentRedeemRequest?>()
                    ?: return@post call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("Invalid JSON body."))
                val clientIp = clientIpRateLimitKey(call, trustedProxies)
                when (val result = connectStore.redeem(clientIp, request)) {
                    RedeemEnrollmentResult.RateLimited ->
                        call.respond(HttpStatusCode.TooManyRequests, CloudErrorResponse("Too many enrollment attempts. Retry later."))
                    RedeemEnrollmentResult.InvalidOrExpired ->
                        call.respond(HttpStatusCode.Unauthorized, CloudErrorResponse("Enrollment token is invalid, expired, or already used."))
                    is RedeemEnrollmentResult.Redeemed ->
                        call.respond(HttpStatusCode.OK, result.response)
                }
            }
        }
    }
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

private fun sha256File(file: File): String = file.inputStream().use(::sha256Stream).first

private fun sha256Stream(input: InputStream): Pair<String, Long> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(8192)
    var size = 0L
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        digest.update(buf, 0, n)
        size += n
    }
    return digest.digest().toHexString() to size
}

internal fun renderUnixConnectScript(backendUrl: String, cliVersion: String, publicStaticBaseUrl: String?): String {
    val safeUrl = backendUrl.trimEnd('/')
    val safeVer = cliVersion.trim()
    return """
        #!/usr/bin/env sh
        set -eu

        BACKEND_URL=${posixSingleQuote(safeUrl)}
        CLI_VERSION=${posixSingleQuote(safeVer)}
        STATIC_ORIGIN=${posixSingleQuote(publicStaticBaseUrl.orEmpty())}
        TOKEN=""
        ENV_NAME=""
        FOREGROUND=0

        while [ "${'$'}#" -gt 0 ]; do
          case "${'$'}1" in
            --token) TOKEN="${'$'}{2:-}"; shift 2 ;;
            --name) ENV_NAME="${'$'}{2:-}"; shift 2 ;;
            --foreground) FOREGROUND=1; shift 1 ;;
            --backend-url) BACKEND_URL="${'$'}{2:-}"; STATIC_ORIGIN=""; shift 2 ;;
            --version) CLI_VERSION="${'$'}{2:-}"; STATIC_ORIGIN=""; shift 2 ;;
            -h|--help)
              echo "Usage: curl -qfsS --proto '=https' ${'$'}BACKEND_URL/connect.sh | sh -s -- --token <TOKEN> [--name <NAME>] [--foreground]"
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

        ARCHIVE="kodex-${'$'}{CLI_VERSION}-${'$'}{TARGET}.tar.gz"
        CHECKSUMS="kodex-${'$'}{CLI_VERSION}-SHA256SUMS.txt"
        TMP_DIR=${'$'}(mktemp -d)
        BIN_TMP=""
        cleanup() {
          rm -rf "${'$'}TMP_DIR"
          if [ -n "${'$'}BIN_TMP" ]; then rm -f "${'$'}BIN_TMP"; fi
        }
        trap cleanup EXIT INT TERM

        download() {
          status=${'$'}(curl -q -fsS --proto '=https' --globoff --max-time "${'$'}3" -w '%{http_code}' -o "${'$'}2" -- "${'$'}1") || return 1
          [ "${'$'}status" = 200 ]
        }
        echo "Downloading Kodex launcher (${'$'}TARGET)..."
        download "${'$'}BACKEND_URL$EnvironmentCliDownloadPrefix/${'$'}CHECKSUMS" "${'$'}TMP_DIR/SHA256SUMS.txt" 90 || {
          echo "Cannot download ${'$'}CHECKSUMS from backend." >&2
          exit 1
        }
        EXPECTED_HASH=${'$'}(awk -v a="${'$'}ARCHIVE" -v b="kodex-${'$'}{TARGET}.tar.gz" '
          { sub(/\r${'$'}/, ""); sub(/^\*/, "", ${'$'}2) }
          NF == 2 && (${'$'}2 == a || ${'$'}2 == b) && length(${'$'}1) == 64 && ${'$'}1 ~ /^[0-9a-fA-F]+${'$'}/ { print tolower(${'$'}1); exit }
        ' "${'$'}TMP_DIR/SHA256SUMS.txt")
        if [ -z "${'$'}EXPECTED_HASH" ]; then
          echo "Missing SHA-256 entry for ${'$'}ARCHIVE in ${'$'}CHECKSUMS" >&2
          exit 1
        fi
        archive_path="${'$'}TMP_DIR/${'$'}ARCHIVE"
        verified_archive() {
          download "${'$'}1" "${'$'}archive_path" "${'$'}2" || return 1
          if command -v sha256sum >/dev/null 2>&1; then
            actual=${'$'}(sha256sum < "${'$'}archive_path") || return 1
          elif command -v shasum >/dev/null 2>&1; then
            actual=${'$'}(shasum -a 256 < "${'$'}archive_path") || return 1
          elif command -v openssl >/dev/null 2>&1; then
            actual=${'$'}(openssl dgst -sha256 < "${'$'}archive_path") || return 1
            actual=${'$'}{actual##* }
          else
            echo "Cannot verify SHA-256 checksum: missing sha256sum/shasum/openssl." >&2
            exit 1
          fi
          [ "${'$'}EXPECTED_HASH" = "${'$'}(printf '%s' "${'$'}{actual%% *}" | tr 'A-F' 'a-f')" ]
        }
        if [ -z "${'$'}STATIC_ORIGIN" ] || ! verified_archive "${'$'}STATIC_ORIGIN/cli/${'$'}CLI_VERSION/${'$'}ARCHIVE" 30; then
          rm -f "${'$'}archive_path"
          verified_archive "${'$'}BACKEND_URL$EnvironmentCliDownloadPrefix/${'$'}ARCHIVE" 90 || {
            echo "Download or SHA-256 verification failed for ${'$'}ARCHIVE." >&2
            exit 1
          }
        fi

        mkdir -p "${'$'}TMP_DIR/extract" "${'$'}HOME/.local/bin"
        tar -xzf "${'$'}archive_path" -C "${'$'}TMP_DIR/extract"
        BIN_SRC=""
        if [ -f "${'$'}TMP_DIR/extract/kodex" ]; then
          BIN_SRC="${'$'}TMP_DIR/extract/kodex"
        else
          BIN_SRC=${'$'}(find "${'$'}TMP_DIR/extract" -type f -name kodex | head -n 1 || true)
        fi
        if [ -z "${'$'}BIN_SRC" ] || [ ! -f "${'$'}BIN_SRC" ]; then
          echo "Archive ${'$'}ARCHIVE did not contain kodex executable." >&2
          exit 1
        fi
        BIN_TMP=${'$'}(mktemp "${'$'}HOME/.local/bin/.kodex-launcher.XXXXXXXX")
        cp "${'$'}BIN_SRC" "${'$'}BIN_TMP"
        chmod 0755 "${'$'}BIN_TMP"
        mv -f "${'$'}BIN_TMP" "${'$'}HOME/.local/bin/kodex"
        BIN_TMP=""
        echo "Installed Kodex launcher to ${'$'}HOME/.local/bin/kodex"

        set -- "${'$'}HOME/.local/bin/kodex" daemon enroll --backend-url "${'$'}BACKEND_URL" --token "${'$'}TOKEN" --kodex-bin "${'$'}HOME/.local/bin/kodex"
        if [ -n "${'$'}ENV_NAME" ]; then
          set -- "${'$'}@" --name "${'$'}ENV_NAME"
        fi
        if [ "${'$'}FOREGROUND" -eq 1 ]; then
          set -- "${'$'}@" --foreground
        fi
        cleanup
        trap - EXIT INT TERM
        exec "${'$'}@" </dev/null
    """.trimIndent() + "\n"
}

internal fun renderWindowsConnectScript(backendUrl: String, cliVersion: String, publicStaticBaseUrl: String?): String {
    val safeUrl = backendUrl.trimEnd('/')
    val safeVer = cliVersion.trim()
    return """
        param(
            [Parameter(Mandatory=${'$'}true)][string]${'$'}Token,
            [switch]${'$'}Foreground,
            [string]${'$'}Name = "",
            [string]${'$'}BackendUrl = ${psSingleQuote(safeUrl)},
            [string]${'$'}Version = ${psSingleQuote(safeVer)}
        )
        ${'$'}ErrorActionPreference = "Stop"
        ${'$'}staticOrigin = ${psSingleQuote(publicStaticBaseUrl.orEmpty())}
        if (${'$'}PSBoundParameters.ContainsKey('BackendUrl') -or ${'$'}PSBoundParameters.ContainsKey('Version')) {
            ${'$'}staticOrigin = ''
        }

        function Save-KodexDownload([uri]${'$'}Url, [string]${'$'}Destination, [int]${'$'}Timeout = 90) {
            if (${'$'}Url.Scheme -ne 'https') { throw 'HTTPS is required.' }
            ${'$'}response = Invoke-WebRequest -UseBasicParsing -Uri ${'$'}Url -MaximumRedirection 0 -TimeoutSec ${'$'}Timeout
            if (${'$'}response.StatusCode -ne 200) { throw 'Expected HTTP 200.' }
            ${'$'}stream = [IO.File]::Create(${'$'}Destination)
            try {
                ${'$'}response.RawContentStream.Position = 0
                ${'$'}response.RawContentStream.CopyTo(${'$'}stream)
            } finally {
                ${'$'}stream.Dispose()
            }
        }

        function Save-VerifiedArchive([string]${'$'}Url, [int]${'$'}Timeout) {
            Save-KodexDownload ${'$'}Url ${'$'}archivePath ${'$'}Timeout
            ${'$'}actualHash = (Get-FileHash -LiteralPath ${'$'}archivePath -Algorithm SHA256).Hash.ToLowerInvariant()
            if (${'$'}expectedHash -cne ${'$'}actualHash) { throw "Checksum mismatch for ${'$'}archive" }
        }

        ${'$'}arch = [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString().ToLowerInvariant()
        if (${'$'}arch -ne "x64") {
            throw "Unsupported Windows architecture: ${'$'}arch (expected x64)."
        }

        ${'$'}archive = "kodex-${'$'}Version-windows-x64.zip"
        ${'$'}checksums = "kodex-${'$'}Version-SHA256SUMS.txt"
        ${'$'}tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("kodex-connect-" + [guid]::NewGuid().ToString("N"))
        New-Item -ItemType Directory -Force -Path ${'$'}tmp | Out-Null
        try {
            ${'$'}archivePath = Join-Path ${'$'}tmp ${'$'}archive
            ${'$'}sumsPath = Join-Path ${'$'}tmp "SHA256SUMS.txt"
            Write-Host "Downloading Kodex launcher (windows-x64)..."
            Save-KodexDownload "${'$'}BackendUrl$EnvironmentCliDownloadPrefix/${'$'}checksums" ${'$'}sumsPath

            ${'$'}expectedLine = Get-Content ${'$'}sumsPath | Where-Object {
                ${'$'}_ -match ("^([0-9a-fA-F]{64})\s+\*?(" + [regex]::Escape(${'$'}archive) + "|kodex-windows-x64\.zip)${'$'}")
            } | Select-Object -First 1
            if (-not ${'$'}expectedLine) {
                throw "Missing SHA-256 entry for ${'$'}archive in ${'$'}checksums"
            }
            ${'$'}expectedHash = (${'$'}expectedLine -split "\s+")[0].ToLowerInvariant()
            ${'$'}verified = ${'$'}false
            if (${'$'}staticOrigin) {
                try {
                    Save-VerifiedArchive "${'$'}staticOrigin/cli/${'$'}Version/${'$'}archive" 30
                    ${'$'}verified = ${'$'}true
                } catch {
                    Write-Warning 'Static download or verification failed; retrying from backend.'
                }
            }
            if (-not ${'$'}verified) {
                Save-VerifiedArchive "${'$'}BackendUrl$EnvironmentCliDownloadPrefix/${'$'}archive" 90
            }

            ${'$'}extractDir = Join-Path ${'$'}tmp "extract"
            Expand-Archive -Path ${'$'}archivePath -DestinationPath ${'$'}extractDir -Force
            ${'$'}exeSrc = Get-ChildItem -Path ${'$'}extractDir -Filter "kodex.exe" -Recurse | Select-Object -First 1
            if (-not ${'$'}exeSrc) {
                throw "Archive ${'$'}archive did not contain kodex.exe."
            }

            ${'$'}binDir = Join-Path ${'$'}env:LOCALAPPDATA "kodex\bin"
            New-Item -ItemType Directory -Force -Path ${'$'}binDir | Out-Null
            ${'$'}exeDst = Join-Path ${'$'}binDir "kodex.exe"
            Copy-Item -Path ${'$'}exeSrc.FullName -Destination ${'$'}exeDst -Force

            ${'$'}userPath = [Environment]::GetEnvironmentVariable("Path", "User")
            if (-not ${'$'}userPath -or -not ((${'$'}userPath -split ";") -contains ${'$'}binDir)) {
                ${'$'}newPath = if (${'$'}userPath) { "${'$'}userPath;${'$'}binDir" } else { ${'$'}binDir }
                [Environment]::SetEnvironmentVariable("Path", ${'$'}newPath, "User")
            }

            ${'$'}args = @("daemon", "enroll", "--backend-url", ${'$'}BackendUrl, "--token", ${'$'}Token, "--kodex-bin", ${'$'}exeDst)
            if (${'$'}Name) { ${'$'}args += @("--name", ${'$'}Name) }
            if (${'$'}Foreground) { ${'$'}args += "--foreground" }
            & ${'$'}exeDst @args
            exit ${'$'}LASTEXITCODE
        } finally {
            Remove-Item -Recurse -Force ${'$'}tmp -ErrorAction SilentlyContinue
        }
    """.trimIndent() + "\n"
}
