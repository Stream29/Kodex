package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.environment.host.BoundedByteStream
import io.github.stream29.kodex.environment.host.BoundedByteStream.Claim
import io.github.stream29.kodex.environment.host.BoundedByteStreamFactory
import io.github.stream29.kodex.utils.redis.RedisBoundedByteStream
import kotlin.time.Duration

public class CloudByteStreams(private val streams: RedisBoundedByteStream) : BoundedByteStreamFactory {
    override suspend fun create(
        id: String, owner: String, direction: String, generation: Long,
        creatorWrites: Boolean, ttl: Duration, metadata: String,
    ): BoundedByteStream = Endpoint(streams.create(id, owner, direction, generation, creatorWrites, ttl, metadata))

    override suspend fun claim(id: String, owner: String, direction: String): Claim =
        when (val result = streams.claim(id, owner, direction)) {
            is RedisBoundedByteStream.Claim.Accepted -> Claim.Accepted(Endpoint(result.endpoint))
            RedisBoundedByteStream.Claim.Forbidden -> Claim.Forbidden
            RedisBoundedByteStream.Claim.WrongDirection -> Claim.WrongDirection
            RedisBoundedByteStream.Claim.Gone -> Claim.Gone
        }

    private class Endpoint(private val endpoint: RedisBoundedByteStream.Endpoint) : BoundedByteStream {
        override val chunkBytes get() = RedisBoundedByteStream.ChunkBytes
        override val generation get() = endpoint.generation
        override val metadata get() = endpoint.metadata
        override suspend fun awaitClaimed() = endpoint.awaitClaimed()
        override suspend fun isClaimed() = endpoint.isClaimed()
        override suspend fun send(bytes: ByteArray) = endpoint.send(bytes)
        override suspend fun finish(receipt: String) = endpoint.finish(receipt)
        override suspend fun consume(sink: suspend (ByteArray) -> Unit) = endpoint.consume(sink)
        override suspend fun complete(receipt: String) = endpoint.complete(receipt)
        override suspend fun awaitCompletion() = endpoint.awaitCompletion()
        override suspend fun cancel() = endpoint.cancel()
        override suspend fun awaitCancellation(): Nothing = endpoint.awaitCancellation()
    }
}
