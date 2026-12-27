@file:OptIn(
    io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class,
    io.github.stream29.kodex.utils.shellclient.ManagedShellSessionApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi
import io.github.stream29.kodex.utils.osenvironment.windowsProcessPath
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessHandle
import io.github.stream29.kodex.utils.processclient.ProcessSession as RawProcessSession
import io.github.stream29.kodex.utils.processclient.ProcessStartObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference

internal class SystemShellClient(
    private val platform: PlatformShellClient,
) : HostShellClient, CoroutineScope by platform {
    override fun close() = platform.close()

    override suspend fun start(command: RawProcessCommand): ProcessSession = startOnPlatform(command)

    override suspend fun launchShellPipes(
        shell: ResolvedShellSpec,
        command: String,
        workingDirectory: Path,
        login: Boolean,
    ): RawProcessSession {
        require(command.isNotBlank()) { "Shell command must not be blank." }
        require('\u0000' !in command) { "Shell command must not contain NUL." }
        val base = RawProcessCommand(shell.executable.hostExecutable(), shell.args, workingDirectory)
        val (prefix, operand) = prepareInlineInvocation(base, inlineShellParts(shell, command, login))
        return platform.startPipes(prefix, operand)
    }

    private suspend fun startOnPlatform(
        command: RawProcessCommand,
        operand: String? = null,
        sessionParent: CoroutineScope = platform,
        scriptObservation: ShellScriptObservation? = null,
    ): ProcessSession = try {
        platform.start(command, operand, sessionParent, scriptObservation)
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: ProcessException) {
        throw failure
    } catch (failure: Exception) {
        throw ProcessException("Failed to start ${command.executable} in ${command.workingDirectory}.", failure)
    }

    private fun prepareInlineInvocation(
        base: RawProcessCommand,
        parts: ShellCommandParts,
    ): Pair<RawProcessCommand, String> =
        base.copy(argv = base.argv + parts.flags) to encodeShellOperand(
            value = parts.operand,
            isScript = false,
            isWindowsCmdTail = parts.usesWindowsCmdTail,
        )

    override suspend fun launchShellCommand(
        shell: ResolvedShellSpec,
        command: String,
        workingDirectory: Path,
        environment: Map<String, String>,
        tty: Boolean,
        login: Boolean,
        requireOutputAck: Boolean,
        interactiveOutput: Boolean,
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
            interactiveOutput,
        )
        val windows = shellHostPlatform == ShellHostPlatform.Windows
        val plan = ShellKindAdapter(shell.kind).executionPlan(
            command = command,
            login = login,
            windows = windows,
            usesWindowsCmdTail = isPlainWindowsCmd(shell, windows),
        )
        return when (plan) {
            is ShellExecutionPlan.Inline -> {
                val (prefix, operand) = prepareInlineInvocation(raw, plan.parts)
                startOnPlatform(prefix, operand)
            }
            is ShellExecutionPlan.Script -> {
                val parentJob = platform.coroutineContext.job
                val outerJob = ShellOwner(parentJob)
                val outerScope = CoroutineScope(platform.coroutineContext + outerJob)
                val handoff = CompletableDeferred<Unit>()
                val observation = ShellScriptObservation(handoff)
                val scriptRef = AtomicReference<CreatedShellScript?>(null)
                val innerSessionRef = AtomicReference<ProcessSession?>(null)
                val startFailureRef = AtomicReference<Throwable?>(null)
                val deliveredRef = AtomicBoolean(false)

                try {
                    outerScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            handoff.await()
                            innerSessionRef.load()?.scope?.coroutineContext?.job?.join()
                        } finally {
                            withContext(NonCancellable) {
                                handoff.await()
                                val inner = innerSessionRef.load()
                                val innerJob = inner?.scope?.coroutineContext?.job
                                innerJob?.join()
                                val created = scriptRef.load()
                                val primary = startFailureRef.load()
                                val delivered = deliveredRef.load()
                                try {
                                    if (created != null || observation.snapshotFailures().isNotEmpty() || observation.mayStillRun) {
                                        withContext(shellIoDispatcher) {
                                            finalizeScriptCleanup(
                                                script = created,
                                                observation = observation,
                                                phase = if (delivered) "lifecycle" else "start",
                                                primary = primary,
                                            )
                                        }
                                    }
                                } finally {
                                    if (innerJob != null && innerJob.isCancelled) {
                                        @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
                                        outerJob.cancel(innerJob.getCancellationException())
                                    } else if (!delivered) {
                                        outerJob.cancel()
                                    } else {
                                        outerJob.complete()
                                    }
                                }
                            }
                        }
                    }
                } catch (registrationFailure: Throwable) {
                    outerJob.cancel()
                    throw registrationFailure
                }

                try {
                    outerJob.ensureActive()
                    currentCoroutineContext().ensureActive()
                    platform.requireOpen()
                    val created = withContext(shellIoDispatcher) {
                        createShellScript(plan.extension, plan.contents).also { scriptRef.store(it) }
                    }
                    val inner = startOnPlatform(
                        command = raw.copy(argv = raw.argv + plan.flags),
                        operand = encodeShellOperand(
                            value = created.script.toString(),
                            isScript = true,
                            isWindowsCmdTail = plan.usesWindowsCmdTail,
                        ),
                        sessionParent = outerScope,
                        scriptObservation = observation,
                    )
                    innerSessionRef.store(inner)
                    val wrapper = if (inner is ManagedShellSession) {
                        ManagedScriptSession(inner, outerScope)
                    } else {
                        ScriptProcessSession(inner, outerScope)
                    }
                    currentCoroutineContext().ensureActive()
                    parentJob.ensureActive()
                    outerJob.ensureActive()
                    (inner as? NativeManagedProcessHandle)?.checkDeliverable()?.let {
                        throw it.reason ?: CancellationException("Shell script cancelled before delivery.")
                    }
                    deliveredRef.store(true)
                    handoff.complete(Unit)
                    wrapper
                } catch (failure: Throwable) {
                    startFailureRef.store(failure)
                    (innerSessionRef.load() as? NativeManagedProcessHandle)?.claimTermination()
                    outerJob.cancel(failure as? CancellationException)
                    handoff.complete(Unit)
                    withContext(NonCancellable) {
                        outerJob.join()
                    }
                    throw failure
                }
            }
        }
    }
}

