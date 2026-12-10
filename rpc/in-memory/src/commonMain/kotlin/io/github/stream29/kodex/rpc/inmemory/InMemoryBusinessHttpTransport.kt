package io.github.stream29.kodex.rpc.inmemory

import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Runs one scripted HTTP exchange per open, with no network or implicit retry. */
public class InMemoryBusinessHttpTransport(
    private val handle: suspend (BusinessHttpRequest) -> Response,
) : BusinessHttpTransport {
    /** Returning this value publishes headers; [body] is then collected in the request's owner. */
    public class Response(
        public val status: Int,
        public val contentType: String?,
        public val requestId: String?,
        public val body: Flow<ByteArray> = emptyFlow(),
    )

    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
        currentCoroutineContext().ensureActive()
        val headers = CompletableDeferred<BusinessHttpReply>()
        val chunks = Channel<ByteArray>(Channel.RENDEZVOUS)
        fun fail(cause: Throwable) {
            headers.completeExceptionally(cause)
            chunks.close(cause)
        }
        val producer = owner.launch {
            try {
                val response = handle(request)
                headers.complete(Reply(response, chunks, coroutineContext.job))
                response.body.collect { chunk ->
                    if (chunk.isNotEmpty()) chunks.send(chunk.copyOf())
                }
                chunks.close()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                fail(cause)
            }
        }
        // Also covers an owner cancelled before the producer starts.
        producer.invokeOnCompletion { cause -> if (cause != null) fail(cause) }
        return try {
            headers.await()
        } catch (cause: Throwable) {
            producer.cancel()
            throw cause
        }
    }

    /** A reply has one reader; closing it may run concurrently with a suspended read. */
    private class Reply(
        response: Response,
        private val chunks: Channel<ByteArray>,
        private val producer: Job,
    ) : BusinessHttpReply {
        override val status: Int = response.status
        override val contentType: String? = response.contentType
        override val requestId: String? = response.requestId
        private val lifetime = Job()
        private var chunk = ByteArray(0)
        private var position = 0

        override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
            require(offset in 0..destination.size && length in 1..(destination.size - offset))
            currentCoroutineContext().ensureActive()
            lifetime.ensureActive()
            if (producer.isCancelled) producer.ensureActive()
            if (position == chunk.size) {
                val next = chunks.receiveCatching()
                lifetime.ensureActive()
                next.exceptionOrNull()?.let { throw it }
                chunk = next.getOrNull() ?: return -1
                position = 0
            }
            val count = minOf(length, chunk.size - position)
            chunk.copyInto(destination, offset, position, position + count)
            position += count
            return count
        }

        override fun close() {
            lifetime.cancel()
            chunks.cancel()
            producer.cancel()
        }
    }
}
