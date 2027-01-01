package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.usage.contract.LocalCliCommandId
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.ClientAgentDaemonOptions
import io.github.stream29.kodex.clientagent.ClientAgentEnrollManagedLaunchContext
import io.github.stream29.kodex.clientagent.ClientAgentEnrollOptions
import io.github.stream29.kodex.clientagent.ClientAgentEnrollOutcome
import io.github.stream29.kodex.clientagent.ClientAgentManagedLaunchContext
import io.github.stream29.kodex.clientagent.ClientAgentRunOutcome
import io.github.stream29.kodex.clientagent.ClientAuthClearResult
import io.github.stream29.kodex.clientagent.CloudDeviceLoginRole
import io.github.stream29.kodex.clientagent.CloudDeviceLoginTarget
import io.github.stream29.kodex.clientagent.KodexDaemonSupervisorMode
import io.github.stream29.kodex.clientagent.defaultKodexAuthFile
import io.github.stream29.kodex.clientagent.executeClientAgentEnrollWithOutcome
import io.github.stream29.kodex.clientagent.executeClientAgentRegister
import io.github.stream29.kodex.clientagent.executeClientAgentRunWithOutcome
import io.github.stream29.kodex.clientagent.executeClientAgentStatus
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DaemonAutoUpdateHandoffFlag
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheAccountScope
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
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
    ): PartialClientConfig? {
        val parsed = ClientAgentConfigStore.loadAuth(path, fileSystem) ?: return null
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
        ClientAgentConfigStore.saveClientAuth(path, normalizedUrl, validatedToken, fileSystem)
    }
}

