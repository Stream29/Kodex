package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.buffered
import kotlinx.io.writeString

internal class SystemShellClient(
    private val platform: PlatformShellClient,
) : ShellClient, CoroutineScope by platform {
    override fun close() = platform.close()

    override suspend fun start(command: ShellProcessCommand): ProcessSession {
        if (command.command.isBlank()) throw ProcessException("Process command must not be blank.")
        // Preserve legacy command-line and exception contracts while sharing raw startup.
        val executable = command.shell.path.toString().hostExecutable()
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

    override suspend fun launchShellCommand(
        shell: ResolvedShellSpec,
        command: String,
        workingDirectory: Path,
        environment: Map<String, String>,
        tty: Boolean,
        login: Boolean,
    ): ProcessSession {
        val raw = RawProcessCommand(shell.executable.hostExecutable(), shell.args, workingDirectory, environment, tty)
        val plan = ShellKindAdapter(shell.kind).directExecPlan(command, login, shellHostPlatform == ShellHostPlatform.Windows)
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
}

private fun String.hostExecutable(): String =
    if (shellHostPlatform == ShellHostPlatform.Windows) replace('/', '\\') else this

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
