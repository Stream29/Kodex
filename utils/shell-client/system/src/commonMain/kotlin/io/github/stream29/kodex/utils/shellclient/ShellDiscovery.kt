package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.github.stream29.kodex.utils.processclient.NativeManagedProcessSession
import io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessException as RawProcessException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal expect val shellIoDispatcher: CoroutineDispatcher

internal expect fun executableRealPath(path: String): String?

public actual suspend fun resolveDefaultHostCommandShell(): ResolvedShellSpec =
    withContext(shellIoDispatcher) {
        BuiltInShellProbe(
            platform = shellHostPlatform,
            environment = ::environmentVariable,
            realPath = ::executableRealPath,
        ).resolveDefaultCommandShell()
    }

@OptIn(NativeProcessAdapterApi::class, ExperimentalAtomicApi::class)
public actual suspend fun discoverHostShells(): HostShellDiscovery = coroutineScope {
    ProcessClient().use { client ->
        BuiltInShellProbe(shellHostPlatform, ::environmentVariable, ::executableRealPath) { argv ->
            val process = try {
                client.start(ProcessCommand(argv.first(), argv.drop(1)))
            } catch (failure: RawProcessException) {
                throw ProcessException(failure.message ?: "Failed to start ${argv.first()}.", failure)
            }
            try {
                runCatching { process.stdin.close() }
                coroutineScope {
                    val stderrFailure = AtomicReference<Throwable?>(null)
                    val stderrDrain = launch {
                        val discard = Buffer()
                        try {
                            while (process.stderr.readAtMostTo(discard, ShellProbeChunkSize) >= 0L) {
                                discard.clear()
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            stderrFailure.compareAndSet(null, failure)
                        }
                    }
                    try {
                        val output = Buffer()
                        val chunk = Buffer()
                        while (true) {
                            val count = process.stdout.readAtMostTo(chunk, ShellProbeChunkSize)
                            if (count < 0L) break
                            if (count > 0L && output.size < ShellProbeMaxOutputBytes) {
                                val take = minOf(count, ShellProbeMaxOutputBytes - output.size)
                                output.write(chunk, take)
                            }
                            chunk.clear()
                        }
                        stderrDrain.join()
                        val code = process.exitCode.await()
                        if (stderrFailure.load() == null && process is NativeManagedProcessSession) {
                            val callerJob = currentCoroutineContext()[Job]
                            process.requestNaturalRelease { callerJob?.isActive != false }
                            // Wait for natural sealing/reap before finally calls closeAndJoin() (which claims Terminate).
                            process.awaitRelease().getOrThrow()
                            process.checkDeliverable()?.let {
                                throw it.reason ?: ProcessException("Shell probe terminated before release.")
                            }
                        }
                        ProbeResult(
                            code = code,
                            stdout = output.readByteArray().decodeToString(),
                        )
                    } catch (failure: IOException) {
                        throw ProcessException(failure.message ?: "Failed reading probe output from ${argv.first()}.", failure)
                    } finally {
                        stderrDrain.cancel()
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    runCatching { process.closeAndJoin() }
                }
            }
        }.discover()
    }
}

private const val ShellProbeChunkSize: Long = 8_192L
private const val ShellProbeMaxOutputBytes: Long = 64L * 1024L

internal data class ProbeResult(val code: Int, val stdout: String)

internal class BuiltInShellProbe(
    private val platform: ShellHostPlatform,
    private val environment: (String) -> String?,
    private val realPath: (String) -> String?,
    private val run: suspend (List<String>) -> ProbeResult = {
        error("Synchronous shell resolution must not spawn subprocesses.")
    },
) {
    private val windows = platform == ShellHostPlatform.Windows
    private val specs = listOf(
        Probe(ShellKind.Sh, "sh", listOf("-c", "printf ok")),
        Probe(ShellKind.Bash, "bash", listOf("--version")),
        Probe(ShellKind.Zsh, "zsh", listOf("--version")),
        Probe(ShellKind.Fish, "fish", listOf("--version")),
        Probe(ShellKind.Nushell, "nu", listOf("--version")),
        Probe(ShellKind.PowerShell, "powershell", listOf("-NoLogo", "-NoProfile", "-Command", "\$PSVersionTable.PSVersion.ToString()"),
            names = if (windows) listOf("pwsh", "powershell") else listOf("pwsh")),
        Probe(ShellKind.Cmd, "cmd", listOf("/d", "/s", "/c", "ver")),
        Probe(ShellKind.Python, "python", listOf("-c", "import sys; print('%d.%d.%d' % sys.version_info[:3])"),
            names = listOf("python3", "python")),
        Probe(ShellKind.Node, "node", listOf("--version"), names = listOf("node", "nodejs")),
    ).filter { windows || it.kind != ShellKind.Cmd }

    fun resolveDefaultCommandShell(): ResolvedShellSpec {
        val anchor = hostAnchor()
        val anchorProbe = anchorProbeFor(anchor)
        val path = initialPathDirectories()
        val fallbackOrder = defaultCommandShellOrder()
        if (!windows && anchor != null && anchorProbe != null && anchorProbe.kind in fallbackOrder &&
            canonicalExecutable(anchor) != null
        ) {
            return ResolvedShellSpec(anchorProbe.name, anchorProbe.kind, anchor)
        }
        for (kind in fallbackOrder) {
            val spec = specs.first { it.kind == kind }
            val candidate = resolvedCandidates(spec, anchor?.takeIf { spec == anchorProbe }, path).firstOrNull()
            if (candidate != null) {
                return ResolvedShellSpec(spec.name, spec.kind, candidate.executable, candidate.arguments)
            }
        }
        return if (windows) ResolvedShellSpec("cmd", ShellKind.Cmd, "cmd.exe")
        else ResolvedShellSpec("sh", ShellKind.Sh, "/bin/sh")
    }

    suspend fun discover(): HostShellDiscovery = coroutineScope {
        val anchor = hostAnchor()
        val anchorProbe = anchorProbeFor(anchor)
        val path = initialPathDirectories()
        if (!windows) {
            val loginShell = anchor?.takeIf {
                anchorProbe != null && anchorProbe.kind != ShellKind.Python &&
                    anchorProbe.kind != ShellKind.Node && realPath(it) != null
            }
                ?: (if (platform == ShellHostPlatform.Macos) listOf("/bin/zsh", "/bin/bash", "/bin/sh")
                    else listOf("/bin/bash", "/bin/zsh", "/bin/sh")).firstOrNull { realPath(it) != null }
            if (loginShell != null) {
                val printPath = when (binaryName(loginShell)) {
                    "fish" -> """printf '\n_KODEX_PATH=%s\n' (string join : ${'$'}PATH)"""
                    "nu" -> """print $"\n_KODEX_PATH=(${'$'}env.PATH | str join ':')""""
                    "pwsh", "powershell" -> "[Console]::WriteLine(); [Console]::WriteLine('_KODEX_PATH=' + \$env:PATH)"
                    else -> """printf '\n_KODEX_PATH=%s\n' "${'$'}PATH"""".trimEnd()
                }
                val flags = when (binaryName(loginShell)) {
                    "nu" -> listOf("--login", "-c")
                    "pwsh", "powershell" -> listOf("-Login", "-Command")
                    else -> listOf("-l", "-c")
                }
                val output = probe(listOf(loginShell) + flags + printPath)
                addPath(path, output?.lineSequence()?.lastOrNull { it.startsWith("_KODEX_PATH=") }?.substringAfter('='))
            }
        }
        val detected = specs.map { spec ->
            async {
                resolvedCandidates(spec, anchor?.takeIf { spec == anchorProbe }, path).firstNotNullOfOrNull { candidate ->
                    val output = probe(listOf(candidate.executable) + candidate.arguments + spec.versionArgs)
                        ?: return@firstNotNullOfOrNull null
                    val version = output.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                        ?: return@firstNotNullOfOrNull null
                    if (spec.kind == ShellKind.Sh && version != "ok") return@firstNotNullOfOrNull null
                    if (spec.kind == ShellKind.Python && (version.substringBefore('.').toIntOrNull() ?: 0) < 3) {
                        return@firstNotNullOfOrNull null
                    }
                    // Keep the invocation path: sh symlinks and venv Python depend on argv[0].
                    AutoDetectedShell(spec.name, spec.kind, candidate.executable, candidate.arguments, version)
                }
            }
        }.awaitAll().filterNotNull()
        val defaults = defaultCommandShellOrder()
        HostShellDiscovery(
            detected,
            (detected.firstOrNull { !windows && it.executable == anchor }
                ?: defaults.firstNotNullOfOrNull { kind -> detected.firstOrNull { it.kind == kind } }
                ?: detected.firstOrNull())?.name,
        )
    }

    private fun hostAnchor(): String? =
        environment(if (windows) "COMSPEC" else "SHELL")?.takeIf { it.isNotBlank() }

    private fun anchorProbeFor(anchor: String?): Probe? =
        anchor?.let { file -> specs.firstOrNull { binaryName(file) in it.names } }

    private fun initialPathDirectories(): MutableSet<String> = linkedSetOf<String>().also {
        addPath(it, environment("PATH"))
    }

    private fun defaultCommandShellOrder(): List<ShellKind> = when (platform) {
        ShellHostPlatform.Windows -> listOf(ShellKind.PowerShell, ShellKind.Cmd)
        ShellHostPlatform.Macos -> listOf(ShellKind.Zsh, ShellKind.Bash, ShellKind.Sh)
        ShellHostPlatform.Linux -> listOf(ShellKind.Bash, ShellKind.Zsh, ShellKind.Sh)
    }

    private fun canonicalExecutable(executable: String): String? =
        executable.takeUnless(::isWindowsStub)?.let(realPath)?.takeUnless(::isWindowsStub)

    private fun resolvedCandidates(
        spec: Probe,
        anchor: String?,
        path: Set<String>,
    ): Sequence<ResolvedCandidate> = sequence {
        val seen = mutableSetOf<String>()
        for ((executable, arguments) in candidates(spec, anchor, path)) {
            val canonical = canonicalExecutable(executable) ?: continue
            if (!seen.add(if (windows) canonical.lowercase() else canonical)) continue
            yield(ResolvedCandidate(executable, arguments))
        }
    }

    private fun candidates(spec: Probe, anchor: String?, path: Set<String>): Sequence<Pair<String, List<String>>> = sequence {
        if (anchor != null) yield(anchor to emptyList())
        val common = commonDirectories()
        for (directories in listOf(path, common)) {
            for (name in spec.names) {
                val filename = if (windows) "$name.exe" else name
                for (dir in directories) yield(Path(dir, filename).toString() to emptyList())
            }
        }
        if (windows && spec.kind == ShellKind.Python) {
            for (dir in path + common) yield(Path(dir, "py.exe").toString() to listOf("-3"))
        }
    }

    private fun commonDirectories(): Set<String> = if (windows) buildSet {
        val root = sequenceOf("SystemRoot", "WINDIR")
            .mapNotNull { environment(it)?.takeIf(String::isNotBlank) }
            .firstOrNull() ?: "C:\\Windows"
        add(Path(root, "System32").toString())
        add(Path(root, "System32", "WindowsPowerShell", "v1.0").toString())
        add(root)
        for (variable in listOf("ProgramW6432", "ProgramFiles")) {
            environment(variable)?.takeIf(String::isNotBlank)?.let {
                add(Path(it, "PowerShell", "7").toString())
            }
        }
        environment("LOCALAPPDATA")?.takeIf(String::isNotBlank)?.let {
            add(Path(it, "Programs", "Python", "Launcher").toString())
        }
    } else buildSet {
        addAll(listOf("/bin", "/usr/bin", "/opt/homebrew/bin", "/usr/local/bin", "/snap/bin"))
        environment("HOME")?.takeIf(String::isNotBlank)?.let { home ->
            add(Path(home, ".cargo", "bin").toString())
            add(Path(home, ".local", "bin").toString())
        }
    }

    private suspend fun probe(argv: List<String>): String? = withTimeoutOrNull(1_000) {
        try {
            run(argv).takeIf { it.code == 0 }?.stdout
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: ProcessException) {
            null
        }
    }

    private fun addPath(path: MutableSet<String>, value: String?) {
        value?.split(if (windows) ';' else ':')?.filterTo(path) { it.isNotBlank() && '\u0000' !in it }
    }

    private fun isWindowsStub(path: String): Boolean {
        if (!windows) return false
        val normalized = path.replace('/', '\\').lowercase()
        return normalized.endsWith("\\system32\\bash.exe") ||
            normalized.endsWith("\\sysnative\\bash.exe") ||
            ("\\microsoft\\windowsapps\\" in normalized && binaryName(normalized).startsWith("python"))
    }

    private fun binaryName(path: String): String =
        path.substringAfterLast('/').substringAfterLast('\\').lowercase().removeSuffix(".exe")

    private data class ResolvedCandidate(
        val executable: String,
        val arguments: List<String>,
    )

    private data class Probe(
        val kind: ShellKind,
        val name: String,
        val versionArgs: List<String>,
        val names: List<String> = listOf(name),
    )
}
