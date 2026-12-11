package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import kotlinx.coroutines.CancellationException

/** No state machine or OS parsing: names, parents, and opaque path spellings come from the target host. */
internal class RpcDirectoryPickerBrowser(
    private val rpc: GlobalBusiness,
    private val launchBaseDirectory: String,
    environmentId: String = "",
) : DirectoryPickerBrowser {
    private val normalizedEnvironmentId: String? = environmentId.trim().takeIf(String::isNotEmpty)

    override suspend fun validate(directory: String): DirectoryValidationResult =
        query("validate", directory, rpc::validateDirectory)

    override suspend fun load(directory: String): DirectoryListResult =
        query("list", directory, rpc::listDirectories)

    private suspend fun <T> query(operation: String, directory: String, call: suspend (DirectoryQuery) -> T): T =
        try {
            call(DirectoryQuery(directory, launchBaseDirectory, normalizedEnvironmentId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IllegalStateException(
                "Could not $operation directory '$directory' (environment ID: ${normalizedEnvironmentId ?: "not specified"}, " +
                    "launch directory: '$launchBaseDirectory'): ${failure.frontendDiagnostic()}",
                failure,
            )
        }
}
