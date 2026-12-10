@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import com.charleskorn.kaml.DuplicateKeyException
import com.charleskorn.kaml.IncorrectTypeException
import com.charleskorn.kaml.InvalidPropertyValueException
import com.charleskorn.kaml.MalformedYamlException
import com.charleskorn.kaml.MissingRequiredPropertyException
import com.charleskorn.kaml.PolymorphismStyle
import com.charleskorn.kaml.SingleLineStringStyle
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlPathSegment
import com.charleskorn.kaml.YamlScalarFormatException
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxConcurrentCalls
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writePrivateStringAtomically
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.io.files.Path
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

public actual fun defaultKodexAuthFile(
    env: ((String) -> String?)?,
): Path {
    val effectiveEnv = env ?: ::environmentVariable
    val overridePath = effectiveEnv(KodexAuthConfigEnvironmentVariable)?.trim()?.takeIf(String::isNotEmpty)
    if (overridePath != null) {
        return Path(overridePath)
    }
    val envHome = effectiveEnv("HOME")?.trim()?.takeIf(String::isNotEmpty)
        ?: effectiveEnv("USERPROFILE")?.trim()?.takeIf(String::isNotEmpty)
    val home = envHome?.let(::Path) ?: userHomeDirectory() ?: Path(".")
    return Path(home, DefaultKodexAuthRelativePath)
}

