package io.github.stream29.kodex.utils.redis

import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.RedisURI
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SslOptions
import io.lettuce.core.SslVerifyMode
import io.lettuce.core.StaticCredentialsProvider
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.StatefulConnection
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.codec.RedisCodec
import io.lettuce.core.codec.StringCodec
import io.lettuce.core.event.command.CommandListener
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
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
    private val lifecycle = Any()
    private val strings = SharedConnection(StringCodec.UTF8)
    private val bytes = SharedConnection(ByteArrayCodec.INSTANCE)
    private val subscriptions = lazy(lifecycle) {
        checkNotClosed()
        RedisPubSubBus(this)
    }

    /** Borrowed by every subscriber using this client. Only the client shuts it down. */
    public val bus: RedisPubSubBus by subscriptions

    public val isClosed: Boolean
        get() = closed.get()

    /** Register before opening connections; the listener lives for this client's lifetime. */
    internal fun addCommandListener(listener: CommandListener) {
        checkNotClosed()
        client.addListener(listener)
    }

    /** Borrowed non-blocking connection. Never close it or change connection-wide state. */
    public suspend fun connectBytes(): StatefulRedisConnection<ByteArray, ByteArray> = bytes.borrow()

    /** Borrowed non-blocking connection. Never close it or change connection-wide state. */
    public suspend fun connectStrings(): StatefulRedisConnection<String, String> = strings.borrow()

    /** Caller-owned connection for blocking commands such as XREADGROUP BLOCK. */
    public suspend fun connectDedicatedStrings(): StatefulRedisConnection<String, String> =
        openDedicated { client.connectAsync(StringCodec.UTF8, redisUri) }

    /** Caller-owned Pub/Sub connection isolated from [bus] (for dedicated pull-reply relays). */
    public suspend fun connectDedicatedPubSubStrings(): StatefulRedisPubSubConnection<String, String> =
        openDedicated { client.connectPubSubAsync(StringCodec.UTF8, redisUri) }

    internal suspend fun connectPubSubStrings(): StatefulRedisPubSubConnection<String, String> =
        openDedicated { client.connectPubSubAsync(StringCodec.UTF8, redisUri) }

    /** Lightweight, non-mutating readiness check executing a Redis `PING`. */
    public suspend fun ping(): Boolean {
        if (closed.get()) return false
        return try {
            connectStrings().async().ping().awaitRedisCancellable().equals("PONG", ignoreCase = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    // A request only awaits this client's handshake. Cancelling any waiter, even the first,
    // must not cancel the handshake. After it succeeds Lettuce owns automatic reconnect.
    private inner class SharedConnection<T>(private val codec: RedisCodec<T, T>) {
        private var pending: CompletableDeferred<StatefulRedisConnection<T, T>>? = null

        suspend fun borrow(): StatefulRedisConnection<T, T> {
            val opening = synchronized(lifecycle) {
                checkNotClosed()
                pending?.takeUnless { it.isCancelled } ?: open().also { pending = it }
            }
            val connection = opening.await()
            checkNotClosed()
            return connection
        }

        private fun open(): CompletableDeferred<StatefulRedisConnection<T, T>> {
            val result = CompletableDeferred<StatefulRedisConnection<T, T>>()
            client.connectAsync(codec, redisUri).whenComplete { connection, error ->
                if (error != null) result.completeExceptionally(unwrapFutureError(error))
                else if (!result.complete(connection)) connection.closeAsync()
            }
            return result
        }

        fun stopOpening() {
            pending?.completeExceptionally(IllegalStateException("SharedRedisClient is closed."))
        }
    }

    private suspend fun <C : StatefulConnection<*, *>> openDedicated(start: () -> CompletionStage<C>): C =
        suspendCancellableCoroutine { waiter ->
            val opening = synchronized(lifecycle) {
                checkNotClosed()
                start()
            }
            opening.whenComplete { connection, error ->
                when {
                    error != null -> waiter.resumeWithException(unwrapFutureError(error))
                    isClosed -> {
                        connection.closeAsync()
                        waiter.resumeWithException(IllegalStateException("SharedRedisClient is closed."))
                    }
                    else -> waiter.resume(connection) { _, unused, _ -> unused.closeAsync() }
                }
            }
        }

    public override fun close() {
        synchronized(lifecycle) {
            if (!closed.compareAndSet(false, true)) return
        }
        logger.debug { "Closing SharedRedisClient ($config)" }
        try {
            if (subscriptions.isInitialized()) bus.close()
        } finally {
            strings.stopOpening()
            bytes.stopOpening()
            // Lettuce closes and waits for all registered connections before the event loops.
            client.shutdown(Duration.ZERO, SHUTDOWN_TIMEOUT)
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
