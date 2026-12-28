package io.github.stream29.kodex.mcp.contract

import io.github.stream29.kodex.cli.usage.contract.cliReservedTopLevelNames

/**
 * Active and retired built-in top-level `kodex` CLI domain names reserved by the host.
 *
 * New or renamed MCP servers cannot use these names ([validatedName], [resolveMcpServerName]);
 * legacy persisted configurations sharing a reserved name remain loadable so users can inspect,
 * rename, or delete them, while the CLI skips mounting them as top-level domains and flags the
 * conflict in `kodex mcp list` and `kodex mcp status`.
 */
public val ReservedMcpServerNames: Set<String> = cliReservedTopLevelNames

/**
 * Returns whether a raw persisted MCP server key can be mounted as a single top-level
 * `kodex <server>` CLI argument. Case-sensitive and never trims [name].
 */
public expect fun isMountableMcpServerName(name: String): Boolean

/**
 * Resolves an editor or RPC server name against the captured [originalName].
 *
 * Compares the raw [serverName] before trimming: an unchanged captured key is preserved as-is,
 * while new or renamed keys are trimmed and must satisfy [isMountableMcpServerName].
 *
 * @throws IllegalArgumentException when a new or renamed server name is not mountable.
 */
public expect fun resolveMcpServerName(serverName: String, originalName: String? = null): String

/**
 * Pure editor validation shared by local and RPC frontends; this performs no manager command.
 *
 * @throws IllegalArgumentException when the trimmed server name is blank, starts with `-`,
 * contains NUL, or collides with [ReservedMcpServerNames].
 */
public expect fun McpServerDraft.validatedName(): String

/**
 * Keeps existing secrets only when explicitly requested, without synthesizing credentials.
 *
 * @throws IllegalArgumentException when the endpoint/command or a secret-entry name is blank,
 * normalized secret-entry names collide, a requested retained secret has no existing value,
 * or OAuth specifies a blank redirect URI or a client secret without a client id.
 */
public expect fun McpServerDraft.toConfiguration(
    existing: McpServerConfiguration?,
    preserveOAuth: Boolean,
): McpServerConfiguration
