package io.github.stream29.kodex.launcher

import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateHandoffFlag
import io.github.stream29.kodex.env.protocol.DaemonLaunchTarget
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.selectDaemonEnrollTarget
import io.github.stream29.kodex.env.protocol.selectDaemonRunTarget
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json

internal const val LauncherUsage: String =
    "Usage: kodex launcher status | update [--backend-url <url>] | clean"

internal sealed interface LauncherSubcommand {
    data object Status : LauncherSubcommand
    data object Clean : LauncherSubcommand
    data class Update(val backendUrl: String?) : LauncherSubcommand
    data class Help(val text: String) : LauncherSubcommand
    data class UsageError(val message: String) : LauncherSubcommand
}

internal fun isRootHelpInvocation(arguments: List<String>): Boolean =
    arguments.isEmpty() || arguments == listOf("-h") || arguments == listOf("--help")

internal fun rootOptionRejectionMessage(arguments: List<String>): String? {
    val first = arguments.firstOrNull() ?: return null
    if (!first.startsWith('-') || isRootHelpInvocation(arguments)) return null
    return when {
        first == "--backend-url" || first.startsWith("--backend-url=") ||
            first == "--token" || first.startsWith("--token=") ->
            "Root-level --backend-url and --token options are no longer supported. " +
                "Use 'kodex config login', KODEX_BACKEND_URL / KODEX_BACKEND_TOKEN, or pass them only to " +
                "bootstrap commands ('config login', 'daemon enroll', 'daemon register', 'launcher update')."
        first == "-h" || first == "--help" ->
            "Unexpected arguments after $first. Run 'kodex --help' for usage."
        else ->
            "Unsupported root option '${sanitizeOptionToken(first)}'. Run 'kodex --help' for usage."
    }
}

internal fun parseLauncherSubcommand(arguments: List<String>): LauncherSubcommand? {
    if (arguments.firstOrNull() != "launcher") return null
    val action = arguments.getOrNull(1)
        ?: return LauncherSubcommand.UsageError("Missing launcher subcommand.\n$LauncherUsage")
    return when (action) {
        "-h", "--help" -> if (arguments.size == 2) {
            LauncherSubcommand.Help(LauncherUsage)
        } else {
            LauncherSubcommand.UsageError("Unexpected arguments after $action.\n$LauncherUsage")
        }
        "status" -> when {
            arguments.size == 2 -> LauncherSubcommand.Status
            arguments.size == 3 && (arguments[2] == "-h" || arguments[2] == "--help") ->
                LauncherSubcommand.Help("Usage: kodex launcher status")
            else -> LauncherSubcommand.UsageError(
                "Unexpected argument '${sanitizeOptionToken(arguments[2])}' for 'kodex launcher status'.\n$LauncherUsage",
            )
        }
        "clean" -> when {
            arguments.size == 2 -> LauncherSubcommand.Clean
            arguments.size == 3 && (arguments[2] == "-h" || arguments[2] == "--help") ->
                LauncherSubcommand.Help("Usage: kodex launcher clean")
            else -> LauncherSubcommand.UsageError(
                "Unexpected argument '${sanitizeOptionToken(arguments[2])}' for 'kodex launcher clean'.\n$LauncherUsage",
            )
        }
        "update" -> {
            if (arguments.size == 3 && (arguments[2] == "-h" || arguments[2] == "--help")) {
                return LauncherSubcommand.Help("Usage: kodex launcher update [--backend-url <url>]")
            }
            var backendUrl: String? = null
            var index = 2
            while (index < arguments.size) {
                val arg = arguments[index++]
                when {
                    arg == "--backend-url" -> {
                        val next = arguments.getOrNull(index++)
                        if (next == null || next.startsWith('-')) {
                            return LauncherSubcommand.UsageError("Missing value for --backend-url.\n$LauncherUsage")
                        }
                        backendUrl = next.nonBlank()
                            ?: return LauncherSubcommand.UsageError("Missing value for --backend-url.\n$LauncherUsage")
                    }
                    arg.startsWith("--backend-url=") -> {
                        backendUrl = arg.substringAfter('=').nonBlank()
                            ?: return LauncherSubcommand.UsageError("Missing value for --backend-url.\n$LauncherUsage")
                    }
                    else -> return LauncherSubcommand.UsageError(
                        "Unexpected argument '${sanitizeOptionToken(arg)}' for 'kodex launcher update'.\n$LauncherUsage",
                    )
                }
            }
            LauncherSubcommand.Update(backendUrl)
        }
        else -> LauncherSubcommand.UsageError(
            "Unknown launcher subcommand '${sanitizeOptionToken(action)}'.\n$LauncherUsage",
        )
    }
}

