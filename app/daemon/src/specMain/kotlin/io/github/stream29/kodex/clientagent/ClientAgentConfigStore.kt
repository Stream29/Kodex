@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.io.files.Path

/**
 * Environment variable overriding the default unified Kodex auth configuration file path (`~/.kodex/auth.yml`).
 */
public const val KodexAuthConfigEnvironmentVariable: String = "KODEX_AUTH_CONFIG"

/**
 * Default relative path under the user's home directory for unified Kodex client and daemon credentials.
 */
public const val DefaultKodexAuthRelativePath: String = ".kodex/auth.yml"

/**
 * Unified snapshot loaded from `~/.kodex/auth.yml`.
 *
 * [toString] strictly redacts [clientToken] and any [daemon] credential.
 */
public data class KodexAuthSnapshot(
    public val backendUrl: String? = null,
    public val clientToken: String? = null,
    public val daemon: ClientAgentConfig? = null,
) {
    override fun toString(): String =
        "KodexAuthSnapshot(" +
            "backendUrl=$backendUrl, " +
            "clientToken=${if (clientToken != null) "<redacted>" else "null"}, " +
            "daemon=$daemon" +
            ")"
}

public enum class ClientAuthClearResult { Cleared, AlreadyAbsent, Replaced }

/**
 * Returns the default local YAML auth config file path ([KodexAuthConfigEnvironmentVariable] when set,
 * otherwise `~/.kodex/auth.yml`).
 */
public expect fun defaultKodexAuthFile(
    env: ((String) -> String?)? = null,
): Path

/**
 * Loads and saves unified Kodex auth YAML (`~/.kodex/auth.yml`) without storing business data
 * or logging credentials.
 */
public expect object ClientAgentConfigStore {
    /** Resolves an existing auth file to the path actually used, including directory and symlink aliases. */
    public suspend fun resolveAuthPath(path: Path, fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem): Path

    /** Returns the written path, or null if [onlyIfAbsent] preserved another login or a daemon on another backend. */
    public suspend fun saveClientAuth(
        path: Path,
        backendUrl: String,
        clientToken: String,
        fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
        onlyIfAbsent: Boolean = false,
    ): Path?

    /** If supplied, both expected values must match the current login before it can be cleared. */
    public suspend fun clearSavedClientAuth(
        path: Path,
        expectedBackendUrl: String? = null,
        expectedClientToken: String? = null,
        fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    ): ClientAuthClearResult

    /**
     * Reads and validates [ClientAgentConfig] from the `daemon` section of [path].
     */
    public suspend fun load(path: Path): ClientAgentConfig

    /**
     * Atomically persists [config] into the `daemon` section of [path] while preserving any
     * matching `client_token`, creating parent directories and restricting permissions to `0600`.
     */
    public suspend fun save(path: Path, config: ClientAgentConfig)

    /**
     * Atomically persists both enrolled [config] (`daemon` section) and its 1:1 [clientToken]
     * into [path] with owner-only (`0600`) permissions.
     */
    public suspend fun saveEnrolled(path: Path, config: ClientAgentConfig, clientToken: String)

    /**
     * Reads the full [KodexAuthSnapshot] from [path], or `null` when [path] does not exist.
     */
    public suspend fun loadAuth(path: Path, fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem): KodexAuthSnapshot?

    /**
     * Decodes a [KodexAuthSnapshot] from raw YAML [yamlText].
     */
    public fun decodeAuth(yamlText: String, sourcePath: Path? = null): KodexAuthSnapshot

    /**
     * Merges [backendUrl] and [clientToken] into [existingYaml] (preserving a `daemon` section
     * only when its normalized backend endpoint matches [backendUrl]) and returns encoded YAML.
     */
    public fun mergeClientAuth(
        existingYaml: String?,
        backendUrl: String,
        clientToken: String,
        sourcePath: Path? = null,
    ): String

    /**
     * Clears `client_token` from [existingYaml], returning updated YAML if a `daemon` section
     * remains, or `null` when the file should be removed.
     */
    public fun clearClientAuth(existingYaml: String?, sourcePath: Path? = null): String?
}
