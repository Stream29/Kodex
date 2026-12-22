/*
 * Copyright 2014-2022 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexwinhttp

import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlin.coroutines.*

@OptIn(DelicateCoroutinesApi::class)
internal fun WinHttpRequest.readBody(callContext: CoroutineContext): ByteReadChannel {
    return GlobalScope.writer(callContext) {
        val readBuffer = ByteArray(4096)
        while (callContext.isActive) {
            val availableBytes = queryDataAvailable()
            if (availableBytes <= 0) {
                break
            }
            val bytesToRead = minOf(availableBytes, readBuffer.size)
            val readBytes = readData(readBuffer, bytesToRead)
            channel.writeFully(readBuffer, 0, readBytes)
            channel.flush()
        }
    }.channel
}
