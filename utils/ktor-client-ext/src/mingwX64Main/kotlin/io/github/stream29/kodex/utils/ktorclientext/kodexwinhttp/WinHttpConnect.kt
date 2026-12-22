/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp

import io.ktor.http.*
import io.ktor.util.logging.KtorSimpleLogger
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.locks.*
import kotlinx.cinterop.*
import platform.windows.*
import platform.winhttp.*

internal val winHttpLogger = KtorSimpleLogger("io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp")

@OptIn(ExperimentalForeignApi::class, InternalAPI::class)
internal class WinHttpConnect(
    private val hConnect: COpaquePointer,
    private val onClosed: () -> Unit,
) {

    private val lock = SynchronizedObject()
    private var openChildren = 1

    /**
     * Opens an HTTP request to the target server.
     * @param method is request method.
     * @param url is request URL.
     */
    @OptIn(ExperimentalForeignApi::class)
    fun openRequest(
        method: HttpMethod,
        url: Url,
        httpVersion: String?
    ): COpaquePointer? {
        var openFlags = WINHTTP_FLAG_ESCAPE_DISABLE or
            WINHTTP_FLAG_ESCAPE_DISABLE_QUERY or
            WINHTTP_FLAG_NULL_CODEPAGE

        if (url.protocol.isSecure()) {
            openFlags = openFlags or WINHTTP_FLAG_SECURE
        }

        return WinHttpOpenRequest(
            hConnect,
            method.value,
            url.fullPath,
            httpVersion,
            WINHTTP_NO_REFERER,
            WINHTTP_DEFAULT_ACCEPT_TYPES,
            openFlags.convert()
        )
    }

    fun acquireChild() {
        synchronized(lock) {
            check(openChildren > 0) { "WinHTTP connection is already closed" }
            openChildren++
        }
    }

    fun releaseChild() {
        val shouldClose = synchronized(lock) {
            check(openChildren > 0) { "WinHTTP connection refcount underflow" }
            openChildren--
            openChildren == 0
        }
        if (!shouldClose) return

        if (WinHttpCloseHandle(hConnect) != 0) {
            onClosed()
        } else {
            val error = GetLastError()
            winHttpLogger.warn("Failed to close WinHTTP connect handle: error $error (${getErrorMessage(error)})")
        }
    }

    companion object {
        private val WINHTTP_NO_REFERER = null
        private val WINHTTP_DEFAULT_ACCEPT_TYPES = null
    }
}

