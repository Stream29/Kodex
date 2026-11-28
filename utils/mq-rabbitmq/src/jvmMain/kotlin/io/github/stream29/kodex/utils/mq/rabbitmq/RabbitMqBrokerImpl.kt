package io.github.stream29.kodex.utils.mq.rabbitmq

import com.rabbitmq.client.AMQP
import com.rabbitmq.client.BuiltinExchangeType
import com.rabbitmq.client.CancelCallback
import com.rabbitmq.client.Channel
import com.rabbitmq.client.Connection
import com.rabbitmq.client.ConnectionFactory
import com.rabbitmq.client.DeliverCallback
import com.rabbitmq.client.LongString
import com.rabbitmq.client.Recoverable
import com.rabbitmq.client.RecoveryListener
import com.rabbitmq.client.ShutdownListener
import com.rabbitmq.client.ShutdownSignalException
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.utils.mq.MqDelivery
import io.github.stream29.kodex.utils.mq.MqHeaders
import io.github.stream29.kodex.utils.mq.MqMessage
import io.github.stream29.kodex.utils.mq.MqResyncReason
import io.github.stream29.kodex.utils.mq.MqTopicSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel as CoroutineChannel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.IOException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

private val logger = KotlinLogging.logger {}

private const val DirectReplyToQueue: String = "amq.rabbitmq.reply-to"
private const val DirectReplyToPrefix: String = "amq.rabbitmq.reply-to."
private const val InternalReplyTokenHeader: String = "x-kodex-reply-token"
private const val MaxTrackedReplyRoutes: Int = 16_384

public actual fun RabbitMqBroker(config: RabbitMqConfig): RabbitMqBroker = RabbitMqBrokerImpl(config)

