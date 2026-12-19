package io.github.stream29.kodex.launcher

import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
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
    val interactive: Boolean get() = arguments.firstOrNull() == "tui"
    val force: Boolean get() = subcommand is LauncherSubcommand.Update || env("KODEX_LAUNCHER_FORCE_UPDATE") == "1"
    val autoUpdate: Boolean get() = env("KODEX_NO_AUTO_UPDATE") != "1"

    fun cacheRoot(windows: Boolean): Path =
        env("KODEX_CACHE_DIR").nonBlank()?.let(::Path)
            ?: (if (windows) env("LOCALAPPDATA").nonBlank()?.let { Path(it, "kodex", "cache") } else null)
            ?: Path(home(), ".kodex", "cache")

    fun backendUrl(): String? {
        val refreshTarget = if (env("KODEX_LAUNCHER_FORCE_UPDATE") == "1" && env("KODEX_LAUNCHER_RETRIED") == "1") {
            env("KODEX_LAUNCHER_RETRY_BACKEND_URL").nonBlank()
        } else null
        val raw = refreshTarget
            ?: bootstrapBackendUrlOption()
            ?: env("KODEX_BACKEND_URL").nonBlank()
            ?: run {
                val config = localConfigOption() ?: env("KODEX_AUTH_CONFIG").nonBlank()
                val path = config?.let(::Path) ?: Path(home(), ".kodex", "auth.yml")
                readText(path)?.let(::decodeBackendUrl)
            }
        return raw?.let {
            normalizeLauncherBackend(it, env(AllowInsecureLoopbackEnvironmentVariable) == "1")
        }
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
                    val next = arguments.getOrNull(index++)
                    require(next != null && !next.startsWith("--")) { "Missing value for $flag." }
                    result = next.nonBlank() ?: error("Missing value for $flag.")
                }
                arg.startsWith("$flag=") ->
                    result = arg.substringAfter('=').nonBlank() ?: error("Missing value for $flag.")
                // Do not interpret values of other local CLI options as launcher flags.
                arg in valueOptions -> index++
            }
        }
        return result
    }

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
            "daemon" to "enroll",
            "daemon" to "register",
        )

        val LocalConfigCommands: Set<Pair<String, String>> = LocalValueOptions.keys
    }
}

private fun sanitizeOptionToken(token: String): String =
    if (token.startsWith('-')) token.substringBefore('=') else token

private fun String?.nonBlank(): String? = this?.trim()?.takeIf(String::isNotEmpty)

private fun normalizeLauncherBackend(raw: String, allowInsecureLoopback: Boolean): String {
    val url = try {
        require(raw.startsWith("https://", true) || raw.startsWith("http://", true))
        validateBackendEndpoint(raw, allowInsecureLoopback).httpBaseUrl
    } catch (_: IllegalArgumentException) {
        error("Invalid backend URL for executable downloads. Use HTTPS, or set $AllowInsecureLoopbackEnvironmentVariable=1 for loopback development.")
    }
    return url
}

/** Reads only the scalar the launcher owns as input, never the credentials or nested daemon settings. */
internal fun decodeBackendUrl(yaml: String): String? {
    val lines = yaml.removePrefix("\uFEFF").lineSequence().mapNotNull { line ->
        Regex("""^(?:backend_url|"backend_url"|'backend_url')[ \t]*:[ \t]*(.*)$""").matchEntire(line)
            ?.groupValues?.get(1)?.trim()
    }.toList()
    check(lines.size <= 1) { "auth.yml has multiple top-level backend_url fields." }
    val scalar = lines.singleOrNull() ?: return null
    return when (scalar.firstOrNull()) {
        '"' -> {
            val value = Regex("""^("(?:[^"\\]|\\.)*")(?:[ \t]+#.*)?$""").matchEntire(scalar)
                ?.groupValues?.get(1) ?: error("Invalid quoted backend_url in auth.yml.")
            try {
                Json.decodeFromString<String>(value)
            } catch (_: IllegalArgumentException) {
                error("Invalid quoted backend_url in auth.yml.")
            }
        }
        '\'' -> {
            val value = Regex("""^'((?:[^']|'')*)'(?:[ \t]+#.*)?$""").matchEntire(scalar)
                ?.groupValues?.get(1) ?: error("Invalid quoted backend_url in auth.yml.")
            value.replace("''", "'")
        }
        '#', null -> null
        else -> scalar.replace(Regex("""[ \t]+#.*$"""), "").takeUnless { it == "~" || it.equals("null", true) }
    }?.nonBlank()
}
