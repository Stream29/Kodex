/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp

import io.ktor.http.*
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.locks.*
import io.ktor.utils.io.core.*
import kotlinx.atomicfu.*
import kotlinx.cinterop.*
import platform.windows.*
import platform.winhttp.*

@OptIn(ExperimentalForeignApi::class)
internal typealias WinHttpStatusHandler = (statusInfo: LPVOID?, statusInfoLength: DWORD) -> Unit

@OptIn(ExperimentalForeignApi::class, InternalAPI::class)
internal class WinHttpConnect(
    private val hConnect: COpaquePointer
) : Closeable {

    private val closed = atomic(false)

    private val lock = SynchronizedObject()
    private class Pending(val success: WinHttpStatusHandler, val failure: ((UInt) -> Unit)?)
    private val handlers = mutableMapOf<UInt, Pending>()
    val contextId = WinHttpCallbacks.register(this)

    /**
     * Opens an HTTP request to the target server.
     * @param method is request method.
     * @param url is request URL.
     * @param chunkedMode is request body chunking mode.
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

    @OptIn(ExperimentalForeignApi::class)
    fun on(status: WinHttpCallbackStatus, failure: ((UInt) -> Unit)? = null, handler: WinHttpStatusHandler) {
        synchronized(lock) {
            check(!closed.value) { "WinHTTP connection is closed" }
            check(status.value !in handlers) { "WinHTTP operation already pending: $status" }
            handlers[status.value] = Pending(handler, failure)
        }
    }

    fun withdraw(status: WinHttpCallbackStatus, handler: WinHttpStatusHandler): Boolean = synchronized(lock) {
        if (handlers[status.value]?.success !== handler) return@synchronized false
        handlers.remove(status.value)
        true
    }

    fun dispatch(status: UInt, info: LPVOID?, length: DWORD) {
        if (status == WinHttpCallbackStatus.RequestError.value || status == WinHttpCallbackStatus.SecureFailure.value) {
            val error = if (status == WinHttpCallbackStatus.RequestError.value) {
                info?.reinterpret<WINHTTP_ASYNC_RESULT>()?.pointed?.dwError
            } else info?.reinterpret<UIntVar>()?.pointed?.value
            // A failed WebSocket transport must settle both pending directions.
            val pending = synchronized(lock) {
                val callbacks = handlers.values.mapNotNull { it.failure }
                handlers.clear()
                callbacks
            }
            pending.forEach { it(error ?: 0u) }
            return
        }
        val handler = synchronized(lock) { handlers.remove(status) }
        handler?.success?.invoke(info, length)
    }

    @OptIn(ExperimentalForeignApi::class)
    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return

        WinHttpCallbacks.unregister(contextId)
        synchronized(lock) { handlers.clear() }
        WinHttpCloseHandle(hConnect)
    }

    companion object {
        private const val WINHTTP_FLAG_AUTOMATIC_CHUNKING = 0x00000200
        private val WINHTTP_NO_REFERER = null
        private val WINHTTP_DEFAULT_ACCEPT_TYPES = null
    }
}