private class RabbitMqBrokerImpl(
    private val config: RabbitMqConfig,
) : RabbitMqBroker {
    private val brokerInstanceId = UUID.randomUUID().toString()
    private val closed = AtomicBoolean(false)
    private val connection: Connection = createConnectionFactory(config).newConnection("kodex-mq-$brokerInstanceId")
    private val controlChannelLock = Any()
    private var controlChannel: Channel = connection.createChannel()

    private val declaredQueues: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val declaredExchanges: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val activeLocalRequests = ConcurrentHashMap<String, ActiveLocalRequest>()
    private val knownReplyRoutes = ConcurrentHashMap<String, KnownReplyRoute>()
    private val replyRouteOrder = ConcurrentLinkedQueue<String>()

    private val outboundQueue = CoroutineChannel<OutboundPublish>(capacity = config.outboundBufferCapacity)
    private val publisherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val brokerRecoveryListener = object : RecoveryListener {
        override fun handleRecovery(recoverable: Recoverable) {
            declaredExchanges.clear()
        }

        override fun handleRecoveryStarted(recoverable: Recoverable) = Unit
    }

    init {
        (connection as? Recoverable)?.addRecoveryListener(brokerRecoveryListener)
        publisherScope.launch {
            runOutboundPublisher()
        }
    }

    override fun declareQueue(queue: String) {
        require(queue.isNotEmpty() && !queue.startsWith(DirectReplyToPrefix)) {
            "Invalid queue name: $queue"
        }
        check(!closed.get()) { "RabbitMqBroker is closed." }
        synchronized(controlChannelLock) {
            val ch = getOrOpenControlChannelLocked()
            ch.queueDeclare(queue, config.durableQueues, false, false, null)
        }
        declaredQueues += queue
    }

    override suspend fun publish(
        exchange: String,
        routingKey: String,
        body: ByteArray,
        headers: Map<String, String>,
    ) {
        check(!closed.get()) { "RabbitMqBroker is closed." }
        val done = CompletableDeferred<Unit>()
        val item = OutboundPublish(
            exchange = exchange,
            routingKey = routingKey,
            properties = toBasicProperties(headers, internalReplyToken = null),
            body = body.copyOf(),
            done = done,
        )
        try {
            outboundQueue.send(item)
        } catch (e: ClosedSendChannelException) {
            throw IllegalStateException("RabbitMqBroker is closed.", e)
        }
        done.await()
    }

    override fun tryPublish(
        exchange: String,
        routingKey: String,
        body: ByteArray,
        headers: Map<String, String>,
    ): Boolean {
        if (closed.get()) return false
        if (exchange.isEmpty()) {
            if (routingKey.startsWith(DirectReplyToPrefix)) {
                return replyTo(routingKey, body, headers)
            }
            if (routingKey !in declaredQueues) return false
        }
        val item = OutboundPublish(
            exchange = exchange,
            routingKey = routingKey,
            properties = toBasicProperties(headers, internalReplyToken = null),
            body = body.copyOf(),
            done = null,
        )
        return outboundQueue.trySend(item).isSuccess
    }

    override fun subscribeTopic(
        exchange: String,
        bindingKeys: Set<String>,
        bufferCapacity: Int,
    ): Flow<MqTopicSignal> {
        require(exchange.isNotEmpty()) { "Exchange name must not be empty." }
        require(bindingKeys.isNotEmpty()) { "At least one binding key is required." }
        require(bufferCapacity > 0) { "Buffer capacity must be positive, got $bufferCapacity." }
        val bindings = bindingKeys.toSet()

        return flow {
            check(!closed.get()) { "RabbitMqBroker is closed." }
            val buffer = TopicSignalBuffer(bufferCapacity)
            val awaitingRecovery = AtomicBoolean(false)

            val shutdownListener = ShutdownListener { cause ->
                if (!cause.isInitiatedByApplication && !closed.get()) {
                    awaitingRecovery.set(true)
                }
            }
            val recoveryListener = object : RecoveryListener {
                override fun handleRecovery(recoverable: Recoverable) {
                    if (awaitingRecovery.compareAndSet(true, false)) {
                        buffer.markReconnected()
                    }
                }

                override fun handleRecoveryStarted(recoverable: Recoverable) {
                    awaitingRecovery.set(true)
                }
            }

            val channel = withContext(Dispatchers.IO) {
                val ch = connection.createChannel()
                try {
                    ch.exchangeDeclare(exchange, BuiltinExchangeType.TOPIC, config.durableExchanges, false, null)
                    declaredExchanges += exchange
                    val queueName = ch.queueDeclare("", false, true, true, null).queue
                    for (key in bindings) {
                        ch.queueBind(queueName, exchange, key)
                    }
                    connection.addShutdownListener(shutdownListener)
                    (connection as? Recoverable)?.addRecoveryListener(recoveryListener)

                    val deliverCallback = DeliverCallback { _, delivery ->
                        if (awaitingRecovery.compareAndSet(true, false)) {
                            buffer.markReconnected()
                        }
                        val message = MqMessage(
                            exchange = delivery.envelope.exchange,
                            routingKey = delivery.envelope.routingKey,
                            body = delivery.body.copyOf(),
                            headers = fromBasicProperties(delivery.properties),
                        )
                        buffer.enqueue(message)
                    }
                    val cancelCallback = CancelCallback { _ ->
                        // Consumer cancellation on broker disconnect will be recovered automatically.
                    }
                    ch.basicConsume(queueName, true, deliverCallback, cancelCallback)
                    ch
                } catch (t: Throwable) {
                    connection.removeShutdownListener(shutdownListener)
                    (connection as? Recoverable)?.removeRecoveryListener(recoveryListener)
                    closeQuietly(ch)
                    throw t
                }
            }

            try {
                while (true) {
                    val signal = buffer.tryPoll()
                    if (signal == null) {
                        buffer.awaitSignal()
                    } else {
                        emit(signal)
                    }
                }
            } finally {
                connection.removeShutdownListener(shutdownListener)
                (connection as? Recoverable)?.removeRecoveryListener(recoveryListener)
                buffer.close()
                withContext(NonCancellable + Dispatchers.IO) {
                    closeQuietly(channel)
                }
            }
        }
    }

    override fun consumeQueue(queue: String, prefetch: Int): Flow<MqDelivery> {
        require(prefetch >= 0) { "Prefetch must not be negative, got $prefetch." }
        return flow {
            check(!closed.get()) { "RabbitMqBroker is closed." }
            withContext(Dispatchers.IO) {
                ensureQueueDeclared(queue)
            }
            val channelLock = Any()
            val deliveries = CoroutineChannel<RabbitMqDelivery>(CoroutineChannel.UNLIMITED)
            val channel = withContext(Dispatchers.IO) {
                val ch = connection.createChannel()
                try {
                    if (prefetch > 0) {
                        ch.basicQos(prefetch)
                    }
                    val deliverCallback = DeliverCallback { _, delivery ->
                        val props = delivery.properties
                        recordReplyRouteIfPresent(props)
                        val message = MqMessage(
                            exchange = delivery.envelope.exchange,
                            routingKey = delivery.envelope.routingKey,
                            body = delivery.body.copyOf(),
                            headers = fromBasicProperties(props),
                        )
                        deliveries.trySend(
                            RabbitMqDelivery(
                                message = message,
                                deliveryTag = delivery.envelope.deliveryTag,
                                channel = ch,
                                channelLock = channelLock,
                            ),
                        )
                    }
                    val cancelCallback = CancelCallback { _ ->
                        deliveries.close()
                    }
                    ch.basicConsume(queue, false, deliverCallback, cancelCallback)
                    ch
                } catch (t: Throwable) {
                    closeQuietly(ch)
                    throw t
                }
            }

            try {
                for (delivery in deliveries) {
                    emit(delivery)
                }
            } finally {
                deliveries.close()
                withContext(NonCancellable + Dispatchers.IO) {
                    synchronized(channelLock) {
                        closeQuietly(channel)
                    }
                }
            }
        }
    }

    override suspend fun requestQueue(
        queue: String,
        body: ByteArray,
        headers: Map<String, String>,
    ): MqMessage {
        val context = currentCoroutineContext()
        context.ensureActive()
        check(!closed.get()) { "RabbitMqBroker is closed." }
        withContext(Dispatchers.IO) {
            ensureQueueDeclared(queue)
        }

        val requestId = UUID.randomUUID().toString()
        val correlationId = headers[MqHeaders.CorrelationId] ?: requestId
        val localRequest = ActiveLocalRequest(correlationId)
        activeLocalRequests[requestId] = localRequest

        val response = CompletableDeferred<MqMessage>()
        val bodyCopy = body.copyOf()
        val requestHeaders = headers + mapOf(
            MqHeaders.ReplyTo to DirectReplyToQueue,
            MqHeaders.CorrelationId to correlationId,
        )
        val props = toBasicProperties(
            headers = requestHeaders,
            internalReplyToken = "$brokerInstanceId:$requestId",
        )

        var replyChannel: Channel? = null
        try {
            replyChannel = withContext(Dispatchers.IO) {
                val ch = connection.createChannel()
                ch.addShutdownListener { cause ->
                    if (!cause.isInitiatedByApplication) {
                        response.completeExceptionally(
                            IllegalStateException("RabbitMQ Direct Reply-To channel closed before receiving a reply.", cause),
                        )
                    }
                }
                val deliverCallback = DeliverCallback { _, delivery ->
                    val replyHeaders = fromBasicProperties(delivery.properties)
                    val replyCorrelationId = replyHeaders[MqHeaders.CorrelationId]
                    if (replyCorrelationId == correlationId) {
                        response.complete(
                            MqMessage(
                                exchange = delivery.envelope.exchange,
                                routingKey = delivery.envelope.routingKey,
                                body = delivery.body.copyOf(),
                                headers = replyHeaders,
                            ),
                        )
                    }
                }
                val cancelCallback = CancelCallback { _ ->
                    response.completeExceptionally(
                        IllegalStateException("RabbitMQ Direct Reply-To consumer was cancelled."),
                    )
                }
                // RabbitMQ Direct Reply-To requires consuming amq.rabbitmq.reply-to before publishing on the same channel.
                ch.basicConsume(DirectReplyToQueue, true, deliverCallback, cancelCallback)
                ch.basicPublish("", queue, false, props, bodyCopy)
                ch
            }
            return response.await()
        } finally {
            localRequest.active.set(false)
            activeLocalRequests.remove(requestId, localRequest)
            response.cancel()
            val ch = replyChannel
            if (ch != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    closeQuietly(ch)
                }
            }
        }
    }

    override fun replyTo(
        replyTo: String,
        body: ByteArray,
        headers: Map<String, String>,
    ): Boolean {
        if (closed.get()) return false
        val route = knownReplyRoutes[replyTo] ?: return false

        val suppliedCorrelationId = headers[MqHeaders.CorrelationId]
        if (suppliedCorrelationId != null && route.correlationId != null && suppliedCorrelationId != route.correlationId) {
            return false
        }

        val localRequest = route.localRequestId?.let { localId ->
            val current = activeLocalRequests[localId]
            if (current == null || !current.active.get()) {
                knownReplyRoutes.remove(replyTo, route)
                return false
            }
            current
        }

        if (!route.used.compareAndSet(false, true)) {
            return false
        }
        if (localRequest != null && !localRequest.settled.compareAndSet(false, true)) {
            knownReplyRoutes.remove(replyTo, route)
            return false
        }

        val effectiveCorrelationId = suppliedCorrelationId ?: route.correlationId
        val effectiveHeaders = if (effectiveCorrelationId != null) {
            headers + (MqHeaders.CorrelationId to effectiveCorrelationId)
        } else {
            headers
        }
        val item = OutboundPublish(
            exchange = "",
            routingKey = replyTo,
            properties = toBasicProperties(effectiveHeaders, internalReplyToken = null),
            body = body.copyOf(),
            done = null,
        )
        if (!outboundQueue.trySend(item).isSuccess) {
            route.used.set(false)
            localRequest?.settled?.set(false)
            return false
        }
        knownReplyRoutes.remove(replyTo, route)
        return true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        (connection as? Recoverable)?.removeRecoveryListener(brokerRecoveryListener)
        outboundQueue.close()
        while (true) {
            val remaining = outboundQueue.tryReceive().getOrNull() ?: break
            remaining.done?.completeExceptionally(IllegalStateException("RabbitMqBroker is closed."))
        }
        publisherScope.cancel()
        synchronized(controlChannelLock) {
            closeQuietly(controlChannel)
        }
        closeQuietly(connection)
    }

    private suspend fun runOutboundPublisher() {
        var publishChannel: Channel? = null
        try {
            if (closed.get()) return
            publishChannel = try {
                connection.createChannel()
            } catch (t: Throwable) {
                if (closed.get()) return
                throw t
            }
            for (item in outboundQueue) {
                try {
                    val ch = publishChannel?.takeIf { it.isOpen } ?: connection.createChannel().also {
                        publishChannel = it
                    }
                    if (item.exchange.isNotEmpty() && item.exchange !in declaredExchanges) {
                        ch.exchangeDeclare(
                            item.exchange,
                            BuiltinExchangeType.TOPIC,
                            config.durableExchanges,
                            false,
                            null,
                        )
                        declaredExchanges += item.exchange
                    }
                    ch.basicPublish(item.exchange, item.routingKey, false, item.properties, item.body)
                    item.done?.complete(Unit)
                } catch (t: Throwable) {
                    if (item.done != null) {
                        item.done.completeExceptionally(t)
                    } else if (!closed.get()) {
                        logger.warn(t) {
                            "Best-effort RabbitMQ publish failed for exchange='${item.exchange}', routingKey='${item.routingKey}'."
                        }
                    }
                }
            }
        } finally {
            publishChannel?.let { closeQuietly(it) }
        }
    }

    private fun getOrOpenControlChannelLocked(): Channel {
        if (!controlChannel.isOpen) {
            controlChannel = connection.createChannel()
        }
        return controlChannel
    }

    private fun ensureQueueDeclared(queue: String) {
        if (queue in declaredQueues) return
        val checkChannel = connection.createChannel()
        try {
            checkChannel.queueDeclarePassive(queue)
            declaredQueues += queue
        } catch (e: IOException) {
            val shutdown = e.cause as? ShutdownSignalException
            val method = shutdown?.reason as? AMQP.Channel.Close
            if (method?.replyCode == AMQP.NOT_FOUND) {
                throw IllegalStateException("Queue is not declared: $queue", e)
            }
            throw e
        } finally {
            closeQuietly(checkChannel)
        }
    }

    private fun recordReplyRouteIfPresent(props: AMQP.BasicProperties?) {
        val replyTo = props?.replyTo ?: return
        if (!replyTo.startsWith(DirectReplyToPrefix)) return
        val rawToken = props.headers?.get(InternalReplyTokenHeader)?.let { decodeAmqpHeaderValue(it) }
        val localPrefix = "$brokerInstanceId:"
        val localRequestId = rawToken?.takeIf { it.startsWith(localPrefix) }?.removePrefix(localPrefix)
        val route = KnownReplyRoute(
            correlationId = props.correlationId,
            localRequestId = localRequestId,
        )
        knownReplyRoutes[replyTo] = route
        replyRouteOrder.add(replyTo)
        while (knownReplyRoutes.size > MaxTrackedReplyRoutes) {
            val oldest = replyRouteOrder.poll() ?: break
            knownReplyRoutes.remove(oldest)
        }
    }
}