internal class ShellScriptObservation(val handoff: kotlinx.coroutines.Deferred<Unit>) {
    // 0 = not started, 1 = may still run, 2 = exit confirmed (sticky)
    private val runState = AtomicInt(0)
    private val pipeObservation = AtomicReference<ProcessStartObservation?>(null)
    private val shellFailures = AtomicReference<List<Pair<String, Throwable>>>(emptyList())

    fun attachPipeObservation(observation: ProcessStartObservation) {
        pipeObservation.compareAndSet(null, observation)
    }

    fun markMayStillRun() {
        while (true) {
            val current = runState.load()
            if (current != 0) return
            if (runState.compareAndSet(0, 1)) return
        }
    }

    fun confirmExited() {
        runState.store(2)
    }

    fun recordFailure(step: String, failure: Throwable) {
        while (true) {
            val current = shellFailures.load()
            if (current.any { it.second === failure }) return
            val updated = ArrayList<Pair<String, Throwable>>(current.size + 1)
            updated.addAll(current)
            updated.add(step to failure)
            if (shellFailures.compareAndSet(current, updated)) return
        }
    }

    val isPipePath: Boolean get() = pipeObservation.load() != null

    val mayStillRun: Boolean
        get() {
            val pipe = pipeObservation.load()
            if (pipe != null) return pipe.mayStillRun && runState.load() != 2
            return runState.load() == 1
        }

    fun snapshotFailures(): List<Pair<String, Throwable>> {
        val merged = mutableListOf<Pair<String, Throwable>>()
        val seen = mutableListOf<Throwable>()
        fun addAll(items: List<Pair<String, Throwable>>) {
            for (item in items) {
                if (seen.none { it === item.second }) {
                    seen += item.second
                    merged += item
                }
            }
        }
        pipeObservation.load()?.let { addAll(it.failures) }
        addAll(shellFailures.load())
        return merged
    }
}

private data class CreatedShellScript(
    val directory: Path,
    val script: Path,
)

private class ScriptProcessSession(
    delegate: ProcessSession,
    override val scope: CoroutineScope,
) : ProcessSession by delegate

private class ManagedScriptSession(
    private val inner: ManagedShellSession,
    override val scope: CoroutineScope,
) : ManagedShellSession by inner {
    override suspend fun awaitRelease() {
        scope.coroutineContext.job.join()
        inner.awaitRelease()
    }
}

private class ShellScriptFailureRecord(message: String) : RuntimeException(message)

@OptIn(WindowsProcessEncodingApi::class)
private fun String.hostExecutable(): String =
    if (shellHostPlatform == ShellHostPlatform.Windows) windowsProcessPath() else this

internal expect fun createPrivateShellDirectory(): Path

