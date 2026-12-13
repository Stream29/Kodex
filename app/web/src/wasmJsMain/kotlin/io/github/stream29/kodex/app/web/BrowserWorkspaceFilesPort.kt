package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.app.application.contract.WorkspaceDirectoryPage
import io.github.stream29.kodex.app.application.contract.WorkspaceEntry
import io.github.stream29.kodex.app.application.contract.WorkspaceEntryKind
import io.github.stream29.kodex.app.application.contract.WorkspaceFileKind
import io.github.stream29.kodex.app.application.contract.WorkspaceFilePayload
import io.github.stream29.kodex.app.application.contract.WorkspaceFilesPort
import io.github.stream29.kodex.app.application.contract.WorkspaceOpenLocalResult
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesQuery
import io.github.stream29.kodex.rpc.models.WorkspaceEntryKind as RpcEntryKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileKind as RpcFileKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileQuery

internal class BrowserWorkspaceFilesPort(private val global: GlobalBusiness) : WorkspaceFilesPort {
    override suspend fun listEntries(
        environmentId: String,
        directory: String,
        workingDirectory: String?,
        maxEntries: Int,
    ): WorkspaceDirectoryPage {
        val listing = global.listWorkspaceEntries(WorkspaceEntriesQuery(environmentId, directory, workingDirectory, maxEntries))
        return WorkspaceDirectoryPage(
            directory = listing.directory,
            parentPath = listing.parentPath,
            entries = listing.entries.map { entry ->
                WorkspaceEntry(
                    name = entry.name,
                    path = entry.path,
                    kind = when (entry.kind) {
                        RpcEntryKind.Directory -> WorkspaceEntryKind.Directory
                        RpcEntryKind.File -> WorkspaceEntryKind.File
                        RpcEntryKind.Other -> WorkspaceEntryKind.Other
                    },
                    sizeBytes = entry.sizeBytes,
                    isSymlink = entry.isSymlink,
                    readable = entry.readable,
                )
            },
            truncated = listing.truncated,
            totalCount = listing.totalCount,
        )
    }

    override suspend fun readFile(
        environmentId: String,
        path: String,
        workingDirectory: String?,
        maxBytes: Long?,
    ): WorkspaceFilePayload {
        val target = WorkspaceFileQuery(environmentId, path, workingDirectory)
        val file = global.readWorkspaceFile(if (maxBytes == null) target else target.copy(maxBytes = maxBytes))
        return WorkspaceFilePayload(
            canonicalPath = file.canonicalPath,
            mimeType = file.mimeType,
            kind = when (file.kind) {
                RpcFileKind.Text -> WorkspaceFileKind.Text
                RpcFileKind.Markdown -> WorkspaceFileKind.Markdown
                RpcFileKind.Html -> WorkspaceFileKind.Html
                RpcFileKind.Image -> WorkspaceFileKind.Image
                RpcFileKind.TooLarge -> WorkspaceFileKind.TooLarge
                RpcFileKind.UnsupportedBinary -> WorkspaceFileKind.UnsupportedBinary
            },
            sizeBytes = file.sizeBytes,
            textContent = file.textContent,
            dataBase64 = file.dataBase64,
            imageWidth = file.imageWidth,
            imageHeight = file.imageHeight,
            reason = file.reason,
            contentSha256 = file.contentSha256,
        )
    }

    override suspend fun openLocally(
        environmentId: String,
        path: String,
        workingDirectory: String?,
    ): WorkspaceOpenLocalResult {
        val result = global.openWorkspaceFileLocally(WorkspaceFileQuery(environmentId, path, workingDirectory))
        return WorkspaceOpenLocalResult(started = result.started, message = result.message)
    }
}
