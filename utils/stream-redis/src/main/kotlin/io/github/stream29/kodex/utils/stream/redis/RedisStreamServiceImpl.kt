package io.github.stream29.kodex.utils.stream.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.utils.stream.StreamEntry
import io.github.stream29.kodex.utils.stream.StreamNotFoundException
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.RedisURI
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SslOptions
import io.lettuce.core.SslVerifyMode
import io.lettuce.core.StaticCredentialsProvider
import io.lettuce.core.StreamMessage
import io.lettuce.core.XReadArgs
import io.lettuce.core.XReadArgs.StreamOffset
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.codec.StringCodec
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.TrustManagerFactory
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val logger = KotlinLogging.logger {}

/**
 * Shared TLS-capable Lettuce client handle that can be borrowed by multiple Redis services
 * (such as [RedisStreamService] and `RedisTurnStore`) so a process maintains a single
 * Netty event-loop and client resource pool.
 */
public class SharedRedisClient private constructor(
    public val config: RedisConnectionConfig,
    private val redisUri: RedisURI,
    private val client: RedisClient,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    public val isClosed: Boolean
        get() = closed.get()

    public suspend fun connectBytes(): StatefulRedisConnection<ByteArray, ByteArray> {
        checkNotClosed()
        return client.connectAsync(ByteArrayCodec.INSTANCE, redisUri).awaitRedisCancellable()
    }

    public suspend fun connectStrings(): StatefulRedisConnection<String, String> {
        checkNotClosed()
        return client.connectAsync(StringCodec.UTF8, redisUri).awaitRedisCancellable()
    }

    public suspend fun connectPubSubStrings(): StatefulRedisPubSubConnection<String, String> {
        checkNotClosed()
        return client.connectPubSubAsync(StringCodec.UTF8, redisUri).awaitRedisCancellable()
    }

    public override fun close() {
        if (!closed.compareAndSet(false, true)) return
        logger.debug { "Closing SharedRedisClient ($config)" }
        runCatching { client.shutdown(Duration.ZERO, SHUTDOWN_TIMEOUT) }
    }

    private fun checkNotClosed() {
        check(!closed.get()) { "SharedRedisClient is closed." }
    }

    public companion object {
        public fun open(config: RedisConnectionConfig): SharedRedisClient {
            val uri = buildRedisUri(config)
            val client = buildRedisClient(uri, config.tls)
            return SharedRedisClient(config = config, redisUri = uri, client = client)
        }
    }
}

/** Pre-hashed Lua script whose [sha1] digest is used for `EVALSHA` with automatic `EVAL` fallback. */
public class RedisLuaScript(public val source: String) {
    public val sha1: String = MessageDigest.getInstance("SHA-1")
        .digest(source.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }
}

/** Evaluates [script] via `EVALSHA`, transparently falling back to `EVAL` on `NOSCRIPT`. */
public suspend fun <K, V, T> StatefulRedisConnection<K, V>.evalLuaScript(
    script: RedisLuaScript,
    outputType: ScriptOutputType,
    keys: Array<K>,
    args: Array<V>,
): T? = try {
    async().evalsha<T>(script.sha1, outputType, keys, *args).awaitRedisCancellable()
} catch (_: RedisNoScriptException) {
    async().eval<T>(script.source, outputType, keys, *args).awaitRedisCancellable()
}

/** Awaits a Lettuce [CompletionStage] with coroutine cancellation support and unwrapped failure causes. */
public suspend fun <T> CompletionStage<T>.awaitRedisCancellable(
    onCancel: (() -> Unit)? = null,
): T = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        if (this is Future<*>) {
            cancel(false)
        }
        onCancel?.invoke()
    }
    whenComplete { value, error ->
        if (cont.isActive) {
            if (error != null) {
                cont.resumeWithException(unwrapFutureError(error))
            } else {
                cont.resume(value)
            }
        }
    }
}

/**
 * Creates a Redis Streams-backed [CloseableStreamService] owning its own [SharedRedisClient].
 *
 * Call [CloseableStreamService.close] when the service is no longer needed to release
 * Redis connections and the underlying client resources.
 */
