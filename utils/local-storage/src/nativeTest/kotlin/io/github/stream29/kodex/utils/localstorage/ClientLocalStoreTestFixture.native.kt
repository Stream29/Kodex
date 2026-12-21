@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.utils.localstorage

import io.github.stream29.kodex.utils.sqlite.SqliteLocation
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.uuid.Uuid

internal actual suspend fun withTempLocalStoreLocation(
    block: suspend (SqliteLocation.Persistent) -> Unit,
) {
    val dir = Path(SystemTemporaryDirectory, "kodex-local-storage-test-${Uuid.random()}")
    SystemFileSystem.createDirectories(dir, mustCreate = false)
    val dbPath = Path(dir, "$ClientStateDbName.db").toString()
    try {
        block(
            SqliteLocation.Persistent(
                name = ClientStateDbName,
                nativeFilePath = dbPath,
                browserPoolDirectory = "$DefaultBrowserPoolDirectory-native",
            ),
        )
    } finally {
        deleteTreeNative(dir)
    }
}

private fun deleteTreeNative(path: Path) {
    val metadata = SystemFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) {
        for (child in SystemFileSystem.list(path)) {
            deleteTreeNative(child)
        }
    }
    SystemFileSystem.delete(path, mustExist = false)
}