internal class LauncherOptions(
    val arguments: List<String>,
    private val env: (String) -> String?,
    private val home: () -> Path,
    private val readText: (Path) -> String? = ::launcherReadText,
) {
    val subcommand: LauncherSubcommand? = parseLauncherSubcommand(arguments)
    private val local: LocalInvocation? = if (subcommand == null) parseLocalInvocation(arguments) else null
    private val leaf: LocalInvocation.Leaf? get() = local as? LocalInvocation.Leaf

    val isDaemonStatus: Boolean get() = leaf?.kind == LocalInvocation.Leaf.Kind.DaemonStatus
    val isHelp: Boolean
        get() = when (val invocation = local) {
            is LocalInvocation.Group -> invocation.help
            is LocalInvocation.Leaf -> invocation.help
            null -> false
        }
    val usageError: String? get() = if (isDaemonStatus) null else leaf?.usageError
    val interactive: Boolean get() = leaf?.interactive == true
    val force: Boolean
        get() = subcommand is LauncherSubcommand.Update ||
            (leaf?.kind?.isDaemonStart != true && env("KODEX_LAUNCHER_FORCE_UPDATE") == "1")
    val autoUpdate: Boolean get() = env("KODEX_NO_AUTO_UPDATE") != "1"
    val daemonAutoUpdateHandoff: Boolean
        get() = leaf?.let { it.kind == LocalInvocation.Leaf.Kind.DaemonRun && it.autoUpdateHandoff } == true

    fun cacheRoot(windows: Boolean): Path =
        env("KODEX_CACHE_DIR").nonBlank()?.let(::Path)
            ?: (if (windows) env("LOCALAPPDATA").nonBlank()?.let { Path(it, "kodex", "cache") } else null)
            ?: Path(home(), ".kodex", "cache")

    fun backendUrl(): String? {
        if (isDaemonStatus) return null
        val envLoopback = env(AllowInsecureLoopbackEnvironmentVariable) == "1"
        val targetLeaf = leaf
        if (targetLeaf?.kind?.isDaemonStart != true) {
            retryBackendUrl()?.let { return normalizeLauncherBackend(it, envLoopback) }
        }
        if (targetLeaf == null) {
            val explicitUrl = (subcommand as? LauncherSubcommand.Update)?.backendUrl
                ?.let { BootstrapValue.Valid(it) }
                ?: BootstrapValue.Absent
            return defaultBackendUrl(envLoopback, explicitUrl = explicitUrl, explicitConfig = BootstrapValue.Absent)
        }
        return when (targetLeaf.kind) {
            LocalInvocation.Leaf.Kind.DaemonEnroll,
            LocalInvocation.Leaf.Kind.DaemonRun -> daemonLaunchTarget()?.httpBaseUrl
            LocalInvocation.Leaf.Kind.DaemonRegister -> daemonRegisterBackendUrl(targetLeaf, envLoopback)
            LocalInvocation.Leaf.Kind.ConfigLogin ->
                defaultBackendUrl(envLoopback, explicitUrl = targetLeaf.backendUrl, explicitConfig = targetLeaf.config)
            LocalInvocation.Leaf.Kind.ConfigStatus,
            LocalInvocation.Leaf.Kind.ConfigLogout ->
                defaultBackendUrl(envLoopback, explicitUrl = BootstrapValue.Absent, explicitConfig = targetLeaf.config)
            LocalInvocation.Leaf.Kind.Tui ->
                defaultBackendUrl(envLoopback, explicitUrl = BootstrapValue.Absent, explicitConfig = BootstrapValue.Absent)
            LocalInvocation.Leaf.Kind.DaemonStatus -> null
        }
    }

    private fun retryBackendUrl(): String? =
        if (env("KODEX_LAUNCHER_FORCE_UPDATE") == "1" && env("KODEX_LAUNCHER_RETRIED") == "1") {
            env("KODEX_LAUNCHER_RETRY_BACKEND_URL").nonBlank()
        } else null

    /** Resolve fresh metadata for a real startup only. A missing run target must not select a global cache entry. */
    fun daemonLaunchTarget(): DaemonLaunchTarget? {
        val start = leaf?.takeIf { it.kind.isDaemonStart && !it.help && it.usageError == null } ?: return null
        val allowLoopback = start.allowInsecureLocal || env(AllowInsecureLoopbackEnvironmentVariable) == "1"
        if (start.kind == LocalInvocation.Leaf.Kind.DaemonEnroll) {
            return selectDaemonEnrollTarget((start.backendUrl as BootstrapValue.Valid).value, allowLoopback)
        }
        val saved = readDaemonTarget((start.config as? BootstrapValue.Valid)?.value, allowLoopback)
        return selectDaemonRunTarget(
            saved = saved,
            explicitEnvironmentId = (start.envId as? BootstrapValue.Valid)?.value,
            explicitBackendInstanceId = start.backendId,
            agentBackendUrl = env("KODEX_AGENT_BACKEND_URL"),
            agentEnvironmentId = env("KODEX_AGENT_ENV_ID"),
            allowInsecureLoopback = allowLoopback,
        )
    }

    private fun daemonRegisterBackendUrl(leaf: LocalInvocation.Leaf, envLoopback: Boolean): String? {
        if (leaf.help) return null
        val raw = (leaf.backendUrl as? BootstrapValue.Valid)?.value
            ?: env("KODEX_AGENT_BACKEND_URL").nonBlank()
            ?: return null
        val explicitLoopback = envLoopback || leaf.allowInsecureLocal
        if (explicitLoopback) return normalizeLauncherBackend(raw, allowInsecureLoopback = true)

        val normalizedTarget = try {
            parseNormalizedBackendEndpoint(raw, stripAgentConnectSuffix = true)
        } catch (_: IllegalArgumentException) {
            return normalizeLauncherBackend(raw, allowInsecureLoopback = false)
        }
        if (normalizedTarget.isSecure) return normalizedTarget.httpBaseUrl

        val candidateEnvId = (leaf.envId as? BootstrapValue.Valid)?.value
            ?: env("KODEX_AGENT_ENV_ID").nonBlank()
        val savedConsent = if (candidateEnvId != null) {
            val configPath = resolveAuthConfigPath((leaf.config as? BootstrapValue.Valid)?.value)
            readText(configPath)?.let { yaml ->
                val metadata = decodeLauncherAuthMetadata(yaml)
                if (metadata.hasDaemonSection && metadata.daemonEnvironmentId == candidateEnvId && metadata.backendUrl != null) {
                    val normalizedSavedUrl = normalizeAuthMetadataBackendUrl(metadata.backendUrl)
                    normalizedSavedUrl == normalizedTarget.httpBaseUrl &&
                        metadata.hasLoopbackConsentFor(normalizedTarget.httpBaseUrl)
                } else {
                    false
                }
            } ?: false
        } else {
            false
        }
        return normalizeLauncherBackend(raw, allowInsecureLoopback = savedConsent)
    }

    private fun readDaemonTarget(explicitConfig: String?, explicitLoopback: Boolean): DaemonLaunchTarget.Run? {
        val configPath = (explicitConfig ?: env("KODEX_AUTH_CONFIG").nonBlank())?.let(::Path) ?: run {
            // defaultKodexAuthFile prefers HOME even on Windows. Cache and lock roots are independent.
            val authHome = env("HOME").nonBlank()?.let(::Path) ?: env("USERPROFILE").nonBlank()?.let(::Path)
                ?: try {
                    home()
                } catch (_: IllegalStateException) {
                    Path(".")
                }
            Path(authHome, ".kodex", "auth.yml")
        }
        val yaml = readText(configPath)
        if (yaml == null) {
            check(explicitConfig == null) { "Daemon config file does not exist: $configPath" }
            return null
        }
        val metadata = decodeLauncherAuthMetadata(yaml)
        check(metadata.hasDaemonSection) {
            "Daemon configuration is missing in $configPath. Use the environment's /connect.sh command or `kodex daemon enroll`."
        }
        val savedUrl = checkNotNull(metadata.backendUrl) {
            "Missing 'backend_url' for daemon configuration in $configPath."
        }
        val normalizedSavedUrl = normalizeAuthMetadataBackendUrl(savedUrl)
        val allowLoopback = explicitLoopback || metadata.hasLoopbackConsentFor(normalizedSavedUrl)
        return DaemonLaunchTarget.Run(
            httpBaseUrl = validateBackendEndpoint(normalizedSavedUrl, allowLoopback).httpBaseUrl,
            environmentId = EnvironmentId(checkNotNull(metadata.daemonEnvironmentId) { "Missing daemon.environment_id in auth.yml." }),
            expectedBackendInstanceId = metadata.daemonExpectedBackendInstanceId?.let(::BackendInstanceId),
        )
    }

    private fun defaultBackendUrl(
        envLoopback: Boolean,
        explicitUrl: BootstrapValue<String>,
        explicitConfig: BootstrapValue<String>,
    ): String? {
        val raw = when (explicitUrl) {
            is BootstrapValue.Valid -> explicitUrl.value
            BootstrapValue.Invalid -> return null
            BootstrapValue.Absent -> env("KODEX_BACKEND_URL").nonBlank() ?: when (explicitConfig) {
                is BootstrapValue.Valid -> readText(Path(explicitConfig.value))?.let(::decodeBackendUrl)
                BootstrapValue.Invalid -> return null
                BootstrapValue.Absent -> readText(resolveAuthConfigPath(null))?.let(::decodeBackendUrl)
            }
        }
        return raw?.let { normalizeLauncherBackend(it, envLoopback) }
    }

    private fun resolveAuthConfigPath(explicitConfig: String?): Path {
        val config = explicitConfig ?: env("KODEX_AUTH_CONFIG").nonBlank()
        return config?.let(::Path) ?: Path(home(), ".kodex", "auth.yml")
    }
}