private class OutboundPublish(
    val exchange: String,
    val routingKey: String,
    val properties: AMQP.BasicProperties,
    val body: ByteArray,
    val done: CompletableDeferred<Unit>?,
)

private class ActiveLocalRequest(
    val correlationId: String,
) {
    val active = AtomicBoolean(true)
    val settled = AtomicBoolean(false)
}

private class KnownReplyRoute(
    val correlationId: String?,
    val localRequestId: String?,
) {
    val used = AtomicBoolean(false)
}

private class RabbitMqDelivery(
    override val message: MqMessage,
    private val deliveryTag: Long,
    private val channel: Channel,
    private val channelLock: Any,
) : MqDelivery {
    private val settled = AtomicBoolean(false)

    override suspend fun ack() {
        if (settled.compareAndSet(false, true)) {
            withContext(Dispatchers.IO) {
                synchronized(channelLock) {
                    if (channel.isOpen) {
                        channel.basicAck(deliveryTag, false)
                    }
                }
            }
        }
    }

    override suspend fun nack(requeue: Boolean) {
        if (settled.compareAndSet(false, true)) {
            withContext(Dispatchers.IO) {
                synchronized(channelLock) {
                    if (channel.isOpen) {
                        channel.basicNack(deliveryTag, false, requeue)
                    }
                }
            }
        }
    }
}

