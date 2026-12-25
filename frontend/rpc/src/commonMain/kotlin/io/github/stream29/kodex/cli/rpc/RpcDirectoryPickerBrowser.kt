package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesQuery
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesResult
import kotlinx.coroutines.CancellationException

/** No state machine or OS parsing: names, parents, and opaque path spellings come from the target host. */
internal class RpcDirectoryPickerBrowser(
    private val rpc: GlobalBusiness,
    private val launchBaseDirectory: String,
    private val environmentId: String,
) : DirectoryPickerBrowser {
    override suspend fun validate(directory: String): DirectoryValidationResult =
        query("validate", directory) { rpc.validateEnvironmentDirectory(environmentId, DirectoryQuery(directory, launchBaseDirectory)) }
            ?: DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRequired)

    override suspend fun load(directory: String): EnvironmentEntriesResult =
        query("list", directory) {
            rpc.listEnvironmentEntries(environmentId, EnvironmentEntriesQuery(
                directory, launchBaseDirectory, maxEntries = Int.MAX_VALUE, directoriesOnly = true,
            ))
        } ?: DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRequired)

    private suspend fun <T> query(operation: String, directory: String, call: suspend () -> T): T? =
        try {
            if (environmentId.isBlank()) null else call()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IllegalStateException(
                "Could not $operation directory '$directory' (environment ID: $environmentId, " +
                    "launch directory: '$launchBaseDirectory'): ${failure.frontendDiagnostic()}",
                failure,
            )
        }
}