private sealed interface BootstrapValue<out T> {
    data object Absent : BootstrapValue<Nothing>
    data class Valid<T>(val value: T) : BootstrapValue<T>
    data object Invalid : BootstrapValue<Nothing>
}

private sealed interface LocalInvocation {
    data class Group(val help: Boolean) : LocalInvocation

    data class Leaf(
        val kind: Kind,
        val help: Boolean = false,
        val interactive: Boolean = false,
        val backendUrl: BootstrapValue<String> = BootstrapValue.Absent,
        val config: BootstrapValue<String> = BootstrapValue.Absent,
        val envId: BootstrapValue<String> = BootstrapValue.Absent,
        val backendId: String? = null,
        val allowInsecureLocal: Boolean = false,
        val autoUpdateHandoff: Boolean = false,
        val usageError: String? = null,
    ) : LocalInvocation {
        enum class Kind {
            Tui,
            ConfigLogin,
            ConfigStatus,
            ConfigLogout,
            DaemonRegister,
            DaemonRun,
            DaemonStatus,
            DaemonEnroll,
        }
    }
}

private val LocalInvocation.Leaf.Kind.isDaemonStart: Boolean
    get() = this == LocalInvocation.Leaf.Kind.DaemonRun || this == LocalInvocation.Leaf.Kind.DaemonEnroll

