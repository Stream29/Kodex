package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.app.application.contract.WorkspaceDirectoryPage
import io.github.stream29.kodex.app.application.contract.WorkspaceEntry
import io.github.stream29.kodex.app.application.contract.WorkspaceEntryKind
import io.github.stream29.kodex.app.application.contract.WorkspaceFilePayload
import io.github.stream29.kodex.app.application.contract.WorkspaceFileWriteResult
import io.github.stream29.kodex.app.application.contract.WorkspaceFilesPort
import io.github.stream29.kodex.app.application.contract.WorkspaceInlineImage
import io.github.stream29.kodex.app.application.contract.WorkspaceOpenLocalResult
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesQuery
import io.github.stream29.kodex.rpc.models.WorkspaceEntryKind as RpcEntryKind
import io.github.stream29.kodex.rpc.models.WorkspaceFileQuery

internal class BrowserWorkspaceFilesPort(
    private val global: GlobalBusiness,
    private val content: BrowserWorkspaceContent,
) : WorkspaceFilesPort {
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
        return content.read(environmentId, path, workingDirectory, maxBytes)
    }

    override suspend fun readInlineImage(
        environmentId: String,
        path: String,
        acceptsCanonicalPath: (String) -> Boolean,
        ifVersion: String?,
    ): WorkspaceInlineImage? = content.readVersioned(environmentId, path, null, null, acceptsCanonicalPath, ifVersion)

    override suspend fun writeText(
        environmentId: String,
        canonicalPath: String,
        expectedSha256: String,
        bytes: ByteArray,
        submittedSha256: String,
    ): WorkspaceFileWriteResult = content.write(environmentId, canonicalPath, expectedSha256, bytes, submittedSha256)

    override suspend fun openLocally(
        environmentId: String,
        path: String,
        workingDirectory: String?,
    ): WorkspaceOpenLocalResult {
        val result = global.openWorkspaceFileLocally(WorkspaceFileQuery(environmentId, path, workingDirectory))
        return WorkspaceOpenLocalResult(started = result.started, message = result.message)
    }
}
