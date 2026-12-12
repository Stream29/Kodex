package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.buffered
import kotlinx.io.writeString

internal class SystemShellClient(
    private val platform: PlatformShellClient,
    private val handshakeTimeoutMillis: Long = 30_000,
) : ShellClient, CoroutineScope by platform {
    override fun close() = platform.close()

    override suspend fun start(command: ShellProcessCommand): ProcessSession {
        if (command.command.isBlank()) throw ProcessException("Process command must not be blank.")
        // Preserve legacy command-line and exception contracts while sharing raw startup.
        val shell = command.shell.toResolvedSpec(command.login)
        val executable = if (shellHostPlatform == ShellHostPlatform.Windows) {
            shell.baseExecutable.replace('/', '\\')
        } else shell.baseExecutable
        return platform.start(
            RawProcessCommand(executable, command.shell.type.argumentsBeforeCommand(command.login) + command.command,
                command.workingDirectory, command.environment, command.tty),
        )
    }

    override suspend fun start(command: RawProcessCommand): ProcessSession = try {
        platform.start(command)
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: ProcessException) {
        throw failure
    } catch (failure: Exception) {
        throw ProcessException("Failed to start ${command.executable} in ${command.workingDirectory}.", failure)
    }

    override suspend fun openStream(
        shell: ResolvedShellSpec,
        workingDirectory: Path,
        environment: Map<String, String>,
        tty: Boolean,
    ): ProcessSession {
        val session = startStream(shell, workingDirectory, environment, tty, null)
        try {
            session.awaitReady()
            return session
        } catch (failure: ProcessException) {
            val diagnostics = session.stdout.read().renderedBytes().decodeToString()
            if (diagnostics.isEmpty()) throw failure
            throw ProcessException("${failure.message}\n$diagnostics", failure)
        } catch (failure: Throwable) {
            session.close()
            throw failure
        }
    }

    override suspend fun launchShellCommand(
        shell: ResolvedShellSpec,
        command: String,
        workingDirectory: Path,
        environment: Map<String, String>,
        tty: Boolean,
    ): ProcessSession {
        if (shell.hops.isNotEmpty()) return startStream(shell, workingDirectory, environment, tty, command)
        val raw = RawProcessCommand(shell.baseExecutable.hostExecutable(), shell.baseArgs, workingDirectory,
            mergedShellEnvironment(shell.baseEnv, environment), tty)
        val plan = ShellKindAdapter(shell.kind).directExecPlan(command, shell.baseLogin == true, shellHostPlatform == ShellHostPlatform.Windows)
        return when (plan) {
            is DirectExecPlan.Arguments -> start(raw.copy(argv = raw.argv + plan.argv))
            is DirectExecPlan.Script -> {
                val script = createShellScript(plan.extension, plan.contents)
                try {
                    start(raw.copy(argv = raw.argv + plan.arguments(script.toString()))).also { session ->
                        session.scope.coroutineContext[Job]!!.invokeOnCompletion { deleteShellScript(script) }
                    }
                } catch (failure: Throwable) {
                    try {
                        deleteShellScript(script)
                    } catch (cleanup: Exception) {
                        failure.addSuppressed(cleanup)
                    }
                    throw failure
                }
            }
        }
    }

    private suspend fun startStream(
        shell: ResolvedShellSpec,
        workingDirectory: Path,
        environment: Map<String, String>,
        tty: Boolean,
        command: String?,
    ): ProcessSession {
        val markers = ShellMarkers()
        val raw = RawProcessCommand(
            shell.baseExecutable.hostExecutable(),
            shell.baseArgs + ShellKindAdapter(shell.baseKind).openStreamArgs(shell.baseLogin == true),
            workingDirectory, mergedShellEnvironment(shell.baseEnv, environment), tty,
        )
        val process = try {
            platform.start(raw, markers)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: ProcessException) {
            throw failure
        } catch (failure: Exception) {
            throw ProcessException("Failed to open shell stream with ${shell.baseExecutable}.", failure)
        }
        val ready = CompletableDeferred<Unit>()
        val exit = CompletableDeferred<Int>()
        // A sibling observes exit so process completion never has to wait for itself.
        val startup = launch {
            try {
                val protocol = ShellStreamProtocol(process, markers, handshakeTimeoutMillis)
                protocol.open(shell, release = command == null)
                if (command != null) protocol.execute(shell.kind, command)
                ready.complete(Unit)
                exit.complete(process.exitCode.await())
            } catch (failure: CancellationException) {
                ready.completeExceptionally(failure)
                exit.completeExceptionally(failure)
                throw failure
            } catch (failure: Exception) {
                if (ready.isCompleted) {
                    exit.completeExceptionally(failure)
                } else {
                    process.close()
                    val code = try {
                        process.exitCode.await()
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        1
                    }
                    ready.completeExceptionally(failure)
                    exit.complete(if (code == 0) 1 else code)
                }
            }
        }
        startup.invokeOnCompletion { cause ->
            if (cause != null) {
                ready.completeExceptionally(cause)
                exit.completeExceptionally(cause)
            }
        }
        return StartingShellSession(process, ready, exit)
    }
}

private fun String.hostExecutable(): String =
    if (shellHostPlatform == ShellHostPlatform.Windows) replace('/', '\\') else this

private fun mergedShellEnvironment(base: Map<String, String>, overrides: Map<String, String>): Map<String, String> {
    if (shellHostPlatform != ShellHostPlatform.Windows) return base + overrides
    val values = (base.entries + overrides.entries).associateBy { it.key.lowercase() }
    return values.values.associate { it.key to it.value }
}

internal expect fun createPrivateShellDirectory(): Path

private fun createShellScript(extension: String, contents: String): Path {
    val directory = createPrivateShellDirectory()
    val script = Path(directory, "command$extension")
    try {
        SystemFileSystem.sink(script).buffered().use { it.writeString(contents) }
        return script
    } catch (failure: Throwable) {
        try {
            deleteShellScript(script)
        } catch (cleanup: Exception) {
            failure.addSuppressed(cleanup)
        }
        throw failure
    }
}

private fun deleteShellScript(script: Path) {
    try {
        SystemFileSystem.delete(script, mustExist = false)
    } finally {
        SystemFileSystem.delete(checkNotNull(script.parent), mustExist = false)
    }
}
