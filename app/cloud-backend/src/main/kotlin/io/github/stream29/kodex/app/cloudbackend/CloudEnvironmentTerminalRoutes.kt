@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.toBusinessRejected
import io.github.stream29.kodex.rpc.contract.http.BusinessInputRejectionReason
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.terminal.ScriptRunService
import io.github.stream29.kodex.terminal.TerminalReason
import io.github.stream29.kodex.terminal.TerminalRejected

internal fun CloudBusinessRoutes.registerEnvironmentTerminalDomains(
    terminals: ScriptRunService,
    remoteFiles: CloudCliRemoteFileGateway? = null,
) {
    stream(G.listEnvironmentTerminalsFlow) { _, body ->
        terminals.observeList(body.environmentName, body.agentId)
    }
    stream(G.followEnvironmentTerminalOutput) { p, _ -> terminals.follow(p.ref, p.offset) }
    unary(G.killEnvironmentTerminal) { p, _ ->
        withVerifiedAgentCaller {
            withTerminalEffect { daemon { terminals.kill(identity.host, p.ref) } }
        }
    }

    unary(G.spawnEnvironmentTerminal) { _, b ->
        withVerifiedAgentCaller {
            val environmentName = b.environmentName
            if (environmentName != null && (environmentName.isBlank() || '\u0000' in environmentName)) {
                rejectBusinessInput(
                    BusinessInputRejectionReason.InvalidArguments,
                    field = "environmentName",
                    phase = "spawn",
                )
            }
            if (b.cwd.isBlank() || '\u0000' in b.cwd) {
                rejectBusinessInput(
                    BusinessInputRejectionReason.InvalidCwd,
                    field = "cwd",
                    phase = "spawn",
                )
            }
            val shell = b.shell
            if (shell != null && (shell.isBlank() || '\u0000' in shell)) {
                rejectBusinessInput(
                    BusinessInputRejectionReason.InvalidArguments,
                    field = "shell",
                    phase = "spawn",
                )
            }
            val commandText = b.command ?: requireRemoteFiles(remoteFiles)
                .readText(this, checkNotNull(b.commandFile), field = "commandFile")
            if (commandText.isBlank()) {
                rejectBusinessInput(
                    BusinessInputRejectionReason.EmptyInput,
                    field = if (b.commandFile != null) "commandFile" else "command",
                    phase = "spawn",
                )
            }
            withTerminalEffect {
                daemon {
                    terminals.spawn(
                        host = identity.host,
                        body = EnvironmentTerminalSpawnRequest(
                            environmentName = environmentName,
                            command = commandText,
                            name = b.name,
                            cwd = b.cwd,
                            shell = shell,
                            timeoutSeconds = b.timeoutSeconds,
                            maxOutputTokens = b.maxOutputTokens,
                            tty = b.tty,
                            login = b.login,
                            ttlSeconds = b.ttlSeconds,
                            notifyOnExit = b.notifyOnExit,
                        ),
                    )
                }
            }
        }
    }

    unary(G.getEnvironmentTerminalDetails) { p, _ ->
        withVerifiedAgentCaller { terminals.details(p.ref) }
    }

    unary(G.readEnvironmentTerminalOutput) { p, b ->
        withVerifiedAgentCaller { daemon { terminals.read(p.ref, b.offset, b.limit) } }
    }

    unary(G.writeEnvironmentTerminal) { p, b ->
        withVerifiedAgentCaller {
            val charsFile = b.charsFile
            val text = if (charsFile != null) {
                // Review record visibility and running lifecycle before opening any remote file.
                val details = terminals.details(p.ref)
                if (details.lifecycle != TerminalLifecycle.Running) {
                    throw TerminalRejected.Local(
                        TerminalReason.SHELL_STDIN_CLOSED,
                        "Terminal ${p.ref.value} is not running (${details.lifecycle}).",
                    )
                }
                requireRemoteFiles(remoteFiles).readText(this, charsFile, field = "charsFile")
            } else {
                b.chars.orEmpty()
            }
            withTerminalEffect {
                daemon {
                    terminals.write(
                        host = identity.host,
                        ref = p.ref,
                        body = EnvironmentTerminalWriteRequest(
                            chars = text,
                            closeInput = b.closeInput,
                        ),
                    )
                }
            }
        }
    }
}

private suspend inline fun <T> withTerminalEffect(block: () -> T): T = try {
    block()
} catch (rejected: TerminalRejected.Remote) {
    val normalized = rejected.toBusinessRejected()
    val effect = if (rejected.state.sideEffectsPossible) BusinessEffect.Unknown else BusinessEffect.NotApplied
    throw BusinessRejected(normalized.code, effect, message = normalized.message, cause = rejected)
}
