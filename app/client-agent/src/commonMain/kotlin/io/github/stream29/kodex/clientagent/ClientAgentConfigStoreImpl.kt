@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import com.charleskorn.kaml.PolymorphismStyle
import com.charleskorn.kaml.SingleLineStringStyle
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxConcurrentCalls
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writePrivateStringAtomically
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.io.files.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private val ConfigStoreLogger = KotlinLogging.logger {}

/**
 * Standard remaining daemon capabilities surface after retiring `LocalMcp`.
 * Legacy `daemon.yml` files specifying a restricted non-empty subset or unknown entries
 * must fail closed rather than silently widening permissions.
 */
private val StandardRemainingCapabilities: Set<String> = setOf(
    "Shell",
    "Filesystem",
    "Directory",
    "ContextDiscovery",
    "Hooks",
)

private const val RetiredLocalMcpCapability: String = "LocalMcp"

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

internal fun preCheckLegacyDaemonYaml(yamlText: String, sourceLabel: String = "daemon.yml") {
    val root = runCatching { ClientAgentYaml.parseToYamlNode(yamlText) }.getOrNull() as? YamlMap ?: return

    val legacyMcp = root.get<com.charleskorn.kaml.YamlNode>("local_mcp_servers")
    if (legacyMcp != null && legacyMcp !is YamlNull) {
        val nonEmpty = when (legacyMcp) {
            is YamlMap -> legacyMcp.entries.isNotEmpty()
            is YamlList -> legacyMcp.items.isNotEmpty()
            else -> true
        }
        if (nonEmpty) {
            ConfigStoreLogger.warn {
                "Ignoring retired 'local_mcp_servers' key in $sourceLabel; device-local MCP hosting has been removed."
            }
        }
    }

    val legacyCaps = root.get<com.charleskorn.kaml.YamlNode>("capabilities")
    if (legacyCaps != null && legacyCaps !is YamlNull) {
        if (legacyCaps !is YamlList) {
            throw IllegalArgumentException(
                "Legacy 'capabilities' key in $sourceLabel is invalid (expected a list). " +
                    "Capability subset negotiation has been retired; remove the 'capabilities' key to migrate.",
            )
        }
        val rawNames = legacyCaps.items.map { item ->
            (item as? YamlScalar)?.content?.trim()
                ?: throw IllegalArgumentException(
                    "Legacy 'capabilities' entry in $sourceLabel must be a scalar capability name. " +
                        "Remove the 'capabilities' key to migrate.",
                )
        }
        val withoutRetired = rawNames.filter { it != RetiredLocalMcpCapability }.toSet()
        val unknown = withoutRetired - StandardRemainingCapabilities
        val missing = StandardRemainingCapabilities - withoutRetired
        if (rawNames.isEmpty() || unknown.isNotEmpty() || missing.isNotEmpty()) {
            val detail = buildList {
                if (rawNames.isEmpty()) add("empty list")
                if (missing.isNotEmpty()) add("missing ${missing.sorted().joinToString(", ")}")
                if (unknown.isNotEmpty()) add("unknown ${unknown.sorted().joinToString(", ")}")
            }.joinToString("; ")
            throw IllegalArgumentException(
                "Refusing to load legacy $sourceLabel with restricted 'capabilities' ($detail). " +
                    "Per-daemon capability subset negotiation has been retired in 0.10.0; " +
                    "remove the 'capabilities' key after verifying full standard daemon execution is intended.",
            )
        }
    }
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
        preCheckLegacyDaemonYaml(yamlText, path.toString())
        val parsed = ClientAgentYaml.decodeFromString(ClientAgentYamlFile.serializer(), yamlText)
        return ClientAgentConfig(
            backendUrl = parsed.backendUrl,
            token = parsed.token,
            environmentId = EnvironmentId(parsed.environmentId),
            displayName = parsed.displayName,
            expectedBackendInstanceId = parsed.expectedBackendInstanceId?.let(::BackendInstanceId),
            hostname = parsed.hostname ?: defaultHostname(),
            osPlatform = parsed.osPlatform ?: currentOsPlatform(),
            capabilities = EnvironmentCapabilities(
                maxFrameBytes = parsed.maxFrameBytes,
                maxConcurrentCalls = parsed.maxConcurrentCalls,
            ),
            allowInsecureLoopback = parsed.allowInsecureLoopback,
            reconnectDelayMillis = parsed.reconnectDelayMillis,
            agentConfigFile = path,
        )
    }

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
        )
        val encoded = ClientAgentYaml.encodeToString(ClientAgentYamlFile.serializer(), payload)
        val contents = if (encoded.endsWith("\n")) encoded else "$encoded\n"
        path.parent?.let { fileSystem.createDirectories(it, mustCreate = false) }
        fileSystem.writePrivateStringAtomically(path, contents)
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