private suspend fun createShellScript(extension: String, contents: String): CreatedShellScript {
    val directory = try {
        createPrivateShellDirectory()
    } catch (failure: ProcessException) {
        throw failure
    } catch (failure: Exception) {
        throw ProcessException("Failed to create private shell script directory.", failure)
    }
    val created = CreatedShellScript(directory, Path(directory, "command$extension"))
    try {
        SystemFileSystem.sink(created.script).buffered().use { it.writeString(contents) }
        return created
    } catch (failure: Throwable) {
        val isNewWrapper = failure is Exception && failure !is CancellationException && failure !is ProcessException
        val wrapped = if (isNewWrapper) {
            ProcessException("Failed to write temporary shell script.", failure)
        } else {
            failure
        }
        withContext(NonCancellable) {
            withContext(shellIoDispatcher) {
                val deleteFailures = mutableListOf<Pair<String, Throwable>>()
                deleteShellScript(created, deleteFailures)
                if (deleteFailures.isNotEmpty()) {
                    if (isNewWrapper) {
                        for ((_, error) in deleteFailures) wrapped.addSuppressed(error)
                    } else {
                        emitScriptDiagnostic(
                            script = created.script,
                            phase = "write",
                            mayStillRun = false,
                            primary = wrapped,
                            reasons = deleteFailures.map { (step, error) ->
                                step to isolatedReason(step, error, exclusive = true)
                            },
                            missingReceipt = null,
                        )
                    }
                }
            }
        }
        throw wrapped
    }
}

private fun deleteShellScript(created: CreatedShellScript, failures: MutableList<Pair<String, Throwable>>) {
    try {
        SystemFileSystem.delete(created.script, mustExist = false)
    } catch (failure: Throwable) {
        failures += "script.deleteFile" to failure
    }
    try {
        SystemFileSystem.delete(created.directory, mustExist = false)
    } catch (failure: Throwable) {
        failures += "script.deleteDirectory" to failure
    }
}

private fun finalizeScriptCleanup(
    script: CreatedShellScript?,
    observation: ShellScriptObservation,
    phase: String,
    primary: Throwable?,
) {
    val mayStillRun = observation.mayStillRun
    val observationFailures = observation.snapshotFailures()
    val deleteFailures = mutableListOf<Pair<String, Throwable>>()
    if (script != null && !mayStillRun) {
        deleteShellScript(script, deleteFailures)
    }

    val reasons = mutableListOf<Pair<String, Throwable>>()
    val seen = mutableListOf<Throwable>()
    for ((step, error) in observationFailures) {
        if (!mayStillRun && error === primary) continue
        if (seen.any { it === error }) continue
        seen += error
        reasons += step to isolatedReason(step, error, exclusive = false)
    }
    for ((step, error) in deleteFailures) {
        if (seen.any { it === error }) continue
        seen += error
        reasons += step to isolatedReason(step, error, exclusive = true)
    }
    if (mayStillRun && reasons.isEmpty() && primary != null) {
        reasons += "primary" to isolatedReason("primary", primary, exclusive = false)
    }
    val missingReceipt = if (mayStillRun && reasons.isEmpty()) {
        val kind = if (observation.isPipePath) "pipe" else "pty"
        "exit confirmation receipt missing from $kind watcher or rollback (no timeout assumed)"
    } else {
        null
    }
    if (!mayStillRun && reasons.isEmpty()) return

    emitScriptDiagnostic(
        script = script?.script,
        phase = phase,
        mayStillRun = mayStillRun,
        primary = primary,
        reasons = reasons,
        missingReceipt = missingReceipt,
    )
}

private fun isolatedReason(step: String, failure: Throwable, exclusive: Boolean): Throwable {
    if (exclusive && failure !is CancellationException) return failure
    val typeName = failure::class.simpleName ?: "Throwable"
    val detail = failure.message?.let { ": $it" }.orEmpty()
    return ShellScriptFailureRecord("[$step] $typeName$detail")
}

private fun emitScriptDiagnostic(
    script: Path?,
    phase: String,
    mayStillRun: Boolean,
    primary: Throwable?,
    reasons: List<Pair<String, Throwable>>,
    missingReceipt: String?,
) {
    val decision = if (mayStillRun) {
        "retained (root exit unconfirmed)"
    } else {
        "deletion allowed (not started or root exit confirmed)"
    }
    val summary = buildString {
        append("Shell script cleanup diagnostic")
        append(" script=").append(script ?: "<none>")
        append(" phase=").append(phase)
        append(" mayStillRun=").append(mayStillRun)
        append(" decision=").append(decision)
        if (primary != null) {
            append(" primary=").append(primary::class.simpleName ?: "Throwable")
            primary.message?.let { append(": ").append(it) }
        }
        if (missingReceipt != null) {
            append(" missingReceipt=").append(missingReceipt)
        }
        if (reasons.isNotEmpty()) {
            append(" steps=").append(reasons.joinToString(",") { it.first })
        }
    }
    val firstCause = reasons.firstOrNull()?.second
    val diagnostic = IllegalStateException(summary, firstCause)
    for (index in 1 until reasons.size) {
        diagnostic.addSuppressed(reasons[index].second)
    }
    try {
        diagnostic.printStackTrace()
    } catch (_: Throwable) {
        // Isolate diagnostic printing failure; never fail the host or mask the primary error.
    }
}
