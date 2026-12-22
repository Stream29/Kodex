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
import java.nio.file.attribute.PosixFileAttributeView

internal actual suspend fun isWorkspaceSymlink(path: Path): Boolean = withContext(Dispatchers.IO) {
    Files.isSymbolicLink(Paths.get(path.toString()))
}

internal actual suspend fun isWorkspaceReadable(path: Path, directory: Boolean): Boolean = withContext(Dispatchers.IO) {
    val nioPath = Paths.get(path.toString())
    Files.isReadable(nioPath) && (!directory || Files.isExecutable(nioPath))
}

internal actual suspend fun copyWorkspaceFileMode(source: Path, destination: Path) {
    withContext(Dispatchers.IO) {
        val sourcePath = Paths.get(source.toString())
        val destinationPath = Paths.get(destination.toString())
        if (!Files.exists(sourcePath)) return@withContext
        try {
            val sourceView = Files.getFileAttributeView(sourcePath, PosixFileAttributeView::class.java)
            val destinationView = Files.getFileAttributeView(destinationPath, PosixFileAttributeView::class.java)
            if (sourceView != null && destinationView != null) {
                destinationView.setPermissions(sourceView.readAttributes().permissions())
            }
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystems rely on inherited ACLs.
        }
    }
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