public actual object ClientAgentConfigStore {
    public actual suspend fun load(path: Path): ClientAgentConfig =
        loadFromFileSystem(path, SystemCoroutineFileSystem)

    public actual suspend fun save(path: Path, config: ClientAgentConfig) {
        saveToFileSystem(path, config, SystemCoroutineFileSystem)
    }

    public actual suspend fun saveEnrolled(path: Path, config: ClientAgentConfig, clientToken: String) {
        saveEnrolledToFileSystem(path, config, clientToken, SystemCoroutineFileSystem)
    }

    public actual suspend fun loadAuth(path: Path): KodexAuthSnapshot? =
        loadAuthFromFileSystem(path, SystemCoroutineFileSystem)

    public actual fun decodeAuth(yamlText: String, sourcePath: Path?): KodexAuthSnapshot {
        if (yamlText.isBlank()) return KodexAuthSnapshot()
        val parsed = try {
            KodexAuthYaml.decodeFromString(KodexAuthYamlFile.serializer(), yamlText)
        } catch (failure: SerializationException) {
            val cause = (failure as? YamlException)?.safeAuthYamlCause()
                ?: IllegalArgumentException("${failure::class.simpleName}: invalid authentication YAML")
            throw IllegalArgumentException(
                "Could not decode authentication YAML${sourcePath?.let { " in $it" }.orEmpty()}: ${cause.message}",
                cause,
            )
        }
        val rawUrl = parsed.backendUrl?.trim()?.takeIf(String::isNotEmpty)
        val rawClientToken = parsed.clientToken?.trim()?.takeIf(String::isNotEmpty)
            ?.also(::validateAuthTokenValue)
        val daemonSection = parsed.daemon
        val daemonConfig = if (daemonSection != null) {
            val url = rawUrl ?: throw IllegalArgumentException(
                "Missing 'backend_url' for daemon configuration${sourcePath?.let { " in $it" } ?: ""}.",
            )
            ClientAgentConfig(
                backendUrl = url,
                token = validateAuthTokenValue(daemonSection.token),
                environmentId = EnvironmentId(daemonSection.environmentId),
                displayName = daemonSection.displayName,
                expectedBackendInstanceId = daemonSection.expectedBackendInstanceId?.let(::BackendInstanceId),
                hostname = daemonSection.hostname ?: defaultHostname(),
                osPlatform = daemonSection.osPlatform ?: currentOsPlatform(),
                capabilities = EnvironmentCapabilities(
                    maxFrameBytes = daemonSection.maxFrameBytes,
                    maxConcurrentCalls = daemonSection.maxConcurrentCalls,
                ),
                allowInsecureLoopback = daemonSection.allowInsecureLoopback,
                reconnectDelayMillis = daemonSection.reconnectDelayMillis,
                agentConfigFile = sourcePath,
            )
        } else {
            null
        }
        return KodexAuthSnapshot(
            backendUrl = rawUrl,
            clientToken = rawClientToken,
            daemon = daemonConfig,
        )
    }

    private fun encodeAuth(snapshot: KodexAuthSnapshot): String {
        val rawUrl = snapshot.backendUrl?.trim()?.takeIf(String::isNotEmpty)
        val clientToken = snapshot.clientToken?.trim()?.takeIf(String::isNotEmpty)?.also(::validateAuthTokenValue)
        val daemonSection = snapshot.daemon?.toYamlSection()
        val effectiveUrl = rawUrl ?: snapshot.daemon?.backendUrl
            ?: error("Cannot encode auth.yml without backend_url.")
        val payload = KodexAuthYamlFile(
            backendUrl = effectiveUrl,
            clientToken = clientToken,
            daemon = daemonSection,
        )
        val encoded = KodexAuthYaml.encodeToString(KodexAuthYamlFile.serializer(), payload)
        return if (encoded.endsWith("\n")) encoded else "$encoded\n"
    }

    public actual fun mergeClientAuth(
        existingYaml: String?,
        backendUrl: String,
        clientToken: String,
        sourcePath: Path?,
    ): String {
        val cleanUrl = backendUrl.trim()
        require(cleanUrl.isNotEmpty()) { "Backend URL must not be blank." }
        val cleanToken = validateAuthTokenValue(clientToken)
        val existing = existingYaml?.let { decodeAuth(it, sourcePath) }
        val preservedDaemon = existing?.daemon?.takeIf { daemon ->
            sameNormalizedEndpoint(daemon.backendUrl, cleanUrl, sourcePath)
        }
        return encodeAuth(
            KodexAuthSnapshot(
                backendUrl = cleanUrl,
                clientToken = cleanToken,
                daemon = preservedDaemon,
            ),
        )
    }

    public actual fun clearClientAuth(existingYaml: String?, sourcePath: Path?): String? {
        if (existingYaml.isNullOrBlank()) return null
        val existing = decodeAuth(existingYaml, sourcePath)
        val daemon = existing.daemon ?: return null
        return encodeAuth(
            KodexAuthSnapshot(
                backendUrl = existing.backendUrl ?: daemon.backendUrl,
                clientToken = null,
                daemon = daemon,
            ),
        )
    }

    internal suspend fun loadAuthFromFileSystem(
        path: Path,
        fileSystem: CoroutineFileSystem,
    ): KodexAuthSnapshot? {
        if (!fileSystem.exists(path)) return null
        return decodeAuth(fileSystem.readString(path), path)
    }

    internal suspend fun loadFromFileSystem(
        path: Path,
        fileSystem: CoroutineFileSystem,
    ): ClientAgentConfig {
        val snapshot = decodeAuth(fileSystem.readString(path), path)
        return snapshot.daemon ?: throw IllegalStateException(
            "Daemon configuration is missing in $path. Run `kodex daemon register` or `kodex daemon enroll`.",
        )
    }

    internal suspend fun saveToFileSystem(
        path: Path,
        config: ClientAgentConfig,
        fileSystem: CoroutineFileSystem,
    ) {
        val existing = loadAuthFromFileSystem(path, fileSystem)
        val preservedClientToken = existing?.clientToken?.takeIf {
            val existingUrl = existing.backendUrl
            existingUrl != null && sameNormalizedEndpoint(existingUrl, config.backendUrl, path)
        }
        val contents = encodeAuth(
            KodexAuthSnapshot(
                backendUrl = config.backendUrl,
                clientToken = preservedClientToken,
                daemon = config,
            ),
        )
        path.parent?.let { fileSystem.createDirectories(it, mustCreate = false) }
        fileSystem.writePrivateStringAtomically(path, contents)
    }

    internal suspend fun saveEnrolledToFileSystem(
        path: Path,
        config: ClientAgentConfig,
        clientToken: String,
        fileSystem: CoroutineFileSystem,
    ) {
        val contents = encodeAuth(
            KodexAuthSnapshot(
                backendUrl = config.backendUrl,
                clientToken = validateAuthTokenValue(clientToken),
                daemon = config,
            ),
        )
        path.parent?.let { fileSystem.createDirectories(it, mustCreate = false) }
        fileSystem.writePrivateStringAtomically(path, contents)
    }
}

