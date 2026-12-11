package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.writeBytes
import io.github.stream29.kodex.utils.osenvironment.processId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.random.Random

private const val CliLogDirectoryName: String = "log"

internal fun logCliFailure(failure: Throwable, home: Path): Unit =
    runBlocking {
        // Only write terminal failure logs into an existing Kodex Home directory.
        val meta = SystemCoroutineFileSystem.metadataOrNull(home)
        if (meta != null && meta.isDirectory) {
            writeCliTerminalFailure(resolveCliLoggingHome(home), processId(), failure)
        }
    }

internal suspend fun writeCliTerminalFailure(kodexHome: Path, processId: Long, failure: Throwable) {
    val directory = Path(kodexHome, CliLogDirectoryName)
    SystemCoroutineFileSystem.createDirectories(directory)
    // Numeric suffixes are owned by the existing process-log retention policy.
    val path = Path(directory, "Cli-$processId-${Random.nextLong(1, Long.MAX_VALUE)}.log")
    var created = false
    try {
        SystemCoroutineFileSystem.useSink(path, mustCreate = true) { sink ->
            created = true
            SystemCoroutineFileSystem.protectPrivateFile(path)
            sink.writeBytes(("CLI invocation failed\n" + failure.cliDiagnostic(stack = true) + "\n").encodeToByteArray())
            sink.flush()
        }
    } catch (writeFailure: Throwable) {
        if (created) {
            try {
                withContext(NonCancellable) { SystemCoroutineFileSystem.delete(path, mustExist = false) }
            } catch (cleanup: Throwable) {
                if (cleanup !== writeFailure) writeFailure.addSuppressed(cleanup)
            }
        }
        throw writeFailure
    }
}

internal suspend fun resolveCliLoggingHome(home: Path): Path {
    val fs = SystemCoroutineFileSystem
    val resolved = fs.resolve(home)
    val logDirectory = Path(resolved, CliLogDirectoryName)
    val existing = fs.metadataOrNull(logDirectory)
    check(if (existing == null) logDirectory !in fs.list(resolved)
        else existing.isDirectory && fs.resolve(logDirectory) == logDirectory
    ) { "The Kodex log directory is not a direct directory: $logDirectory" }
    return resolved
}
