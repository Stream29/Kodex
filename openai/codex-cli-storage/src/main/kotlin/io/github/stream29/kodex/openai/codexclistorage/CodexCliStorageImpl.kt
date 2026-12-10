package io.github.stream29.kodex.openai.codexclistorage

import dev.eav.tomlkt.Toml
import dev.eav.tomlkt.TomlArray
import dev.eav.tomlkt.TomlElement
import dev.eav.tomlkt.TomlLiteral
import dev.eav.tomlkt.TomlTable
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.io.files.Path
import kotlinx.serialization.SerializationException

internal class CodexCliStorageImpl(
    internal val directory: Path,
    internal val fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
) : CodexCliStorage {
    private val authPath: Path = Path(directory, CodexAuthFileName)
    private val configPath: Path = Path(directory, CodexConfigFileName)

    /**
     * @return Nullable because Codex CLI may not be signed in; `null` means
     * `auth.json` is absent.
     */
    override suspend fun readAuthOrNull(): CodexAuthJson? {
        val text = authPath.readTextOrNull(fileSystem) ?: return null
        return OpenAiJsonCodec.decodeFromString(CodexAuthJson.serializer(), text)
    }

    /**
     * Reads and classifies every Codex MCP declaration for an explicit import.
     *
     * A declaration is supported only when all of its fields can be preserved
     * by Kodex. Unsupported previews expose field names, never their values.
     */
    override suspend fun readMcpImportCandidates(): List<CodexCliMcpImportCandidate> {
        val text = configPath.readTextOrNull(fileSystem) ?: return emptyList()
        val root = try {
            CodexConfigToml.parseToTomlTable(text)
        } catch (failure: SerializationException) {
            val line = TomlErrorLine.find(failure.message.orEmpty())?.groupValues?.get(1)
            val location = line?.let { " at line $it" }.orEmpty()
            throw IllegalArgumentException("Could not parse ${configPath.name}$location (${failure::class.simpleName}).")
        }
        val declaration = root["mcp_servers"] ?: return emptyList()
        val servers = declaration as? TomlTable
            ?: throw IllegalArgumentException("Field 'mcp_servers' must be a table; found ${declaration.typeName()}.")
        return servers.entries
            .sortedBy(Map.Entry<String, TomlElement>::key)
            .map { (serverName, element) ->
                classifyMcpImportCandidate(serverName, element)
            }
    }

}

/** Creates a read-only Codex CLI storage view over [directory]. */
public fun CodexCliStorage(
    directory: Path,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
): CodexCliStorage = CodexCliStorageImpl(directory, fileSystem)

private fun classifyMcpImportCandidate(
    serverName: String,
    declaration: TomlElement,
): CodexCliMcpImportCandidate {
    val table = declaration as? TomlTable
    if (table == null) {
        return CodexCliMcpImportCandidate.Unsupported(
            serverName = serverName,
            transport = null,
            detail = "The declaration is not a server table; found ${declaration.typeName()}.",
        )
    }
    val hasCommand = "command" in table
    val hasUrl = "url" in table
    val transport = when {
        hasCommand && !hasUrl -> CodexCliMcpTransportKind.Stdio
        hasUrl && !hasCommand -> CodexCliMcpTransportKind.StreamableHttp
        else -> null
    }
    if (transport == null) {
        return CodexCliMcpImportCandidate.Unsupported(
            serverName = serverName,
            transport = null,
            detail = "The declaration must contain exactly one transport field: 'command' or 'url'.",
        )
    }
    val supportedFields = when (transport) {
        CodexCliMcpTransportKind.StreamableHttp -> SupportedHttpMcpImportFields
        CodexCliMcpTransportKind.Stdio -> SupportedStdioMcpImportFields
    }
    val unsupportedFields = (table.keys - supportedFields).sorted()
    if (unsupportedFields.isNotEmpty()) {
        return CodexCliMcpImportCandidate.Unsupported(
            serverName = serverName,
            transport = transport,
            detail = "Unsupported fields: ${unsupportedFields.joinToString()}.",
        )
    }
    val invalidField = table.invalidImportField()
    if (invalidField != null) return CodexCliMcpImportCandidate.Unsupported(serverName, transport, invalidField)

    val configuration = try {
        CodexConfigToml.decodeFromTomlElement(CodexCliMcpServer.serializer(), table)
    } catch (failure: SerializationException) {
        return CodexCliMcpImportCandidate.Unsupported(
            serverName = serverName,
            transport = transport,
            // Decoder text can contain literal values; the structural checks above supply safe field diagnostics.
            detail = "Could not decode '${if (hasCommand) "command" else "url"}' transport (${failure::class.simpleName}).",
        )
    }
    val invalidSupportedFields = when (configuration) {
        is CodexCliMcpServer.StreamableHttp -> when {
            configuration.url.isBlank() -> "Field 'url' must not be blank."
            !configuration.headers.keys.haveValidImportNames() ->
                "Field 'http_headers' must have nonblank names that are unique after trimming."
            else -> null
        }
        is CodexCliMcpServer.Stdio -> when {
            configuration.command.isBlank() -> "Field 'command' must not be blank."
            !configuration.env.keys.haveValidImportNames() ->
                "Field 'env' must have nonblank names that are unique after trimming."
            else -> null
        }
    }
    if (invalidSupportedFields != null) {
        return CodexCliMcpImportCandidate.Unsupported(
            serverName = serverName,
            transport = transport,
            detail = invalidSupportedFields,
        )
    }
    if (configuration is CodexCliMcpServer.StreamableHttp) {
        val oauthTable = table["oauth"] as? TomlTable
        val unsupportedOAuthFields = oauthTable
            ?.keys
            .orEmpty()
            .minus(SupportedOAuthMcpImportFields)
            .sorted()
        if (unsupportedOAuthFields.isNotEmpty()) {
            return CodexCliMcpImportCandidate.Unsupported(
                serverName = serverName,
                transport = transport,
                detail = "Unsupported OAuth fields: ${unsupportedOAuthFields.joinToString()}.",
            )
        }
        if (configuration.auth == CodexCliMcpAuth.ChatGpt) {
            return CodexCliMcpImportCandidate.Unsupported(
                serverName = serverName,
                transport = transport,
                detail = "Unsupported fields: auth.",
            )
        }
    }
    return CodexCliMcpImportCandidate.Supported(
        serverName = serverName,
        configuration = configuration,
    )
}