private class LeafOptionSpec(
    val kind: LocalInvocation.Leaf.Kind,
    val hasBackendUrl: Boolean = false,
    val hasConfig: Boolean = false,
    val hasEnvId: Boolean = false,
    val hasAllowInsecureLocal: Boolean = false,
    val hasAutoUpdateHandoff: Boolean = false,
    val otherValueOptions: Set<String> = emptySet(),
    val otherFlagOptions: Set<String> = emptySet(),
)

private val TuiSpec = LeafOptionSpec(LocalInvocation.Leaf.Kind.Tui)

private val ConfigSpecs: Map<String, LeafOptionSpec?> = mapOf(
    "login" to LeafOptionSpec(
        kind = LocalInvocation.Leaf.Kind.ConfigLogin,
        hasBackendUrl = true,
        hasConfig = true,
        otherValueOptions = setOf("--token", "--username", "--file"),
        otherFlagOptions = setOf("--password", "--no-verify"),
    ),
    "status" to LeafOptionSpec(
        kind = LocalInvocation.Leaf.Kind.ConfigStatus,
        hasConfig = true,
    ),
    "logout" to LeafOptionSpec(
        kind = LocalInvocation.Leaf.Kind.ConfigLogout,
        hasConfig = true,
    ),
)

private val DaemonSpecs: Map<String, LeafOptionSpec?> = mapOf(
    "register" to LeafOptionSpec(
        kind = LocalInvocation.Leaf.Kind.DaemonRegister,
        hasBackendUrl = true,
        hasConfig = true,
        hasEnvId = true,
        hasAllowInsecureLocal = true,
        otherValueOptions = setOf(
            "--token", "--name", "--backend-id", "--hostname",
            "--reconnect-delay-ms", "--username", "--file",
        ),
        otherFlagOptions = setOf("--password"),
    ),
    "run" to LeafOptionSpec(
        kind = LocalInvocation.Leaf.Kind.DaemonRun,
        hasConfig = true,
        hasEnvId = true,
        hasAllowInsecureLocal = true,
        hasAutoUpdateHandoff = true,
        otherValueOptions = setOf("--name", "--backend-id", "--hostname", "--reconnect-delay-ms"),
    ),
    "status" to null,
    "enroll" to LeafOptionSpec(
        kind = LocalInvocation.Leaf.Kind.DaemonEnroll,
        hasBackendUrl = true,
        hasConfig = true,
        hasAllowInsecureLocal = true,
        otherValueOptions = setOf("--token", "--scope", "--name", "--hostname", "--kodex-bin"),
        otherFlagOptions = setOf("--foreground"),
    ),
)

private fun parseLocalInvocation(arguments: List<String>): LocalInvocation? = when (arguments.firstOrNull()) {
    "tui" -> {
        if (arguments.size == 1 || (arguments.size == 2 && arguments[1] == "--")) {
            LocalInvocation.Leaf(LocalInvocation.Leaf.Kind.Tui, interactive = true)
        } else {
            parseLeaf(TuiSpec, arguments, startIndex = 1)
        }
    }
    "config" -> parseGroup(arguments, ConfigSpecs)
    "daemon" -> parseGroup(arguments, DaemonSpecs)
    else -> null
}

private fun parseGroup(
    arguments: List<String>,
    subcommands: Map<String, LeafOptionSpec?>,
): LocalInvocation {
    val second = arguments.getOrNull(1) ?: return LocalInvocation.Group(help = true)
    val subcommandIndex = if (second == "--") 2 else 1
    val subcommand = arguments.getOrNull(subcommandIndex) ?: return LocalInvocation.Group(help = true)
    if (subcommand in subcommands) {
        val spec = subcommands[subcommand]
            ?: return LocalInvocation.Leaf(LocalInvocation.Leaf.Kind.DaemonStatus)
        return parseLeaf(spec, arguments, startIndex = subcommandIndex + 1)
    }
    if (second == "--") return LocalInvocation.Group(help = false)
    // Group commands disable interspersed args: stop at the first non-help token.
    var help = false
    for (index in 1 until arguments.size) {
        val arg = arguments[index]
        if (arg == "--help" || isShortHelpGroup(arg)) help = true else break
    }
    return LocalInvocation.Group(help = help)
}

