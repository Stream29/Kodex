@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.launcher

import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.utils.osenvironment.ProcessHandoffException
import io.github.stream29.kodex.utils.osenvironment.currentNativeExecutablePath
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.handoffProcess
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess
import kotlin.time.Clock

internal data class LauncherPlatform(val target: String, val windows: Boolean) {
    val coreName: String get() = if (windows) "kodex-core.exe" else "kodex-core"
}

private val ReleaseVersion = Regex("[0-9A-Za-z][0-9A-Za-z._-]{0,63}")
private const val FirstRunHelp =
    "No Kodex core is cached. Set KODEX_BACKEND_URL, run 'kodex config login --backend-url <url>' " +
        "or 'kodex app --backend-url <url>', or use the backend's connect script."

public actual fun main(args: Array<String>) {
    val result = try {
        runLauncher(args.asList())
    } catch (_: CancellationException) {
        130
    } catch (failure: Exception) {
        launcherStderr("Kodex launcher: ${failure.message ?: "operation failed"}")
        1
    }
    exitProcess(result)
}

private fun runLauncher(args: List<String>): Int {
    val platform = launcherPlatform()
    val options = LauncherOptions(args, ::environmentVariable, ::requireUserHomeDirectory)
    val cache = LauncherCache(options.cacheRoot(platform.windows), platform.coreName)
    if (options.action == "clean") {
        cache.clean()
        return 0
    }
    if (options.action != null && options.action !in listOf("status", "update")) {
        println("Usage: kodex launcher status | update [--backend-url <url>] | clean")
        return if (options.action == "--help") 0 else 1
    }
    val backend = options.backendUrl()
    val previous = cache.cached(backend)
    if (options.action == "status") {
        println("Kodex launcher $GeneratedKodexApplicationVersion (${platform.target})")
        println("cache: ${cache.root}")
        println("backend_url: ${backend ?: "(not configured)"}")
        println("core_sha256: ${previous?.takeIf { backend != null }?.sha256 ?: "(none)"}")
        println("cached: ${cache.versions().joinToString(", ").ifEmpty { "(none)" }}")
        return 0
    }
    if (backend == null && (previous == null || options.force)) {
        if (args == listOf("--help")) println(FirstRunHelp) else launcherStderr(FirstRunHelp)
        return if (args == listOf("--help")) 0 else 1
    }
    val selected = if (backend != null && (options.force || options.autoUpdate && (options.interactive || previous == null))) {
        try {
            runBlocking { LauncherHttp().use { refreshCore(it, cache, platform, backend, previous, options.force) } }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (previous == null || options.force) throw failure
            if (failure !is ManifestUnavailable || !failure.silentWithCache) {
                launcherStderr("Kodex launcher: ${failure.message ?: "update failed"} Using cached core.")
            }
            previous
        }
    } else {
        previous ?: error("No core is cached for this backend. Run 'kodex launcher update' to download it.")
    }
    if (options.action == "update") {
        println("${selected.version} ${selected.sha256}")
        return 0
    }

    val ownPath = currentNativeExecutablePath() ?: error("Could not resolve the launcher executable path.")
    fun handoff(entry: BackendCore): Int = handoffProcess(
        cache.binary(entry.sha256).toString(),
        args,
        mapOf(
            "KODEX_LAUNCHER_BIN" to ownPath,
            "KODEX_CORE_SHA256" to entry.sha256,
            "KODEX_BACKEND_ORIGIN_HASH" to entry.origin,
            "KODEX_LAUNCHER_FORCE_UPDATE" to null,
            "KODEX_LAUNCHER_RETRY_BACKEND_URL" to null,
        ),
    )

    return try {
        handoff(selected)
    } catch (failure: ProcessHandoffException) {
        val diagnostic = "Could not launch ${cache.binary(selected.sha256)} (SHA-256 ${selected.sha256}, " +
            "OS error ${failure.platformError}). Check file permissions or quarantine."
        if (!platform.windows || previous == null || previous.sha256 == selected.sha256 ||
            previous.businessProtocol != selected.businessProtocol || !cache.hasBinary(previous)
        ) error(diagnostic)
        launcherStderr("Kodex launcher: $diagnostic Trying the previous cached core.")
        runCatching { cache.rollback(selected, previous) }
        handoff(previous)
    }
}

private suspend fun refreshCore(
    http: LauncherHttp,
    cache: LauncherCache,
    platform: LauncherPlatform,
    backend: String,
    cached: BackendCore?,
    force: Boolean,
): BackendCore {
    val reply = http.manifest(backend, if (force) null else cached?.etag)
    val manifest = reply.manifest ?: return checkNotNull(cached?.takeIf { !force && it.etag != null }) {
        "Backend returned HTTP 304 without a conditional manifest request."
    }
    check(manifest.schemaVersion == EnvironmentCliManifestSchemaVersion) { "Unsupported CLI manifest schema." }
    check(ReleaseVersion.matches(manifest.version) && ".." !in manifest.version) { "Invalid CLI manifest version." }
    check(ReleaseVersion.matches(manifest.businessProtocol)) { "Invalid CLI manifest business protocol." }
    val core = checkNotNull(manifest.targets[platform.target]?.core) {
        "This backend does not publish a Kodex core for ${platform.target}."
    }
    val expectedPath = "$EnvironmentCliDownloadPrefix/kodex-core-${manifest.version}-${platform.target}" +
        if (platform.windows) ".exe" else ""
    check(core.path == expectedPath && Sha256Pattern.matches(core.sha256) && core.size in 1..MaxCoreBytes) {
        "Invalid CLI core metadata."
    }
    val next = BackendCore(
        backend, core.sha256, reply.etag, manifest.version, manifest.businessProtocol,
        Clock.System.now().toEpochMilliseconds(), core.size,
    )
    if (cached != null && cached.copy(updatedAt = next.updatedAt) == next) return cached
    return cache.publish(core, next) { consume ->
        launcherStderr("Downloading Kodex core ${manifest.version} (${platform.target})…")
        http.download(backend, core, consume)
    }
}

internal expect fun launcherPlatform(): LauncherPlatform
internal expect fun launcherStderr(message: String)