@OptIn(ExperimentalForeignApi::class, InternalAPI::class)
internal class WinHttpHandleState(
    private val connect: WinHttpConnect,
    private val isWebSocket: Boolean,
) {
    private val lock = SynchronizedObject()
    private var handle: COpaquePointer? = null
    private var closing = false
    private var activeSubmits = 0
    private var lastSecureFailureFlags: UInt = 0u
    private var pendingCloseError: UInt? = null

    internal class Pending(
        var success: ((LPVOID?, DWORD) -> Unit)?,
        var failure: ((UInt, UInt) -> Unit)?,
        val pinned: Pinned<ByteArray>?,
    )

    internal class OperationRegistration(
        val handle: COpaquePointer,
        val pending: Pending,
    )

    private val handlers = mutableMapOf<UInt, Pending>()
    val contextId: ULong = WinHttpCallbacks.register(this)

    fun attachHandle(h: COpaquePointer) {
        synchronized(lock) {
            check(handle == null && !closing) { "WinHTTP handle state already initialized or closing" }
            handle = h
        }
    }

    fun disposeUnattached() {
        synchronized(lock) {
            check(handle == null) { "Cannot dispose an attached WinHTTP handle" }
            check(activeSubmits == 0 && handlers.isEmpty()) { "Unattached WinHTTP handle has active work" }
            closing = true
        }
        WinHttpCallbacks.unregister(contextId)
    }

    fun acquireHandle(): COpaquePointer = synchronized(lock) {
        check(!closing) { "WinHTTP handle is closed" }
        val h = checkNotNull(handle) { "WinHTTP handle is not attached" }
        activeSubmits++
        h
    }

    fun acquireHandleOrNull(): COpaquePointer? = synchronized(lock) {
        if (closing) return@synchronized null
        val h = handle ?: return@synchronized null
        activeSubmits++
        h
    }

    inline fun <T> withHandle(block: (COpaquePointer) -> T): T {
        val h = acquireHandle()
        try {
            return block(h)
        } finally {
            endSubmit()
        }
    }

    inline fun <T> withHandleOrNull(block: (COpaquePointer) -> T): T? {
        val h = acquireHandleOrNull() ?: return null
        try {
            return block(h)
        } finally {
            endSubmit()
        }
    }

    fun beginOperation(
        status: WinHttpCallbackStatus,
        pinnedSource: ByteArray?,
        onSuccess: (LPVOID?, DWORD) -> Unit,
        onFailure: (UInt, UInt) -> Unit,
    ): OperationRegistration = synchronized(lock) {
        check(!closing) { "WinHTTP handle is closed" }
        val h = checkNotNull(handle) { "WinHTTP handle is not attached" }
        check(status.value !in handlers) { "WinHTTP operation already pending: $status" }
        val pinned = pinnedSource?.pin()
        val pending = Pending(onSuccess, onFailure, pinned)
        handlers[status.value] = pending
        activeSubmits++
        OperationRegistration(h, pending)
    }

    fun endSubmit() {
        val handleToClose = synchronized(lock) {
            check(activeSubmits > 0) { "WinHTTP activeSubmits underflow" }
            activeSubmits--
            if (closing && activeSubmits == 0) handle else null
        }
        if (handleToClose != null) {
            closeNativeHandle(handleToClose)
        }
    }

    fun withdraw(status: WinHttpCallbackStatus, pending: Pending): Boolean {
        val removed = synchronized(lock) {
            if (handlers[status.value] !== pending) return@synchronized false
            handlers.remove(status.value)
            true
        }
        if (removed) {
            pending.pinned?.unpin()
        }
        return removed
    }

    fun closeHandle() {
        val handleToClose = synchronized(lock) {
            if (closing) return
            closing = true
            if (activeSubmits == 0) handle else null
        }
        if (handleToClose != null) {
            closeNativeHandle(handleToClose)
        }
    }

    private fun closeNativeHandle(h: COpaquePointer) {
        if (WinHttpCloseHandle(h) != 0) return

        val error = GetLastError()
        winHttpLogger.warn("Failed to close WinHTTP handle: error $error (${getErrorMessage(error)})")
        val (failures, failureCode, secureFlags) = synchronized(lock) {
            if (pendingCloseError == null && error != 0u) {
                pendingCloseError = error
            }
            val code = pendingCloseError ?: error
            val detached = ArrayList<((UInt, UInt) -> Unit)>(handlers.size)
            for (pending in handlers.values) {
                pending.failure?.let(detached::add)
                pending.success = null
                pending.failure = null
            }
            Triple(detached, code, lastSecureFailureFlags)
        }
        for (failure in failures) {
            failure(failureCode, secureFlags)
        }
    }

    fun createException(
        message: String,
        errorCode: UInt,
        status: WinHttpCallbackStatus,
        secureFailureFlags: UInt = synchronized(lock) { lastSecureFailureFlags },
    ): Exception {
        val isSecureError = errorCode == ERROR_WINHTTP_SECURE_FAILURE.toUInt() ||
            errorCode == ERROR_WINHTTP_SECURE_CHANNEL_ERROR.toUInt()
        val detailedMessage = if (isSecureError && secureFailureFlags != 0u) {
            "$message (TLS flags: ${formatSecureFailureFlags(secureFailureFlags)})"
        } else {
            message
        }
        return getWinHttpException(
            detailedMessage,
            errorCode,
            connectTimeout = status == WinHttpCallbackStatus.SendRequestComplete,
        )
    }

    fun dispatch(status: UInt, info: LPVOID?, length: DWORD) {
        when (status) {
            WinHttpCallbackStatus.HandleClosing.value -> {
                onHandleClosing()
            }

            WinHttpCallbackStatus.SecureFailure.value -> {
                if (info != null && length >= sizeOf<DWORDVar>().convert<DWORD>()) {
                    val flags = info.reinterpret<DWORDVar>().pointed.value
                    synchronized(lock) {
                        lastSecureFailureFlags = lastSecureFailureFlags or flags
                    }
                }
            }

            WinHttpCallbackStatus.RequestError.value -> {
                dispatchRequestError(info, length)
            }

            else -> {
                val pending = synchronized(lock) {
                    if (status == WinHttpCallbackStatus.SendRequestComplete.value) {
                        lastSecureFailureFlags = 0u
                    }
                    handlers.remove(status)
                } ?: return
                pending.pinned?.unpin()
                pending.success?.invoke(info, length)
            }
        }
    }

    private fun dispatchRequestError(info: LPVOID?, length: DWORD) {
        val hasAsyncResult = info != null && length >= sizeOf<WINHTTP_ASYNC_RESULT>().convert<DWORD>()
        val dwError: UInt = if (hasAsyncResult) {
            info.reinterpret<WINHTTP_ASYNC_RESULT>().pointed.dwError
        } else {
            winHttpLogger.warn("WinHTTP REQUEST_ERROR received with insufficient statusInfo length: $length")
            0u
        }

        if (!isWebSocket) {
            val (pendingList, effectiveError, secureFlags) = synchronized(lock) {
                val list = handlers.values.toList()
                handlers.clear()
                Triple(list, resolveCancelledErrorLocked(dwError), lastSecureFailureFlags)
            }
            for (pending in pendingList) {
                pending.pinned?.unpin()
            }
            for (pending in pendingList) {
                pending.failure?.invoke(effectiveError, secureFlags)
            }
            return
        }

        val targetStatus = if (info != null && length >= sizeOf<WINHTTP_WEB_SOCKET_ASYNC_RESULT>().convert<DWORD>()) {
            when (info.reinterpret<WINHTTP_WEB_SOCKET_ASYNC_RESULT>().pointed.Operation) {
                WINHTTP_WEB_SOCKET_SEND_OPERATION -> WinHttpCallbackStatus.WriteComplete
                WINHTTP_WEB_SOCKET_RECEIVE_OPERATION -> WinHttpCallbackStatus.ReadComplete
                WINHTTP_WEB_SOCKET_SHUTDOWN_OPERATION -> WinHttpCallbackStatus.ShutdownComplete
                else -> null
            }
        } else {
            null
        }

        if (targetStatus == null) {
            synchronized(lock) {
                if (pendingCloseError == null && dwError != 0u) {
                    pendingCloseError = dwError
                }
            }
            closeHandle()
            return
        }

        val (pending, effectiveError, secureFlags) = synchronized(lock) {
            Triple(
                handlers.remove(targetStatus.value),
                resolveCancelledErrorLocked(dwError),
                lastSecureFailureFlags,
            )
        }
        if (pending != null) {
            pending.pinned?.unpin()
            pending.failure?.invoke(effectiveError, secureFlags)
        }
    }

    private fun resolveCancelledErrorLocked(dwError: UInt): UInt {
        return if (dwError == ERROR_WINHTTP_OPERATION_CANCELLED.toUInt()) {
            pendingCloseError ?: dwError
        } else {
            dwError
        }
    }

    private fun onHandleClosing() {
        if (!WinHttpCallbacks.unregister(contextId)) return
        val (pendingList, errorCode, secureFlags) = synchronized(lock) {
            val list = handlers.values.toList()
            handlers.clear()
            Triple(
                list,
                pendingCloseError ?: ERROR_WINHTTP_OPERATION_CANCELLED.toUInt(),
                lastSecureFailureFlags,
            )
        }
        for (pending in pendingList) {
            pending.pinned?.unpin()
        }
        try {
            for (pending in pendingList) {
                pending.failure?.invoke(errorCode, secureFlags)
            }
        } finally {
            connect.releaseChild()
        }
    }

    private companion object {
        private val secureFailureFlagNames: List<Pair<UInt, String>> = listOf(
            WINHTTP_CALLBACK_STATUS_FLAG_CERT_REV_FAILED.toUInt() to "CERT_REV_FAILED",
            WINHTTP_CALLBACK_STATUS_FLAG_INVALID_CERT.toUInt() to "INVALID_CERT",
            WINHTTP_CALLBACK_STATUS_FLAG_CERT_REVOKED.toUInt() to "CERT_REVOKED",
            WINHTTP_CALLBACK_STATUS_FLAG_INVALID_CA.toUInt() to "INVALID_CA",
            WINHTTP_CALLBACK_STATUS_FLAG_CERT_CN_INVALID.toUInt() to "CERT_CN_INVALID",
            WINHTTP_CALLBACK_STATUS_FLAG_CERT_DATE_INVALID.toUInt() to "CERT_DATE_INVALID",
            WINHTTP_CALLBACK_STATUS_FLAG_CERT_WRONG_USAGE.toUInt() to "CERT_WRONG_USAGE",
            WINHTTP_CALLBACK_STATUS_FLAG_SECURITY_CHANNEL_ERROR to "SECURITY_CHANNEL_ERROR",
        )

        private val knownSecureFailureMask: UInt =
            secureFailureFlagNames.fold(0u) { acc, (flag, _) -> acc or flag }

        private fun formatSecureFailureFlags(flags: UInt): String {
            val parts = mutableListOf<String>()
            for ((flag, name) in secureFailureFlagNames) {
                if ((flags and flag) != 0u) parts.add(name)
            }
            val unknown = flags and knownSecureFailureMask.inv()
            if (unknown != 0u) {
                parts.add("0x${unknown.toString(16)}")
            }
            return parts.joinToString("|")
        }
    }
}
