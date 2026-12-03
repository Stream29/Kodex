package io.github.stream29.kodex.utils.kotlinxiocoroutines

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
public actual suspend fun CoroutineFileSystem.writePrivateStringAtomically(
    path: Path,
    content: String,
) {
    val directory = path.parent ?: Path(".")
    writePrivateStringAtomically(path, content) {
        Path(directory, ".${path.name}.${Uuid.generateV7()}.tmp")
    }
}

internal suspend fun CoroutineFileSystem.writePrivateStringAtomically(
    path: Path,
    content: String,
    temporaryPath: () -> Path,
) {
    val temporary = temporaryPath()
    var acquired = false
    var published = false
    var primaryFailure: Throwable? = null
    try {
        useSink(temporary, append = false, mustCreate = true) { sink ->
            acquired = true
            protectPrivateFile(temporary)
            sink.writeBytes(content.encodeToByteArray())
            sink.flush()
        }
        currentCoroutineContext().ensureActive()
        atomicMove(temporary, path)
        published = true
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        if (acquired && !published) {
            try {
                withContext(NonCancellable) {
                    withTimeout(10.seconds) {
                        delete(temporary, mustExist = false)
                    }
                }
            } catch (cleanupFailure: Throwable) {
                val primary = primaryFailure
                if (primary == null) throw cleanupFailure
                if (cleanupFailure !== primary) primary.addSuppressed(cleanupFailure)
            }
        }
    }
}
