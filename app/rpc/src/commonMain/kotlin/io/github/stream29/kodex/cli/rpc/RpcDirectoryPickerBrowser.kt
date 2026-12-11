package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult

/** No state machine or OS parsing: names, parents, and opaque path spellings come from the target host. */
internal class RpcDirectoryPickerBrowser(
    private val rpc: GlobalBusiness,
    private val launchBaseDirectory: String,
    environmentId: String = "",
) : DirectoryPickerBrowser {
    private val normalizedEnvironmentId: String? = environmentId.trim().takeIf(String::isNotEmpty)

    override suspend fun validate(directory: String): DirectoryValidationResult =
        rpc.validateDirectory(DirectoryQuery(directory, launchBaseDirectory, normalizedEnvironmentId))

    override suspend fun load(directory: String): DirectoryListResult =
        rpc.listDirectories(DirectoryQuery(directory, launchBaseDirectory, normalizedEnvironmentId))
}
