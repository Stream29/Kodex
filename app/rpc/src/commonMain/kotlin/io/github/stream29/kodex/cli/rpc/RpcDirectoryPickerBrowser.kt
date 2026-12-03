package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerBrowser
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerFailure
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerListing
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadResult
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerValidationResult
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult

/** No state machine or OS parsing: names, parents, and opaque path spellings come from the target host. */
internal class RpcDirectoryPickerBrowser(
    private val rpc: GlobalRpc,
    private val launchBaseDirectory: String,
    environmentId: String = "",
) : DirectoryPickerBrowser {
    private val normalizedEnvironmentId: String? = environmentId.trim().takeIf(String::isNotEmpty)

    private fun String.requireNonEmptyPath(): String =
        takeIf { it.isNotEmpty() && '\u0000' !in it } ?: throw UnrepresentableBackendPath()

    override suspend fun validate(directory: String): DirectoryPickerValidationResult {
        val result = rpc.validateDirectory(
            DirectoryQuery(directory, launchBaseDirectory, normalizedEnvironmentId),
        )
        return try {
            when (result) {
                is DirectoryValidationResult.Directory ->
                    DirectoryPickerValidationResult.Success(result.path.requireNonEmptyPath())
                is DirectoryValidationResult.Failure -> DirectoryPickerValidationResult.Failure(
                    result.reason.toPickerFailure(directory),
                    result.parentDirectory?.requireNonEmptyPath(),
                )
            }
        } catch (_: UnrepresentableBackendPath) {
            DirectoryPickerValidationResult.Failure(unsupportedPathSpelling())
        }
    }

    override suspend fun load(directory: String): DirectoryPickerLoadResult {
        val result = rpc.listDirectories(
            DirectoryQuery(directory, launchBaseDirectory, normalizedEnvironmentId),
        )
        return try {
            when (result) {
                is DirectoryListResult.Directories -> {
                    val children = result.children.map { it.path.requireNonEmptyPath() }
                    DirectoryPickerLoadResult.Success(
                        DirectoryPickerListing(
                            directory = result.directory.requireNonEmptyPath(),
                            children = children,
                            parentDirectory = result.parentDirectory?.requireNonEmptyPath(),
                            childNames = children.zip(result.children.map { it.name }).toMap(),
                        ),
                    )
                }
                is DirectoryListResult.Failure -> DirectoryPickerLoadResult.Failure(
                    result.reason.toPickerFailure(directory),
                    result.parentDirectory?.requireNonEmptyPath(),
                )
            }
        } catch (_: UnrepresentableBackendPath) {
            DirectoryPickerLoadResult.Failure(unsupportedPathSpelling())
        }
    }
}

private class UnrepresentableBackendPath : Exception()
private fun unsupportedPathSpelling(): DirectoryPickerFailure =
    DirectoryPickerFailure.FileSystem("Backend path spelling cannot be represented by this frontend.")

private fun DirectoryQueryFailure.toPickerFailure(requested: String): DirectoryPickerFailure = when (this) {
    DirectoryQueryFailure.HomeDirectoryUnavailable -> DirectoryPickerFailure.HomeDirectoryUnavailable
    DirectoryQueryFailure.NotDirectory -> DirectoryPickerFailure.NotDirectory(requested)
    DirectoryQueryFailure.InvalidPath -> DirectoryPickerFailure.FileSystem("Invalid directory path.")
    DirectoryQueryFailure.InvalidLaunchBase -> DirectoryPickerFailure.FileSystem("Invalid launch directory.")
    DirectoryQueryFailure.FileSystem -> DirectoryPickerFailure.FileSystem("Daemon filesystem query failed.")
    DirectoryQueryFailure.LimitExceeded -> DirectoryPickerFailure.FileSystem("Directory query limit exceeded.")
    DirectoryQueryFailure.EnvironmentRequired -> DirectoryPickerFailure.FileSystem("Select an online kodex daemon first.")
    DirectoryQueryFailure.UnknownEnvironment -> DirectoryPickerFailure.FileSystem("The selected daemon is not registered.")
    DirectoryQueryFailure.EnvironmentOffline -> DirectoryPickerFailure.FileSystem("The selected daemon is offline.")
    DirectoryQueryFailure.EnvironmentRevoked -> DirectoryPickerFailure.FileSystem("The selected daemon has been revoked.")
}