public fun RedisStreamService(config: RedisStreamConfig): CloseableStreamService =
    RedisStreamServiceImpl(
        sharedClient = SharedRedisClient.open(config.toConnectionConfig()),
        ownsClient = true,
        keyPrefix = config.keyPrefix,
        readBlockTimeoutMillis = config.readBlockTimeoutMillis,
    )

/**
 * Creates a Redis Streams-backed [CloseableStreamService] borrowing an existing [SharedRedisClient].
 *
 * Closing the returned service releases only its own connections and does not shut down [client].
 */
public fun RedisStreamService(
    client: SharedRedisClient,
    keyPrefix: String = "kodex:stream:",
    readBlockTimeoutMillis: Long = 1_000L,
): CloseableStreamService {
    require(readBlockTimeoutMillis > 0L) {
        "Redis readBlockTimeoutMillis must be positive, got $readBlockTimeoutMillis."
    }
    return RedisStreamServiceImpl(
        sharedClient = client,
        ownsClient = false,
        keyPrefix = keyPrefix,
        readBlockTimeoutMillis = readBlockTimeoutMillis,
    )
}

private class RedisStreamServiceImpl(
    private val sharedClient: SharedRedisClient,
    private val ownsClient: Boolean,
    private val keyPrefix: String,
    private val readBlockTimeoutMillis: Long,
) : CloseableStreamService {
    private val closed = AtomicBoolean(false)
    private val sharedConnectionMutex = Mutex()

    @Volatile
    private var sharedConnection: StatefulRedisConnection<ByteArray, ByteArray>? = null
    private val activeReaderConnections = ConcurrentHashMap.newKeySet<StatefulRedisConnection<ByteArray, ByteArray>>()

    private val ptrPrefix = "${keyPrefix}ptr:"
    private val streamPrefixBytes = "${keyPrefix}s:".encodeToByteArray()
    private val metaPrefixBytes = "${keyPrefix}m:".encodeToByteArray()

    override suspend fun create(key: String) {
        checkNotClosed()
        val newUuid = UUID.randomUUID().toString()
        evalScript<Long>(
            script = CREATE_SCRIPT,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(ptrKeyBytes(key)),
            args = arrayOf(
                streamPrefixBytes,
                metaPrefixBytes,
                newUuid.encodeToByteArray(),
                DELETED_STREAM_TTL_MILLIS_BYTES,
            ),
        )
    }

    override suspend fun append(key: String, payload: ByteArray, maxLen: Int?): String {
        require(maxLen == null || maxLen > 0) { "Stream maxLen must be positive, got $maxLen." }
        checkNotClosed()
        val payloadCopy = payload.copyOf()
        val newUuid = UUID.randomUUID().toString()
        val maxLenBytes = (maxLen?.toString() ?: "").encodeToByteArray()
        val idBytes = try {
            evalScript<ByteArray>(
                script = APPEND_SCRIPT,
                outputType = ScriptOutputType.VALUE,
                keys = arrayOf(ptrKeyBytes(key)),
                args = arrayOf(
                    streamPrefixBytes,
                    metaPrefixBytes,
                    newUuid.encodeToByteArray(),
                    payloadCopy,
                    maxLenBytes,
                ),
            )
        } catch (ex: RedisCommandExecutionException) {
            if (ex.message?.contains(ERR_STREAM_COMPLETED) == true) {
                throw IllegalStateException("Stream is complete: $key", ex)
            }
            throw ex
        }
        return checkNotNull(idBytes) { "Redis XADD returned null entry ID for key: $key" }.decodeToString()
    }

    override suspend fun complete(key: String) {
        checkNotClosed()
        evalScript<Long>(
            script = COMPLETE_SCRIPT,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(ptrKeyBytes(key)),
            args = arrayOf(streamPrefixBytes, metaPrefixBytes),
        )
    }

    override suspend fun delete(key: String) {
        checkNotClosed()
        evalScript<Long>(
            script = DELETE_SCRIPT,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(ptrKeyBytes(key)),
            args = arrayOf(streamPrefixBytes, metaPrefixBytes, DELETED_STREAM_TTL_MILLIS_BYTES),
        )
    }

    override suspend fun exists(key: String): Boolean {
        checkNotClosed()
        val result = evalScript<Long>(
            script = EXISTS_SCRIPT,
            outputType = ScriptOutputType.INTEGER,
            keys = arrayOf(ptrKeyBytes(key)),
            args = arrayOf(metaPrefixBytes),
        )
        return result == 1L
    }

    override suspend fun latest(key: String): StreamEntry? {
        checkNotClosed()
        val raw = evalScript<List<Any?>>(
            script = LATEST_SCRIPT,
            outputType = ScriptOutputType.MULTI,
            keys = arrayOf(ptrKeyBytes(key)),
            args = arrayOf(streamPrefixBytes, metaPrefixBytes),
        )
        if (raw.isNullOrEmpty() || raw.size < 2) return null
        val id = (raw[0] as ByteArray).decodeToString()
        val payload = (raw[1] as? ByteArray)?.copyOf() ?: ByteArray(0)
        return StreamEntry(id, payload)
    }

    override fun read(key: String, afterId: String?): Flow<StreamEntry> = flow {
        checkNotClosed()
        val initMode: String
        val normalizedAfter: String?
        when (afterId) {
            null -> {
                initMode = "ALL"
                normalizedAfter = ""
            }
            "$" -> {
                initMode = "TAIL"
                normalizedAfter = ""
            }
            else -> {
                initMode = "AFTER"
                normalizedAfter = parseCursorOrNull(afterId)
            }
        }

        if (normalizedAfter == null) {
            // Preserve StreamNotFoundException precedence over IllegalArgumentException.
            if (!exists(key)) throw StreamNotFoundException(key)
            throw IllegalArgumentException("Invalid stream cursor: $afterId")
        }

        val initResult = evalScript<List<Any?>>(
            script = INIT_READ_SCRIPT,
            outputType = ScriptOutputType.MULTI,
            keys = arrayOf(ptrKeyBytes(key)),
            args = arrayOf(
                streamPrefixBytes,
                metaPrefixBytes,
                initMode.encodeToByteArray(),
                normalizedAfter.encodeToByteArray(),
            ),
        )
        val status = (initResult?.firstOrNull() as? ByteArray)?.decodeToString()
        if (status != "OK" || initResult.size < 3) {
            throw StreamNotFoundException(key)
        }
        val uuid = (initResult[1] as ByteArray).decodeToString()
        var cursor = (initResult[2] as ByteArray).decodeToString()

        val streamKeyBytes = "${keyPrefix}s:$uuid".encodeToByteArray()
        val metaKeyBytes = "${keyPrefix}m:$uuid".encodeToByteArray()
        var blockingConn: StatefulRedisConnection<ByteArray, ByteArray>? = null

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                when (val step = readNextOrStatus(streamKeyBytes, metaKeyBytes, cursor)) {
                    ReadStep.Deleted, ReadStep.Eof -> return@flow
                    is ReadStep.Entries -> {
                        val batch = step.entries
                        for ((idx, item) in batch.withIndex()) {
                            cursor = item.id
                            when (item.type) {
                                ENTRY_TYPE_DATA -> {
                                    val suspended = emitDetectingSuspension(StreamEntry(item.id, item.payload.copyOf()))
                                    if (suspended && idx < batch.lastIndex) {
                                        // Re-check stream deletion status in Redis before emitting further prefetched entries.
                                        break
                                    }
                                }
                                ENTRY_TYPE_EOF, ENTRY_TYPE_DELETED -> return@flow
                            }
                        }
                    }
                    ReadStep.Wait -> {
                        val conn = blockingConn ?: openBlockingConnection().also { blockingConn = it }
                        val messages = conn.async().xread(
                            XReadArgs.Builder.block(readBlockTimeoutMillis).count(STREAM_READ_BATCH_SIZE.toLong()),
                            StreamOffset.from(streamKeyBytes, cursor),
                        ).awaitRedisCancellable(
                            onCancel = {
                                if (activeReaderConnections.remove(conn) && conn.isOpen) {
                                    conn.closeAsync()
                                }
                            },
                        )
                        if (messages.isNullOrEmpty()) {
                            continue
                        }
                        val parsedBatch = messages.map { msg -> msg.id to parseStreamMessage(msg) }
                        if (parsedBatch.any { (_, parsed) -> parsed.type == ENTRY_TYPE_DELETED }) {
                            return@flow
                        }
                        for ((idx, pair) in parsedBatch.withIndex()) {
                            val (entryId, parsed) = pair
                            cursor = entryId
                            when (parsed.type) {
                                ENTRY_TYPE_DATA -> {
                                    val suspended = emitDetectingSuspension(StreamEntry(entryId, parsed.payload.copyOf()))
                                    if (suspended && idx < parsedBatch.lastIndex) {
                                        break
                                    }
                                }
                                ENTRY_TYPE_EOF, ENTRY_TYPE_DELETED -> return@flow
                            }
                        }
                    }
                }
            }
        } finally {
            blockingConn?.let { conn ->
                if (activeReaderConnections.remove(conn) && conn.isOpen) {
                    conn.closeAsync()
                }
            }
        }
    }

    override suspend fun ping(): Boolean {
        if (closed.get()) return false
        return runCatching {
            getSharedConnection().async().ping().awaitRedisCancellable().equals("PONG", ignoreCase = true)
        }.getOrDefault(false)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        logger.debug { "Closing RedisStreamService (${sharedClient.config}, keyPrefix=$keyPrefix)" }
        val readerSnapshot = activeReaderConnections.toList()
        activeReaderConnections.clear()
        for (conn in readerSnapshot) {
            runCatching { conn.closeAsync() }
        }
        sharedConnection?.let { conn ->
            sharedConnection = null
            runCatching { conn.closeAsync() }
        }
        if (ownsClient) {
            runCatching { sharedClient.close() }
        }
    }

    private suspend fun readNextOrStatus(
        streamKeyBytes: ByteArray,
        metaKeyBytes: ByteArray,
        cursor: String,
    ): ReadStep {
        val raw = evalScript<List<Any?>>(
            script = READ_NEXT_SCRIPT,
            outputType = ScriptOutputType.MULTI,
            keys = arrayOf(streamKeyBytes, metaKeyBytes),
            args = arrayOf(cursor.encodeToByteArray(), STREAM_READ_BATCH_SIZE_BYTES),
        )
        val tag = (raw?.firstOrNull() as? ByteArray)?.decodeToString()
        return when (tag) {
            "DELETED" -> ReadStep.Deleted
            "EOF" -> ReadStep.Eof
            "WAIT" -> ReadStep.Wait
            "ENTRIES" -> {
                @Suppress("UNCHECKED_CAST")
                val rawEntries = raw.getOrNull(1) as? List<Any?> ?: return ReadStep.Deleted
                val parsedEntries = ArrayList<ReadBatchEntry>(rawEntries.size)
                for (rawEntry in rawEntries) {
                    @Suppress("UNCHECKED_CAST")
                    val tuple = rawEntry as? List<Any?> ?: continue
                    val id = (tuple.getOrNull(0) as? ByteArray)?.decodeToString() ?: continue
                    @Suppress("UNCHECKED_CAST")
                    val fields = tuple.getOrNull(1) as? List<Any?> ?: continue
                    val parsed = parseFlatFields(fields)
                    parsedEntries.add(ReadBatchEntry(id = id, type = parsed.type, payload = parsed.payload))
                }
                ReadStep.Entries(parsedEntries)
            }
            else -> ReadStep.Deleted
        }
    }

    private suspend fun getSharedConnection(): StatefulRedisConnection<ByteArray, ByteArray> {
        checkNotClosed()
        sharedConnection?.takeIf { it.isOpen }?.let { return it }
        return sharedConnectionMutex.withLock {
            checkNotClosed()
            sharedConnection?.takeIf { it.isOpen }?.let { return@withLock it }
            val conn = sharedClient.connectBytes()
            if (closed.get()) {
                conn.closeAsync()
                throw IllegalStateException("RedisStreamService is closed.")
            }
            sharedConnection = conn
            conn
        }
    }

    private suspend fun openBlockingConnection(): StatefulRedisConnection<ByteArray, ByteArray> {
        checkNotClosed()
        val conn = sharedClient.connectBytes()
        if (closed.get()) {
            conn.closeAsync()
            throw IllegalStateException("RedisStreamService is closed.")
        }
        activeReaderConnections.add(conn)
        if (closed.get()) {
            activeReaderConnections.remove(conn)
            conn.closeAsync()
            throw IllegalStateException("RedisStreamService is closed.")
        }
        return conn
    }

    private suspend fun <T> evalScript(
        script: RedisLuaScript,
        outputType: ScriptOutputType,
        keys: Array<ByteArray>,
        args: Array<ByteArray>,
    ): T? = getSharedConnection().evalLuaScript(script, outputType, keys, args)

    private fun ptrKeyBytes(key: String): ByteArray = "$ptrPrefix$key".encodeToByteArray()

    private fun checkNotClosed() {
        check(!closed.get()) { "RedisStreamService is closed." }
    }
}

