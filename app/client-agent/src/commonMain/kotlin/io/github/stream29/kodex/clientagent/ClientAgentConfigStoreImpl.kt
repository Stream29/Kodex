@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import com.charleskorn.kaml.PolymorphismStyle
import com.charleskorn.kaml.SingleLineStringStyle
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxConcurrentCalls
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentCapability
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

public actual fun defaultClientAgentConfigFile(
    env: ((String) -> String?)?,
): Path {
    val effectiveEnv = env ?: ::environmentVariable
    val overridePath = effectiveEnv(KodexDaemonConfigEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
    if (overridePath != null) {
        return Path(overridePath)
    }
    val home = userHomeDirectory() ?: Path(".")
    return Path(home, DefaultClientAgentConfigRelativePath)
}

public actual object ClientAgentConfigStore {
    public actual suspend fun load(path: Path): ClientAgentConfig =
        loadFromFileSystem(path, SystemCoroutineFileSystem)

    public actual suspend fun save(path: Path, config: ClientAgentConfig) {
        saveToFileSystem(path, config, SystemCoroutineFileSystem)
    }

    internal suspend fun loadFromFileSystem(
        path: Path,
        fileSystem: CoroutineFileSystem,
    ): ClientAgentConfig {
        val yamlText = fileSystem.readString(path)
        val parsed = ClientAgentYaml.decodeFromString(ClientAgentYamlFile.serializer(), yamlText)
        val capabilitySet = parsed.capabilities ?: EnvironmentCapability.entries.toSet()
        return ClientAgentConfig(
            backendUrl = parsed.backendUrl,
            token = parsed.token,
            environmentId = EnvironmentId(parsed.environmentId),
            displayName = parsed.displayName,
            expectedBackendInstanceId = parsed.expectedBackendInstanceId?.let(::BackendInstanceId),
            hostname = parsed.hostname ?: defaultHostname(),
            osPlatform = parsed.osPlatform ?: currentOsPlatform(),
            capabilities = EnvironmentCapabilities(
                capabilities = capabilitySet,
                maxFrameBytes = parsed.maxFrameBytes,
                maxConcurrentCalls = parsed.maxConcurrentCalls,
            ),
            allowInsecureLoopback = parsed.allowInsecureLoopback,
            reconnectDelayMillis = parsed.reconnectDelayMillis,
            localMcpServers = parsed.localMcpServers,
            agentConfigFile = path,
        )
    }

    @OptIn(ExperimentalUuidApi::class)
    internal suspend fun saveToFileSystem(
        path: Path,
        config: ClientAgentConfig,
        fileSystem: CoroutineFileSystem,
    ) {
        val payload = ClientAgentYamlFile(
            backendUrl = config.backendUrl,
            token = config.token,
            environmentId = config.environmentId.value,
            displayName = config.displayName,
            expectedBackendInstanceId = config.expectedBackendInstanceId?.value,
            hostname = config.hostname,
            osPlatform = config.osPlatform,
            allowInsecureLoopback = config.allowInsecureLoopback,
            reconnectDelayMillis = config.reconnectDelayMillis,
            maxFrameBytes = config.capabilities.maxFrameBytes,
            maxConcurrentCalls = config.capabilities.maxConcurrentCalls,
            capabilities = config.capabilities.capabilities,
            localMcpServers = config.localMcpServers,
        )
        val encoded = ClientAgentYaml.encodeToString(ClientAgentYamlFile.serializer(), payload)
        val contents = if (encoded.endsWith("\n")) encoded else "$encoded\n"
        val directory = path.parent ?: Path(".")
        val temporary = Path(directory, ".${path.name}.${Uuid.generateV7()}.tmp")
        var primaryFailure: Throwable? = null
        try {
            if (path.parent != null) {
                fileSystem.createDirectories(directory, mustCreate = false)
            }
            fileSystem.writePrivateString(temporary, contents, mustCreate = true)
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
}

@Serializable
private data class ClientAgentYamlFile(
    @SerialName("backend_url")
    val backendUrl: String,
    val token: String,
    @SerialName("environment_id")
    val environmentId: String,
    @SerialName("display_name")
    val displayName: String,
    @SerialName("expected_backend_instance_id")
    val expectedBackendInstanceId: String? = null,
    val hostname: String? = null,
    @SerialName("os_platform")
    val osPlatform: OsPlatform? = null,
    @SerialName("allow_insecure_loopback")
    val allowInsecureLoopback: Boolean = false,
    @SerialName("reconnect_delay_millis")
    val reconnectDelayMillis: Long = 1_000L,
    @SerialName("max_frame_bytes")
    val maxFrameBytes: Int = DefaultEnvironmentMaxFrameBytes,
    @SerialName("max_concurrent_calls")
    val maxConcurrentCalls: Int = DefaultEnvironmentMaxConcurrentCalls,
    val capabilities: Set<EnvironmentCapability>? = null,
    @SerialName("local_mcp_servers")
    val localMcpServers: Map<String, McpServerConfiguration> = emptyMap(),
)

private val ClientAgentYaml: Yaml = Yaml(
    configuration = YamlConfiguration(
        encodeDefaults = true,
        strictMode = false,
        polymorphismStyle = PolymorphismStyle.Property,
        polymorphismPropertyName = "type",
        singleLineStringStyle = SingleLineStringStyle.PlainExceptAmbiguous,
    ),
)
