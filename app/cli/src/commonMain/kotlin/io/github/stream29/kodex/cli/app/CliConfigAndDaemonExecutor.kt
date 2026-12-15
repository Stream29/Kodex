package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.businessProtocolVersion
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.cli.contract.CliParseResult
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.ClientAgentDaemonOptions
import io.github.stream29.kodex.clientagent.ClientAgentEnrollOptions
import io.github.stream29.kodex.clientagent.CloudDeviceLoginRole
import io.github.stream29.kodex.clientagent.CloudDeviceLoginTarget
import io.github.stream29.kodex.clientagent.clientAgentWebSocketUrl
import io.github.stream29.kodex.clientagent.defaultKodexAuthFile
import io.github.stream29.kodex.clientagent.executeClientAgentEnroll
import io.github.stream29.kodex.clientagent.executeClientAgentRegister
import io.github.stream29.kodex.clientagent.executeClientAgentRun
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateRemoteBackendUrl
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writePrivateStringAtomically
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json

internal data class PartialClientConfig(
    val backendUrl: String? = null,
    val token: String? = null,
) {
    override fun toString(): String =
        "PartialClientConfig(backendUrl=$backendUrl, token=${if (token != null) "<redacted>" else "null"})"
}

@OptIn(ExperimentalSerializationApi::class)
private val CliConfigReceiptJson: Json = Json {
    ignoreUnknownKeys = false
    explicitNulls = true
    encodeDefaults = true
}

private enum class ConfigFieldSource { Env, File }