private sealed interface ReadStep {
    data object Deleted : ReadStep
    data object Eof : ReadStep
    data object Wait : ReadStep
    class Entries(val entries: List<ReadBatchEntry>) : ReadStep
}

private class ReadBatchEntry(val id: String, val type: String, val payload: ByteArray)

private suspend fun <T> FlowCollector<T>.emitDetectingSuspension(value: T): Boolean {
    var completedSynchronously = false
    suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
        val emitter: suspend () -> Unit = { emit(value) }
        val result = emitter.startCoroutineUninterceptedOrReturn(cont)
        if (result !== COROUTINE_SUSPENDED) {
            completedSynchronously = true
        }
        result
    }
    return !completedSynchronously
}

private class ParsedEntryFields(val type: String, val payload: ByteArray)

private fun parseFlatFields(fields: List<Any?>): ParsedEntryFields {
    var type = ""
    var payload = ByteArray(0)
    var index = 0
    while (index + 1 < fields.size) {
        val fieldName = fields[index] as? ByteArray
        val fieldValue = fields[index + 1] as? ByteArray
        if (fieldName != null && fieldValue != null) {
            when {
                fieldName.contentEquals(FIELD_TYPE) -> type = fieldValue.decodeToString()
                fieldName.contentEquals(FIELD_PAYLOAD) -> payload = fieldValue
            }
        }
        index += 2
    }
    return ParsedEntryFields(type = type, payload = payload)
}

