/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp

import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.util.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import platform.winhttp.WINHTTP_IGNORE_REQUEST_TOTAL_LENGTH
import kotlin.collections.set
import kotlin.coroutines.coroutineContext

@OptIn(InternalAPI::class, ExperimentalForeignApi::class)
internal class WinHttpRequestProducer(
    private val request: WinHttpRequest,
    private val data: HttpRequestData
) {
    private val headers: Map<String, String>
    private val chunked: Boolean
    val totalLength: UInt

    init {
        val merged = data.headersToMap()
        val canonicalContentLength = merged[HttpHeaders.ContentLength]?.let(::parseCanonicalContentLength)
        if (canonicalContentLength != null) {
            merged[HttpHeaders.ContentLength] = canonicalContentLength
        }
        val rawTransferEncoding = merged[HttpHeaders.TransferEncoding]

        if (data.body.isEmpty()) {
            require(rawTransferEncoding == null) {
                "Transfer-Encoding is not allowed for an empty request body"
            }
            require(canonicalContentLength == null || canonicalContentLength == "0") {
                "Non-zero Content-Length ($canonicalContentLength) is not allowed for an empty request body"
            }
        } else if (rawTransferEncoding != null) {
            validateChunkedTransferEncoding(rawTransferEncoding)
            merged.remove(HttpHeaders.ContentLength)
        } else if (canonicalContentLength == null) {
            merged[HttpHeaders.TransferEncoding] = "chunked"
        }

        headers = merged
        chunked = HttpHeaders.TransferEncoding in merged
        totalLength = merged[HttpHeaders.ContentLength]?.toUIntOrNull()
            ?: WINHTTP_IGNORE_REQUEST_TOTAL_LENGTH.convert()
    }

    fun getHeaders(): Map<String, String> = headers

    suspend fun writeBody() {
        val requestBody = data.body.toByteChannel() ?: return
        val readBuffer = ByteArray(4096)
        if (chunked) {
            writeChunkedBody(requestBody, readBuffer)
        } else {
            writeRegularBody(requestBody, readBuffer)
        }
    }

    private suspend fun writeChunkedBody(requestBody: ByteReadChannel, readBuffer: ByteArray) {
        while (true) {
            val readBytes = requestBody.readAvailable(readBuffer).takeIf { it > 0 } ?: break
            writeBodyChunk(readBuffer, readBytes)
        }
        request.writeData(chunkTerminator, chunkTerminator.size)
    }

    private suspend fun writeBodyChunk(readBuffer: ByteArray, length: Int) {
        // Write chunk length
        val chunkStart = "${length.toString(16)}\r\n".toByteArray()
        request.writeData(chunkStart, chunkStart.size)
        // Write chunk data
        request.writeData(readBuffer, length)
        // Write chunk ending
        request.writeData(chunkEnd, chunkEnd.size)
    }

    private suspend fun writeRegularBody(requestBody: ByteReadChannel, readBuffer: ByteArray) {
        while (true) {
            val readBytes = requestBody.readAvailable(readBuffer).takeIf { it > 0 } ?: break
            request.writeData(readBuffer, readBytes)
        }
    }

    private fun parseCanonicalContentLength(raw: String): String {
        val trimmed = raw.trim(::isHttpOws)
        require(trimmed.isNotEmpty() && trimmed.all { it in '0'..'9' }) {
            "Invalid Content-Length header: '$raw'"
        }
        return trimmed.trimStart('0').ifEmpty { "0" }
    }

    private fun validateChunkedTransferEncoding(raw: String) {
        val codings = parseHeaderValue(raw)
        val hasValidChunkedSuffix = codings.isNotEmpty() &&
            codings.all { it.value.isNotEmpty() } &&
            codings.last().value.equals("chunked", ignoreCase = true) &&
            codings.last().params.isEmpty() &&
            codings.dropLast(1).none { it.value.equals("chunked", ignoreCase = true) } &&
            raw.substringAfterLast(',').trim(::isHttpOws).equals("chunked", ignoreCase = true)
        require(hasValidChunkedSuffix) {
            "Unsupported Transfer-Encoding header: '$raw'"
        }
    }

    private fun HttpRequestData.headersToMap(): MutableMap<String, String> {
        val result = caseInsensitiveMap<String>()
        val secure = url.protocol.isSecure()
        forEachHeader { key, value ->
            if (secure && key.equals(HttpHeaders.ProxyAuthorization, ignoreCase = true)) return@forEachHeader
            result[key] = value
        }

        return result
    }

    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun OutgoingContent.toByteChannel(): ByteReadChannel? = when (this) {
        is OutgoingContent.ByteArrayContent -> ByteReadChannel(bytes())

        is OutgoingContent.WriteChannelContent -> GlobalScope.writer(coroutineContext) {
            writeTo(channel)
        }.channel

        is OutgoingContent.ReadChannelContent -> readFrom()

        is OutgoingContent.NoContent -> null

        is OutgoingContent.ContentWrapper -> delegate().toByteChannel()

        is OutgoingContent.ProtocolUpgrade -> throw UnsupportedContentTypeException(this)
    }

    companion object {
        private val chunkEnd = "\r\n".toByteArray()
        private val chunkTerminator = "0\r\n\r\n".toByteArray()

        private fun isHttpOws(char: Char): Boolean = char == ' ' || char == '\t'
    }
}
