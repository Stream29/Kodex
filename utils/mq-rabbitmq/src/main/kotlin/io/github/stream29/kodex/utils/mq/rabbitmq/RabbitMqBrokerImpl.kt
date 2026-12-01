package io.github.stream29.kodex.utils.mq.rabbitmq

import com.rabbitmq.client.AMQP
import com.rabbitmq.client.BuiltinExchangeType
import com.rabbitmq.client.CancelCallback
import com.rabbitmq.client.Channel
import com.rabbitmq.client.Connection
import com.rabbitmq.client.ConnectionFactory
import com.rabbitmq.client.DeliverCallback
import com.rabbitmq.client.Delivery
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
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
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
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

private val logger = KotlinLogging.logger {}

private const val DirectReplyToQueue: String = "amq.rabbitmq.reply-to"
private const val DirectReplyToPrefix: String = "amq.rabbitmq.reply-to."
private const val InternalReplyTokenHeader: String = "x-kodex-reply-token"
private const val MaxTrackedReplyRoutes: Int = 16_384

/** Connects to RabbitMQ using [config] and returns a live [RabbitMqBroker]. */
public fun RabbitMqBroker(config: RabbitMqConfig): RabbitMqBroker = RabbitMqBrokerImpl(config)

internal class RabbitMqBrokerImpl(
    private val config: RabbitMqConfig,
    connectionProvider: (String) -> Connection = { name -> createConnectionFactory(config).newConnection(name) },
) : RabbitMqBroker {
    private val brokerInstanceId = UUID.randomUUID().toString()
    private val closed = AtomicBoolean(false)
    private val amqpDispatcher: ExecutorCoroutineDispatcher = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("kodex-amqp-vt-", 0).factory(),
    ).asCoroutineDispatcher()

    private val connection: Connection = try {
        connectionProvider("kodex-mq-$brokerInstanceId")
    } catch (failure: Throwable) {
        closeQuietly(amqpDispatcher)
        throw failure
    }

    private val controlChannelLock = Any()
    private var controlChannel: Channel = try {
        connection.createChannel()
    } catch (failure: Throwable) {
        closeQuietly(connection)
        closeQuietly(amqpDispatcher)
        throw failure
    }

    private val rpcChannelLock = Any()
    private var rpcChannel: Channel? = null
    private var rpcChannelHealthy: Boolean = false

    private val declaredQueues: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val declaredExchanges: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val pendingRpcRequests = ConcurrentHashMap<String, PendingRpcRequest>()
    private val knownReplyRoutes = ConcurrentHashMap<String, KnownReplyRoute>()
    private val replyRouteOrder = ConcurrentLinkedQueue<String>()

    private val outboundQueue = CoroutineChannel<OutboundPublish>(capacity = config.outboundBufferCapacity)
    private val publisherScope = CoroutineScope(SupervisorJob() + amqpDispatcher)

    private val brokerShutdownListener = ShutdownListener { cause ->
        if (!cause.isInitiatedByApplication) {
            declaredExchanges.clear()
            declaredQueues.clear()
            failPendingRpcRequests(
                IllegalStateException("RabbitMQ connection closed before Direct Reply-To completed.", cause),
                invalidatedChannel = null,
            )
        }
    }

    private val brokerRecoveryListener = object : RecoveryListener {
        override fun handleRecovery(recoverable: Recoverable) {
            declaredExchanges.clear()
            declaredQueues.clear()
        }

        override fun handleRecoveryStarted(recoverable: Recoverable) {
            declaredExchanges.clear()
            declaredQueues.clear()
            failPendingRpcRequests(
                IllegalStateException("RabbitMQ connection recovering before Direct Reply-To completed."),
                invalidatedChannel = null,
            )
        }
    }

    init {
        connection.addShutdownListener(brokerShutdownListener)
        (connection as? Recoverable)?.addRecoveryListener(brokerRecoveryListener)
        publisherScope.launch {
            runOutboundPublisher()
        }
    }

    override suspend fun declareQueue(queue: String) {
        require(queue.isNotEmpty() && !queue.startsWith(DirectReplyToPrefix)) {
            "Invalid queue name: $queue"
        }
        check(!closed.get()) { "RabbitMqBroker is closed." }
        if (queue in declaredQueues) return
        withContext(amqpDispatcher) {
            check(!closed.get()) { "RabbitMqBroker is closed." }
            if (queue in declaredQueues) return@withContext
            synchronized(controlChannelLock) {
                if (queue in declaredQueues) return@synchronized
                val ch = getOrOpenControlChannelLocked()
                ch.queueDeclare(queue, config.durableQueues, false, false, null)
                declaredQueues += queue
            }
        }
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

            val channel = withContext(amqpDispatcher) {
                check(!closed.get()) { "RabbitMqBroker is closed." }
                val ch = connection.createChannel()
                try {
                    if (exchange !in declaredExchanges) {
                        ch.exchangeDeclare(exchange, BuiltinExchangeType.TOPIC, config.durableExchanges, false, null)
                        declaredExchanges += exchange
                    }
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
                runAmqpCleanup {
                    closeQuietly(channel)
                }
            }
        }
    }

    override fun consumeQueue(queue: String, prefetch: Int): Flow<MqDelivery> {
        require(prefetch >= 0) { "Prefetch must not be negative, got $prefetch." }
        return flow {
            check(!closed.get()) { "RabbitMqBroker is closed." }
            if (queue !in declaredQueues) {
                withContext(amqpDispatcher) {
                    ensureQueueDeclared(queue)
                }
            }
            val channelLock = Any()
            val channelEpoch = AtomicLong(0L)
            val recovering = AtomicBoolean(false)
            val deliveries = CoroutineChannel<RabbitMqDelivery>(CoroutineChannel.UNLIMITED)

            val shutdownListener = ShutdownListener { cause ->
                if (!cause.isInitiatedByApplication && recovering.compareAndSet(false, true)) {
                    channelEpoch.incrementAndGet()
                }
            }
            val recoveryListener = object : RecoveryListener {
                override fun handleRecoveryStarted(recoverable: Recoverable) {
                    if (recovering.compareAndSet(false, true)) {
                        channelEpoch.incrementAndGet()
                    }
                }

                override fun handleRecovery(recoverable: Recoverable) {
                    if (recovering.compareAndSet(false, true)) {
                        channelEpoch.incrementAndGet()
                    }
                    recovering.set(false)
                }
            }

            var recoverableTarget: Recoverable? = null
            val channel = withContext(amqpDispatcher) {
                check(!closed.get()) { "RabbitMqBroker is closed." }
                val ch = connection.createChannel()
                try {
                    if (prefetch > 0) {
                        ch.basicQos(prefetch)
                    }
                    ch.addShutdownListener(shutdownListener)
                    val target = (ch as? Recoverable) ?: (connection as? Recoverable)
                    target?.addRecoveryListener(recoveryListener)
                    recoverableTarget = target

                    val deliverCallback = DeliverCallback { _, delivery ->
                        recovering.set(false)
                        val deliveryEpoch = channelEpoch.get()
                        val props = delivery.properties
                        val exposedReplyTo = recordReplyRouteIfPresent(props)
                        val decodedHeaders = fromBasicProperties(props, replyToOverride = exposedReplyTo)
                        val message = MqMessage(
                            exchange = delivery.envelope.exchange,
                            routingKey = delivery.envelope.routingKey,
                            body = delivery.body.copyOf(),
                            headers = decodedHeaders,
                        )
                        deliveries.trySend(
                            RabbitMqDelivery(
                                message = message,
                                deliveryTag = delivery.envelope.deliveryTag,
                                deliveryEpoch = deliveryEpoch,
                                channelEpoch = channelEpoch,
                                brokerClosed = closed,
                                channel = ch,
                                channelLock = channelLock,
                                amqpDispatcher = amqpDispatcher,
                            ),
                        )
                    }
                    val cancelCallback = CancelCallback { _ ->
                        deliveries.close()
                    }
                    ch.basicConsume(queue, false, deliverCallback, cancelCallback)
                    ch
                } catch (t: Throwable) {
                    ch.removeShutdownListener(shutdownListener)
                    recoverableTarget?.removeRecoveryListener(recoveryListener)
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
                channel.removeShutdownListener(shutdownListener)
                recoverableTarget?.removeRecoveryListener(recoveryListener)
                runAmqpCleanup {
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
        if (queue !in declaredQueues) {
            withContext(amqpDispatcher) {
                ensureQueueDeclared(queue)
            }
        }

        val requestId = UUID.randomUUID().toString()
        val correlationId = headers[MqHeaders.CorrelationId] ?: requestId
        val replyAddress = DirectReplyToPrefix + requestId
        val response = CompletableDeferred<MqMessage>()
        val pending = PendingRpcRequest(
            requestId = requestId,
            correlationId = correlationId,
            replyAddress = replyAddress,
            response = response,
        )
        pendingRpcRequests[requestId] = pending

        val bodyCopy = body.copyOf()
        val requestHeaders = headers + mapOf(
            MqHeaders.ReplyTo to DirectReplyToQueue,
            MqHeaders.CorrelationId to correlationId,
        )
        val props = toBasicProperties(
            headers = requestHeaders,
            internalReplyToken = "$brokerInstanceId:$requestId",
        )

        try {
            withContext(amqpDispatcher) {
                context.ensureActive()
                check(!closed.get()) { "RabbitMqBroker is closed." }
                synchronized(rpcChannelLock) {
                    val ch = ensureRpcChannelLocked()
                    // RabbitMQ Direct Reply-To requires consuming amq.rabbitmq.reply-to before publishing on the same channel.
                    ch.basicPublish("", queue, false, props, bodyCopy)
                }
            }
            return response.await()
        } finally {
            pending.active.set(false)
            pendingRpcRequests.remove(requestId, pending)
            response.cancel()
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
            val current = pendingRpcRequests[localId]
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
            routingKey = route.amqpRoutingKey,
            properties = toBasicProperties(effectiveHeaders, internalReplyToken = route.replyToken),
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

    override fun isHealthy(): Boolean = !closed.get() && connection.isOpen

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        connection.removeShutdownListener(brokerShutdownListener)
        (connection as? Recoverable)?.removeRecoveryListener(brokerRecoveryListener)
        outboundQueue.close()
        while (true) {
            val remaining = outboundQueue.tryReceive().getOrNull() ?: break
            remaining.done?.completeExceptionally(IllegalStateException("RabbitMqBroker is closed."))
        }
        publisherScope.cancel()
        failPendingRpcRequests(
            IllegalStateException("RabbitMqBroker is closed."),
            invalidatedChannel = null,
        )
        synchronized(rpcChannelLock) {
            rpcChannelHealthy = false
            rpcChannel?.let(::closeQuietly)
            rpcChannel = null
        }
        synchronized(controlChannelLock) {
            closeQuietly(controlChannel)
        }
        closeQuietly(connection)
        closeQuietly(amqpDispatcher)
    }

    private suspend fun runAmqpCleanup(block: () -> Unit) {
        if (closed.get()) {
            runCatching { block() }
            return
        }
        try {
            withContext(NonCancellable + amqpDispatcher) {
                block()
            }
        } catch (_: RejectedExecutionException) {
            runCatching { block() }
        }
    }

    private fun ensureRpcChannelLocked(): Channel {
        val existing = rpcChannel
        if (existing != null && existing.isOpen && rpcChannelHealthy) {
            return existing
        }
        if (existing != null) {
            closeQuietly(existing)
            rpcChannel = null
        }
        val ch = connection.createChannel()
        try {
            ch.addShutdownListener { cause ->
                if (!cause.isInitiatedByApplication) {
                    failPendingRpcRequests(
                        IllegalStateException("RabbitMQ Direct Reply-To channel closed before receiving a reply.", cause),
                        invalidatedChannel = ch,
                    )
                }
            }
            val deliverCallback = DeliverCallback { _, delivery ->
                dispatchDirectReply(delivery)
            }
            val cancelCallback = CancelCallback { _ ->
                failPendingRpcRequests(
                    IllegalStateException("RabbitMQ Direct Reply-To consumer was cancelled."),
                    invalidatedChannel = ch,
                )
            }
            ch.basicConsume(DirectReplyToQueue, true, deliverCallback, cancelCallback)
            rpcChannel = ch
            rpcChannelHealthy = true
            return ch
        } catch (failure: Throwable) {
            closeQuietly(ch)
            throw failure
        }
    }

    private fun dispatchDirectReply(delivery: Delivery) {
        val props = delivery.properties
        val rawToken = props?.headers?.get(InternalReplyTokenHeader)?.let(::decodeAmqpHeaderValue)
        val replyHeaders = fromBasicProperties(props)
        val replyCorrelationId = replyHeaders[MqHeaders.CorrelationId]

        if (rawToken != null) {
            val localPrefix = "$brokerInstanceId:"
            val requestId = rawToken.takeIf { it.startsWith(localPrefix) }?.removePrefix(localPrefix) ?: return
            val pending = pendingRpcRequests[requestId] ?: return
            if (!pending.active.get()) return
            if (replyCorrelationId != null && replyCorrelationId != pending.correlationId) return
            if (pendingRpcRequests.remove(requestId, pending)) {
                val effectiveHeaders = if (MqHeaders.CorrelationId in replyHeaders) {
                    replyHeaders
                } else {
                    replyHeaders + (MqHeaders.CorrelationId to pending.correlationId)
                }
                pending.response.complete(
                    MqMessage(
                        exchange = delivery.envelope.exchange,
                        routingKey = pending.replyAddress,
                        body = delivery.body.copyOf(),
                        headers = effectiveHeaders,
                    ),
                )
            }
            return
        }

        if (replyCorrelationId == null) return
        val fallback = pendingRpcRequests.values.firstOrNull { candidate ->
            candidate.active.get() && candidate.correlationId == replyCorrelationId
        } ?: return
        if (pendingRpcRequests.remove(fallback.requestId, fallback)) {
            fallback.response.complete(
                MqMessage(
                    exchange = delivery.envelope.exchange,
                    routingKey = delivery.envelope.routingKey,
                    body = delivery.body.copyOf(),
                    headers = replyHeaders,
                ),
            )
        }
    }

    private fun failPendingRpcRequests(cause: Throwable, invalidatedChannel: Channel?) {
        synchronized(rpcChannelLock) {
            if (invalidatedChannel == null || rpcChannel === invalidatedChannel) {
                rpcChannelHealthy = false
            }
        }
        val snapshot = pendingRpcRequests.values.toList()
        for (pending in snapshot) {
            if (pendingRpcRequests.remove(pending.requestId, pending)) {
                pending.active.set(false)
                pending.response.completeExceptionally(cause)
            }
        }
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

    private fun recordReplyRouteIfPresent(props: AMQP.BasicProperties?): String? {
        val amqpReplyTo = props?.replyTo ?: return null
        if (!amqpReplyTo.startsWith(DirectReplyToPrefix)) return null
        val rawToken = props.headers?.get(InternalReplyTokenHeader)?.let(::decodeAmqpHeaderValue)
        val colonIdx = rawToken?.indexOf(':') ?: -1
        val senderBrokerId = if (rawToken != null && colonIdx > 0) rawToken.substring(0, colonIdx) else null
        val tokenRequestId = if (rawToken != null && colonIdx > 0 && colonIdx + 1 < rawToken.length) {
            rawToken.substring(colonIdx + 1)
        } else {
            null
        }
        val localRequestId = tokenRequestId?.takeIf { senderBrokerId == brokerInstanceId }
        val exposedReplyTo = if (tokenRequestId != null) {
            DirectReplyToPrefix + tokenRequestId
        } else {
            amqpReplyTo
        }
        val route = KnownReplyRoute(
            amqpRoutingKey = amqpReplyTo,
            correlationId = props.correlationId,
            replyToken = rawToken,
            localRequestId = localRequestId,
        )
        knownReplyRoutes[exposedReplyTo] = route
        replyRouteOrder.add(exposedReplyTo)
        while (knownReplyRoutes.size > MaxTrackedReplyRoutes) {
            val oldest = replyRouteOrder.poll() ?: break
            knownReplyRoutes.remove(oldest)
        }
        return exposedReplyTo
    }
}

private class OutboundPublish(
    val exchange: String,
    val routingKey: String,
    val properties: AMQP.BasicProperties,
    val body: ByteArray,
    val done: CompletableDeferred<Unit>?,
)

private class PendingRpcRequest(
    val requestId: String,
    val correlationId: String,
    val replyAddress: String,
    val response: CompletableDeferred<MqMessage>,
) {
    val active = AtomicBoolean(true)
    val settled = AtomicBoolean(false)
}

private class KnownReplyRoute(
    val amqpRoutingKey: String,
    val correlationId: String?,
    val replyToken: String?,
    val localRequestId: String?,
) {
    val used = AtomicBoolean(false)
}

private class RabbitMqDelivery(
    override val message: MqMessage,
    private val deliveryTag: Long,
    private val deliveryEpoch: Long,
    private val channelEpoch: AtomicLong,
    private val brokerClosed: AtomicBoolean,
    private val channel: Channel,
    private val channelLock: Any,
    private val amqpDispatcher: ExecutorCoroutineDispatcher,
) : MqDelivery {
    private val settled = AtomicBoolean(false)

    override suspend fun ack() {
        if (!settled.compareAndSet(false, true)) return
        if (brokerClosed.get() || channelEpoch.get() != deliveryEpoch || !channel.isOpen) {
            logger.debug {
                "Ignoring stale or closed AMQP ack for deliveryTag=$deliveryTag (deliveryEpoch=$deliveryEpoch, currentEpoch=${channelEpoch.get()})."
            }
            return
        }
        try {
            withContext(amqpDispatcher) {
                synchronized(channelLock) {
                    if (!brokerClosed.get() && channelEpoch.get() == deliveryEpoch && channel.isOpen) {
                        channel.basicAck(deliveryTag, false)
                    } else {
                        logger.debug {
                            "Ignoring stale or closed AMQP ack for deliveryTag=$deliveryTag after epoch advance."
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            logger.debug { "Ignoring AMQP ack after broker dispatcher shutdown for deliveryTag=$deliveryTag." }
        }
    }

    override suspend fun nack(requeue: Boolean) {
        if (!settled.compareAndSet(false, true)) return
        if (brokerClosed.get() || channelEpoch.get() != deliveryEpoch || !channel.isOpen) {
            logger.debug {
                "Ignoring stale or closed AMQP nack for deliveryTag=$deliveryTag (deliveryEpoch=$deliveryEpoch, currentEpoch=${channelEpoch.get()})."
            }
            return
        }
        try {
            withContext(amqpDispatcher) {
                synchronized(channelLock) {
                    if (!brokerClosed.get() && channelEpoch.get() == deliveryEpoch && channel.isOpen) {
                        channel.basicNack(deliveryTag, false, requeue)
                    } else {
                        logger.debug {
                            "Ignoring stale or closed AMQP nack for deliveryTag=$deliveryTag after epoch advance."
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            logger.debug { "Ignoring AMQP nack after broker dispatcher shutdown for deliveryTag=$deliveryTag." }
        }
    }
}

internal class TopicSignalBuffer(
    private val capacity: Int,
) {
    private val lock = Any()
    private val items = ArrayDeque<MqMessage>(minOf(capacity, 256))
    private var overflowed = false
    private var reconnected = false
    private val wakeup = CoroutineChannel<Unit>(CoroutineChannel.CONFLATED)

    fun enqueue(message: MqMessage) {
        synchronized(lock) {
            if (items.size >= capacity) {
                while (items.size >= capacity) {
                    items.removeFirst()
                }
                overflowed = true
            }
            items.addLast(message)
        }
        wakeup.trySend(Unit)
    }

    fun markReconnected() {
        synchronized(lock) {
            reconnected = true
        }
        wakeup.trySend(Unit)
    }

    fun tryPoll(): MqTopicSignal? {
        val message = synchronized(lock) {
            when {
                reconnected -> {
                    reconnected = false
                    return MqTopicSignal.ResyncRequired(MqResyncReason.BrokerReconnected)
                }
                overflowed -> {
                    overflowed = false
                    return MqTopicSignal.ResyncRequired(MqResyncReason.Overflow)
                }
                else -> items.removeFirstOrNull() ?: return null
            }
        }
        return MqTopicSignal.Message(message.copy(body = message.body.copyOf(), headers = message.headers.toMap()))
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

private fun fromBasicProperties(
    props: AMQP.BasicProperties?,
    replyToOverride: String? = null,
): Map<String, String> {
    if (props == null) return emptyMap()
    val result = LinkedHashMap<String, String>()
    props.headers?.forEach { (key, value) ->
        if (key != InternalReplyTokenHeader && value != null) {
            result[key] = decodeAmqpHeaderValue(value)
        }
    }
    props.correlationId?.let { result[MqHeaders.CorrelationId] = it }
    (replyToOverride ?: props.replyTo)?.let { result[MqHeaders.ReplyTo] = it }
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