private fun parseLeaf(
    spec: LeafOptionSpec,
    arguments: List<String>,
    startIndex: Int,
): LocalInvocation.Leaf {
    val startup = spec.kind.isDaemonStart
    val enroll = spec.kind == LocalInvocation.Leaf.Kind.DaemonEnroll
    val seenStartOptions = mutableSetOf<String>()
    var help = false
    var backendUrl: BootstrapValue<String> = BootstrapValue.Absent
    var config: BootstrapValue<String> = BootstrapValue.Absent
    var envId: BootstrapValue<String> = BootstrapValue.Absent
    var backendId: String? = null
    var allowInsecureLocal = false
    var allowInsecureLocalSeen = false
    var autoUpdateHandoff = false
    var autoUpdateHandoffSeen = false
    var usageError: String? = null

    fun recordError(message: String) {
        if (usageError == null) usageError = message
    }

    var index = startIndex
    fun readValue(
        current: BootstrapValue<String>,
        flagName: String,
        hasAttached: Boolean,
        attached: String,
        requireNonBlank: Boolean,
    ): BootstrapValue<String> {
        val raw = if (hasAttached) {
            attached
        } else if (index < arguments.size) {
            arguments[index++]
        } else {
            recordError(if (current is BootstrapValue.Absent) "Missing value for $flagName." else "$flagName cannot be repeated.")
            return BootstrapValue.Invalid
        }
        if (current !is BootstrapValue.Absent) {
            recordError("$flagName cannot be repeated.")
            return BootstrapValue.Invalid
        }
        if (!requireNonBlank) return BootstrapValue.Valid(raw)
        val trimmed = raw.nonBlank()
        if (trimmed == null) {
            recordError("Missing value for $flagName.")
            return BootstrapValue.Invalid
        }
        return BootstrapValue.Valid(trimmed)
    }

    while (index < arguments.size) {
        val arg = arguments[index++]
        when {
            arg == "--" -> {
                if (startup && index < arguments.size) recordError("Unexpected daemon positional argument.")
                break
            }
            arg == "--help" || isShortHelpGroup(arg) -> help = true
            arg == "-" || !arg.startsWith('-') -> {
                if (startup) recordError("Unexpected daemon positional argument.")
            }
            else -> {
                val eq = arg.indexOf('=')
                val name = if (eq >= 0) arg.substring(0, eq) else arg
                val hasAttached = eq >= 0
                val attached = if (hasAttached) arg.substring(eq + 1) else ""
                when {
                    spec.hasBackendUrl && name == "--backend-url" ->
                        backendUrl = readValue(backendUrl, name, hasAttached, attached, requireNonBlank = true)
                    spec.hasConfig && name == "--config" ->
                        config = readValue(config, name, hasAttached, attached, requireNonBlank = true)
                    spec.hasEnvId && name == "--env-id" ->
                        envId = readValue(envId, name, hasAttached, attached, requireNonBlank = false)
                    spec.hasAllowInsecureLocal && name == "--allow-insecure-local" -> {
                        when {
                            hasAttached -> {
                                allowInsecureLocal = false
                                recordError("$name does not take a value.")
                            }
                            allowInsecureLocalSeen -> {
                                allowInsecureLocal = false
                                recordError("$name cannot be repeated.")
                            }
                            else -> allowInsecureLocal = true
                        }
                        allowInsecureLocalSeen = true
                    }
                    spec.hasAutoUpdateHandoff && name == DaemonAutoUpdateHandoffFlag -> {
                        when {
                            hasAttached -> {
                                autoUpdateHandoff = false
                                recordError("$name does not take a value.")
                            }
                            autoUpdateHandoffSeen -> {
                                autoUpdateHandoff = false
                                recordError("$name cannot be repeated.")
                            }
                            else -> autoUpdateHandoff = true
                        }
                        autoUpdateHandoffSeen = true
                    }
                    startup && name in spec.otherValueOptions -> {
                        if (!seenStartOptions.add(name)) recordError("$name cannot be repeated.")
                        // Clikt consumes the next token for a required value, even `--` or `--help`.
                        val value = if (hasAttached) attached else arguments.getOrNull(index++)
                        when {
                            value == null -> recordError("Missing value for $name.")
                            name == "--backend-id" -> backendId = value
                            name == "--reconnect-delay-ms" && value.toLongOrNull()?.let { it > 0 } != true ->
                                recordError("Reconnect delay must be positive.")
                            name == "--scope" && value != "user" && value != "tenant" ->
                                recordError("Choose user or tenant for --scope.")
                            name == "--token" && (value.isBlank() || value.any { it <= ' ' || it == '\u007f' }) ->
                                recordError("--token must be non-blank and must not contain whitespace or control characters.")
                            enroll && value.isBlank() -> recordError("$name must not be blank.")
                        }
                    }
                    startup && name in spec.otherFlagOptions -> {
                        if (hasAttached) recordError("$name does not take a value.")
                        if (!seenStartOptions.add(name)) recordError("$name cannot be repeated.")
                    }
                    // Keep scanning for eager help, but never echo an unknown token or its value.
                    startup -> recordError("Unknown daemon option.")
                    name in spec.otherValueOptions -> {
                        if (!hasAttached && index < arguments.size) index++
                    }
                    !hasAttached && name in spec.otherFlagOptions -> Unit
                    // Unknown option: stop scanning so its uncertain suffix cannot steer bootstrap or errors.
                    else -> break
                }
            }
        }
    }

    if (enroll && (backendUrl !is BootstrapValue.Valid || "--token" !in seenStartOptions)) {
        recordError("--backend-url and --token are required.")
    }
    return LocalInvocation.Leaf(
        kind = spec.kind,
        help = help,
        backendUrl = backendUrl,
        config = config,
        envId = envId,
        backendId = backendId,
        allowInsecureLocal = allowInsecureLocal && !help,
        autoUpdateHandoff = autoUpdateHandoff && !help,
        usageError = usageError?.takeUnless { help },
    )
}

