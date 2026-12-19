package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.rpc.models.EnvironmentEntriesQuery
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesResult
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.EnvironmentFileQuery

/** Host binding for file operations on the selected environment, with no local fallback. */
public interface BackendEnvironmentFiles {
    public suspend fun listEnvironmentEntries(environmentId: String, query: EnvironmentEntriesQuery): EnvironmentEntriesResult
    public suspend fun openEnvironmentFileLocally(environmentId: String, query: EnvironmentFileQuery): EnvironmentFileOpenLocalResult
}
