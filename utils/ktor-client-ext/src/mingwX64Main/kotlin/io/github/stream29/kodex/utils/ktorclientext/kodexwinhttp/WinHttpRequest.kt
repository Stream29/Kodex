/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp

import io.ktor.client.engine.*
import io.ktor.client.engine.winhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.WEBSOCKETS_KEY
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.core.*
import kotlinx.cinterop.*
import kotlinx.coroutines.ensureActive
import platform.windows.DWORD
import platform.windows.DWORDVar
import platform.windows.ERROR_INSUFFICIENT_BUFFER
import platform.windows.GetLastError
import platform.windows.SECURITY_FLAG_IGNORE_CERT_CN_INVALID
import platform.windows.SECURITY_FLAG_IGNORE_CERT_DATE_INVALID
import platform.windows.SECURITY_FLAG_IGNORE_UNKNOWN_CA
import platform.winhttp.*
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalForeignApi::class)
internal class WinHttpRequest(
    private val connect: WinHttpConnect,
    data: HttpRequestData,
    config: WinHttpClientEngineConfig
) : Closeable {
    private val requestState: WinHttpHandleState

    private val attributes = data.attributes

    init {
        // Try using explicitly specified HTTP protocol version
        val protocolVersion = config.protocolVersion
        val httpVersion = when (protocolVersion) {
            HttpProtocolVersion.HTTP_1_0 -> protocolVersion.toString()
            HttpProtocolVersion.HTTP_1_1 -> protocolVersion.toString()
            else -> null
        }

        val hRequest = try {
            connect.openRequest(data.method, data.url, httpVersion)
                ?: throw getWinHttpException("Unable to open request")
        } catch (failure: Throwable) {
            connect.releaseChild()
            throw failure
        }
        val state = WinHttpHandleState(connect, isWebSocket = false)
        try {
            configureTimeouts(hRequest, data)
            configureFeatures(hRequest)
            enableHttpProtocols(hRequest, protocolVersion)
            if (!config.sslVerify) disableTlsVerification(hRequest)
            setContextValue(hRequest, state.contextId)
            installStatusCallback(hRequest)
        } catch (failure: Throwable) {
            state.disposeUnattached()
            if (WinHttpCloseHandle(hRequest) == 0) {
                val error = GetLastError()
                winHttpLogger.warn(
                    "Failed to close unattached WinHTTP request handle: error $error (${getErrorMessage(error)})"
                )
            }
            connect.releaseChild()
            throw failure
        }
        state.attachHandle(hRequest)
        requestState = state
    }

    fun upgradeToWebSocket() {
        requestState.withHandle { hRequest ->
            if (WinHttpSetOption(hRequest, WINHTTP_OPTION_UPGRADE_TO_WEB_SOCKET.convert(), null, 0.convert()) == 0) {
                throw getWinHttpException("Unable to request WebSocket upgrade")
            }
        }
    }

    /**
     * Sends request with headers to remote server. WinHTTP executes request asynchronously,
     * where to receive notifications about operations used callback function with context.
     *
     * @param headers is request headers.
     * @param totalLength is the total request body length in bytes, or `WINHTTP_IGNORE_REQUEST_TOTAL_LENGTH` (`0u`).
     */
    suspend fun sendRequest(headers: Map<String, String>, totalLength: UInt) {
        requestState.awaitOperation(
            status = WinHttpCallbackStatus.SendRequestComplete,
            errorMessage = ERROR_FAILED_TO_SEND_REQUEST,
            result = { _, _ -> },
        ) { hRequest, _ ->
            val headersString = headers.map {
                "${it.key}: ${it.value}"
            }.joinToString("\r\n")

            // Send request
            if (WinHttpSendRequest(
                    hRequest,
                    headersString,
                    headersString.length.convert(),
                    WINHTTP_NO_REQUEST_DATA,
                    0.convert(),
                    totalLength,
                    requestState.contextId.convert()
                ) == 0
            ) {
                val errorCode = GetLastError()
                throw requestState.createException(
                    ERROR_FAILED_TO_SEND_REQUEST,
                    errorCode,
                    WinHttpCallbackStatus.SendRequestComplete,
                )
            }
        }
    }

    /**
     * Writes request body data.
     *
     * @param buffer is source buffer.
     * @param length is a number of bytes to write.
     */
    suspend fun writeData(buffer: ByteArray, length: Int = buffer.size) {
        requestState.awaitOperation(
            status = WinHttpCallbackStatus.WriteComplete,
            errorMessage = ERROR_FAILED_TO_WRITE_REQUEST,
            buffer = buffer,
            length = length,
            result = { _, _ -> },
        ) { hRequest, pinned ->
            if (WinHttpWriteData(hRequest, pinned?.addressOf(0), length.convert(), null) == 0) {
                throw getWinHttpException(ERROR_FAILED_TO_WRITE_REQUEST)
            }
        }
    }

    /**
     * Request server to send a response.
     */
    suspend fun getResponse(): WinHttpResponseData {
        requestState.awaitOperation(
            status = WinHttpCallbackStatus.HeadersAvailable,
            errorMessage = ERROR_FAILED_TO_RECEIVE_RESPONSE,
            result = { _, _ -> },
        ) { hRequest, _ ->
            if (WinHttpReceiveResponse(hRequest, null) == 0) {
                throw getWinHttpException(ERROR_FAILED_TO_RECEIVE_RESPONSE)
            }
        }
        return getResponseData()
    }

    /**
     * Construct a body after receiving response headers.
     */
    private fun getResponseData(): WinHttpResponseData = requestState.withHandle { hRequest ->
        memScoped {
            val dwStatusCode = alloc<UIntVar>()
            val dwSize = alloc<UIntVar> {
                value = UINT_SIZE
            }

            // Get status code
            val statusCodeFlags = WINHTTP_QUERY_STATUS_CODE or WINHTTP_QUERY_FLAG_NUMBER
            if (WinHttpQueryHeaders(
                    hRequest,
                    statusCodeFlags.convert(),
                    null,
                    dwStatusCode.ptr,
                    dwSize.ptr,
                    null
                ) == 0
            ) {
                throw getWinHttpException("Failed to query status code")
            }

            val httpVersion = if (isHttp2Response(hRequest)) {
                "HTTP/2.0"
            } else {
                getHeader(hRequest, WINHTTP_QUERY_VERSION)
            }

            WinHttpResponseData(
                statusCode = dwStatusCode.value.convert(),
                httpProtocol = httpVersion,
                headers = getHeader(hRequest, WINHTTP_QUERY_RAW_HEADERS_CRLF)
            )
        }
    }

    /**
     * Requests a number of available bytes of response body.
     */
    suspend fun queryDataAvailable(): Int {
        return requestState.awaitOperation(
            status = WinHttpCallbackStatus.DataAvailable,
            errorMessage = ERROR_FAILED_TO_QUERY_DATA,
            result = { info, length ->
                check(info != null && length >= sizeOf<DWORDVar>().convert<DWORD>()) {
                    "Invalid WinHTTP data available payload length: $length"
                }
                info.reinterpret<DWORDVar>().pointed.value.toInt()
            },
        ) { hRequest, _ ->
            if (WinHttpQueryDataAvailable(hRequest, null) == 0) {
                throw getWinHttpException(ERROR_FAILED_TO_QUERY_DATA)
            }
        }
    }

    /**
     * Reads a response body into buffer.
     *
     * @param buffer is target buffer.
     * @param length is number of bytes to read.
     */
    suspend fun readData(buffer: ByteArray, length: Int): Int {
        return requestState.awaitOperation(
            status = WinHttpCallbackStatus.ReadComplete,
            errorMessage = ERROR_FAILED_TO_READ_RESPONSE,
            buffer = buffer,
            length = length,
            result = { _, lengthRead -> lengthRead.toInt() },
        ) { hRequest, pinned ->
            if (WinHttpReadData(hRequest, pinned?.addressOf(0), length.convert(), null) == 0) {
                throw getWinHttpException(ERROR_FAILED_TO_READ_RESPONSE)
            }
        }
    }

    /**
     * Creates a new WebSocket.
     *
     * @param callContext is call context.
     */
    @OptIn(InternalAPI::class)
    fun createWebSocket(callContext: CoroutineContext): WinHttpWebSocket {
        callContext.ensureActive()
        val wsConfig = attributes[WEBSOCKETS_KEY]
        val wsState = WinHttpHandleState(connect, isWebSocket = true)
        try {
            requestState.withHandle { hRequest ->
                val hWebSocket = WinHttpWebSocketCompleteUpgrade(hRequest, wsState.contextId.convert())
                    ?: throw getWinHttpException("Unable to upgrade websocket")
                connect.acquireChild()
                wsState.attachHandle(hWebSocket)
            }
        } catch (failure: Throwable) {
            wsState.disposeUnattached()
            throw failure
        }
        requestState.closeHandle()
        return try {
            WinHttpWebSocket(wsState, callContext, wsConfig.channelsConfig)
        } catch (failure: Throwable) {
            wsState.closeHandle()
            throw failure
        }
    }

    @OptIn(InternalAPI::class)
    private fun configureTimeouts(hRequest: COpaquePointer, data: HttpRequestData) {
        val timeout = data.getCapabilityOrNull(HttpTimeoutCapability) ?: return
        hRequest.setTimeouts(
            connectTimeout = timeout.connectTimeoutMillis?.let(::convertLongTimeoutToIntWithInfiniteAsZero)
                ?: DEFAULT_CONNECT_TIMEOUT,
            socketTimeout = timeout.socketTimeoutMillis?.let(::convertLongTimeoutToIntWithInfiniteAsZero)
                ?: DEFAULT_SOCKET_TIMEOUT,
        )
    }

    /**
     * Disables built-in features which are handled by Ktor client.
     */
    private fun configureFeatures(hRequest: COpaquePointer) = memScoped {
        val options = alloc<DWORDVar> {
            value = (WINHTTP_DISABLE_COOKIES or WINHTTP_DISABLE_REDIRECTS).convert()
        }

        if (WinHttpSetOption(
                hRequest,
                WINHTTP_OPTION_DISABLE_FEATURE.convert(),
                options.ptr,
                sizeOf<DWORDVar>().convert()
            ) == 0
        ) {
            throw getWinHttpException("Unable to configure request options")
        }
    }

    private fun setContextValue(hRequest: COpaquePointer, contextId: ULong) = memScoped {
        val value = alloc<ULongVar> {
            this.value = contextId
        }
        if (WinHttpSetOption(
                hRequest,
                WINHTTP_OPTION_CONTEXT_VALUE.convert(),
                value.ptr,
                sizeOf<ULongVar>().convert()
            ) == 0
        ) {
            throw getWinHttpException("Unable to set request context")
        }
    }

    /**
     * Receive status callbacks about completions, TLS failures, handle lifecycle, and WS shutdown.
     */
    private fun installStatusCallback(hRequest: COpaquePointer) {
        val notifications = (
            WINHTTP_CALLBACK_FLAG_ALL_COMPLETIONS or
                WINHTTP_CALLBACK_FLAG_SECURE_FAILURE or
                WINHTTP_CALLBACK_FLAG_HANDLES or
                WINHTTP_CALLBACK_STATUS_SHUTDOWN_COMPLETE
            ).convert<UInt>()

        val oldStatusCallback = WinHttpSetStatusCallback(
            hRequest,
            staticCFunction(::winHttpCallback),
            notifications,
            0.convert()
        )
        if (oldStatusCallback?.rawValue?.toLong() == WINHTTP_INVALID_STATUS_CALLBACK) {
            throw getWinHttpException("Unable to set request callback", GetLastError())
        }
    }

    /**
     * Enables requested HTTP protocols.
     *
     * @param protocolVersion is required protocol version.
     */
    private fun enableHttpProtocols(hRequest: COpaquePointer, protocolVersion: HttpProtocolVersion) = memScoped {
        if (protocolVersion != HttpProtocolVersion.HTTP_2_0) return@memScoped
        val flags = alloc<UIntVar> {
            value = WINHTTP_PROTOCOL_FLAG_HTTP2.convert()
        }
        WinHttpSetOption(hRequest, WINHTTP_OPTION_ENABLE_HTTP_PROTOCOL, flags.ptr, UINT_SIZE)
    }

    /**
     * Disables TLS verification for testing purposes.
     */
    private fun disableTlsVerification(hRequest: COpaquePointer) = memScoped {
        val flags = alloc<UIntVar> {
            value = (
                SECURITY_FLAG_IGNORE_UNKNOWN_CA or
                    SECURITY_FLAG_IGNORE_CERT_WRONG_USAGE or
                    SECURITY_FLAG_IGNORE_CERT_CN_INVALID or
                    SECURITY_FLAG_IGNORE_CERT_DATE_INVALID
                ).convert()
        }
        if (WinHttpSetOption(hRequest, WINHTTP_OPTION_SECURITY_FLAGS.convert(), flags.ptr, UINT_SIZE) == 0) {
            throw getWinHttpException("Unable to disable TLS verification")
        }
    }

    /**
     * Gets a string length in bytes.
     */
    private fun getLength(dwSize: UIntVar) = (dwSize.value / sizeOf<ShortVar>().convert()).convert<Int>()

    /**
     * Returns a header value.
     *
     * @param headerId is header identifier.
     */
    private fun getHeader(hRequest: COpaquePointer, headerId: Int): String = memScoped {
        val dwSize = alloc<UIntVar>()

        // Get header length
        if (WinHttpQueryHeaders(hRequest, headerId.convert(), null, null, dwSize.ptr, null) == 0) {
            val errorCode = GetLastError()
            if (errorCode != ERROR_INSUFFICIENT_BUFFER.convert<UInt>()) {
                throw getWinHttpException("Unable to query response headers length", errorCode)
            }
        }

        // Read header into buffer
        val buffer = allocArray<ShortVar>(getLength(dwSize) + 1)
        if (WinHttpQueryHeaders(hRequest, headerId.convert(), null, buffer, dwSize.ptr, null) == 0) {
            throw getWinHttpException("Unable to query response headers")
        }

        buffer.toKStringFromUtf16()
    }

    /**
     * Gets an HTTP protocol version from server response.
     */
    private fun isHttp2Response(hRequest: COpaquePointer): Boolean = memScoped {
        val flags = alloc<UIntVar>()
        val dwSize = alloc<UIntVar> {
            value = UINT_SIZE
        }
        WinHttpQueryOption(hRequest, WINHTTP_OPTION_HTTP_PROTOCOL_USED, flags.ptr, dwSize.ptr) != 0 &&
            (flags.value.convert<Int>() and WINHTTP_PROTOCOL_FLAG_HTTP2) != 0
    }

    override fun close() {
        requestState.closeHandle()
    }

    companion object {
        private const val WINHTTP_OPTION_ENABLE_HTTP_PROTOCOL = 133u
        private const val WINHTTP_OPTION_HTTP_PROTOCOL_USED = 134u
        private const val WINHTTP_PROTOCOL_FLAG_HTTP2 = 0x1
        private const val WINHTTP_INVALID_STATUS_CALLBACK: Long = -1
        private val WINHTTP_NO_REQUEST_DATA = null

        private val UINT_SIZE: UInt = sizeOf<UIntVar>().convert()

        private const val ERROR_FAILED_TO_SEND_REQUEST = "Failed to send request"
        private const val ERROR_FAILED_TO_WRITE_REQUEST = "Failed to write request data"
        private const val ERROR_FAILED_TO_RECEIVE_RESPONSE = "Failed to receive response"
        private const val ERROR_FAILED_TO_QUERY_DATA = "Failed to query data length"
        private const val ERROR_FAILED_TO_READ_RESPONSE = "Failed to read response data"
    }
}
