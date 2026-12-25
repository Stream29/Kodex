package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.files.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val statusJson = Json {
    explicitNulls = true
    encodeDefaults = true
    prettyPrint = false
}

@Serializable
private class DaemonStatus(
    val config: ConfigStatus,
    val process: DaemonProcessStatus,
    val service: DaemonServiceStatus,
    val logs: LogStatus,
)

@Serializable
private data class ConfigStatus(
    val state: String,
    @SerialName("config_path") val configPath: String?,
    @SerialName("path_source") val pathSource: String,
    @SerialName("file_present") val filePresent: Boolean?,
    val source: String = "none",
    @SerialName("backend_url") val backendUrl: String? = null,
    @SerialName("environment_id") val environmentId: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("credential_present") val credentialPresent: Boolean = false,
    @SerialName("allow_insecure_loopback") val allowInsecureLoopback: Boolean,
    val missing: List<String> = emptyList(),
    val issue: String? = null,
)

@Serializable
private class LogStatus(
    @SerialName("journal_command") val journalCommand: String?,
    val files: List<LogFile>,
)

@Serializable
private class LogFile(val kind: String, val path: String, val present: Boolean?)

public actual suspend fun executeClientAgentStatus(
    configPath: String?,
    json: Boolean,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)?,
): Int = try {
    val effectiveEnv = env ?: ::environmentVariable
    val home = daemonUserHome(effectiveEnv)?.takeIf { it.isAbsolute && '\u0000' !in it.toString() }
    val (config, process) = observeTarget(configPath, home, effectiveEnv)
    val platform = currentOsPlatform()
    val snapshot = DaemonStatus(
        config, process, observeDaemonService(platform, home, effectiveEnv), observeLogs(platform, home),
    )
    currentCoroutineContext().ensureActive()
    output(if (json) statusJson.encodeToString(snapshot) else snapshot.text(), false)
    0
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    // Neither a decoding exception nor an output failure may disclose the input or reach CLI file logging.
    1
}

private suspend fun observeTarget(
    argument: String?,
    home: Path?,
    env: (String) -> String?,
): Pair<ConfigStatus, DaemonProcessStatus> {
    val explicit = argument?.trim()?.takeIf(String::isNotEmpty)
    val override = if (explicit == null) env(KodexAuthConfigEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty) else null
    val pathSource = when {
        explicit != null -> "argument"
        override != null -> "env"
        else -> "default"
    }
    val path = (explicit ?: override)?.let(::Path) ?: home?.let { Path(it, DefaultKodexAuthRelativePath) }
    val loopback = allowDaemonLoopback(false, env)
    val base = ConfigStatus("unconfigured", path?.toString(), pathSource, null, allowInsecureLoopback = loopback)
    fun ConfigStatus.noTarget() = this to DaemonProcessStatus.NoTarget
    if (path == null) return base.copy(state = "unavailable", issue = "home_unavailable").noTarget()

    val auth = try {
        // The hostname is not observed. In particular, JVM defaultHostname() may perform DNS.
        ClientAgentConfigStore.loadAuthFromFileSystem(path, SystemCoroutineFileSystem, loopback) { "localhost" }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        return if (failure is IllegalArgumentException || failure is CharacterCodingException) {
            base.copy(state = "invalid", filePresent = true, issue = "invalid_config").noTarget()
        } else {
            base.copy(state = "unavailable", filePresent = filePresent(path), issue = "file_unreadable").noTarget()
        }
    }
    val selected = base.copy(filePresent = auth != null)
    val daemon = when {
        auth != null -> auth.daemon ?: return selected.copy(issue = "daemon_section_missing").noTarget()
        explicit != null -> return selected.copy(state = "invalid", issue = "explicit_config_missing").noTarget()
        else -> {
            fun value(key: String) = env(key)?.trim()?.takeIf(String::isNotEmpty)
            val url = value("KODEX_AGENT_BACKEND_URL")
            val id = value("KODEX_AGENT_ENV_ID")
            val name = value("KODEX_AGENT_NAME")
            val token = value("KODEX_AGENT_TOKEN")
            if (url == null && id == null && name == null && token == null) return selected.noTarget()
            val fromEnv = selected.copy(source = "env", credentialPresent = token != null)
            if (url == null || id == null || name == null || token == null) {
                val missing = buildList {
                    if (url == null) add("KODEX_AGENT_BACKEND_URL")
                    if (id == null) add("KODEX_AGENT_ENV_ID")
                    if (name == null) add("KODEX_AGENT_NAME")
                    if (token == null) add("KODEX_AGENT_TOKEN")
                }
                return fromEnv.copy(state = "incomplete", missing = missing, issue = "missing_fields").noTarget()
            }
            try {
                ClientAgentConfig(url, token, EnvironmentId(id), name, hostname = "localhost", allowInsecureLoopback = loopback)
            } catch (_: IllegalArgumentException) {
                return fromEnv.copy(state = "invalid", issue = "invalid_config").noTarget()
            }
        }
    }
    val url = daemon.endpoint.httpBaseUrl
    val id = daemon.environmentId.value
    val process = DaemonInstanceLock.probe(url, id, env)
    val secrets = listOfNotNull(daemon.token, auth?.clientToken)
    return selected.copy(
        state = "configured",
        source = if (auth == null) "env" else "file",
        configPath = path.toString().redactClientAgentCredentials(secrets),
        backendUrl = url.redactClientAgentCredentials(secrets),
        environmentId = id.redactClientAgentCredentials(secrets),
        displayName = daemon.displayName.redactClientAgentCredentials(secrets),
        credentialPresent = true,
        allowInsecureLoopback = daemon.allowInsecureLoopback,
    ) to process
}

