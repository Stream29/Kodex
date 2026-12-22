/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.windows.DWORD
import platform.windows.LPVOID
import kotlin.coroutines.*

@OptIn(ExperimentalForeignApi::class)
internal suspend inline fun <T> WinHttpHandleState.awaitOperation(
    status: WinHttpCallbackStatus,
    errorMessage: String,
    buffer: ByteArray? = null,
    length: Int = buffer?.size ?: 0,
    crossinline result: (LPVOID?, DWORD) -> T,
    crossinline submit: (COpaquePointer, Pinned<ByteArray>?) -> Unit,
): T = suspendCancellableCoroutine { continuation ->
    if (!continuation.isActive) {
        closeHandle()
        return@suspendCancellableCoroutine
    }

    val pinnedSource = buffer?.takeIf { it.isNotEmpty() && length > 0 }
    val registration = try {
        beginOperation(
            status = status,
            pinnedSource = pinnedSource,
            onSuccess = { info, infoLength ->
                if (continuation.isActive) {
                    continuation.resumeWith(runCatching { result(info, infoLength) })
                }
            },
            onFailure = { error, secureFailureFlags ->
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        createException(errorMessage, error, status, secureFailureFlags)
                    )
                }
            },
        )
    } catch (cause: Throwable) {
        if (continuation.isActive) {
            continuation.resumeWithException(cause)
        }
        return@suspendCancellableCoroutine
    }

    var syncFailure: Throwable? = null
    val submitted = try {
        submit(registration.handle, registration.pending.pinned)
        true
    } catch (cause: Throwable) {
        // Withdraw before endSubmit so a concurrent closeHandle cannot mask the synchronous failure.
        if (withdraw(status, registration.pending)) {
            syncFailure = cause
        }
        false
    } finally {
        endSubmit()
    }

    if (submitted) {
        // Route A': cancel triggers closeHandle and returns immediately; callbacks release pins and parent refs.
        continuation.invokeOnCancellation {
            closeHandle()
        }
    } else {
        syncFailure?.let { cause ->
            if (continuation.isActive) {
                continuation.resumeWithException(cause)
            }
        }
    }
}