private fun parseStreamMessage(message: StreamMessage<ByteArray, ByteArray>): ParsedEntryFields {
    var type = ""
    var payload = ByteArray(0)
    for ((fieldName, fieldValue) in message.body) {
        when {
            fieldName.contentEquals(FIELD_TYPE) -> type = fieldValue.decodeToString()
            fieldName.contentEquals(FIELD_PAYLOAD) -> payload = fieldValue
        }
    }
    return ParsedEntryFields(type = type, payload = payload)
}

private fun parseCursorOrNull(cursor: String): String? {
    val dashIndex = cursor.indexOf('-')
    val timePart = if (dashIndex < 0) cursor else cursor.substring(0, dashIndex)
    val seqPart = if (dashIndex < 0) "0" else cursor.substring(dashIndex + 1)
    val time = parseIdPart(timePart) ?: return null
    val seq = parseIdPart(seqPart) ?: return null
    return "$time-$seq"
}

private fun parseIdPart(value: String): ULong? =
    if (value.isNotEmpty() && value.all { it in '0'..'9' }) value.toULongOrNull() else null

private fun buildRedisUri(config: RedisConnectionConfig): RedisURI {
    val uri = RedisURI.create(config.uri)
    if (config.username != null || config.password != null) {
        uri.credentialsProvider = StaticCredentialsProvider(
            config.username,
            config.password?.toCharArray(),
        )
    }
    if (uri.isSsl) {
        uri.setVerifyPeer(if (config.tls.verifyPeer) SslVerifyMode.FULL else SslVerifyMode.NONE)
    }
    return uri
}