internal fun resolveClientConfigPath(
    explicitPath: String? = null,
    env: (String) -> String? = ::environmentVariable,
    defaultHome: () -> Path = { KodexHome },
): Path {
    val explicit = explicitPath?.trim()?.takeIf(String::isNotEmpty)
    if (explicit != null) return Path(explicit)
    val fromEnv = env(KodexAuthConfigEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
    if (fromEnv != null) return Path(fromEnv)
    return Path(defaultHome(), DefaultAuthConfigFileName)
}

internal object ClientConfigStore {
    suspend fun load(
        path: Path,
        fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    ): PartialClientConfig {
        val yamlText = fileSystem.readString(path)
        if (yamlText.isBlank()) return PartialClientConfig()
        // The auth store already retains parser kind, field, line and column without the raw YAML.
        val parsed = ClientAgentConfigStore.decodeAuth(yamlText, path)
        val validatedUrl = parsed.backendUrl?.trim()?.takeIf(String::isNotEmpty)?.let { rawUrl ->
            try {
                parseCloudBackendUrl(rawUrl)
            } catch (e: IllegalArgumentException) {
                throw CliCredentialFailure("Invalid backend_url in $path.", e, parsed.clientToken)
            }
        }
        val validatedToken = parsed.clientToken?.let { rawToken ->
            try {
                validateBackendTokenValue(rawToken)
            } catch (e: IllegalArgumentException) {
                throw CliCredentialFailure("Invalid client_token in $path.", e, rawToken)
            }
        }
        return PartialClientConfig(backendUrl = validatedUrl, token = validatedToken)
    }

    suspend fun save(
        path: Path,
        backendUrl: String,
        token: String,
        fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    ) {
        val normalizedUrl = parseCloudBackendUrl(backendUrl)
        val validatedToken = validateBackendTokenValue(token)
        val existingYaml = if (fileSystem.exists(path)) fileSystem.readString(path) else null
        val encoded = ClientAgentConfigStore.mergeClientAuth(
            existingYaml = existingYaml,
            backendUrl = normalizedUrl,
            clientToken = validatedToken,
            sourcePath = path,
        )
        writePrivateFileAtomically(fileSystem, path, encoded)
    }
}

internal suspend fun writePrivateFileAtomically(
    fileSystem: CoroutineFileSystem,
    path: Path,
    contents: String,
) {
    path.parent?.let { fileSystem.createDirectories(it) }
    val normalizedContents = if (contents.endsWith("\n")) contents else "$contents\n"
    fileSystem.writePrivateStringAtomically(path, normalizedContents)
}

internal suspend fun executeCliConfigCommand(
    command: CliParseResult.ParsedCommand,
    stdin: String? = null,
    env: (String) -> String? = ::environmentVariable,
    defaultHome: () -> Path = { KodexHome },
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    verifyConnection: suspend (backendUrl: String, token: String) -> Unit = { backendUrl, token ->
        preflightCloudBackendSession(backendUrl, token)
        withCloudNativeGlobalBusiness(backendUrl, token, ::httpOAuthAttemptBusiness) { global ->
            global.listProviders()
        }
    },
    writeStdout: (String) -> Unit = ::println,
    login: CliCloudLogin = CliCloudLogin(),
): Int {
    val configPath = resolveClientConfigPath(command.arguments.option("--config"), env, defaultHome)
    when (command.staticId) {
        CliCommandId.ConfigLogin -> {
            val options = command.loginOptions(stdin)
            val token = command.backend?.token
            val noVerify = command.arguments.flag("--no-verify")
            val normalizedUrl = resolveClientLoginBackendUrl(command.backend?.backendUrl, configPath, env, fileSystem)
                ?: login.promptForBackendUrl(options)
            val validatedToken = token ?: login.login(
                normalizedUrl,
                CloudDeviceLoginTarget(CloudDeviceLoginRole.Frontend, "Kodex CLI"),
                options,
            )
            if (!noVerify) {
                if (token != null) {
                    withLauncherPreflight(normalizedUrl) { verifyConnection(normalizedUrl, validatedToken) }
                } else {
                    // Do not replay device/password sign-in or re-read password stdin.
                    verifyConnection(normalizedUrl, validatedToken)
                }
            }
            ClientConfigStore.save(configPath, normalizedUrl, validatedToken, fileSystem)
            writeStdout(
                CliConfigReceiptJson.encodeToString(
                    CliConfigLoginOutput.serializer(),
                    CliConfigLoginOutput(
                        status = "logged_in",
                        backendUrl = normalizedUrl,
                        configPath = configPath.toString(),
                        verified = !noVerify,
                    ),
                ),
            )
        }
        CliCommandId.ConfigStatus -> {
            val envUrl = env(KodexBackendUrlEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
                ?.let(::parseCloudBackendUrl)
            val envToken = env(KodexBackendTokenEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
                ?.let(::validateBackendTokenValue)
            val filePresent = fileSystem.exists(configPath)
            val fileConfig = if (filePresent) ClientConfigStore.load(configPath, fileSystem) else null
            val fileUrl = fileConfig?.backendUrl
            val fileToken = fileConfig?.token

            val effectiveUrl = envUrl ?: fileUrl
            val effectiveToken = envToken ?: fileToken
            val urlSource = when {
                envUrl != null -> ConfigFieldSource.Env
                fileUrl != null -> ConfigFieldSource.File
                else -> null
            }
            val tokenSource = when {
                envToken != null -> ConfigFieldSource.Env
                fileToken != null -> ConfigFieldSource.File
                else -> null
            }
            val sources = listOfNotNull(urlSource, tokenSource).toSet()
            val sourceLabel = when {
                sources.isEmpty() -> "none"
                sources.size == 2 -> "mixed"
                sources.single() == ConfigFieldSource.Env -> "env"
                else -> "file"
            }
            writeStdout(
                CliConfigReceiptJson.encodeToString(
                    CliConfigStatusOutput.serializer(),
                    CliConfigStatusOutput(
                        configured = effectiveUrl != null && effectiveToken != null,
                        backendUrl = effectiveUrl,
                        source = sourceLabel,
                        configPath = configPath.toString(),
                        filePresent = filePresent,
                    ),
                ),
            )
        }
        CliCommandId.ConfigLogout -> {
            val existed = fileSystem.exists(configPath)
            val removed = if (existed) {
                val existingYaml = fileSystem.readString(configPath)
                val updatedYaml = ClientAgentConfigStore.clearClientAuth(existingYaml, configPath)
                if (updatedYaml == null) {
                    fileSystem.delete(configPath, mustExist = false)
                    true
                } else {
                    val hadClientToken = runCatching {
                        ClientAgentConfigStore.decodeAuth(existingYaml, configPath).clientToken != null
                    }.getOrDefault(false)
                    if (hadClientToken) {
                        writePrivateFileAtomically(fileSystem, configPath, updatedYaml)
                    }
                    hadClientToken
                }
            } else {
                false
            }
            writeStdout(
                CliConfigReceiptJson.encodeToString(
                    CliConfigLogoutOutput.serializer(),
                    CliConfigLogoutOutput(
                        status = "logged_out",
                        removed = removed,
                        configPath = configPath.toString(),
                    ),
                ),
            )
        }
        else -> error("Not a config command: ${command.staticId}")
    }
    return 0
}

internal suspend fun executeCliDaemonCommand(
    command: CliParseResult.ParsedCommand,
    stdin: String? = null,
    output: (message: String, error: Boolean) -> Unit = ::printCliMessage,
    env: ((String) -> String?)? = null,
    login: CliCloudLogin = CliCloudLogin(terminal = CliLoginTerminal(write = { output(it, true) })),
): Int {
    val args = command.arguments
    val options = ClientAgentDaemonOptions(
        backendUrl = command.backend?.backendUrl,
        token = command.backend?.token,
        envId = args.option("--env-id"),
        displayName = args.option("--name"),
        expectedBackendInstanceId = args.option("--backend-id"),
        hostname = args.option("--hostname"),
        configPath = args.option("--config")?.trim(),
        allowInsecureLocal = args.flag("--allow-insecure-local"),
        reconnectDelayMillis = args.option("--reconnect-delay-ms")?.toLong(),
    )
    return when (command.staticId) {
        CliCommandId.DaemonRegister -> {
            val loginOptions = command.loginOptions(stdin)
            val effectiveEnv = env ?: ::environmentVariable
            val envHasToken = !effectiveEnv("KODEX_AGENT_TOKEN").isNullOrBlank()
            val registration = if (options.token != null || (envHasToken && !loginOptions.requestsPassword)) {
                options
            } else {
                authorizeDaemonRegistration(options, loginOptions, effectiveEnv, login)
            }
            executeClientAgentRegister(registration, output = output, env = env)
        }
        CliCommandId.DaemonRun -> executeClientAgentRun(
            options,
            businessProtocolVersion(GeneratedKodexApplicationVersion),
            output = output,
            env = env,
        )
        else -> error("Not a daemon command: ${command.staticId}")
    }
}

internal suspend fun executeCliDaemonEnrollCommand(
    command: CliParseResult.ParsedCommand,
    output: (message: String, error: Boolean) -> Unit = ::printCliMessage,
    env: ((String) -> String?)? = null,
): Int = executeClientAgentEnroll(
    ClientAgentEnrollOptions(
        backendUrl = checkNotNull(command.backend?.backendUrl).trim(),
        enrollmentToken = checkNotNull(command.backend?.token),
        displayName = command.arguments.option("--name")?.trim(),
        hostname = command.arguments.option("--hostname")?.trim(),
        configPath = command.arguments.option("--config")?.trim(),
        kodexBin = command.arguments.option("--kodex-bin")?.trim(),
        foreground = command.arguments.flag("--foreground"),
        allowInsecureLocal = command.arguments.flag("--allow-insecure-local"),
    ),
    protocolVersion = businessProtocolVersion(GeneratedKodexApplicationVersion),
    output = output,
    env = env,
)

private fun CliParseResult.ParsedCommand.loginOptions(stdin: String?): CliDeviceLoginOptions =
    CliDeviceLoginOptions(
        password = arguments.flag("--password"),
        username = arguments.option("--username")?.trim(),
        stdinPassword = stdin?.let { if (it.endsWith("\r\n")) it.dropLast(2) else it.removeSuffix("\n") },
    )

private suspend fun authorizeDaemonRegistration(
    options: ClientAgentDaemonOptions,
    loginOptions: CliDeviceLoginOptions,
    env: (String) -> String?,
    login: CliCloudLogin,
): ClientAgentDaemonOptions {
    val id = EnvironmentId(
        options.envId ?: env("KODEX_AGENT_ENV_ID")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --env-id (or KODEX_AGENT_ENV_ID)."),
    )
    // The issuance API trims IDs. Reject a noncanonical argument rather than saving a different identity.
    require(id.value == id.value.trim() && id.value.none(Char::isISOControl)) {
        "Environment ID must not contain surrounding whitespace or control characters."
    }
    val backendUrl = options.backendUrl
        ?: env("KODEX_AGENT_BACKEND_URL")?.trim()?.takeIf(String::isNotEmpty)
        ?: throw IllegalArgumentException("Missing --backend-url (or KODEX_AGENT_BACKEND_URL).")
    val path = options.configPath?.let(::Path) ?: defaultKodexAuthFile(env)
    val existing = ClientAgentConfigStore.loadAuth(path)?.daemon
    val sameTarget = existing?.takeIf {
        it.environmentId == id &&
            clientAgentWebSocketUrl(it.backendUrl, it.allowInsecureLoopback) ==
            clientAgentWebSocketUrl(backendUrl, options.allowInsecureLocal || it.allowInsecureLoopback)
    }
    val allowInsecure = options.allowInsecureLocal || (sameTarget?.allowInsecureLoopback == true)
    validateRemoteBackendUrl(backendUrl, allowInsecure)
    val displayName = options.displayName ?: sameTarget?.displayName
        ?: env("KODEX_AGENT_NAME")?.trim()?.takeIf(String::isNotEmpty) ?: id.value
    require(displayName.isNotBlank()) { "Environment display name must not be blank." }
    options.hostname?.let { require(it.isNotBlank()) { "Hostname must not be blank." } }
    options.expectedBackendInstanceId?.let(::BackendInstanceId)
    val label = displayName.trim().takeIf { it.length <= 128 && it.none(Char::isISOControl) } ?: id.value
    val authUrl = parseNormalizedBackendEndpoint(backendUrl, stripAgentConnectSuffix = true).httpBaseUrl
    val token = login.login(
        authUrl,
        CloudDeviceLoginTarget(CloudDeviceLoginRole.Agent, label, id.value),
        loginOptions,
        allowInsecureLoopback = allowInsecure,
    )
    return options.copy(backendUrl = backendUrl, envId = id.value, displayName = displayName, token = token)
}
