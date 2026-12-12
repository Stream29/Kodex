package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.LocalFileOpened
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.WorkspaceDirectoryListing
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.WorkspaceFileContent
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.WorkspaceEntryKind
import io.github.stream29.kodex.env.protocol.WorkspaceEntryMetadata
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.files.FileMetadata
import kotlinx.io.files.Path

internal class ClientAgentWorkspaceFiles(
    private val pathResolver: ClientAgentPathResolver,
    private val openFile: (suspend (Path) -> LocalFileOpened)? = null,
) {
    private val fileSystem = pathResolver.fileSystem

    suspend fun list(operation: EnvironmentOperation.ListWorkspaceEntries): WorkspaceDirectoryListing {
        val (root, directory) = resolveWithinRoot(operation.rootDirectory, operation.directory)
        require(fileSystem.metadataOrNull(directory.physical)?.isDirectory == true) {
            "Workspace path is not a directory: ${operation.directory}"
        }
        require(isWorkspaceReadable(directory.physical, directory = true)) {
            "Workspace directory is not readable: ${operation.directory}"
        }
        val limit = operation.maxEntries.coerceIn(1, 2000)
        val entries = fileSystem.list(directory.physical).map { child ->
            currentCoroutineContext().ensureActive()
            describeEntry(root.physical, directory.logical, child)
        }
        return WorkspaceDirectoryListing(
            rootDirectory = root.logical,
            directory = directory.logical,
            entries = entries.sortedWith(WorkspaceEntryOrder).take(limit),
            truncated = entries.size > limit,
            totalCount = entries.size,
        )
    }

    suspend fun read(operation: EnvironmentOperation.ReadWorkspaceFile): WorkspaceFileContent {
        require(operation.maxBytes > 0) { "Workspace file maxBytes must be positive." }
        val (_, file) = resolveWithinRoot(operation.rootDirectory, operation.path)
        val metadata = requireRegularFile(file.physical, operation.path)
        val fileName = if (pathResolver.osPlatform == OsPlatform.Windows) {
            operation.path.substringAfterLast('\\').substringAfterLast('/')
        } else {
            operation.path.substringAfterLast('/')
        }
        return readWorkspaceFilePreview(fileSystem, file, fileName, metadata.size, operation.maxBytes)
    }

    suspend fun open(operation: EnvironmentOperation.OpenWorkspaceFileLocally): LocalFileOpened {
        val (_, file) = resolveWithinRoot(operation.rootDirectory, operation.path)
        requireRegularFile(file.physical, operation.path)
        return openFile?.invoke(file.physical) ?: openWorkspaceFileOnHost(pathResolver.osPlatform, file.physical)
    }

    private suspend fun resolveWithinRoot(
        rootDirectory: String,
        targetPath: String,
    ): Pair<ResolvedEnvironmentPath, ResolvedEnvironmentPath> {
        val root = pathResolver.resolveWorkspacePath(rootDirectory)
        require(fileSystem.metadataOrNull(root.physical)?.isDirectory == true) {
            "Workspace root is not a directory: $rootDirectory"
        }
        val target = pathResolver.resolveWorkspacePath(targetPath, relativeTo = root.logical)
        require(canonicalPathRelativeTo(root.physical, target.physical) != null) {
            "Workspace path is outside the selected root: $targetPath"
        }
        return root to target
    }

    private suspend fun describeEntry(root: Path, directory: String, child: Path): WorkspaceEntryMetadata {
        val name = child.name
        val separator = if (pathResolver.osPlatform == OsPlatform.Windows) '\\' else '/'
        val path = "${directory.trimEnd(separator)}$separator$name"
        val symlink = inspectWorkspaceEntry { isWorkspaceSymlink(child) } == true
        val resolved = inspectWorkspaceEntry { fileSystem.resolve(child) }
        val canonical = resolved?.takeIf { canonicalPathRelativeTo(root, it) != null }
        val metadata = canonical?.let { inspectWorkspaceEntry { fileSystem.metadataOrNull(it) } }
        val kind = when {
            metadata?.isDirectory == true -> WorkspaceEntryKind.Directory
            metadata?.isRegularFile == true -> WorkspaceEntryKind.File
            else -> WorkspaceEntryKind.Other
        }
        val readable = canonical != null && kind != WorkspaceEntryKind.Other &&
            inspectWorkspaceEntry { isWorkspaceReadable(canonical, kind == WorkspaceEntryKind.Directory) } == true
        return WorkspaceEntryMetadata(
            name = name,
            path = path,
            kind = if (symlink && !readable) WorkspaceEntryKind.Other else kind,
            sizeBytes = metadata?.size?.takeIf { kind == WorkspaceEntryKind.File },
            isSymlink = symlink,
            readable = readable,
        )
    }

    private suspend fun requireRegularFile(path: Path, displayPath: String): FileMetadata {
        val metadata = fileSystem.metadataOrNull(path)
        require(metadata != null && metadata.isRegularFile) { "Workspace path is not a regular file: $displayPath" }
        require(isWorkspaceReadable(path, directory = false)) { "Workspace file is not readable: $displayPath" }
        return metadata
    }
}

private val WorkspaceEntryOrder = compareBy<WorkspaceEntryMetadata> { it.kind != WorkspaceEntryKind.Directory }
    .thenBy { it.name.lowercase() }
    .thenBy { it.name }

private suspend fun <T> inspectWorkspaceEntry(block: suspend () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

internal expect suspend fun isWorkspaceSymlink(path: Path): Boolean
internal expect suspend fun isWorkspaceReadable(path: Path, directory: Boolean): Boolean
internal expect suspend fun launchWorkspaceFile(path: Path): LocalFileOpened

internal suspend fun openWorkspaceFileOnHost(
    osPlatform: OsPlatform,
    path: Path,
    environment: (String) -> String? = ::environmentVariable,
    launcher: suspend (Path) -> LocalFileOpened = ::launchWorkspaceFile,
): LocalFileOpened {
    if (osPlatform == OsPlatform.Linux && environment("DISPLAY").isNullOrBlank() &&
        environment("WAYLAND_DISPLAY").isNullOrBlank()
    ) {
        return LocalFileOpened(false, "No graphical desktop session (DISPLAY and WAYLAND_DISPLAY are unset).")
    }
    return launcher(path)
}
