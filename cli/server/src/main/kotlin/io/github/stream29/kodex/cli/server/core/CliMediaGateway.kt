package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.FileReadError
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.environment.host.isAbsolutePathForPlatform
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.ktor.http.HttpStatusCode
import kotlin.io.encoding.Base64

public data class CliMediaTarget(public val environmentId: EnvironmentId, public val workingDirectory: String = "~")

public interface CliMediaFiles {
    public suspend fun requireVisible(target: CliMediaTarget): Unit
    /** Returns null if the daemon rejected the size before transferring the bytes. */
    public suspend fun read(target: CliMediaTarget, path: String, maxBytes: Long): ByteArray?
    public suspend fun save(target: CliMediaTarget, homeRelativePath: String, bytes: ByteArray): String
}

internal class CliMediaFailure(
    message: String,
    val status: HttpStatusCode,
    val exitCode: Int = 1,
    val code: String? = null,
) : RuntimeException(message) {
    fun errorCode(): String = code ?: when (status) {
        HttpStatusCode.NotFound -> "not_found"
        HttpStatusCode.ServiceUnavailable -> "unavailable"
        HttpStatusCode.Conflict -> "conflict"
        HttpStatusCode.BadGateway -> "file_access_failed"
        HttpStatusCode.BadRequest -> "invalid_request"
        else -> "internal"
    }

    fun toResult(): CliResult.Text = CliResult.Text(
        body = "${message}\n",
        exitCode = exitCode,
        status = if (exitCode == 2) HttpStatusCode.OK else status,
        resultKind = CliResultKind.Raw,
    )
}

internal suspend fun CliContext.verifyMediaCaller() {
    if (!identity.credential.verify()) rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
}

public class CliMediaGateway(
    private val backend: CliCoreBackend,
    private val files: CliMediaFiles? = null,
) {
    internal suspend fun requireAgent(agentId: AgentId?) {
        if (agentId != null) backend.requireMediaAgent(agentId)
    }

    internal suspend fun requireOutput(target: CliMediaTarget) {
        requireFiles().requireVisible(target)
    }

    public suspend fun target(env: String?, agentId: AgentId?): CliMediaTarget {
        requireAgent(agentId)
        if (env != null) return explicitTarget(env)
        if (agentId != null) {
            val cwd = backend.readAgentCwd(agentId)
                ?: throw CliMediaFailure("Agent ${agentId.value} was not found.", HttpStatusCode.NotFound, code = "agent_not_found")
            val id = EnvironmentId(cwd.environmentId)
            if (onlineEnvironments().none { it.environmentId == id }) {
                throw CliMediaFailure(
                    "The bound environment for Agent ${agentId.value} is offline; specify --env.",
                    HttpStatusCode.ServiceUnavailable,
                    code = "environment_offline",
                )
            }
            return CliMediaTarget(id, cwd.path)
        }
        val online = onlineEnvironments()
        return when (online.size) {
            0 -> throw CliMediaFailure(
                "No online execution environment is available for media files.",
                HttpStatusCode.ServiceUnavailable,
                code = "environment_offline",
            )
            1 -> CliMediaTarget(online.single().environmentId)
            else -> cliUsage("Multiple execution environments are online; specify --env <env_name>.")
        }
    }

    internal suspend fun readText(host: EnvironmentId?, cwd: String?, rawPath: String, maxBytes: Int): String {
        val (source, path) = resolveSource(rawPath) { path ->
            if (host != null) {
                val base = if (isAbsoluteOrHome(path)) "~" else cwd?.takeIf { it.isNotBlank() && '\u0000' !in it }
                    ?: cliUsage("The CLI process cwd is unavailable; specify an absolute path or <env>:<path>.")
                CliMediaTarget(host, base)
            } else {
                if (!isAbsoluteOrHome(path)) cliUsage("Use an absolute path, ~/path or <env>:<path> for --file outside an Agent.")
                val environment = onlineEnvironments().singleOrNull()
                    ?: cliUsage("--file needs exactly one online environment or an explicit <env>:<path>.")
                if (!isAbsoluteOrHome(path, environment.osPlatform)) {
                    cliUsage("The path is not absolute on the selected environment; use ~/path or <env>:<path>.")
                }
                CliMediaTarget(environment.environmentId)
            }
        }
        val bytes = requireFiles().read(source, path, maxBytes.toLong())
            ?: cliUsage("--file exceeds $maxBytes bytes.")
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            cliUsage("--file must contain valid UTF-8 text.")
        }
    }

    private fun isAbsoluteOrHome(path: String, platform: OsPlatform? = null): Boolean =
        path == "~" || path.startsWith("~/") ||
            ((platform == null || platform == OsPlatform.Windows) && path.startsWith("~\\")) ||
            if (platform != null) isAbsolutePathForPlatform(path, platform)
            else path.startsWith('/') || isAbsolutePathForPlatform(path, OsPlatform.Windows)

    private suspend fun resolveSource(
        rawPath: String,
        defaultTarget: suspend (String) -> CliMediaTarget,
    ): Pair<CliMediaTarget, String> {
        val separator = rawPath.indexOf(':')
        val windowsDrive = separator == 1 && (rawPath[0] in 'A'..'Z' || rawPath[0] in 'a'..'z') &&
            (rawPath.getOrNull(2) == '/' || rawPath.getOrNull(2) == '\\')
        val qualified = separator >= 0 && !windowsDrive && rawPath.take(separator).none { it == '/' || it == '\\' }
        val path = if (qualified) rawPath.substring(separator + 1) else rawPath
        if (path.isBlank() || '\u0000' in rawPath) cliUsage("A file path must not be blank or contain NUL.")
        val target = if (qualified) explicitTarget(rawPath.substring(0, separator)) else defaultTarget(path)
        return target to path
    }

    public suspend fun readReference(
        target: CliMediaTarget,
        rawPath: String,
        maxBytes: Long,
        exceededMessage: String = "Reference image exceeds the $maxBytes-byte read limit.",
    ): ByteArray {
        val (source, path) = resolveSource(rawPath) { target }
        return requireFiles().read(source, path, maxBytes)
            ?: cliUsage(exceededMessage)
    }

    public suspend fun save(target: CliMediaTarget, homeRelativePath: String, bytes: ByteArray): String =
        requireFiles().save(target, homeRelativePath, bytes)

    private suspend fun explicitTarget(selector: String): CliMediaTarget {
        if (selector.isBlank()) cliUsage("An environment selector must not be blank.")
        val environment = resolveEnvironmentByName(backend.getEnvironments(), selector)
        if (environment.status != EnvironmentStatus.Online) {
            throw CliMediaFailure(
                "Execution environment '$selector' is offline. Reconnect its daemon or select an online environment.",
                HttpStatusCode.ServiceUnavailable,
                code = "environment_offline",
            )
        }
        return CliMediaTarget(environment.environmentId)
    }

    private suspend fun onlineEnvironments() = backend.getEnvironments().filter { it.status == EnvironmentStatus.Online }

    private fun requireFiles(): CliMediaFiles =
        files ?: throw CliMediaFailure("Daemon file access is unavailable.", HttpStatusCode.ServiceUnavailable)
}