private fun validateAuthTokenValue(raw: String): String {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty() && trimmed.none { it <= ' ' || it.isISOControl() }) {
        "Authentication token must be non-blank and must not contain whitespace or control characters."
    }
    return trimmed
}

private fun sameNormalizedEndpoint(firstUrl: String, secondUrl: String, sourcePath: Path?): Boolean =
    normalizeAuthEndpoint(firstUrl, sourcePath) == normalizeAuthEndpoint(secondUrl, sourcePath)

private fun normalizeAuthEndpoint(url: String, sourcePath: Path?): String = try {
    parseNormalizedBackendEndpoint(url, stripAgentConnectSuffix = true).httpBaseUrl
} catch (failure: IllegalArgumentException) {
    // A malformed authority/port can contain unrecognized credential material.
    // Keep the validator's reason, not the input fragment it quotes.
    val reason = failure.message?.substringBefore(" '") ?: "Invalid endpoint"
    throw IllegalArgumentException("Invalid backend_url${sourcePath?.let { " in $it" }.orEmpty()}: $reason")
}

private val AuthYamlFields by lazy { diagnosticFieldNames(KodexAuthYamlFile.serializer().descriptor) }

private fun YamlException.safeAuthYamlCause(): Throwable {
    fun String.asField() = takeIf { it in AuthYamlFields } ?: "<unknown field>"
    val fieldPath = path.segments.filterIsInstance<YamlPathSegment.MapElementKey>()
        .joinToString(".") { it.key.asField() }.ifEmpty { "<root>" }
    val reason = when (this) {
        is MissingRequiredPropertyException -> "missing required field '${propertyName.asField()}'"
        is DuplicateKeyException -> "duplicate key '${key.asField()}' (first declared at line ${originalLocation.line})"
        is YamlScalarFormatException, is InvalidPropertyValueException -> when (fieldPath.substringAfterLast('.')) {
            "reconnect_delay_millis", "max_frame_bytes", "max_concurrent_calls" -> "expected an integer in range"
            "allow_insecure_loopback" -> "expected a boolean"
            "os_platform" -> "expected a supported OS platform"
            else -> "invalid scalar value"
        }
        is IncorrectTypeException -> "unexpected YAML node type for this field"
        is MalformedYamlException -> "invalid YAML syntax"
        else -> "invalid YAML value"
    }
    // Kaml/SnakeYAML exception messages and causes can embed full source lines or scalar values.
    return IllegalArgumentException("${this::class.simpleName} at $fieldPath (line $line, column $column): $reason")
}

private fun ClientAgentConfig.toYamlSection(): DaemonAuthYamlSection = DaemonAuthYamlSection(
    token = token,
    environmentId = environmentId.value,
    displayName = displayName,
    expectedBackendInstanceId = expectedBackendInstanceId?.value,
    hostname = hostname,
    osPlatform = osPlatform,
    allowInsecureLoopback = allowInsecureLoopback,
    reconnectDelayMillis = reconnectDelayMillis,
    maxFrameBytes = capabilities.maxFrameBytes,
    maxConcurrentCalls = capabilities.maxConcurrentCalls,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private data class KodexAuthYamlFile(
    @SerialName("backend_url")
    val backendUrl: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("client_token")
    val clientToken: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val daemon: DaemonAuthYamlSection? = null,
)

@Serializable
private data class DaemonAuthYamlSection(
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

private val KodexAuthYaml: Yaml = Yaml(
    configuration = YamlConfiguration(
        encodeDefaults = true,
        strictMode = false,
        polymorphismStyle = PolymorphismStyle.Property,
        polymorphismPropertyName = "type",
        singleLineStringStyle = SingleLineStringStyle.PlainExceptAmbiguous,
    ),
)
