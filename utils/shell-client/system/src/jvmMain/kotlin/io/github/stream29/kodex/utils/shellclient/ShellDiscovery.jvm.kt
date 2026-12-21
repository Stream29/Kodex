package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.io.files.Path
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions

internal actual val shellIoDispatcher: CoroutineDispatcher
    get() = Dispatchers.IO

internal actual fun executableRealPath(path: String): String? = runCatching {
    val candidate = Paths.get(path)
    if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) candidate.toRealPath().toString() else null
}.getOrNull()

internal actual fun createPrivateShellDirectory(): Path {
    val directory = if (shellHostPlatform == ShellHostPlatform.Windows) Files.createTempDirectory("kodex-shell-")
    else Files.createTempDirectory("kodex-shell-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    return Path(directory.toAbsolutePath().toString())
}
