package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.rpc.models.WorkspaceEntriesQuery
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileQuery
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult

/** Host binding for file operations on each query's exact environment, with no local fallback. */
public interface BackendWorkspaceFiles {
    public suspend fun listWorkspaceEntries(query: WorkspaceEntriesQuery): WorkspaceEntriesResult
    public suspend fun readWorkspaceFile(query: WorkspaceFileQuery): WorkspaceFileReadResult
    public suspend fun openWorkspaceFileLocally(query: WorkspaceFileQuery): WorkspaceFileOpenLocalResult
}