private fun isShortHelpGroup(token: String): Boolean =
    token.length >= 2 && token[0] == '-' && (1 until token.length).all { token[it] == 'h' }

private fun sanitizeOptionToken(token: String): String =
    if (token.startsWith('-')) token.substringBefore('=') else token

private fun String?.nonBlank(): String? = this?.trim()?.takeIf(String::isNotEmpty)

private fun normalizeLauncherBackend(raw: String, allowInsecureLoopback: Boolean): String = try {
    validateBackendEndpoint(raw, allowInsecureLoopback, stripAgentConnectSuffix = true).httpBaseUrl
} catch (_: IllegalArgumentException) {
    error(
        "Invalid backend URL for executable downloads. Use HTTPS or WSS, " +
            "or allow loopback development with $AllowInsecureLoopbackEnvironmentVariable=1 " +
            "(or --allow-insecure-local for daemon commands).",
    )
}

private fun normalizeAuthMetadataBackendUrl(raw: String): String = try {
    parseNormalizedBackendEndpoint(raw, stripAgentConnectSuffix = true).httpBaseUrl
} catch (_: IllegalArgumentException) {
    error("Invalid backend_url in auth.yml.")
}

internal data class LauncherAuthMetadata(
    val backendUrl: String? = null,
    val hasDaemonSection: Boolean = false,
    val daemonEnvironmentId: String? = null,
    val daemonInsecureLoopbackUrl: String? = null,
    val daemonAllowInsecureLoopback: Boolean = false,
    val daemonExpectedBackendInstanceId: String? = null,
) {
    fun hasLoopbackConsentFor(canonicalHttpBaseUrl: String): Boolean =
        daemonInsecureLoopbackUrl?.let { it == canonicalHttpBaseUrl } ?: daemonAllowInsecureLoopback
}

