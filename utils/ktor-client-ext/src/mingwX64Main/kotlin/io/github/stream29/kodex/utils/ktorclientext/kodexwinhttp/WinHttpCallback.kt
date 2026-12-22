/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp

import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.locks.*
import kotlinx.cinterop.*
import platform.windows.*
import platform.windows.HINTERNET
import platform.winhttp.*

@OptIn(ExperimentalForeignApi::class)
internal enum class WinHttpCallbackStatus(val value: UInt) {
    SecureFailure(WINHTTP_CALLBACK_STATUS_SECURE_FAILURE.convert<UInt>()),
    HeadersAvailable(WINHTTP_CALLBACK_STATUS_HEADERS_AVAILABLE.convert<UInt>()),
    DataAvailable(WINHTTP_CALLBACK_STATUS_DATA_AVAILABLE.convert<UInt>()),
    ReadComplete(WINHTTP_CALLBACK_STATUS_READ_COMPLETE.convert<UInt>()),
    WriteComplete(WINHTTP_CALLBACK_STATUS_WRITE_COMPLETE.convert<UInt>()),
    RequestError(WINHTTP_CALLBACK_STATUS_REQUEST_ERROR.convert<UInt>()),
    SendRequestComplete(WINHTTP_CALLBACK_STATUS_SENDREQUEST_COMPLETE.convert<UInt>()),
    ShutdownComplete(WINHTTP_CALLBACK_STATUS_SHUTDOWN_COMPLETE.convert<UInt>()),
    HandleClosing(WINHTTP_CALLBACK_STATUS_HANDLE_CLOSING.convert<UInt>()),
}

// CloseHandle can return before the final callback. A callback takes a
// strong reference while locked; late callbacks cannot reuse an old address.
@OptIn(InternalAPI::class, ExperimentalForeignApi::class)
internal object WinHttpCallbacks {
    private val lock = SynchronizedObject()
    private val states = mutableMapOf<ULong, WinHttpHandleState>()
    private var sequence = 0uL

    fun register(state: WinHttpHandleState): ULong = synchronized(lock) {
        val id = ++sequence
        states[id] = state
        id
    }

    fun unregister(id: ULong): Boolean = synchronized(lock) {
        states.remove(id) != null
    }

    fun find(id: ULong): WinHttpHandleState? = synchronized(lock) { states[id] }
}

@OptIn(ExperimentalForeignApi::class)
internal fun winHttpCallback(
    @Suppress("UNUSED_PARAMETER")
    hInternet: HINTERNET?,
    dwContext: DWORD_PTR,
    dwStatus: DWORD,
    statusInfo: LPVOID?,
    statusInfoLength: DWORD
) {
    val state = WinHttpCallbacks.find(dwContext) ?: return
    state.dispatch(dwStatus, statusInfo, statusInfoLength)
}