internal suspend fun filePresent(path: Path): Boolean? = try {
    SystemCoroutineFileSystem.fingerprintOrNull(path) != null
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private suspend fun observeLogs(platform: OsPlatform, home: Path?): LogStatus {
    val journal = if (platform == OsPlatform.Linux) "journalctl --user -u $DaemonSystemdUnit" else null
    suspend fun log(kind: String, path: Path) = LogFile(kind, path.toString(), filePresent(path))
    return LogStatus(journal, buildList {
        if (home != null && platform != OsPlatform.Windows) {
            if (platform == OsPlatform.Macos) {
                for (kind in listOf("stdout", "stderr")) add(log(kind, daemonMacLog(home, kind)))
            }
            add(log("fallback", daemonFallbackLog(home)))
        }
    })
}

private fun String.visible(): String = buildString {
    for (ch in this@visible) {
        if (ch.isISOControl() || ch == '\u2028' || ch == '\u2029') append("\\u${ch.code.toString(16).padStart(4, '0')}")
        else append(ch)
    }
}

private fun Boolean?.presence(): String = when (this) {
    true -> "present"
    false -> "absent"
    null -> "unknown"
}

private fun DaemonStatus.text(): String = buildString {
    appendLine("Daemon configuration: ${config.state} (${config.source})")
    appendLine("Config: ${config.configPath?.visible() ?: "(unknown)"} (${config.filePresent.presence()})")
    config.issue?.let { appendLine("Issue: $it") }
    if (config.missing.isNotEmpty()) appendLine("Missing: ${config.missing.joinToString()}")
    config.backendUrl?.let { appendLine("Backend: ${it.visible()}") }
    config.environmentId?.let { appendLine("Environment: ${it.visible()} (${config.displayName?.visible()})") }
    appendLine("Credential: ${config.credentialPresent.presence()}")
    appendLine("Insecure loopback: ${if (config.allowInsecureLoopback) "enabled" else "disabled"}")
    appendLine("Local instance: ${process.state}${process.reason?.let { " ($it)" }.orEmpty()}")
    val loaded = when (service.present) {
        true -> "loaded"
        false -> "not loaded"
        null -> "registration unknown"
    }
    append("Service: ${service.manager} / ${service.name} — $loaded, ${service.state}")
    appendLine(service.reason?.let { " ($it)" }.orEmpty())
    service.definitionPath?.let { appendLine("Service file: ${it.visible()} (${service.definitionPresent.presence()})") }
    logs.journalCommand?.let { appendLine("Journal: $it") }
    for (file in logs.files) appendLine("Log (${file.kind}): ${file.path.visible()} (${file.present.presence()})")
    if (config.pathSource != "default") {
        appendLine("Note: the user service is queried by fixed platform name and may use a different configuration.")
    }
}.trimEnd()
