package io.github.stream29.kodex.acp.backend

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Serializes snapshot + subscription with the single local writer for each text key. */
internal class AcpActiveText(
    private val read: suspend (String) -> String?,
    private val append: suspend (String, String) -> Unit,
    private val clear: suspend (String) -> Unit,
) {
    private class Shard {
        val mutex = Mutex()
        val followers = mutableMapOf<String, MutableSet<Channel<String>>>()
    }

    private val shards = Array(16) { Shard() }
    private fun shard(key: String) = shards[key.hashCode() and (shards.size - 1)]

    fun follow(key: String): Flow<String> = flow {
        val shard = shard(key)
        val chunks = Channel<String>(32)
        val snapshot = shard.mutex.withLock {
            val text = read(key)?.takeIf { it.isNotEmpty() } ?: return@flow
            shard.followers.getOrPut(key) { mutableSetOf() }.add(chunks)
            text
        }
        try {
            emit(snapshot)
            for (chunk in chunks) emit(chunk)
        } finally {
            chunks.cancel()
            withContext(NonCancellable) {
                shard.mutex.withLock {
                    val followers = shard.followers[key] ?: return@withLock
                    followers.remove(chunks)
                    if (followers.isEmpty()) shard.followers.remove(key)
                }
            }
        }
    }

    suspend fun write(key: String, chunk: String) {
        if (chunk.isEmpty()) return
        val shard = shard(key)
        shard.mutex.withLock {
            append(key, chunk)
            // A slow SSE reader must not block ACP or silently lose chunks.
            val followers = shard.followers[key] ?: return@withLock
            followers.removeIf { follower ->
                follower.trySend(chunk).isFailure.also { failed ->
                    if (failed) follower.close(IllegalStateException("ACP text follower fell behind."))
                }
            }
            if (followers.isEmpty()) shard.followers.remove(key)
        }
    }

    suspend fun finish(key: String) {
        val shard = shard(key)
        shard.mutex.withLock {
            try {
                clear(key)
            } finally {
                shard.followers.remove(key)?.forEach { it.close() }
            }
        }
    }
}
