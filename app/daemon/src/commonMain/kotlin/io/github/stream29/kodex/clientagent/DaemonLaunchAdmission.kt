package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.io.files.Path

internal data class DaemonImageId(val volume: Long, val file: Long)

/** @return The resolved regular file identity, or null only for a missing path. */
internal expect fun daemonLaunchImage(path: Path, executable: Boolean): DaemonImageId?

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
