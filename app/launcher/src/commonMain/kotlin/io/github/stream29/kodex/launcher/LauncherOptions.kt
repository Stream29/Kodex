package io.github.stream29.kodex.launcher

import io.github.stream29.kodex.env.protocol.AllowInsecureLoopbackEnvironmentVariable
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json

internal class LauncherOptions(
    val arguments: List<String>,
    private val env: (String) -> String?,
    private val home: () -> Path,
) {
    val action: String? get() = if (arguments.firstOrNull() == "launcher") arguments.getOrNull(1) ?: "" else null
    val interactive: Boolean get() = arguments.firstOrNull() == "tui"
    val force: Boolean get() = action == "update" || env("KODEX_LAUNCHER_FORCE_UPDATE") == "1"
    val autoUpdate: Boolean get() = env("KODEX_NO_AUTO_UPDATE") != "1"

    fun cacheRoot(windows: Boolean): Path =
        env("KODEX_CACHE_DIR").nonBlank()?.let(::Path)
            ?: (if (windows) env("LOCALAPPDATA").nonBlank()?.let { Path(it, "kodex", "cache") } else null)
            ?: Path(home(), ".kodex", "cache")

    fun backendUrl(): String? {
        val option = option("--backend-url")
        val configured = option ?: env("KODEX_BACKEND_URL").nonBlank() ?: run {
            val config = option("--config") ?: env("KODEX_AUTH_CONFIG").nonBlank()
            val path = config?.let(::Path) ?: Path(home(), ".kodex", "auth.yml")
            launcherReadText(path)?.let(::decodeBackendUrl)
        }
        val refreshTarget = if (force && env("KODEX_LAUNCHER_RETRIED") == "1") {
            env("KODEX_LAUNCHER_RETRY_BACKEND_URL").nonBlank()
        } else null
        return (refreshTarget ?: configured)?.let {
            normalizeLauncherBackend(it, env(AllowInsecureLoopbackEnvironmentVariable) == "1")
        }
    }

    private fun option(flag: String): String? {
        var result: String? = null
        var index = 0
        while (index < arguments.size) {
            val arg = arguments[index++]
            when {
                arg == "--" -> break
                arg == flag -> {
                    val next = arguments.getOrNull(index++)
                    require(next != null && !next.startsWith("--")) { "Missing value for $flag." }
                    result = next.nonBlank() ?: error("Missing value for $flag.")
                }
                arg.startsWith("$flag=") -> result = arg.substringAfter('=').nonBlank() ?: error("Missing value for $flag.")
                // Do not interpret values of other CLI options as launcher flags.
                arg in ValueOptions -> index++
            }
        }
        return result
    }

    private companion object {
        val ValueOptions = setOf("--backend-url", "--config", "--token", "--name", "--kodex-bin", "--username", "--json")
    }
}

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
