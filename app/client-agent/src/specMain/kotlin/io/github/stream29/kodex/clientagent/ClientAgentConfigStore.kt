@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import kotlinx.io.files.Path

/**
 * Environment variable overriding the default Client Agent daemon configuration file path.
 */
public const val KodexDaemonConfigEnvironmentVariable: String = "KODEX_DAEMON_CONFIG"

/**
 * Default relative path under the user's home directory for Client Agent daemon registration YAML.
 */
public const val DefaultClientAgentConfigRelativePath: String = ".kodex/daemon.yml"

/**
 * Returns the default local YAML config file path ([KodexDaemonConfigEnvironmentVariable] when set,
 * otherwise `~/.kodex/daemon.yml`).
 */
public expect fun defaultClientAgentConfigFile(
    env: ((String) -> String?)? = null,
): Path

/**
 * Loads and saves Client Agent daemon registration YAML (`daemon.yml`) without storing business data
 * or logging credentials.
 */
public expect object ClientAgentConfigStore {
    /**
     * Reads and validates [ClientAgentConfig] from [path].
     */
    public suspend fun load(path: Path): ClientAgentConfig

    /**
     * Atomically persists [config] to [path], creating parent directories and restricting permissions
     * to owner-only (`0600`) where supported by the host OS.
     */
    public suspend fun save(path: Path, config: ClientAgentConfig)
}