internal suspend fun executeCliConfigCommand(
    command: LocalCliCommand,
    env: (String) -> String? = ::environmentVariable,
    defaultHome: () -> Path = { KodexHome },
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    verifyConnection: suspend (backendUrl: String, token: String) -> Unit = { backendUrl, token ->
        preflightCloudBackendSession(backendUrl, token)
        withCloudNativeBusinessClient(backendUrl, token) { http ->
            httpGlobalBusiness(http).getProvidersFlow().first()
        }
    },
    writeStdout: (String) -> Unit,
    writeStderr: (String) -> Unit = { printCliMessage(it, true) },
    login: CliCloudLogin = CliCloudLogin(),
    currentWorkingDirectory: () -> String? = ::cliCurrentWorkingDirectory,
    verifiedLogoutAccount: ClientCacheAccountScope? = null,
): Int {
    val configPath = resolveClientConfigPath(command.arguments.option("--config"), env, defaultHome)
    when (command.id) {
        LocalCliCommandId.ConfigLogin -> {
            val token = command.arguments.option("--token")
            val noVerify = command.arguments.flag("--no-verify")
            val hasPasswordOrFileOptions = command.arguments.option("--file") != null ||
                command.arguments.flag("--stdin") ||
                command.arguments.flag("--password") ||
                command.arguments.option("--login") != null
            if (token == null || noVerify || hasPasswordOrFileOptions) {
                currentCoroutineContext()[CliLauncherRecovery]?.ensureNotExpectingCredentialReentry()
            }
            val passwordSelection = selectCliTextInputSlot(
                checkNotNull(CliTextInputCatalog.localPasswordSlot(command.id)),
                command.arguments.toLoginTextSlotArguments(),
            )
            val nonInteractivePassword = passwordSelection is CliTextSlotSelection.File ||
                passwordSelection is CliTextSlotSelection.Stdin
            val normalizedUrl = resolveClientLoginBackendUrl(command.arguments.option("--backend-url"), configPath, env, fileSystem)
                ?: run {
                    check(!nonInteractivePassword) {
                        "Missing cloud backend URL. Pass --backend-url or set $KodexBackendUrlEnvironmentVariable."
                    }
                    login.promptForBackendUrl()
                }
            val allowLoopback = allowCliLoopback(env)
            validateBackendEndpoint(normalizedUrl, allowLoopback)
            val validatedToken = if (token != null) {
                token
            } else {
                command.arguments.option("--login")?.let {
                    require(parseLoginIdentity(it) != null) { "Enter a valid username or email address." }
                }
                val options = resolveCliLocalPasswordOptions(command)
                login.login(
                    normalizedUrl,
                    CloudDeviceLoginTarget(CloudDeviceLoginRole.Frontend, "Kodex CLI"),
                    options,
                    allowInsecureLoopback = allowLoopback,
                )
            }
            if (!noVerify) {
                if (token != null) {
                    val target = CliReentryPreflightTarget.Credential(
                        operationKind = CliReentryOperationKind.ConfigLoginTokenVerify,
                        backendUrl = normalizedUrl,
                        token = validatedToken,
                        credentialSource = CliReentryCredentialSource(CliReentryCredentialSourceKind.CliTokenOption),
                        workingDirectory = currentWorkingDirectory(),
                        contextHeaders = CliContextHeaders(env),
                    )
                    withLauncherPreflight(target) { verifyConnection(normalizedUrl, validatedToken) }
                } else {
                    // Do not replay device/password sign-in or re-read a password file or stdin.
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
        LocalCliCommandId.ConfigStatus -> {
            val envUrl = env(KodexBackendUrlEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
                ?.let(::parseCloudBackendUrl)
            val envToken = env(KodexBackendTokenEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
                ?.let(::validateBackendTokenValue)
            val fileConfig = ClientConfigStore.load(configPath, fileSystem)
            val filePresent = fileConfig != null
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
            val session = if (effectiveUrl != null && effectiveToken != null) {
                val credentialSource = when (tokenSource) {
                    ConfigFieldSource.Env -> CliReentryCredentialSource(CliReentryCredentialSourceKind.Environment)
                    ConfigFieldSource.File -> CliReentryCredentialSource(
                        kind = CliReentryCredentialSourceKind.File,
                        filePath = ClientAgentConfigStore.resolveAuthPath(configPath, fileSystem).toString(),
                    )
                    null -> error("Missing credential source for resolved config status token.")
                }
                val target = CliReentryPreflightTarget.Credential(
                    operationKind = CliReentryOperationKind.ConfigStatusPreflight,
                    backendUrl = effectiveUrl,
                    token = effectiveToken,
                    credentialSource = credentialSource,
                    workingDirectory = currentWorkingDirectory(),
                    contextHeaders = CliContextHeaders(env),
                )
                withLauncherPreflight(target) { preflightCloudBackendSession(effectiveUrl, effectiveToken) }
            } else {
                currentCoroutineContext()[CliLauncherRecovery]?.ensureNotExpectingCredentialReentry()
                null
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
                        displayName = session?.displayName,
                        username = session?.username,
                        tenantName = session?.tenantName,
                        role = session?.role?.name?.lowercase(),
                    ),
                ),
            )
        }
        LocalCliCommandId.ConfigLogout -> {
            val removed = ClientAgentConfigStore.clearSavedClientAuth(configPath, fileSystem = fileSystem) ==
                ClientAuthClearResult.Cleared
            val cacheClearOutcome = if (removed) {
                clearVerifiedNativeClientCacheAccount(
                    accountScope = verifiedLogoutAccount,
                    location = verifiedLogoutAccount?.let {
                        resolveNativeClientCacheLocation(env = env, defaultHome = defaultHome)
                    },
                )
            } else {
                null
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
            if (cacheClearOutcome != null && !cacheClearOutcome.confirmedPersistent) {
                writeStderr(
                    if (verifiedLogoutAccount == null) {
                        OfflineLogoutCacheNotice
                    } else {
                        UnconfirmedCacheClearNotice
                    },
                )
            }
        }
        else -> error("Not a config command: ${command.id}")
    }
    return 0
}

internal suspend fun executeCliDaemonStatus(command: LocalCliCommand): Int = withCliInterrupt {
    executeClientAgentStatus(
        configPath = command.arguments.option("--config"),
        json = command.arguments.flag("--json"),
        output = ::printDaemonStatus,
    )
}

internal fun buildCliDaemonOptions(
    command: LocalCliCommand,
    managedLaunch: ClientAgentManagedLaunchContext? = null,
    supervisorMode: KodexDaemonSupervisorMode = KodexDaemonSupervisorMode.None,
): ClientAgentDaemonOptions {
    val args = command.arguments
    return ClientAgentDaemonOptions(
        backendUrl = args.option("--backend-url"),
        token = args.option("--token"),
        envId = args.option("--env-id"),
        displayName = args.option("--name"),
        expectedBackendInstanceId = args.option("--backend-id"),
        hostname = args.option("--hostname"),
        configPath = args.option("--config")?.trim(),
        allowInsecureLocal = args.flag("--allow-insecure-local"),
        reconnectDelayMillis = args.option("--reconnect-delay-ms")?.toLong(),
        autoUpdateHandoff = args.flag(DaemonAutoUpdateHandoffFlag),
        managedLaunch = managedLaunch,
        supervisorMode = supervisorMode,
    )
}

internal fun buildCliDaemonEnrollOptions(
    command: LocalCliCommand,
    managedLaunch: ClientAgentEnrollManagedLaunchContext? = null,
): ClientAgentEnrollOptions = ClientAgentEnrollOptions(
    backendUrl = checkNotNull(command.arguments.option("--backend-url")).trim(),
    enrollmentToken = checkNotNull(command.arguments.option("--token")),
    scope = command.arguments.requestedScope(),
    displayName = command.arguments.option("--name")?.trim(),
    hostname = command.arguments.option("--hostname")?.trim(),
    configPath = command.arguments.option("--config")?.trim(),
    kodexBin = command.arguments.option("--kodex-bin")?.trim(),
    foreground = command.arguments.flag("--foreground"),
    allowInsecureLocal = command.arguments.flag("--allow-insecure-local"),
    managedLaunch = managedLaunch,
)

internal suspend fun executeCliDaemonRegisterCommand(
    command: LocalCliCommand,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)? = null,
    login: CliCloudLogin = CliCloudLogin(terminal = CliLoginTerminal(write = { output(it, true) })),
): Int {
    require(command.id == LocalCliCommandId.DaemonRegister) { "Not a daemon register command: ${command.id}" }
    val args = command.arguments
    val options = buildCliDaemonOptions(command, managedLaunch = null)
    val passwordSelection = selectCliTextInputSlot(
        checkNotNull(CliTextInputCatalog.localPasswordSlot(command.id)),
        args.toLoginTextSlotArguments(),
    )
    val requestsPassword = args.flag("--password") ||
        args.option("--login") != null ||
        passwordSelection !is CliTextSlotSelection.Absent
    val effectiveEnv = env ?: ::environmentVariable
    val envHasToken = !effectiveEnv("KODEX_AGENT_TOKEN").isNullOrBlank()
    val registration = if (options.token != null || (envHasToken && !requestsPassword)) {
        require(!args.flag("--scope")) { "Cannot select an owner for an existing daemon token." }
        options
    } else {
        authorizeDaemonRegistration(
            options = options,
            rawLogin = args.option("--login"),
            resolveLoginOptions = { resolveCliLocalPasswordOptions(command) },
            env = effectiveEnv,
            login = login,
            scope = args.requestedScope(),
        )
    }
    return executeClientAgentRegister(registration, output = output, env = env)
}

internal suspend fun executeCliDaemonRunWithOutcome(
    command: LocalCliCommand,
    managedLaunch: ClientAgentManagedLaunchContext?,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)? = null,
    supervisorMode: KodexDaemonSupervisorMode = KodexDaemonSupervisorMode.None,
): ClientAgentRunOutcome {
    require(command.id == LocalCliCommandId.DaemonRun) { "Not a daemon run command: ${command.id}" }
    return executeClientAgentRunWithOutcome(
        options = buildCliDaemonOptions(
            command = command,
            managedLaunch = managedLaunch,
            supervisorMode = supervisorMode,
        ),
        protocolVersion = GeneratedKodexApplicationVersion,
        output = output,
        env = env,
    )
}

internal suspend fun executeCliDaemonEnrollWithOutcome(
    command: LocalCliCommand,
    managedLaunch: ClientAgentEnrollManagedLaunchContext?,
    output: (message: String, error: Boolean) -> Unit,
    env: ((String) -> String?)? = null,
): ClientAgentEnrollOutcome {
    require(command.id == LocalCliCommandId.DaemonEnroll) { "Not a daemon enroll command: ${command.id}" }
    return executeClientAgentEnrollWithOutcome(
        options = buildCliDaemonEnrollOptions(command, managedLaunch = managedLaunch),
        protocolVersion = GeneratedKodexApplicationVersion,
        output = output,
        env = env,
    )
}

private suspend fun authorizeDaemonRegistration(
    options: ClientAgentDaemonOptions,
    rawLogin: String?,
    resolveLoginOptions: suspend () -> CliDeviceLoginOptions,
    env: (String) -> String?,
    login: CliCloudLogin,
    scope: ResourceScope?,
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
    val sameTarget = existing?.takeIf { it.matchesTarget(backendUrl, id.value) }
    val allowInsecure = options.allowInsecureLocal || allowCliLoopback(env) || (sameTarget?.allowInsecureLoopback == true)
    val authUrl = validateBackendEndpoint(backendUrl, allowInsecure, stripAgentConnectSuffix = true).httpBaseUrl
    val displayName = options.displayName ?: sameTarget?.displayName
        ?: env("KODEX_AGENT_NAME")?.trim()?.takeIf(String::isNotEmpty) ?: id.value
    require(displayName.isNotBlank()) { "Environment display name must not be blank." }
    options.hostname?.let { require(it.isNotBlank()) { "Hostname must not be blank." } }
    options.expectedBackendInstanceId?.let(::BackendInstanceId)
    rawLogin?.let { require(parseLoginIdentity(it) != null) { "Enter a valid username or email address." } }
    val label = displayName.trim().takeIf { it.length <= 128 && it.none(Char::isISOControl) } ?: id.value
    val loginOptions = resolveLoginOptions()
    val token = login.login(
        authUrl,
        CloudDeviceLoginTarget(CloudDeviceLoginRole.Agent, label, id.value, options.hostname ?: sameTarget?.hostname, scope),
        loginOptions,
        allowInsecureLoopback = allowInsecure,
    )
    return options.copy(backendUrl = backendUrl, envId = id.value, displayName = displayName, token = token)
}
