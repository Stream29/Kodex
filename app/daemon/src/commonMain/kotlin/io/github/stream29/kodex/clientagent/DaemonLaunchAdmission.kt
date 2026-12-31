package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.currentNativeExecutablePath
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import org.kotlincrypto.hash.sha2.SHA256

internal data class DaemonImageId(val volume: Long, val file: Long)

/** @return The resolved regular file identity, or null only for a missing path. */
internal expect fun daemonLaunchImage(path: Path, executable: Boolean): DaemonImageId?

internal class DaemonUpdateSource(
    val launcher: String,
    val sha256: String,
    val target: String,
    val cache: DaemonCache,
    /** Null for libraries and older launchers without the private cache lookup. */
    val pairedLaunch: ClientAgentNativeLaunchInput? = null,
)

internal class DaemonCache(val root: Path, val legacyGuards: List<Path>) {
    companion object {
        /**
         * @param env Returns null for unset variables.
         * @param home Returns null when the home directory is unavailable.
         * @return Null when neither an override nor a platform default is available.
         */
        fun resolve(
            env: (String) -> String?,
            platform: OsPlatform = currentOsPlatform(),
            home: () -> Path? = ::userHomeDirectory,
        ): DaemonCache? {
            val explicit = env("KODEX_CACHE_DIR")?.trim()?.takeIf(String::isNotEmpty)
            val windows = platform == OsPlatform.Windows
            val homeCache = home()?.let { Path(it, ".kodex", "cache") }
            val root = explicit?.let(::Path)
                ?: (if (windows) env("LOCALAPPDATA")?.trim()?.takeIf(String::isNotEmpty)?.let {
                    Path(it, "kodex", "cache")
                } else null)
                ?: homeCache ?: return null
            val guards = buildList {
                add(Path(root, LegacyGuardFileName))
                if (explicit == null && windows && homeCache != null) add(Path(homeCache, LegacyGuardFileName))
            }
            return DaemonCache(root, guards.distinct())
        }
    }
}

internal fun ClientAgentConfig.runTarget(): DaemonLaunchTarget.Run =
    DaemonLaunchTarget.Run(endpoint.httpBaseUrl, environmentId, expectedBackendInstanceId)

internal const val LauncherRequired =
    "Cannot verify daemon auto-update support. Start with the matching official Kodex launcher."

internal fun ClientAgentNativeLaunchInput.checkTarget(actual: DaemonLaunchTarget) {
    check(target == null || target == actual) { "Daemon target changed since launcher selection." }
}

/** @param env Returns null for missing environment variables. */
internal fun ClientAgentNativeLaunchInput.requireUpdateSource(
    actual: DaemonLaunchTarget,
    env: (String) -> String?,
): DaemonUpdateSource {
    val sha = checkNotNull(coreSha256?.takeIf(Sha256::matches)) { LauncherRequired }
    val launcher = checkNotNull(launcherBin) { LauncherRequired }
    val platform = checkNotNull(currentLauncherTarget()) { LauncherRequired }
    val origin = SHA256().digest(actual.httpBaseUrl.encodeToByteArray()).toHexString().take(16)
    check(originHash == origin || (target == null && originHash == null)) { LauncherRequired }
    val cache = checkNotNull(DaemonCache.resolve(env)) { LauncherRequired }
    checkLaunchFiles(launcher, cache, sha)
    return DaemonUpdateSource(launcher, sha, platform, cache, takeIf { it.target is DaemonLaunchTarget.Run })
}

/** @param env Returns null for missing environment variables. */
internal fun checkedServiceEntry(raw: String, env: (String) -> String?): Path {
    require(raw.isNotBlank() && '\u0000' !in raw) { "Invalid --kodex-bin." }
    val entry = resolveEnrollExecutablePath(Path(raw), currentOsPlatform())
    checkLaunchFiles(entry.toString(), DaemonCache.resolve(env), null)
    return entry
}

/**
 * @param cache May be null only for an explicit service entry with no configured cache.
 * @param sha Null for a user-specified service entry, which need not have launched this process.
 */
private fun checkLaunchFiles(launcher: String, cache: DaemonCache?, sha: String?) {
    val windows = currentOsPlatform() == OsPlatform.Windows
    val absolute = if (windows) {
        launcher.startsWith("\\\\") || (launcher.length >= 3 && launcher[0].isLetter() &&
            launcher[1] == ':' && launcher[2] in "\\/")
    } else launcher.startsWith('/')
    check(absolute && launcher.none { it == '\u0000' || it == '\n' || it == '\r' }) { LauncherRequired }
    try {
        val entry = checkNotNull(daemonLaunchImage(Path(launcher), executable = true))
        val image = checkNotNull(daemonLaunchImage(Path(checkNotNull(currentNativeExecutablePath())), executable = true))
        check(entry != image)
        val bins = cache?.let { Path(it.root, "bin") } ?: return
        val coreName = if (windows) "kodex-core.exe" else "kodex-core"
        if (sha != null) check(daemonLaunchImage(Path(bins, sha, coreName), executable = true) == image)
        // A different cached version, including a hard link or a redirected entry, is not a launcher.
        if (SystemFileSystem.exists(bins)) {
            for (version in SystemFileSystem.list(bins)) {
                if (version.name != sha && Sha256.matches(version.name)) {
                    check(daemonLaunchImage(Path(version, coreName), executable = false) != entry)
                }
            }
        }
    } catch (_: Exception) {
        error(LauncherRequired)
    }
}
