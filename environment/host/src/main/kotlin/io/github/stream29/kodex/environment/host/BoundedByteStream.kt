package io.github.stream29.kodex.environment.host

import kotlin.time.Duration

public interface BoundedByteStreamFactory {
    public suspend fun create(
        id: String, owner: String, direction: String, generation: Long,
        creatorWrites: Boolean, ttl: Duration, metadata: String,
    ): BoundedByteStream
    public suspend fun claim(id: String, owner: String, direction: String): BoundedByteStream.Claim
}

public interface BoundedByteStream {
    public sealed interface Claim {
        public class Accepted(public val endpoint: BoundedByteStream) : Claim
        public data object Forbidden : Claim
        public data object WrongDirection : Claim
        public data object Gone : Claim
    }

    public val chunkBytes: Int
    public val generation: Long
    public val metadata: String
    public suspend fun awaitClaimed()
    public suspend fun isClaimed(): Boolean
    public suspend fun send(bytes: ByteArray)
    public suspend fun finish(receipt: String)
    public suspend fun consume(sink: suspend (ByteArray) -> Unit): String
    public suspend fun complete(receipt: String)
    public suspend fun awaitCompletion(): String
    public suspend fun cancel()
    public suspend fun awaitCancellation(): Nothing
}
