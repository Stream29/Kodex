package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.EnvironmentConnectionHub
import io.github.stream29.kodex.app.cloudbackend.RemoteEnvironmentExecutionGateway
import io.github.stream29.kodex.app.cloudbackend.RemoteExecutionResult
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.ktor.http.HttpStatusCode
import kotlin.io.encoding.Base64

internal data class CliMediaTarget(val environmentId: EnvironmentId, val workingDirectory: String = "~")

internal interface CliMediaFiles {
    /** Returns null if the daemon rejected the size before transferring the bytes. */
    suspend fun read(target: CliMediaTarget, path: String, maxBytes: Long): ByteArray?
    suspend fun save(target: CliMediaTarget, homeRelativePath: String, bytes: ByteArray): String
}

internal class CliMediaFailure(message: String, val status: HttpStatusCode) : RuntimeException(message) {
    fun toResult(): CliResult.Text = CliResult.Text("${message}\n", exitCode = 1, status = status)
}

internal class CliMediaGateway(
    private val backend: CliCoreBackend,
    private val files: CliMediaFiles? = null,
) {
    suspend fun target(env: String?, agentId: AgentId?): CliMediaTarget {
        if (env != null) return explicitTarget(env)
        if (agentId != null) {
            val cwd = backend.readAgentCwd(agentId)
                ?: throw CliMediaFailure("Agent ${agentId.value} was not found.", HttpStatusCode.NotFound)
            val id = EnvironmentId(cwd.environmentId)
            if (onlineEnvironments().none { it.environmentId == id }) {
                throw CliMediaFailure("The bound environment for Agent ${agentId.value} is offline; specify --env.", HttpStatusCode.ServiceUnavailable)
            }
            return CliMediaTarget(id, cwd.path)
        }
        val online = onlineEnvironments()
        return when (online.size) {
            0 -> throw CliMediaFailure("No online execution environment is available for media files.", HttpStatusCode.ServiceUnavailable)
            1 -> CliMediaTarget(online.single().environmentId)
            else -> cliUsage("Multiple execution environments are online; specify --env <name|id>.")
        }
    }

    suspend fun readReference(target: CliMediaTarget, rawPath: String, maxBytes: Long): ByteArray {
        val separator = rawPath.indexOf(':')
        val windowsDrive = separator == 1 && (rawPath[0] in 'A'..'Z' || rawPath[0] in 'a'..'z') &&
            (rawPath.getOrNull(2) == '/' || rawPath.getOrNull(2) == '\\')
        val qualified = separator >= 0 && !windowsDrive && rawPath.take(separator).none { it == '/' || it == '\\' }
        val (source, path) = if (qualified) {
            explicitTarget(rawPath.substring(0, separator)) to rawPath.substring(separator + 1)
        } else target to rawPath
        if (path.isBlank()) cliUsage("A reference image path must not be blank.")
        return requireFiles().read(source, path, maxBytes)
            ?: cliUsage("Reference images exceed the combined $MaxMediaPayloadBytes-byte limit.")
    }

    suspend fun save(target: CliMediaTarget, homeRelativePath: String, bytes: ByteArray): String =
        requireFiles().save(target, homeRelativePath, bytes)

    private suspend fun explicitTarget(selector: String): CliMediaTarget {
        val name = selector.trim()
        if (name.isEmpty()) cliUsage("An environment selector must not be blank.")
        return try {
            CliMediaTarget(matchEnvironmentSelector(onlineEnvironments(), name).environmentId)
        } catch (failure: CliOperationRejected) {
            throw CliMediaFailure(failure.diagnostic, HttpStatusCode.ServiceUnavailable)
        }
    }

    private suspend fun onlineEnvironments() = backend.getEnvironments().filter { it.status == EnvironmentStatus.Online }

    private fun requireFiles(): CliMediaFiles =
        files ?: throw CliMediaFailure("Daemon media file access is unavailable.", HttpStatusCode.ServiceUnavailable)
}

internal class DaemonCliMediaFiles(private val hub: EnvironmentConnectionHub) : CliMediaFiles {
    override suspend fun read(target: CliMediaTarget, path: String, maxBytes: Long): ByteArray? {
        val file = RemoteEnvironmentExecutionGateway(hub, target.environmentId)
            .readFileBytes(path, maxBytes, target.workingDirectory).requireMediaValue()
        return when (file.outcome) {
            is FileReadOutcome.Completed -> checkNotNull(file.bytes)
            is FileReadOutcome.TooLarge -> null
            is FileReadOutcome.RevisionMismatch -> error("Unconditional CLI media read rejected by daemon.")
        }
    }

    override suspend fun save(target: CliMediaTarget, homeRelativePath: String, bytes: ByteArray): String {
        val kodexHome = synchronized(hub.stateLock) {
            hub.liveSessions[target.environmentId]?.takeIf { !it.closed }?.kodexHome
        } ?: throw CliMediaFailure("The selected execution environment went offline.", HttpStatusCode.ServiceUnavailable)
        val path = "${kodexHome.trimEnd('/', '\\')}/$homeRelativePath"
        return when (val result = RemoteEnvironmentExecutionGateway(hub, target.environmentId)
            .writeFileBytes(path, bytes, FileWriteCondition.CreateNew, createParents = true).requireMediaValue()) {
            is FileWriteOutcome.Written -> result.stat.canonicalPath
            is FileWriteOutcome.Conflict -> throw CliMediaFailure("Could not create media file: ${result.reason}.", HttpStatusCode.Conflict)
        }
    }

    private fun <T> RemoteExecutionResult<T>.requireMediaValue(): T = when (this) {
        is RemoteExecutionResult.Success -> value
        is RemoteExecutionResult.Failure -> throw CliMediaFailure(agentFacingMessage, HttpStatusCode.BadGateway)
    }
}

internal fun decodeCliMediaBase64(raw: String): ByteArray? {
    val maxEncodedLength = (MaxMediaPayloadBytes + 2) / 3 * 4
    val compact = buildString {
        for (ch in raw) {
            if (ch.isWhitespace()) continue
            if (length == maxEncodedLength) return null
            append(ch)
        }
    }
    return try {
        Base64.Default.decode(compact).takeIf { it.isNotEmpty() && it.size <= MaxMediaPayloadBytes }
    } catch (_: IllegalArgumentException) {
        null
    }
}
