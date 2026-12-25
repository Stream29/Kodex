@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.launcher

import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateRestartExitCode
import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.LauncherDaemonAutoUpdateHandoffEnvVar
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.utils.osenvironment.ProcessHandoffException
import io.github.stream29.kodex.utils.osenvironment.currentNativeExecutablePath
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.handoffProcess
import io.github.stream29.kodex.utils.osenvironment.requireUserHomeDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.system.exitProcess
import kotlin.time.Clock
import kotlin.time.TimeSource

internal data class LauncherPlatform(val target: String, val windows: Boolean) {
    val coreName: String get() = if (windows) "kodex-core.exe" else "kodex-core"
}

private val ReleaseVersion = Regex("[0-9A-Za-z][0-9A-Za-z._-]{0,63}")
private const val StaticDownloadTimeoutMs = 30_000L
// The daemon allows 120 seconds for the entire launcher, including manifest, publication and exit.
private const val DownloadBudgetMs = 90_000L
internal const val FirstRunHelp: String =
    "No Kodex core is cached. Set KODEX_BACKEND_URL, run 'kodex config login --backend-url <url>' " +
        "or 'kodex launcher update --backend-url <url>', or use the backend's connect script."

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

internal fun runLauncher(
    args: List<String>,
    platform: LauncherPlatform = launcherPlatform(),
    env: (String) -> String? = ::environmentVariable,
    home: () -> Path = ::requireUserHomeDirectory,
    readText: (Path) -> String? = ::launcherReadText,
    stdout: (String) -> Unit = ::println,
    stderr: (String) -> Unit = ::launcherStderr,
    ownExecutablePath: () -> String? = ::currentNativeExecutablePath,
    handoff: (String, List<String>, Map<String, String?>) -> Int = ::handoffProcess,
    refresh: suspend (
        cache: LauncherCache,
        platform: LauncherPlatform,
        backend: String,
        cached: BackendCore?,
        force: Boolean,
    ) -> BackendCore = { cache, targetPlatform, backend, cached, force ->
        withLauncherHttp { refreshCore(it, cache, targetPlatform, backend, cached, force) }
    },
): Int {
    rootOptionRejectionMessage(args)?.let { message ->
        stderr(message)
        return 2
    }
    val options = LauncherOptions(args, env, home, readText)
    when (val subcommand = options.subcommand) {
        is LauncherSubcommand.Help -> {
            stdout(subcommand.text)
            return 0
        }
        is LauncherSubcommand.UsageError -> {
            stderr(subcommand.message)
            return 2
        }
        LauncherSubcommand.Clean -> {
            LauncherCache(options.cacheRoot(platform.windows), platform.coreName).clean()
            return 0
        }
        LauncherSubcommand.Status -> {
            val cache = LauncherCache(options.cacheRoot(platform.windows), platform.coreName)
            val backend = options.backendUrl()
            val previous = cache.cached(backend)
            stdout("Kodex launcher $GeneratedKodexApplicationVersion (${platform.target})")
            stdout("cache: ${cache.root}")
            stdout("backend_url: ${backend ?: "(not configured)"}")
            stdout("core_sha256: ${previous?.takeIf { backend != null }?.sha256 ?: "(none)"}")
            stdout("cached: ${cache.versions().joinToString(", ").ifEmpty { "(none)" }}")
            return 0
        }
        is LauncherSubcommand.Update, null -> Unit
    }

    fun launch(cache: LauncherCache, entry: BackendCore, windowsDaemonHandoff: Boolean): Int = handoff(
        cache.binary(entry.sha256).toString(),
        args,
        buildMap {
            put("KODEX_LAUNCHER_BIN", ownExecutablePath() ?: error("Could not resolve the launcher executable path."))
            put("KODEX_CORE_SHA256", entry.sha256)
            put("KODEX_BACKEND_ORIGIN_HASH", entry.origin)
            put("KODEX_LAUNCHER_FORCE_UPDATE", null)
            put("KODEX_LAUNCHER_RETRY_BACKEND_URL", null)
            if (options.isDaemonStatus) put("KODEX_LAUNCHER_RETRIED", null)
            put(LauncherDaemonAutoUpdateHandoffEnvVar, if (windowsDaemonHandoff) "1" else null)
        },
    )

    // Do not resolve auth, refresh, lock the cache or roll back a mapping for this offline query.
    if (options.isDaemonStatus) {
        return try {
            val cache = LauncherCache(options.cacheRoot(platform.windows), platform.coreName)
            launch(cache, checkNotNull(cache.cached(null)), windowsDaemonHandoff = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            stderr("Could not start a cached Kodex core. Run 'kodex launcher update --backend-url <url>' while online.")
            1
        }
    }

    options.usageError?.let { message ->
        stderr(message)
        return 2
    }

    val cache = LauncherCache(options.cacheRoot(platform.windows), platform.coreName)
    val rootHelp = isRootHelpInvocation(args)
    val backend = if (!options.force && rootHelp) {
        try {
            options.backendUrl()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            stdout(FirstRunHelp)
            return 0
        }
    } else if (!options.force && options.isHelp) {
        try {
            options.backendUrl()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    } else {
        options.backendUrl()
    }
    val previous = cache.cached(backend)
    if (!options.force && previous == null && rootHelp) {
        stdout(FirstRunHelp)
        return 0
    }
    if (backend == null && (previous == null || options.force)) {
        stderr(FirstRunHelp)
        return 1
    }
    val selected = if (backend != null && (options.force || options.autoUpdate && (options.interactive || previous == null))) {
        try {
            runBlocking { refresh(cache, platform, backend, previous, options.force) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (previous == null || options.force) throw failure
            if (failure !is ManifestUnavailable || !failure.silentWithCache) {
                stderr("Kodex launcher: ${failure.message ?: "update failed"} Using cached core.")
            }
            previous
        }
    } else {
        previous ?: error("No core is cached for this backend. Run 'kodex launcher update' to download it.")
    }
    if (options.subcommand is LauncherSubcommand.Update) {
        stdout("${selected.version} ${selected.sha256}")
        return 0
    }

    val windowsDaemonHandoff = platform.windows && options.autoUpdate && options.daemonAutoUpdateHandoff

    var current = selected
    var rollbackCandidate = previous
    while (true) {
        val exitCode = try {
            launch(cache, current, windowsDaemonHandoff)
        } catch (failure: ProcessHandoffException) {
            val diagnostic = "Could not launch ${cache.binary(current.sha256)} (SHA-256 ${current.sha256}, " +
                "OS error ${failure.platformError}). Check file permissions or quarantine."
            val fallback = rollbackCandidate
            if (!platform.windows || fallback == null || fallback.sha256 == current.sha256 ||
                fallback.businessProtocol != current.businessProtocol || !cache.hasBinary(fallback)
            ) error(diagnostic)
            stderr("Kodex launcher: $diagnostic Trying the previous cached core.")
            runCatching { cache.rollback(current, fallback) }
            current = fallback
            rollbackCandidate = null
            continue
        }
        if (!windowsDaemonHandoff || exitCode != DaemonAutoUpdateRestartExitCode) {
            return exitCode
        }
        val next = cache.cached(options.backendUrl() ?: backend)
        if (next == null || next.sha256 == current.sha256) {
            stderr(
                "Kodex launcher: Daemon requested auto-update handoff, but no newer cached core is available " +
                    "(current SHA-256 ${current.sha256}).",
            )
            return 1
        }
        rollbackCandidate = current
        current = next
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
    val start = TimeSource.Monotonic.markNow()
    suspend fun publish(url: String, gzipObject: Boolean): BackendCore = cache.publish(core, next) { consume ->
        launcherStderr("Downloading Kodex core ${manifest.version} (${platform.target})…")
        val remaining = DownloadBudgetMs - start.elapsedNow().inWholeMilliseconds
        http.download(
            url = url,
            timeoutMs = if (gzipObject) minOf(StaticDownloadTimeoutMs, remaining) else remaining,
            acceptGzip = core.gzipAvailable,
            gzipObject = gzipObject,
            consume = consume,
        )
    }
    val origin = manifest.staticBaseUrl?.takeIf(::isCanonicalStaticOrigin)
    if (origin != null && core.gzipAvailable) {
        val objectUrl = "$origin/cli/${manifest.version}/${core.path.substringAfterLast('/')}.gz"
        try {
            return publish(objectUrl, gzipObject = true)
        } catch (_: CoreDownloadFailure) {
            currentCoroutineContext().ensureActive()
            launcherStderr("Static core unavailable; retrying from the backend.")
        }
    }
    return publish("$backend${core.path}", gzipObject = false)
}

private val HostLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val NumericHostSuffix = Regex("[0-9]+|0x[0-9a-f]*")
private val Ipv6Group = Regex("0|[1-9a-f][0-9a-f]{0,3}")

private fun isCanonicalStaticOrigin(value: String): Boolean {
    val endpoint = try {
        validateBackendEndpoint(value)
    } catch (_: IllegalArgumentException) {
        return false
    }
    if (!endpoint.isSecure || endpoint.origin != value) return false
    val host = endpoint.host
    if (host.startsWith('[')) return isCanonicalIpv6(host.substring(1, host.lastIndex))
    val labels = host.split('.')
    if (host.length > 253 || !labels.all(HostLabel::matches)) return false
    if (!NumericHostSuffix.matches(labels.last())) return true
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
    if (!(left + right).all(Ipv6Group::matches)) return false
    // URL.origin compresses the first longest run of at least two zero groups.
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

internal expect fun launcherPlatform(): LauncherPlatform
internal expect fun launcherStderr(message: String)