private fun buildRedisClient(uri: RedisURI, tls: RedisTlsConfig): RedisClient {
    val client = RedisClient.create(uri)
    val sslOptions = buildSslOptions(tls)
    if (sslOptions != null) {
        client.options = ClientOptions.builder()
            .sslOptions(sslOptions)
            .build()
    }
    return client
}

private fun buildSslOptions(tls: RedisTlsConfig): SslOptions? {
    if (tls.caCertificatePath == null && tls.trustStorePath == null) {
        return null
    }
    val trustManagerFactory = when {
        tls.caCertificatePath != null -> loadPemTrustManagerFactory(File(tls.caCertificatePath))
        tls.trustStorePath != null -> loadKeyStoreTrustManagerFactory(
            file = File(tls.trustStorePath),
            password = tls.trustStorePassword?.toCharArray(),
        )
        else -> return null
    }
    return SslOptions.builder()
        .jdkSslProvider()
        .trustManager(trustManagerFactory)
        .build()
}

private fun loadPemTrustManagerFactory(caFile: File): TrustManagerFactory {
    require(caFile.isFile) { "CA certificate file does not exist: ${caFile.path}" }
    val certificateFactory = CertificateFactory.getInstance("X.509")
    val certificates = FileInputStream(caFile).use { input ->
        certificateFactory.generateCertificates(input)
    }
    require(certificates.isNotEmpty()) { "CA certificate file contains no certificates: ${caFile.path}" }
    val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        certificates.forEachIndexed { index, cert ->
            setCertificateEntry("ca-$index", cert)
        }
    }
    return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(keyStore)
    }
}

