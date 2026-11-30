package io.github.stream29.kodex.cli.app

import com.charleskorn.kaml.SingleLineStringStyle
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.clientagent.ClientAgentDaemonOptions
import io.github.stream29.kodex.clientagent.executeClientAgentRegister
import io.github.stream29.kodex.clientagent.executeClientAgentRun
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.utils.kodexhome.KodexHome
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal data class PartialClientConfig(
    val backendUrl: String? = null,
    val token: String? = null,
) {
    override fun toString(): String =
        "PartialClientConfig(backendUrl=$backendUrl, token=${if (token != null) "<redacted>" else "null"})"
}

@Serializable
private data class ClientConfigYamlPayload(
    @SerialName("backend_url")
    val backendUrl: String? = null,
    val token: String? = null,
) {
    override fun toString(): String =
        "ClientConfigYamlPayload(backendUrl=$backendUrl, token=${if (token != null) "<redacted>" else "null"})"
}

private val ClientConfigYaml: Yaml = Yaml(
    configuration = YamlConfiguration(
        encodeDefaults = false,
        strictMode = false,
        singleLineStringStyle = SingleLineStringStyle.PlainExceptAmbiguous,
    ),
)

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
    val fromEnv = env(KodexClientConfigEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
    if (fromEnv != null) return Path(fromEnv)
    return Path(defaultHome(), DefaultClientConfigFileName)
}

internal object ClientConfigStore {
    suspend fun load(
        path: Path,
        fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    ): PartialClientConfig {
        val yamlText = fileSystem.readString(path)
        if (yamlText.isBlank()) return PartialClientConfig()
        val parsed = try {
            ClientConfigYaml.decodeFromString(ClientConfigYamlPayload.serializer(), yamlText)
        } catch (_: Exception) {
            throw IllegalStateException("Invalid client configuration YAML at $path.")
        }
        val validatedUrl = parsed.backendUrl?.trim()?.takeIf(String::isNotEmpty)?.let { rawUrl ->
            try {
                parseCloudBackendUrl(rawUrl)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("Invalid backend_url in $path: ${e.message}")
            }
        }
        val validatedToken = parsed.token?.let { rawToken ->
            try {
                validateBackendTokenValue(rawToken)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("Invalid token in $path: ${e.message}")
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
        val encoded = ClientConfigYaml.encodeToString(
            ClientConfigYamlPayload.serializer(),
            ClientConfigYamlPayload(backendUrl = normalizedUrl, token = validatedToken),
        )
        writePrivateFileAtomically(fileSystem, path, encoded)
    }
}

@OptIn(ExperimentalUuidApi::class)
internal suspend fun writePrivateFileAtomically(
    fileSystem: CoroutineFileSystem,
    path: Path,
    contents: String,
) {
    val directory = path.parent ?: Path(".")
    val temporary = Path(directory, ".${path.name}.${Uuid.generateV7()}.tmp")
    var primaryFailure: Throwable? = null
    try {
        if (path.parent != null) {
            fileSystem.createDirectories(directory)
        }
        val normalizedContents = if (contents.endsWith("\n")) contents else "$contents\n"
        fileSystem.writePrivateString(temporary, normalizedContents, mustCreate = true)
        currentCoroutineContext().ensureActive()
        fileSystem.atomicMove(temporary, path)
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        try {
            withContext(NonCancellable) {
                withTimeout(10.seconds) {
                    fileSystem.delete(temporary, mustExist = false)
                }
            }
        } catch (cleanupFailure: Throwable) {
            val primary = primaryFailure
            if (primary == null) throw cleanupFailure
            primary.addSuppressed(cleanupFailure)
        }
    }
}

internal suspend fun executeCliConfigCommand(
    command: ConfigLeafCommand,
    env: (String) -> String? = ::environmentVariable,
    defaultHome: () -> Path = { KodexHome },
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
    verifyConnection: suspend (backendUrl: String, token: String) -> Unit = { backendUrl, token ->
        withCloudRpcClient(backendUrl, token) { connection ->
            RpcServices(RestoringRpcClient(connection)).global.getAuthentication()
        }
    },
    writeStdout: (String) -> Unit = ::println,
): Int {
    val configPath = resolveClientConfigPath(command.configPath, env, defaultHome)
    when (command) {
        is ConfigLoginCommand -> {
            val normalizedUrl = parseCloudBackendUrl(command.backendUrl)
            val validatedToken = validateBackendTokenValue(command.token)
            if (!command.noVerify) {
                verifyConnection(normalizedUrl, validatedToken)
            }
            ClientConfigStore.save(configPath, normalizedUrl, validatedToken, fileSystem)
            writeStdout(
                CliConfigReceiptJson.encodeToString(
                    CliConfigLoginOutput.serializer(),
                    CliConfigLoginOutput(
                        status = "logged_in",
                        backendUrl = normalizedUrl,
                        configPath = configPath.toString(),
                        verified = !command.noVerify,
                    ),
                ),
            )
        }
        is ConfigStatusCommand -> {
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
        is ConfigLogoutCommand -> {
            val existed = fileSystem.exists(configPath)
            if (existed) {
                fileSystem.delete(configPath, mustExist = false)
            }
            writeStdout(
                CliConfigReceiptJson.encodeToString(
                    CliConfigLogoutOutput.serializer(),
                    CliConfigLogoutOutput(
                        status = "logged_out",
                        removed = existed,
                        configPath = configPath.toString(),
                    ),
                ),
            )
        }
    }
    return 0
}

internal suspend fun executeCliDaemonCommand(
    command: DaemonLeafCommand,
    output: (message: String, error: Boolean) -> Unit = ::printCliMessage,
    env: ((String) -> String?)? = null,
): Int {
    val options = ClientAgentDaemonOptions(
        backendUrl = command.daemon.backendUrl,
        token = command.daemon.token,
        envId = command.daemon.envId,
        displayName = command.daemon.displayName,
        expectedBackendInstanceId = command.daemon.expectedBackendInstanceId,
        hostname = command.daemon.hostname,
        configPath = command.daemon.configPath,
        allowInsecureLocal = command.daemon.allowInsecureLocal,
        reconnectDelayMillis = command.daemon.reconnectDelayMillis,
    )
    return when (command) {
        is DaemonRegisterCommand -> executeClientAgentRegister(options, output = output, env = env)
        is DaemonRunCommand -> executeClientAgentRun(options, output = output, env = env)
    }
}