public class DaemonCliMediaFiles(private val hub: EnvironmentChannel) : CliMediaFiles {
    override suspend fun requireVisible(target: CliMediaTarget) {
        hub.inventory.bindEnvironment(originalAgentCaller(), target.environmentId)
            ?: throw CliMediaFailure("Execution environment not found.", HttpStatusCode.NotFound, code = "unknown_environment")
    }

    override suspend fun read(target: CliMediaTarget, path: String, maxBytes: Long): ByteArray? {
        requireVisible(target)
        val file = EnvironmentFileSystem(hub, target.environmentId)
            .readFile(path, maxBytes, target.workingDirectory).requireMediaValue()
        return when (file.outcome) {
            is FileReadOutcome.Completed -> checkNotNull(file.bytes)
            is FileReadOutcome.TooLarge -> null
            is FileReadOutcome.RevisionMismatch -> error("Unconditional CLI media read rejected by daemon.")
        }
    }

    override suspend fun save(target: CliMediaTarget, homeRelativePath: String, bytes: ByteArray): String {
        requireVisible(target)
        val kodexHome = hub.kodexHome(target.environmentId)
            ?: throw CliMediaFailure(
                "The selected execution environment went offline.",
                HttpStatusCode.ServiceUnavailable,
                code = "environment_offline",
            )
        val path = "${kodexHome.trimEnd('/', '\\')}/$homeRelativePath"
        return when (val result = EnvironmentFileSystem(hub, target.environmentId)
            .writeFile(path, bytes, FileWriteCondition.CreateNew, createParents = true).requireMediaValue()) {
            is FileWriteOutcome.Written -> result.stat.canonicalPath
            is FileWriteOutcome.Conflict -> throw CliMediaFailure("Could not create media file: ${result.reason}.", HttpStatusCode.Conflict)
        }
    }

    private fun <T> RemoteExecutionResult<T>.requireMediaValue(): T = when (this) {
        is RemoteExecutionResult.Success -> value
        is RemoteExecutionResult.Failure -> {
            when ((state as? RemoteCallState.FailedToolError)?.code) {
                "PROCESS_FD_PATH_UNSUPPORTED" -> throw CliMediaFailure(
                    "Process file descriptors and process substitution are unsupported. Save the input to a regular file first.",
                    HttpStatusCode.BadRequest, exitCode = 2,
                )
                "NON_REGULAR_FILE_UNSUPPORTED", FileReadError.NotRegular -> throw CliMediaFailure(
                    "Input must be a regular file, not a pipe, device or directory.", HttpStatusCode.BadRequest, exitCode = 2,
                )
            }
            if ((state as? RemoteCallState.FailedNotDispatched)?.reason == NotDispatchedReason.EnvironmentOffline) {
                throw CliMediaFailure(
                    "Execution environment '${environmentId.value}' is offline.",
                    HttpStatusCode.ServiceUnavailable,
                    code = "environment_offline",
                )
            }
            throw CliMediaFailure(agentFacingMessage, HttpStatusCode.BadGateway)
        }
    }
}

internal fun decodeCliMediaBase64(raw: String): ByteArray? {
    var nonWhitespaceCount = 0
    for (ch in raw) {
        if (ch.isWhitespace()) continue
        if (nonWhitespaceCount == MaxMediaPayloadBytes) return null
        nonWhitespaceCount++
    }
    if (nonWhitespaceCount == 0) return null
    val compact: CharSequence = if (nonWhitespaceCount == raw.length) {
        raw
    } else {
        raw.filterNotTo(StringBuilder(nonWhitespaceCount), Char::isWhitespace)
    }
    return try {
        Base64.Default.decode(compact).takeIf { it.isNotEmpty() }
    } catch (_: IllegalArgumentException) {
        null
    }
}