/** Reads only the non-secret metadata fields the launcher needs, never credentials. */
internal fun decodeLauncherAuthMetadata(yaml: String): LauncherAuthMetadata {
    var backendUrl: String? = null
    var seenBackendUrl = false
    var seenDaemonKey = false
    var hasDaemonSection = false
    var daemonEnvironmentId: String? = null
    var seenEnvId = false
    var daemonExpectedBackendInstanceId: String? = null
    var seenExpectedBackendId = false
    var daemonInsecureLoopbackUrl: String? = null
    var seenInsecureLoopbackUrl = false
    var daemonAllowInsecureLoopback = false
    var seenAllowInsecureLoopback = false

    var seenContent = false
    var seenDocumentStart = false
    var seenDocumentEnd = false
    var inDaemon = false
    var daemonChildIndent: Int? = null
    var skipTopLevelNested = false
    var lastTopLevelTrackedKey: String? = null
    var skipDaemonNested = false
    var lastDaemonTrackedKey: String? = null

    for (rawLine in yaml.removePrefix("\uFEFF").lineSequence()) {
        if (rawLine.isBlank()) continue
        var indent = 0
        while (indent < rawLine.length) {
            val ch = rawLine[indent]
            when (ch) {
                ' ' -> indent++
                '\t' -> error("Tab indentation is not supported in auth.yml.")
                else -> break
            }
        }
        val content = rawLine.substring(indent)
        if (content.isEmpty() || content.startsWith('#')) continue

        if (indent == 0 && (content == "---" || content.startsWith("--- ") || content.startsWith("---\t"))) {
            check(!seenContent && !seenDocumentStart) { "Multiple YAML documents are not supported in auth.yml." }
            check(content == "---") { "Unsupported YAML document header in auth.yml." }
            seenDocumentStart = true
            continue
        }
        if (indent == 0 && (content == "..." || content.startsWith("... ") || content.startsWith("...\t"))) {
            seenDocumentEnd = true
            continue
        }
        check(!seenDocumentEnd) { "Unexpected content after YAML document end in auth.yml." }
        seenContent = true

        if (inDaemon) {
            if (indent == 0) {
                inDaemon = false
                daemonChildIndent = null
                skipDaemonNested = false
                lastDaemonTrackedKey = null
            } else {
                val expectedIndent = daemonChildIndent ?: indent.also {
                    daemonChildIndent = it
                    hasDaemonSection = true
                }
                when {
                    indent < expectedIndent -> error("Inconsistent indentation under daemon in auth.yml.")
                    indent > expectedIndent -> {
                        if (skipDaemonNested) continue
                        val tracked = lastDaemonTrackedKey
                        if (tracked != null) {
                            error("Unsupported multiline or nested value for daemon.$tracked in auth.yml.")
                        }
                        error("Unexpected indentation under daemon in auth.yml.")
                    }
                    else -> {
                        skipDaemonNested = false
                        lastDaemonTrackedKey = null
                        val (key, rawValue) = parseYamlMappingLine(content)
                        when (key) {
                            "environment_id" -> {
                                check(!seenEnvId) { "auth.yml has multiple daemon.environment_id fields." }
                                seenEnvId = true
                                daemonEnvironmentId = parseYamlStringScalar(rawValue, "daemon.environment_id")
                                lastDaemonTrackedKey = if (rawValue.isEmpty()) "environment_id" else null
                            }
                            "expected_backend_instance_id" -> {
                                check(!seenExpectedBackendId) { "auth.yml has multiple daemon.expected_backend_instance_id fields." }
                                seenExpectedBackendId = true
                                daemonExpectedBackendInstanceId = parseYamlStringScalar(rawValue, "daemon.expected_backend_instance_id")
                                lastDaemonTrackedKey = if (rawValue.isEmpty()) key else null
                            }
                            "insecure_loopback_url" -> {
                                check(!seenInsecureLoopbackUrl) { "auth.yml has multiple daemon.insecure_loopback_url fields." }
                                seenInsecureLoopbackUrl = true
                                daemonInsecureLoopbackUrl = parseYamlStringScalar(rawValue, "daemon.insecure_loopback_url")
                                lastDaemonTrackedKey = if (rawValue.isEmpty()) "insecure_loopback_url" else null
                            }
                            "allow_insecure_loopback" -> {
                                check(!seenAllowInsecureLoopback) { "auth.yml has multiple daemon.allow_insecure_loopback fields." }
                                seenAllowInsecureLoopback = true
                                daemonAllowInsecureLoopback = parseYamlBooleanScalar(rawValue, "daemon.allow_insecure_loopback")
                            }
                            else -> {
                                validateIgnoredScalarSyntax(rawValue)
                                skipDaemonNested = rawValue.isEmpty()
                            }
                        }
                        continue
                    }
                }
            }
        }

        if (indent > 0) {
            if (skipTopLevelNested) continue
            val tracked = lastTopLevelTrackedKey
            if (tracked != null) {
                error("Unsupported multiline or nested value for $tracked in auth.yml.")
            }
            error("Unexpected indentation in auth.yml.")
        }

        skipTopLevelNested = false
        lastTopLevelTrackedKey = null
        val (key, rawValue) = parseYamlMappingLine(content)
        when (key) {
            "backend_url" -> {
                check(!seenBackendUrl) { "auth.yml has multiple top-level backend_url fields." }
                seenBackendUrl = true
                backendUrl = parseYamlStringScalar(rawValue, "backend_url")?.nonBlank()
                lastTopLevelTrackedKey = if (rawValue.isEmpty()) "backend_url" else null
            }
            "daemon" -> {
                check(!seenDaemonKey) { "auth.yml has multiple top-level daemon sections." }
                seenDaemonKey = true
                if (rawValue.isEmpty()) {
                    inDaemon = true
                    daemonChildIndent = null
                    skipDaemonNested = false
                    lastDaemonTrackedKey = null
                } else {
                    validateYamlNullScalar(rawValue, "daemon")
                }
            }
            else -> {
                validateIgnoredScalarSyntax(rawValue)
                skipTopLevelNested = rawValue.isEmpty()
            }
        }
    }

    return LauncherAuthMetadata(
        backendUrl = backendUrl,
        hasDaemonSection = hasDaemonSection,
        daemonEnvironmentId = daemonEnvironmentId,
        daemonExpectedBackendInstanceId = daemonExpectedBackendInstanceId,
        daemonInsecureLoopbackUrl = daemonInsecureLoopbackUrl,
        daemonAllowInsecureLoopback = daemonAllowInsecureLoopback,
    )
}

/** Reads only the scalar the launcher owns as input, never the credentials or nested daemon settings. */
internal fun decodeBackendUrl(yaml: String): String? = decodeLauncherAuthMetadata(yaml).backendUrl

private val DoubleQuotedKeyLine = Regex("""^("(?:[^"\\]|\\.)*")[ \t]*:[ \t]*(.*)$""")
private val SingleQuotedKeyLine = Regex("""^'((?:[^']|'')*)'[ \t]*:[ \t]*(.*)$""")
private val DoubleQuotedScalarPattern = Regex("""^("(?:[^"\\]|\\.)*")(?:[ \t]+#.*)?$""")
private val SingleQuotedScalarPattern = Regex("""^'((?:[^']|'')*)'(?:[ \t]+#.*)?$""")
private val TrailingCommentPattern = Regex("""[ \t]+#.*$""")
private val ForbiddenPlainValuePrefixes = setOf('{', '[', '&', '*', '|', '>', '!', '%', '@', '`', '?', ',')
private val ForbiddenPlainKeyChars = setOf('{', '}', '[', ']', '&', '*', '#', '!', '|', '>', '%', '@', '`', ',', '?')

