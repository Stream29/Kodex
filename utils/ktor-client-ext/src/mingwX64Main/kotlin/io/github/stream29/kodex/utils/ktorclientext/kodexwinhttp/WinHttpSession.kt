/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp

import io.ktor.client.engine.*
import io.ktor.client.engine.winhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.core.*
import io.ktor.utils.io.locks.*
import kotlinx.cinterop.*
import platform.windows.GetLastError
import platform.winhttp.*

@OptIn(ExperimentalForeignApi::class, InternalAPI::class)
internal class WinHttpSession(private val config: WinHttpClientEngineConfig) : Closeable {

    private val hSession: COpaquePointer
    private val sessionLock = SynchronizedObject()
    private var closing = false
    private var activeConnections = 0

    init {
        hSession = WinHttpOpen(
            WINHTTP_NO_USER_AGENT,
            WINHTTP_ACCESS_TYPE_DEFAULT_PROXY.convert(),
            WINHTTP_NO_PROXY_NAME,
            WINHTTP_NO_PROXY_BYPASS,
            WINHTTP_FLAG_ASYNC.convert()
        ) ?: throw getWinHttpException("Unable to create session")

        try {
            setSecurityProtocols(config.securityProtocols)
            hSession.setTimeouts(DEFAULT_CONNECT_TIMEOUT, DEFAULT_SOCKET_TIMEOUT)
            config.proxy?.let { setProxy(it) }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun createRequest(data: HttpRequestData): WinHttpRequest {
        synchronized(sessionLock) {
            check(!closing) { "WinHTTP session is closed" }
            activeConnections++
        }
        val hConnect = try {
            WinHttpConnect(hSession, data.url.host, data.url.port.convert(), 0.convert())
                ?: throw getWinHttpException("Unable to create connection")
        } catch (failure: Throwable) {
            releaseConnection()
            throw failure
        }
        val connect = WinHttpConnect(hConnect, onClosed = ::releaseConnection)
        return WinHttpRequest(connect, data, config)
    }

    private fun releaseConnection() {
        val shouldClose = synchronized(sessionLock) {
            check(activeConnections > 0) { "WinHTTP session connection refcount underflow" }
            activeConnections--
            closing && activeConnections == 0
        }
        if (shouldClose) {
            closeSessionHandle()
        }
    }

    private fun setSecurityProtocols(protocol: WinHttpSecurityProtocol) = memScoped {
        val options = alloc<UIntVar> {
            value = when (protocol) {
                WinHttpSecurityProtocol.Default -> 0u
                WinHttpSecurityProtocol.Tls10 -> 0x80u
                WinHttpSecurityProtocol.Tls11 -> 0x200u
                WinHttpSecurityProtocol.Tls12 -> 0x800u
                WinHttpSecurityProtocol.Tls13 -> 0x2000u
            }
        }
        val dwSize = sizeOf<UIntVar>().convert<UInt>()
        WinHttpSetOption(hSession, WINHTTP_OPTION_SECURE_PROTOCOLS.convert(), options.ptr, dwSize)
    }

    private fun setProxy(proxy: ProxyConfig) = memScoped {
        when (val type = proxy.type) {
            ProxyType.HTTP -> {
                val proxyInfo = alloc<WINHTTP_PROXY_INFO> {
                    dwAccessType = WINHTTP_ACCESS_TYPE_NAMED_PROXY.convert()
                    lpszProxy = proxy.url.toString().wcstr.ptr
                }

                if (WinHttpSetOption(
                        hSession,
                        WINHTTP_OPTION_PROXY.convert(),
                        proxyInfo.ptr,
                        sizeOf<WINHTTP_PROXY_INFO>().convert()
                    ) == 0
                ) {
                    throw getWinHttpException("Unable to set proxy")
                }
            }

            else -> throw IllegalStateException("Proxy of type $type is unsupported by WinHTTP engine.")
        }
    }

    override fun close() {
        val shouldClose = synchronized(sessionLock) {
            if (closing) return
            closing = true
            activeConnections == 0
        }
        if (shouldClose) {
            closeSessionHandle()
        }
    }

    private fun closeSessionHandle() {
        if (WinHttpCloseHandle(hSession) == 0) {
            val error = GetLastError()
            winHttpLogger.warn("Failed to close WinHTTP session handle: error $error (${getErrorMessage(error)})")
        }
    }

    companion object {
        private val WINHTTP_NO_PROXY_NAME = null
        private val WINHTTP_NO_PROXY_BYPASS = null
        private val WINHTTP_NO_USER_AGENT = null
    }
}

internal const val DEFAULT_CONNECT_TIMEOUT = 60_000
internal const val DEFAULT_SOCKET_TIMEOUT = 30_000
private const val DEFAULT_RESOLVE_TIMEOUT = 10_000

/**
 * Sets timeouts on a session or request handle. Timeouts set on a request handle override the session ones.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun COpaquePointer.setTimeouts(connectTimeout: Int, socketTimeout: Int) {
    if (WinHttpSetTimeouts(this, DEFAULT_RESOLVE_TIMEOUT, connectTimeout, socketTimeout, socketTimeout) == 0) {
        throw getWinHttpException("Unable to set timeouts")
    }
}