private fun loadKeyStoreTrustManagerFactory(file: File, password: CharArray?): TrustManagerFactory {
    require(file.isFile) { "Truststore file does not exist: ${file.path}" }
    val keyStore = KeyStore.getInstance(file, password)
    return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(keyStore)
    }
}

private fun unwrapFutureError(error: Throwable): Throwable {
    var current = error
    while ((current is CompletionException || current is ExecutionException) && current.cause != null) {
        current = current.cause!!
    }
    return current
}

private const val STREAM_READ_BATCH_SIZE = 64
private const val ENTRY_TYPE_DATA = "d"
private const val ENTRY_TYPE_EOF = "e"
private const val ENTRY_TYPE_DELETED = "x"
private const val ERR_STREAM_COMPLETED = "ERR_STREAM_COMPLETED"
private val FIELD_TYPE = "t".encodeToByteArray()
private val FIELD_PAYLOAD = "p".encodeToByteArray()
private val DELETED_STREAM_TTL_MILLIS_BYTES = "5000".encodeToByteArray()
private val STREAM_READ_BATCH_SIZE_BYTES = STREAM_READ_BATCH_SIZE.toString().encodeToByteArray()
private val SHUTDOWN_TIMEOUT: Duration = Duration.ofSeconds(2)

private val CREATE_SCRIPT = RedisLuaScript(
    """
    local oldUuid = redis.call('GET', KEYS[1])
    if oldUuid then
        local oldStream = ARGV[1] .. oldUuid
        local oldMeta = ARGV[2] .. oldUuid
        redis.call('DEL', oldMeta)
        redis.call('XADD', oldStream, '*', 't', 'x', 'p', '')
        redis.call('XTRIM', oldStream, 'MAXLEN', 1)
        redis.call('PEXPIRE', oldStream, tonumber(ARGV[4]))
    end
    redis.call('SET', KEYS[1], ARGV[3])
    redis.call('SET', ARGV[2] .. ARGV[3], 'o')
    return 1
    """.trimIndent(),
)

private val APPEND_SCRIPT = RedisLuaScript(
    """
    local uuid = redis.call('GET', KEYS[1])
    if not uuid then
        uuid = ARGV[3]
        redis.call('SET', KEYS[1], uuid)
        redis.call('SET', ARGV[2] .. uuid, 'o')
    else
        local status = redis.call('GET', ARGV[2] .. uuid)
        if status == 'c' then
            return redis.error_reply('ERR_STREAM_COMPLETED')
        end
        if not status then
            uuid = ARGV[3]
            redis.call('SET', KEYS[1], uuid)
            redis.call('SET', ARGV[2] .. uuid, 'o')
        end
    end
    local streamKey = ARGV[1] .. uuid
    if ARGV[5] ~= '' then
        return redis.call('XADD', streamKey, 'MAXLEN', tonumber(ARGV[5]), '*', 't', 'd', 'p', ARGV[4])
    else
        return redis.call('XADD', streamKey, '*', 't', 'd', 'p', ARGV[4])
    end
    """.trimIndent(),
)

