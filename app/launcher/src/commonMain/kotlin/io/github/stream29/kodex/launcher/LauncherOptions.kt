package io.github.stream29.kodex.launcher

import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateHandoffFlag
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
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
    val isDaemonStatus: Boolean get() = commandKey() == ("daemon" to "status")
    val interactive: Boolean get() = arguments.firstOrNull() == "tui"
    val force: Boolean get() = subcommand is LauncherSubcommand.Update || env("KODEX_LAUNCHER_FORCE_UPDATE") == "1"
    val autoUpdate: Boolean get() = env("KODEX_NO_AUTO_UPDATE") != "1"
    val daemonAutoUpdateHandoff: Boolean
        get() = commandKey() == ("daemon" to "run") &&
            !hasHelpFlag(DaemonRunValueOptions) &&
            localFlag(DaemonAutoUpdateHandoffFlag, DaemonRunValueOptions)

    fun cacheRoot(windows: Boolean): Path =
        env("KODEX_CACHE_DIR").nonBlank()?.let(::Path)
            ?: (if (windows) env("LOCALAPPDATA").nonBlank()?.let { Path(it, "kodex", "cache") } else null)
            ?: Path(home(), ".kodex", "cache")

    fun backendUrl(): String? {
        if (isDaemonStatus) return null
        val envLoopback = env(AllowInsecureLoopbackEnvironmentVariable) == "1"
        val refreshTarget = if (env("KODEX_LAUNCHER_FORCE_UPDATE") == "1" && env("KODEX_LAUNCHER_RETRIED") == "1") {
            env("KODEX_LAUNCHER_RETRY_BACKEND_URL").nonBlank()
        } else null
        if (refreshTarget != null) {
            return normalizeLauncherBackend(refreshTarget, envLoopback)
        }
        return when (commandKey()) {
            "daemon" to "enroll" -> daemonEnrollBackendUrl(envLoopback)
            "daemon" to "register" -> daemonRegisterBackendUrl(envLoopback)
            "daemon" to "run" -> daemonRunBackendUrl(envLoopback)
            else -> defaultBackendUrl(envLoopback)
        }
    }

    private fun daemonEnrollBackendUrl(envLoopback: Boolean): String? {
        if (hasHelpFlag(DaemonEnrollValueOptions)) return null
        val raw = localOption("--backend-url", DaemonEnrollValueOptions) ?: return null
        val allowLoopback = envLoopback || localFlag("--allow-insecure-local", DaemonEnrollValueOptions)
        return normalizeLauncherBackend(raw, allowLoopback)
    }

    private fun daemonRegisterBackendUrl(envLoopback: Boolean): String? {
        if (hasHelpFlag(DaemonRegisterValueOptions)) return null
        val raw = localOption("--backend-url", DaemonRegisterValueOptions)
            ?: env("KODEX_AGENT_BACKEND_URL").nonBlank()
            ?: return null
        val explicitLoopback = envLoopback || localFlag("--allow-insecure-local", DaemonRegisterValueOptions)
        if (explicitLoopback) return normalizeLauncherBackend(raw, allowInsecureLoopback = true)

        val normalizedTarget = try {
            parseNormalizedBackendEndpoint(raw, stripAgentConnectSuffix = true)
        } catch (_: IllegalArgumentException) {
            return normalizeLauncherBackend(raw, allowInsecureLoopback = false)
        }
        if (normalizedTarget.isSecure) return normalizedTarget.httpBaseUrl

        val candidateEnvId = localOption("--env-id", DaemonRegisterValueOptions)
            ?: env("KODEX_AGENT_ENV_ID").nonBlank()
        val savedConsent = if (candidateEnvId != null) {
            val configPath = resolveAuthConfigPath(localOption("--config", DaemonRegisterValueOptions))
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

    private fun daemonRunBackendUrl(envLoopback: Boolean): String? {
        if (hasHelpFlag(DaemonRunValueOptions)) return null
        val explicitLoopback = envLoopback || localFlag("--allow-insecure-local", DaemonRunValueOptions)
        val explicitConfig = localOption("--config", DaemonRunValueOptions)
        val configPath = resolveAuthConfigPath(explicitConfig)
        val yaml = readText(configPath)
        if (yaml == null) {
            if (explicitConfig != null) {
                error("Daemon config file does not exist: $configPath")
            }
            val fallback = env("KODEX_AGENT_BACKEND_URL").nonBlank() ?: return null
            return normalizeLauncherBackend(fallback, explicitLoopback)
        }
        val metadata = decodeLauncherAuthMetadata(yaml)
        check(metadata.hasDaemonSection) {
            "Daemon configuration is missing in $configPath. Use the environment's /connect.sh command or `kodex daemon enroll`."
        }
        val savedUrl = checkNotNull(metadata.backendUrl) {
            "Missing 'backend_url' for daemon configuration in $configPath."
        }
        val normalizedSavedUrl = normalizeAuthMetadataBackendUrl(savedUrl)
        val explicitEnvId = localOption("--env-id", DaemonRunValueOptions)
        if (explicitEnvId != null && explicitEnvId != metadata.daemonEnvironmentId) {
            val fallback = env("KODEX_AGENT_BACKEND_URL").nonBlank() ?: return null
            return normalizeLauncherBackend(fallback, explicitLoopback)
        }
        val allowLoopback = explicitLoopback || metadata.hasLoopbackConsentFor(normalizedSavedUrl)
        return normalizeLauncherBackend(savedUrl, allowLoopback)
    }

    private fun defaultBackendUrl(envLoopback: Boolean): String? {
        val raw = bootstrapBackendUrlOption()
            ?: env("KODEX_BACKEND_URL").nonBlank()
            ?: run {
                val configPath = resolveAuthConfigPath(localConfigOption())
                readText(configPath)?.let(::decodeBackendUrl)
            }
        return raw?.let { normalizeLauncherBackend(it, envLoopback) }
    }

    private fun resolveAuthConfigPath(explicitConfig: String?): Path {
        val config = explicitConfig ?: env("KODEX_AUTH_CONFIG").nonBlank()
        return config?.let(::Path) ?: Path(home(), ".kodex", "auth.yml")
    }

    private fun commandKey(): Pair<String, String>? =
        if (arguments.size >= 2) arguments[0] to arguments[1] else null

    private fun bootstrapBackendUrlOption(): String? {
        if (subcommand is LauncherSubcommand.Update) return subcommand.backendUrl
        val key = commandKey() ?: return null
        if (key !in BootstrapBackendUrlCommands) return null
        return localOption("--backend-url", LocalValueOptions.getValue(key))
    }

    private fun localConfigOption(): String? {
        val key = commandKey() ?: return null
        if (key !in LocalConfigCommands) return null
        return localOption("--config", LocalValueOptions.getValue(key))
    }

    private fun localOption(flag: String, valueOptions: Set<String>): String? {
        var result: String? = null
        var index = 2
        while (index < arguments.size) {
            val arg = arguments[index++]
            when {
                arg == "--" -> break
                arg == flag -> {
                    require(result == null) { "$flag cannot be repeated." }
                    val next = arguments.getOrNull(index++)
                    require(next != null && !next.startsWith("--")) { "Missing value for $flag." }
                    result = next.nonBlank() ?: error("Missing value for $flag.")
                }
                arg.startsWith("$flag=") -> {
                    require(result == null) { "$flag cannot be repeated." }
                    result = arg.substringAfter('=').nonBlank() ?: error("Missing value for $flag.")
                }
                // Do not interpret values of other local CLI options as launcher flags.
                arg in valueOptions -> index++
            }
        }
        return result
    }

    private fun localFlag(flag: String, valueOptions: Set<String>): Boolean {
        var index = 2
        while (index < arguments.size) {
            val arg = arguments[index++]
            when {
                arg == "--" -> break
                arg == flag -> return true
                arg in valueOptions -> index++
            }
        }
        return false
    }

    private fun hasHelpFlag(valueOptions: Set<String>): Boolean =
        localFlag("-h", valueOptions) || localFlag("--help", valueOptions)

    private companion object {
        val ConfigLoginValueOptions: Set<String> =
            setOf("--backend-url", "--config", "--token", "--username", "--file")
        val ConfigReadOnlyValueOptions: Set<String> =
            setOf("--config")
        val DaemonRegisterValueOptions: Set<String> = setOf(
            "--backend-url", "--config", "--token", "--env-id", "--name",
            "--backend-id", "--hostname", "--reconnect-delay-ms", "--username", "--file",
        )
        val DaemonRunValueOptions: Set<String> = setOf(
            "--config", "--env-id", "--name", "--backend-id", "--hostname", "--reconnect-delay-ms",
        )
        val DaemonEnrollValueOptions: Set<String> = setOf(
            "--backend-url", "--config", "--token", "--name", "--hostname", "--kodex-bin",
        )

        val LocalValueOptions: Map<Pair<String, String>, Set<String>> = mapOf(
            ("config" to "login") to ConfigLoginValueOptions,
            ("config" to "status") to ConfigReadOnlyValueOptions,
            ("config" to "logout") to ConfigReadOnlyValueOptions,
            ("daemon" to "register") to DaemonRegisterValueOptions,
            ("daemon" to "run") to DaemonRunValueOptions,
            ("daemon" to "enroll") to DaemonEnrollValueOptions,
        )

        val BootstrapBackendUrlCommands: Set<Pair<String, String>> = setOf(
            "config" to "login",
        )

        val LocalConfigCommands: Set<Pair<String, String>> = setOf(
            "config" to "login",
            "config" to "status",
            "config" to "logout",
        )
    }
}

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
