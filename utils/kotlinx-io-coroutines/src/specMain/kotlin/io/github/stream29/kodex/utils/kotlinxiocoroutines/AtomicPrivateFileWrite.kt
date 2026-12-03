package io.github.stream29.kodex.utils.kotlinxiocoroutines

import kotlinx.io.files.Path

/**
 * Atomically publishes [content] to [path] via a private same-directory temporary file
 * (`mustCreate = true`, protected before writing, flushed/closed, checked for cancellation
 * with `ensureActive()`, and moved into place via [CoroutineFileSystem.atomicMove] with no
 * copy/delete fallback).
 *
 * Callers own parent-directory creation/validation and trailing-newline formatting.
 * On POSIX, the temporary file is restricted to owner-only permissions (`0600`) before writing.
 * On Windows, secrecy relies on a trusted parent directory with inherited ACLs rather than
 * per-file `0600` enforcement.
 *
 * If an error or cancellation occurs after the temporary file is acquired and before publication,
 * the temporary file is deleted under `NonCancellable` with a cooperative 10-second timeout
 * without deleting any pre-existing file that failed exclusive creation, and the primary failure
 * is preserved with any distinct cleanup failure attached as suppressed.
 */
public expect suspend fun CoroutineFileSystem.writePrivateStringAtomically(
    path: Path,
    content: String,
)