private data class TopicBufferState(
    val items: List<MqMessage> = emptyList(),
    val overflowed: Boolean = false,
    val reconnected: Boolean = false,
)

private class TopicSignalBuffer(
    private val capacity: Int,
) {
    private val state = AtomicReference(TopicBufferState())
    private val wakeup = CoroutineChannel<Unit>(CoroutineChannel.CONFLATED)

    fun enqueue(message: MqMessage) {
        while (true) {
            val current = state.get()
            val updated = if (current.items.size >= capacity) {
                val trimmed = if (capacity == 1) emptyList() else current.items.drop(current.items.size - capacity + 1)
                current.copy(items = trimmed + message, overflowed = true)
            } else {
                current.copy(items = current.items + message)
            }
            if (state.compareAndSet(current, updated)) {
                wakeup.trySend(Unit)
                return
            }
        }
    }

    fun markReconnected() {
        while (true) {
            val current = state.get()
            if (current.reconnected) {
                wakeup.trySend(Unit)
                return
            }
            if (state.compareAndSet(current, current.copy(reconnected = true))) {
                wakeup.trySend(Unit)
                return
            }
        }
    }

    fun tryPoll(): MqTopicSignal? {
        while (true) {
            val current = state.get()
            when {
                current.reconnected -> {
                    if (state.compareAndSet(current, current.copy(reconnected = false))) {
                        return MqTopicSignal.ResyncRequired(MqResyncReason.BrokerReconnected)
                    }
                }
                current.overflowed -> {
                    if (state.compareAndSet(current, current.copy(overflowed = false))) {
                        return MqTopicSignal.ResyncRequired(MqResyncReason.Overflow)
                    }
                }
                else -> {
                    val message = current.items.firstOrNull() ?: return null
                    if (state.compareAndSet(current, current.copy(items = current.items.drop(1)))) {
                        return MqTopicSignal.Message(message.copy(body = message.body.copyOf(), headers = message.headers.toMap()))
                    }
                }
            }
        }
    }

    suspend fun awaitSignal() {
        wakeup.receive()
    }

    fun close() {
        wakeup.close()
    }
}

