package io.github.stream29.kodex.utils.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.RedisURI
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SslOptions
import io.lettuce.core.SslVerifyMode
import io.lettuce.core.StaticCredentialsProvider
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.codec.StringCodec
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.time.Duration
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.TrustManagerFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val logger = KotlinLogging.logger {}
private val SHUTDOWN_TIMEOUT: Duration = Duration.ofSeconds(2)

/**
 * Shared TLS-capable Lettuce client handle borrowed by `RedisTurnStore` and [RedisTurnWakeups]
 * so a process maintains a single Netty event-loop and client resource pool.
 */
public class SharedRedisClient private constructor(
    public val config: RedisConnectionConfig,
    private val redisUri: RedisURI,
    private val client: RedisClient,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val pingConnectionMutex = Mutex()

    @Volatile
    private var pingConnection: StatefulRedisConnection<String, String>? = null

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

    /** Lightweight, non-mutating readiness check executing a Redis `PING`. */
    public suspend fun ping(): Boolean {
        if (closed.get()) return false
        return runCatching {
            getPingConnection().async().ping().awaitRedisCancellable().equals("PONG", ignoreCase = true)
        }.getOrDefault(false)
    }

    /**
     * One-time startup cleanup of legacy `kodex:stream:*` keys from retired `:utils-stream-redis`.
     * Uses non-blocking `SCAN` + `UNLINK` in batches.
     */
    public suspend fun cleanupLegacyStreamKeys(
        legacyPrefix: String = "kodex:stream:",
        batchSize: Long = 200L,
    ): Long {
        checkNotClosed()
        require(legacyPrefix.isNotBlank()) { "legacyPrefix must not be blank." }
        val conn = getPingConnection()
        val pattern = if (legacyPrefix.endsWith("*")) legacyPrefix else "$legacyPrefix*"
        var cursor: ScanCursor = ScanCursor.INITIAL
        var removed = 0L
        while (!cursor.isFinished) {
            val result = conn.async().scan(
                cursor,
                ScanArgs.Builder.matches(pattern).limit(batchSize),
            ).awaitRedisCancellable()
            val keys = result.keys
            if (!keys.isNullOrEmpty()) {
                removed += conn.async().unlink(*keys.toTypedArray()).awaitRedisCancellable()
            }
            cursor = result
        }
        return removed
    }

    public override fun close() {
        if (!closed.compareAndSet(false, true)) return
        logger.debug { "Closing SharedRedisClient ($config)" }
        pingConnection?.let { conn ->
            pingConnection = null
            runCatching { conn.closeAsync() }
        }
        runCatching { client.shutdown(Duration.ZERO, SHUTDOWN_TIMEOUT) }
    }

    private suspend fun getPingConnection(): StatefulRedisConnection<String, String> {
        checkNotClosed()
        pingConnection?.takeIf { it.isOpen }?.let { return it }
        return pingConnectionMutex.withLock {
            checkNotClosed()
            pingConnection?.takeIf { it.isOpen }?.let { return@withLock it }
            val conn = connectStrings()
            if (closed.get()) {
                conn.closeAsync()
                throw IllegalStateException("SharedRedisClient is closed.")
            }
            pingConnection = conn
            conn
        }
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
