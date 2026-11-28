@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import kotlinx.io.files.Path

/**
 * Default relative path under the user's home directory for Client Agent registration YAML.
 */
public const val DefaultClientAgentConfigRelativePath: String = ".kodex-agent/agent.yml"

/**
 * Returns the default local YAML config file path (`~/.kodex-agent/agent.yml`).
 */
public expect fun defaultClientAgentConfigFile(): Path

/**
 * Loads and saves Client Agent registration YAML (`agent.yml`) without storing business data
 * or logging credentials.
 */
public expect object ClientAgentConfigStore {
    /**
     * Reads and validates [ClientAgentConfig] from [path].
     */
    public suspend fun load(path: Path): ClientAgentConfig

    /**
     * Persists [config] to [path], creating parent directories and restricting permissions
     * to owner-only (`0600`) where supported by the host OS.
     */
    public suspend fun save(path: Path, config: ClientAgentConfig)
}