private fun createConnectionFactory(config: RabbitMqConfig): ConnectionFactory {
    val factory = ConnectionFactory()
    val uri = config.uri
    val tlsEnabled: Boolean
    if (uri != null) {
        val isAmqps = uri.startsWith("amqps://", ignoreCase = true)
        val parsed = java.net.URI(uri)
        // Pass an amqp:// URI to ConnectionFactory so setUri() does not install TrustEverythingTrustManager.
        val normalizedUri = if (isAmqps) "amqp://" + uri.substring("amqps://".length) else uri
        factory.setUri(normalizedUri)
        if (isAmqps && parsed.port == -1) {
            factory.port = ConnectionFactory.DEFAULT_AMQP_OVER_SSL_PORT
        }
        if (factory.virtualHost.isEmpty()) {
            factory.virtualHost = config.virtualHost
        }
        tlsEnabled = config.useTls || config.tls != null || isAmqps
    } else {
        factory.host = config.host
        factory.port = config.port
        factory.virtualHost = config.virtualHost
        factory.username = config.username
        factory.password = config.password
        tlsEnabled = config.useTls || config.tls != null
    }

    factory.isAutomaticRecoveryEnabled = true
    factory.isTopologyRecoveryEnabled = true
    factory.networkRecoveryInterval = config.networkRecoveryInterval.inWholeMilliseconds
    factory.connectionTimeout = config.connectionTimeout.inWholeMilliseconds.toInt()
    factory.requestedHeartbeat = config.requestedHeartbeat.inWholeSeconds.toInt()

    if (tlsEnabled) {
        val tls = config.tls
        val sslContext = buildSslContext(tls) ?: SSLContext.getDefault()
        factory.useSslProtocol(sslContext)
        if (tls == null || tls.verifyHostname) {
            factory.enableHostnameVerification()
        }
    }

    return factory
}

