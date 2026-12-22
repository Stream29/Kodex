package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi
import io.github.stream29.kodex.utils.osenvironment.windowsProcessPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString

internal class SystemShellClient(
    private val platform: PlatformShellClient,
) : ShellClient, CoroutineScope by platform {
    override fun close() = platform.close()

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
        requireOutputAck: Boolean,
    ): ProcessSession {
        platform.requireOpen()
        if (command.isBlank()) throw ProcessException("Process command must not be blank.")
        require('\u0000' !in command) { "Shell command must not contain NUL." }
        val raw = RawProcessCommand(
            shell.executable.hostExecutable(),
            shell.args,
            workingDirectory,
            environment,
            tty,
            requireOutputAck,
        )
        val plan = ShellKindAdapter(shell.kind).directExecPlan(command, login, shellHostPlatform == ShellHostPlatform.Windows)
        return when (plan) {
            is DirectExecPlan.Arguments -> start(raw.copy(argv = raw.argv + plan.argv))
            is DirectExecPlan.Script -> {
                var script: Path? = null
                try {
                    val created = withContext(shellIoDispatcher) {
                        createShellScript(plan.extension, plan.contents).also { script = it }
                    }
                    start(raw.copy(argv = raw.argv + plan.arguments(created.toString()))).also { session ->
                        session.scope.coroutineContext[Job]!!.invokeOnCompletion {
                            runCatching { deleteShellScript(created) }
                        }
                    }
                } catch (failure: Throwable) {
                    script?.let { created ->
                        withContext(NonCancellable + shellIoDispatcher) {
                            try {
                                deleteShellScript(created)
                            } catch (cleanup: Exception) {
                                failure.addSuppressed(cleanup)
                            }
                        }
                    }
                    throw failure
                }
            }
        }
    }
}

@OptIn(WindowsProcessEncodingApi::class)
private fun String.hostExecutable(): String =
    if (shellHostPlatform == ShellHostPlatform.Windows) windowsProcessPath() else this

internal expect fun createPrivateShellDirectory(): Path

private fun createShellScript(extension: String, contents: String): Path {
    val directory = try {
        createPrivateShellDirectory()
    } catch (failure: ProcessException) {
        throw failure
    } catch (failure: Exception) {
        throw ProcessException("Failed to create private shell script directory.", failure)
    }
    val script = Path(directory, "command$extension")
    try {
        SystemFileSystem.sink(script).buffered().use { it.writeString(contents) }
        return script
    } catch (failure: Throwable) {
        val wrapped = if (failure is Exception && failure !is CancellationException && failure !is ProcessException) {
            ProcessException("Failed to write temporary shell script.", failure)
        } else {
            failure
        }
        try {
            deleteShellScript(script)
        } catch (cleanup: Exception) {
            wrapped.addSuppressed(cleanup)
        }
        throw wrapped
    }
}

private fun deleteShellScript(script: Path) {
    try {
        SystemFileSystem.delete(script, mustExist = false)
    } finally {
        SystemFileSystem.delete(checkNotNull(script.parent), mustExist = false)
    }
}
