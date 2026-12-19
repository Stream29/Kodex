package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.app.application.contract.EnvironmentFilePayload
import io.github.stream29.kodex.app.application.contract.EnvironmentFileWriteResult
import io.github.stream29.kodex.app.application.contract.EnvironmentFilesPort
import io.github.stream29.kodex.app.application.contract.EnvironmentInlineImage
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesQuery
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.EnvironmentFileQuery

internal class BrowserEnvironmentFilesPort(
    private val global: GlobalBusiness,
    private val content: BrowserEnvironmentFileContent,
) : EnvironmentFilesPort {
    override suspend fun listEntries(
        environmentId: String,
        directory: String,
        workingDirectory: String?,
        maxEntries: Int,
    ): EnvironmentDirectoryPage {
        val query = EnvironmentEntriesQuery(directory, workingDirectory, maxEntries)
        return when (val result = global.listEnvironmentEntries(environmentId, query)) {
            is EnvironmentDirectoryPage -> result
            is DirectoryValidationResult.Failure -> error(result.details ?: result.reason.name)
        }
    }

    override suspend fun readFile(
        environmentId: String,
        path: String,
        workingDirectory: String?,
        maxBytes: Long?,
    ): EnvironmentFilePayload {
        return content.read(environmentId, path, workingDirectory, maxBytes)
    }

    override suspend fun readInlineImage(
        environmentId: String,
        path: String,
        acceptsCanonicalPath: (String) -> Boolean,
        ifVersion: String?,
    ): EnvironmentInlineImage? = content.readVersioned(environmentId, path, null, null, acceptsCanonicalPath, ifVersion)

    override suspend fun writeText(
        environmentId: String,
        canonicalPath: String,
        expectedSha256: String,
        bytes: ByteArray,
        submittedSha256: String,
    ): EnvironmentFileWriteResult = content.write(environmentId, canonicalPath, expectedSha256, bytes, submittedSha256)

    override suspend fun openLocally(
        environmentId: String,
        path: String,
        workingDirectory: String?,
    ): EnvironmentFileOpenLocalResult = global.openEnvironmentFileLocally(environmentId, EnvironmentFileQuery(path, workingDirectory))
}