private fun parseYamlMappingLine(content: String): Pair<String, String> {
    val first = content.firstOrNull() ?: error("Invalid YAML mapping line in auth.yml.")
    if (first == '-' && (content.length == 1 || content[1] == ' ' || content[1] == '\t')) {
        error("YAML sequences are not supported in auth.yml.")
    }
    if (first in ForbiddenPlainValuePrefixes) {
        error("Unsupported YAML syntax in auth.yml.")
    }
    val (key, rawValueText) = when (first) {
        '"' -> {
            val match = DoubleQuotedKeyLine.matchEntire(content) ?: error("Invalid quoted YAML key in auth.yml.")
            val decoded = try {
                Json.decodeFromString<String>(match.groupValues[1])
            } catch (_: IllegalArgumentException) {
                error("Invalid quoted YAML key in auth.yml.")
            }
            decoded to match.groupValues[2]
        }
        '\'' -> {
            val match = SingleQuotedKeyLine.matchEntire(content) ?: error("Invalid quoted YAML key in auth.yml.")
            match.groupValues[1].replace("''", "'") to match.groupValues[2]
        }
        else -> {
            var colonIdx = -1
            for (i in content.indices) {
                if (content[i] == ':' && (i + 1 == content.length || content[i + 1] == ' ' || content[i + 1] == '\t')) {
                    colonIdx = i
                    break
                }
            }
            check(colonIdx > 0) { "Invalid YAML mapping line in auth.yml." }
            val plainKey = content.substring(0, colonIdx).trimEnd()
            check(plainKey.isNotEmpty() && plainKey != "<<" && plainKey.none { it in ForbiddenPlainKeyChars }) {
                "Unsupported YAML key in auth.yml."
            }
            plainKey to content.substring(colonIdx + 1)
        }
    }
    val trimmedValue = rawValueText.trim()
    val effectiveValue = if (trimmedValue.startsWith('#')) "" else trimmedValue
    return key to effectiveValue
}

private fun validateIgnoredScalarSyntax(rawValue: String) {
    if (rawValue.isEmpty()) return
    when (rawValue[0]) {
        '"' -> check(DoubleQuotedScalarPattern.matches(rawValue)) { "Invalid quoted value in auth.yml." }
        '\'' -> check(SingleQuotedScalarPattern.matches(rawValue)) { "Invalid quoted value in auth.yml." }
        in ForbiddenPlainValuePrefixes -> error("Unsupported YAML value syntax in auth.yml.")
    }
}

private fun validateYamlNullScalar(rawValue: String, fieldName: String) {
    if (rawValue[0] == '"' || rawValue[0] == '\'' || rawValue[0] in ForbiddenPlainValuePrefixes) {
        error("Invalid $fieldName section in auth.yml.")
    }
    val unquoted = TrailingCommentPattern.replace(rawValue, "").trimEnd()
    check(unquoted == "~" || unquoted.equals("null", ignoreCase = true)) {
        "Invalid $fieldName section in auth.yml."
    }
}

private fun parseYamlStringScalar(rawValue: String, fieldName: String): String? {
    if (rawValue.isEmpty()) return null
    return when (rawValue[0]) {
        '"' -> {
            val match = DoubleQuotedScalarPattern.matchEntire(rawValue)
                ?: error("Invalid quoted $fieldName in auth.yml.")
            try {
                Json.decodeFromString<String>(match.groupValues[1])
            } catch (_: IllegalArgumentException) {
                error("Invalid quoted $fieldName in auth.yml.")
            }
        }
        '\'' -> {
            val match = SingleQuotedScalarPattern.matchEntire(rawValue)
                ?: error("Invalid quoted $fieldName in auth.yml.")
            match.groupValues[1].replace("''", "'")
        }
        in ForbiddenPlainValuePrefixes -> error("Unsupported YAML syntax for $fieldName in auth.yml.")
        else -> {
            val unquoted = TrailingCommentPattern.replace(rawValue, "").trimEnd()
            check(!unquoted.contains(": ") && !unquoted.contains(":\t") && !unquoted.endsWith(':')) {
                "Invalid YAML value for $fieldName in auth.yml."
            }
            unquoted.takeUnless { it == "~" || it.equals("null", ignoreCase = true) }
        }
    }
}

private fun parseYamlBooleanScalar(rawValue: String, fieldName: String): Boolean {
    check(rawValue.isNotEmpty()) { "Invalid boolean $fieldName in auth.yml." }
    if (rawValue[0] == '"' || rawValue[0] == '\'' || rawValue[0] in ForbiddenPlainValuePrefixes) {
        error("Invalid boolean $fieldName in auth.yml.")
    }
    val unquoted = TrailingCommentPattern.replace(rawValue, "").trimEnd()
    return when {
        unquoted.equals("true", ignoreCase = true) -> true
        unquoted.equals("false", ignoreCase = true) -> false
        else -> error("Invalid boolean $fieldName in auth.yml.")
    }
}