private fun TomlTable.invalidImportField(): String? {
    fun invalid(field: String, value: TomlElement, expected: String): String =
        "Field '$field' must be $expected; found ${value.typeName()}."

    for ((field, value) in entries) {
        when (field) {
            "command", "cwd", "url", "oauth_resource" ->
                if (!value.isStringLiteral()) return invalid(field, value, "a string")
            "enabled" -> if ((value as? TomlLiteral)?.type != TomlLiteral.Type.Boolean) {
                return invalid(field, value, "a boolean")
            }
            "args", "scopes" -> {
                if (value !is TomlArray) return invalid(field, value, "an array of strings")
                val index = value.indexOfFirst { !it.isStringLiteral() }
                if (index >= 0) return invalid("$field[$index]", value[index], "a string")
            }
            "env", "http_headers" -> {
                if (value !is TomlTable) return invalid(field, value, "a table of strings")
                // Do not echo map keys from authentication/environment data.
                val nonString = value.values.firstOrNull { !it.isStringLiteral() }
                if (nonString != null) return invalid("$field entry", nonString, "a string")
            }
            "auth" -> {
                if (!value.isStringLiteral()) return invalid(field, value, "a string")
                if ((value as TomlLiteral).content !in setOf("oauth", "chatgpt")) {
                    return "Field 'auth' must name a supported authentication mode (oauth or chatgpt)."
                }
            }
            "oauth" -> {
                if (value !is TomlTable) return invalid(field, value, "a table")
                val clientId = value["client_id"]
                if (clientId != null && !clientId.isStringLiteral()) return invalid("oauth.client_id", clientId, "a string")
            }
        }
    }
    return null
}

private fun TomlElement.isStringLiteral(): Boolean = (this as? TomlLiteral)?.type == TomlLiteral.Type.String

private fun TomlElement.typeName(): String = when (this) {
    is TomlTable -> "table"
    is TomlArray -> "array"
    is TomlLiteral -> type.name.lowercase()
    else -> "null"
}

private fun Set<String>.haveValidImportNames(): Boolean =
    all(String::isNotBlank) && map(String::trim).distinct().size == size

private suspend fun Path.readTextOrNull(fileSystem: CoroutineFileSystem): String? {
    if (!fileSystem.exists(this)) return null
    return fileSystem.readString(this)
}

private const val CodexAuthFileName: String = "auth.json"
private const val CodexConfigFileName: String = "config.toml"
private val TomlErrorLine = Regex("""(?i)\bline[ :]+(\d+)\b""")

private val SupportedHttpMcpImportFields: Set<String> =
    setOf(
        "url",
        "http_headers",
        "auth",
        "scopes",
        "oauth",
        "oauth_resource",
        "enabled",
    )
private val SupportedStdioMcpImportFields: Set<String> =
    setOf("command", "args", "env", "cwd", "enabled")
private val SupportedOAuthMcpImportFields: Set<String> = setOf("client_id")

private val CodexConfigToml: Toml = Toml {
    ignoreUnknownKeys = true
}
