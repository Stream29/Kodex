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
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writePrivateStringAtomically
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
    return Path(daemonUserHome(effectiveEnv) ?: Path("."), DefaultKodexAuthRelativePath)
}

internal fun daemonUserHome(env: (String) -> String?): Path? =
    env("HOME")?.trim()?.takeIf(String::isNotEmpty)?.let(::Path)
        ?: env("USERPROFILE")?.trim()?.takeIf(String::isNotEmpty)?.let(::Path)
        ?: userHomeDirectory()

public actual object ClientAgentConfigStore {
    public actual suspend fun resolveAuthPath(path: Path, fileSystem: CoroutineFileSystem): Path =
        fileSystem.run { checkAuthEntry(path); resolve(path) }

    public actual suspend fun load(path: Path): ClientAgentConfig =
        loadFromFileSystem(path, SystemCoroutineFileSystem)

    public actual suspend fun save(path: Path, config: ClientAgentConfig) {
        saveToFileSystem(path, config, SystemCoroutineFileSystem)
    }

    public actual suspend fun saveEnrolled(path: Path, config: ClientAgentConfig, clientToken: String) {
        saveEnrolledToFileSystem(path, config, clientToken, SystemCoroutineFileSystem)
    }

    public actual suspend fun loadAuth(path: Path, fileSystem: CoroutineFileSystem): KodexAuthSnapshot? =
        loadAuthFromFileSystem(path, fileSystem)

    public actual fun decodeAuth(yamlText: String, sourcePath: Path?): KodexAuthSnapshot =
        decodeAuthInternal(yamlText, sourcePath, allowInsecureLoopback = false)

    private fun decodeAuthInternal(
        yamlText: String,
        sourcePath: Path?,
        allowInsecureLoopback: Boolean,
        fallbackHostname: () -> String = ::defaultHostname,
    ): KodexAuthSnapshot {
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
            val savedConsent = daemonSection.insecureLoopbackUrl?.let {
                it == normalizeAuthEndpoint(url, sourcePath)
            } ?: daemonSection.allowInsecureLoopback
            ClientAgentConfig(
                backendUrl = url,
                token = validateAuthTokenValue(daemonSection.token),
                environmentId = EnvironmentId(daemonSection.environmentId),
                displayName = daemonSection.displayName,
                expectedBackendInstanceId = daemonSection.expectedBackendInstanceId?.let(::BackendInstanceId),
                hostname = daemonSection.hostname ?: fallbackHostname(),
                osPlatform = daemonSection.osPlatform ?: currentOsPlatform(),
                allowInsecureLoopback = allowInsecureLoopback || savedConsent,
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
        return encodeClientAuth(existingYaml?.let { decodeAuth(it, sourcePath) }, backendUrl, clientToken, sourcePath)
    }

    private fun encodeClientAuth(
        existing: KodexAuthSnapshot?,
        backendUrl: String,
        clientToken: String,
        sourcePath: Path?,
    ): String {
        val cleanUrl = backendUrl.trim()
        require(cleanUrl.isNotEmpty()) { "Backend URL must not be blank." }
        val cleanToken = validateAuthTokenValue(clientToken)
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
        return encodeWithoutClientAuth(decodeAuth(existingYaml, sourcePath))
    }

    private fun encodeWithoutClientAuth(existing: KodexAuthSnapshot): String? {
        val daemon = existing.daemon ?: return null
        return encodeAuth(existing.copy(clientToken = null))
    }

    public actual suspend fun saveClientAuth(
        path: Path,
        backendUrl: String,
        clientToken: String,
        fileSystem: CoroutineFileSystem,
        onlyIfAbsent: Boolean,
    ): Path? = withAuthTransaction(path, fileSystem, createParent = true) { target ->
        val existing = loadAuthFromFileSystem(target, fileSystem)
        if (onlyIfAbsent && (existing?.clientToken != null || existing?.daemon?.let {
                !sameNormalizedEndpoint(it.backendUrl, backendUrl, target)
            } == true)
        ) return@withAuthTransaction null
        fileSystem.writePrivateStringAtomically(target, encodeClientAuth(existing, backendUrl, clientToken, target))
        target
    }

    public actual suspend fun clearSavedClientAuth(
        path: Path,
        expectedBackendUrl: String?,
        expectedClientToken: String?,
        fileSystem: CoroutineFileSystem,
    ): ClientAuthClearResult {
        require((expectedBackendUrl == null) == (expectedClientToken == null))
        return withAuthTransaction(path, fileSystem, createParent = false) { target ->
            val existing = loadAuthFromFileSystem(target, fileSystem)
                ?: return@withAuthTransaction ClientAuthClearResult.AlreadyAbsent
            val token = existing.clientToken
            if (expectedBackendUrl != null) {
                if (token == null) return@withAuthTransaction ClientAuthClearResult.AlreadyAbsent
                if (token != expectedClientToken ||
                    !sameNormalizedEndpoint(checkNotNull(existing.backendUrl), expectedBackendUrl, target)
                ) return@withAuthTransaction ClientAuthClearResult.Replaced
            }
            if (token == null && existing.daemon != null) {
                return@withAuthTransaction ClientAuthClearResult.AlreadyAbsent
            }
            val updated = encodeWithoutClientAuth(existing)
            currentCoroutineContext().ensureActive()
            // Once the last check succeeds, finish the short local publication even if the caller is cancelled.
            withContext(NonCancellable) {
                if (updated == null) fileSystem.delete(target, mustExist = false)
                else fileSystem.writePrivateStringAtomically(target, updated)
            }
            ClientAuthClearResult.Cleared
        } ?: ClientAuthClearResult.AlreadyAbsent
    }

    internal suspend fun loadAuthFromFileSystem(
        path: Path,
        fileSystem: CoroutineFileSystem,
        allowInsecureLoopback: Boolean = false,
        fallbackHostname: () -> String = ::defaultHostname,
    ): KodexAuthSnapshot? {
        val text = fileSystem.readAuthOrNull(path) ?: return null
        return decodeAuthInternal(text, path, allowInsecureLoopback, fallbackHostname).also { snapshot ->
            val url = snapshot.backendUrl
            if (url != null) normalizeAuthEndpoint(url, path)
            require(snapshot.clientToken == null || url != null) { "Missing 'backend_url' in $path." }
        }
    }

    internal suspend fun loadFromFileSystem(
        path: Path,
        fileSystem: CoroutineFileSystem,
        allowInsecureLoopback: Boolean = false,
    ): ClientAgentConfig {
        val snapshot = loadAuthFromFileSystem(path, fileSystem, allowInsecureLoopback)
        return snapshot?.daemon ?: throw IllegalStateException(
            "Daemon configuration is missing in $path. Use the environment's /connect.sh command or `kodex daemon enroll`.",
        )
    }

    internal suspend fun saveToFileSystem(
        path: Path,
        config: ClientAgentConfig,
        fileSystem: CoroutineFileSystem,
    ) {
        updateDaemon(path, fileSystem) { config }
    }

    /** Resolve register defaults from the same snapshot that will be updated. */
    internal suspend fun updateDaemon(
        path: Path,
        fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
        update: (ClientAgentConfig?) -> ClientAgentConfig,
    ): ClientAgentConfig = checkNotNull(withAuthTransaction(path, fileSystem, createParent = true) { target ->
        val existing = loadAuthFromFileSystem(target, fileSystem)
        val config = update(existing?.daemon)
        val preservedClientToken = existing?.clientToken?.takeIf {
            val existingUrl = existing.backendUrl
            existingUrl != null && sameNormalizedEndpoint(existingUrl, config.backendUrl, target)
        }
        val contents = encodeAuth(
            KodexAuthSnapshot(
                backendUrl = config.backendUrl,
                clientToken = preservedClientToken,
                daemon = config,
            ),
        )
        fileSystem.writePrivateStringAtomically(target, contents)
        config
    })

    internal suspend fun saveEnrolledToFileSystem(
        path: Path,
        config: ClientAgentConfig,
        clientToken: String,
        fileSystem: CoroutineFileSystem,
    ): Path {
        val contents = encodeAuth(
            KodexAuthSnapshot(
                backendUrl = config.backendUrl,
                clientToken = validateAuthTokenValue(clientToken),
                daemon = config,
            ),
        )
        return checkNotNull(
            withAuthTransaction(path, fileSystem, createParent = true) { target ->
                // Enrollment explicitly supplies both credentials, but must not overwrite malformed YAML.
                loadAuthFromFileSystem(target, fileSystem)
                fileSystem.writePrivateStringAtomically(target, contents)
                target
            },
        )
    }
}

private suspend fun <T> withAuthTransaction(
    path: Path,
    fileSystem: CoroutineFileSystem,
    createParent: Boolean,
    block: suspend (Path) -> T,
): T? {
    fileSystem.checkAuthEntry(path)
    val parent = path.parent ?: Path(".")
    if (createParent) fileSystem.createDirectories(parent)
    else if (fileSystem.fingerprintOrNull(parent) == null) return null
    val target = if (fileSystem.fingerprintOrNull(path) != null) {
        try {
            fileSystem.resolve(path)
        } catch (failure: kotlinx.io.IOException) {
            // A cooperating logout may have deleted the leaf since the probe.
            if (fileSystem.fingerprintOrNull(path) != null) throw failure
            Path(fileSystem.resolve(parent), path.name)
        }
    } else {
        Path(fileSystem.resolve(parent), path.name)
    }
    // Never unlink the sidecar: waiters may already have opened the same inode.
    val sidecar = Path(checkNotNull(target.parent), ".${target.name}.lock")
    return if (fileSystem === SystemCoroutineFileSystem) {
        withLocalAuthMutex(sidecar) { withAuthFileLock(sidecar) { block(target) } }
    } else {
        withLocalAuthMutex(sidecar) { block(target) }
    }
}

// POSIX record locks are per process, so same-process writers need a coroutine mutex as well.
private class AuthLockEntry(val mutex: Mutex = Mutex(), var users: Int = 0)
private val authLockRegistryMutex = Mutex()
private val authLockRegistry = mutableMapOf<Path, AuthLockEntry>()

private suspend fun <T> withLocalAuthMutex(path: Path, block: suspend () -> T): T {
    val entry = authLockRegistryMutex.withLock {
        authLockRegistry.getOrPut(path) { AuthLockEntry() }.also { it.users++ }
    }
    try {
        return entry.mutex.withLock { block() }
    } finally {
        withContext(NonCancellable) {
            authLockRegistryMutex.withLock {
                if (--entry.users == 0) authLockRegistry.remove(path)
            }
        }
    }
}

internal expect suspend fun <T> withAuthFileLock(path: Path, block: suspend () -> T): T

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
            "reconnect_delay_millis" -> "expected an integer in range"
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
    insecureLoopbackUrl = endpoint.httpBaseUrl.takeIf { allowInsecureLoopback && !endpoint.isSecure },
    reconnectDelayMillis = reconnectDelayMillis,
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

@OptIn(ExperimentalSerializationApi::class)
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
    // The old opt-in is accepted on read only. New consent is scoped to the saved endpoint.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("allow_insecure_loopback")
    val allowInsecureLoopback: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("insecure_loopback_url")
    val insecureLoopbackUrl: String? = null,
    @SerialName("reconnect_delay_millis")
    val reconnectDelayMillis: Long = 1_000L,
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