private val COMPLETE_SCRIPT = RedisLuaScript(
    """
    local uuid = redis.call('GET', KEYS[1])
    if not uuid then
        return 0
    end
    local metaKey = ARGV[2] .. uuid
    local status = redis.call('GET', metaKey)
    if status ~= 'o' then
        return 0
    end
    redis.call('SET', metaKey, 'c')
    local streamKey = ARGV[1] .. uuid
    redis.call('XADD', streamKey, '*', 't', 'e', 'p', '')
    return 1
    """.trimIndent(),
)

private val DELETE_SCRIPT = RedisLuaScript(
    """
    local oldUuid = redis.call('GET', KEYS[1])
    if not oldUuid then
        return 0
    end
    redis.call('DEL', KEYS[1])
    local oldStream = ARGV[1] .. oldUuid
    local oldMeta = ARGV[2] .. oldUuid
    redis.call('DEL', oldMeta)
    redis.call('XADD', oldStream, '*', 't', 'x', 'p', '')
    redis.call('XTRIM', oldStream, 'MAXLEN', 1)
    redis.call('PEXPIRE', oldStream, tonumber(ARGV[3]))
    return 1
    """.trimIndent(),
)

private val EXISTS_SCRIPT = RedisLuaScript(
    """
    local uuid = redis.call('GET', KEYS[1])
    if not uuid then
        return 0
    end
    return redis.call('EXISTS', ARGV[1] .. uuid)
    """.trimIndent(),
)

private val LATEST_SCRIPT = RedisLuaScript(
    """
    local uuid = redis.call('GET', KEYS[1])
    if not uuid then
        return nil
    end
    local meta = redis.call('GET', ARGV[2] .. uuid)
    if not meta then
        return nil
    end
    local entries = redis.call('XREVRANGE', ARGV[1] .. uuid, '+', '-', 'COUNT', 2)
    for _, entry in ipairs(entries) do
        local fields = entry[2]
        local entryType = nil
        local payload = nil
        for i = 1, #fields, 2 do
            if fields[i] == 't' then
                entryType = fields[i + 1]
            elseif fields[i] == 'p' then
                payload = fields[i + 1]
            end
        end
        if entryType == 'd' then
            return {entry[1], payload or ''}
        end
    end
    return nil
    """.trimIndent(),
)

private val INIT_READ_SCRIPT = RedisLuaScript(
    """
    local uuid = redis.call('GET', KEYS[1])
    if not uuid then
        return {'NOT_FOUND'}
    end
    local meta = redis.call('GET', ARGV[2] .. uuid)
    if not meta then
        return {'NOT_FOUND'}
    end
    local cursor
    if ARGV[3] == 'ALL' then
        cursor = '0-0'
    elseif ARGV[3] == 'TAIL' then
        local last = redis.call('XREVRANGE', ARGV[1] .. uuid, '+', '-', 'COUNT', 1)
        if #last > 0 then
            cursor = last[1][1]
        else
            cursor = '0-0'
        end
    else
        cursor = ARGV[4]
    end
    return {'OK', uuid, cursor}
    """.trimIndent(),
)

private val READ_NEXT_SCRIPT = RedisLuaScript(
    """
    local meta = redis.call('GET', KEYS[2])
    if not meta then
        return {'DELETED'}
    end
    local entries = redis.call('XRANGE', KEYS[1], '(' .. ARGV[1], '+', 'COUNT', tonumber(ARGV[2]))
    if #entries > 0 then
        return {'ENTRIES', entries}
    end
    if meta == 'c' then
        return {'EOF'}
    end
    return {'WAIT'}
    """.trimIndent(),
)