private fun buildSslContext(tls: RabbitMqTlsConfig?): SSLContext? {
    if (tls == null) return null
    val keyStore = when {
        tls.caCertPem != null -> loadPemCertificates(ByteArrayInputStream(tls.caCertPem.encodeToByteArray()))
        tls.caCertPath != null -> FileInputStream(tls.caCertPath).use { loadPemCertificates(it) }
        tls.trustStorePath != null -> {
            KeyStore.getInstance(tls.trustStoreType).apply {
                FileInputStream(tls.trustStorePath).use { stream ->
                    load(stream, tls.trustStorePassword?.toCharArray())
                }
            }
        }
        else -> return null
    }
    val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(keyStore)
    }
    return SSLContext.getInstance("TLS").apply {
        init(null, trustManagerFactory.trustManagers, null)
    }
}

private fun loadPemCertificates(input: java.io.InputStream): KeyStore {
    val factory = CertificateFactory.getInstance("X.509")
    val certs = factory.generateCertificates(input)
    require(certs.isNotEmpty()) { "No X.509 certificates found in provided PEM CA bundle." }
    return KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        certs.forEachIndexed { index, cert ->
            setCertificateEntry("ca-$index", cert)
        }
    }
}

private fun toBasicProperties(
    headers: Map<String, String>,
    internalReplyToken: String?,
): AMQP.BasicProperties {
    val builder = AMQP.BasicProperties.Builder()
    headers[MqHeaders.CorrelationId]?.let { builder.correlationId(it) }
    headers[MqHeaders.ReplyTo]?.let { builder.replyTo(it) }
    headers[MqHeaders.ContentType]?.let { builder.contentType(it) }

    val amqpHeaders = LinkedHashMap<String, Any>()
    for ((key, value) in headers) {
        if (key != MqHeaders.CorrelationId && key != MqHeaders.ReplyTo && key != MqHeaders.ContentType) {
            amqpHeaders[key] = value
        }
    }
    if (internalReplyToken != null) {
        amqpHeaders[InternalReplyTokenHeader] = internalReplyToken
    }
    if (amqpHeaders.isNotEmpty()) {
        builder.headers(amqpHeaders)
    }
    return builder.build()
}

private fun fromBasicProperties(props: AMQP.BasicProperties?): Map<String, String> {
    if (props == null) return emptyMap()
    val result = LinkedHashMap<String, String>()
    props.headers?.forEach { (key, value) ->
        if (key != InternalReplyTokenHeader && value != null) {
            result[key] = decodeAmqpHeaderValue(value)
        }
    }
    props.correlationId?.let { result[MqHeaders.CorrelationId] = it }
    props.replyTo?.let { result[MqHeaders.ReplyTo] = it }
    props.contentType?.let { result[MqHeaders.ContentType] = it }
    return result
}

private fun decodeAmqpHeaderValue(value: Any): String =
    when (value) {
        is LongString -> value.bytes.decodeToString()
        is ByteArray -> value.decodeToString()
        else -> value.toString()
    }

private fun closeQuietly(closeable: AutoCloseable) {
    runCatching { closeable.close() }
}
