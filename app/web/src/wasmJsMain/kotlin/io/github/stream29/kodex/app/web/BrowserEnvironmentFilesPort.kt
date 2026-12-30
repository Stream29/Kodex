@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileLocation
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileRead
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileWriteResult
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFilesPort
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FileReadCondition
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

    override suspend fun read(
        location: EnvironmentFileLocation,
        maxBytes: Long?,
        condition: FileReadCondition,
    ): EnvironmentFileRead = content.read(location, maxBytes, condition)

    override suspend fun writeText(
        environmentId: String,
        canonicalPath: String,
        expectedSha256: String,
        bytes: ByteArray,
    ): EnvironmentFileWriteResult = content.write(environmentId, canonicalPath, expectedSha256, bytes)

    override suspend fun openLocally(
        environmentId: String,
        path: String,
        workingDirectory: String?,
    ): EnvironmentFileOpenLocalResult = global.openEnvironmentFileLocally(environmentId, EnvironmentFileQuery(path, workingDirectory))

    override fun htmlModuleAddress(htmlPath: String, reference: String): String =
        resolveModuleAddress("/" + htmlPath.replace('\\', '/').replace("%", "%25"), reference)
}

@JsFun("""(basePath, reference) => {
    const base = new URL('https://preview.invalid/');
    base.pathname = basePath;
    return new URL(reference, base).href;
}""")
private external fun resolveModuleAddress(basePath: String, reference: String): String
