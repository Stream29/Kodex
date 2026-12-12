package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.LocalFileOpened
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import java.awt.Desktop
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths

internal actual suspend fun isWorkspaceSymlink(path: Path): Boolean = withContext(Dispatchers.IO) {
    Files.isSymbolicLink(Paths.get(path.toString()))
}

internal actual suspend fun isWorkspaceReadable(path: Path, directory: Boolean): Boolean = withContext(Dispatchers.IO) {
    val nioPath = Paths.get(path.toString())
    Files.isReadable(nioPath) && (!directory || Files.isExecutable(nioPath))
}

internal actual suspend fun launchWorkspaceFile(path: Path): LocalFileOpened = withContext(Dispatchers.IO) {
    if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
        return@withContext LocalFileOpened(false, "Opening files in a desktop application is not supported on this host.")
    }
    try {
        Desktop.getDesktop().open(File(path.toString()))
        LocalFileOpened(true)
    } catch (_: IOException) {
        LocalFileOpened(false, "The system file opener could not open the file.")
    } catch (_: IllegalArgumentException) {
        LocalFileOpened(false, "The workspace file is no longer available.")
    }
}
