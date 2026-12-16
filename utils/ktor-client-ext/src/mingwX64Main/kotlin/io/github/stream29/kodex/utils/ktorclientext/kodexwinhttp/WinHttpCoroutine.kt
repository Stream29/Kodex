/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp

import io.ktor.utils.io.core.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.windows.DWORD
import platform.windows.LPVOID
import kotlin.coroutines.*

@OptIn(ExperimentalForeignApi::class)
internal suspend inline fun <T> Closeable.closeableCoroutine(
    state: WinHttpConnect,
    status: WinHttpCallbackStatus,
    errorMessage: String,
    crossinline result: (LPVOID?, DWORD) -> T,
    crossinline submit: () -> Unit
): T = suspendCancellableCoroutine { continuation ->
    if (!continuation.isActive) {
        close()
        return@suspendCancellableCoroutine
    }

    continuation.invokeOnCancellation {
        close()
    }

    val success: WinHttpStatusHandler = { info, length ->
        continuation.resumeWith(runCatching { result(info, length) })
    }
    try {
        state.on(status, { error ->
            if (continuation.isActive) continuation.resumeWithException(getWinHttpException(errorMessage, error))
        }, success)
    } catch (cause: Throwable) {
        continuation.resumeWithException(cause)
        return@suspendCancellableCoroutine
    }
    try {
        submit()
    } catch (cause: Throwable) {
        // A native completion may already have claimed this operation.
        if (state.withdraw(status, success)) {
            continuation.resumeWithException(cause)
        }
    }
}
