@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.auth.EmailDeliveryPort
import io.github.stream29.kodex.auth.EmailDeliverySlot
import io.github.stream29.kodex.auth.EmailPurpose
import io.github.stream29.kodex.rpc.models.EmailDelivery
import jakarta.mail.Address
import jakarta.mail.Message
import jakarta.mail.MessagingException
import jakarta.mail.SendFailedException
import jakarta.mail.Session
import jakarta.mail.URLName
import jakarta.mail.internet.AddressException
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException
import org.eclipse.angus.mail.smtp.SMTPAddressSucceededException
import org.eclipse.angus.mail.smtp.SMTPSendFailedException
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException
import org.eclipse.angus.mail.smtp.SMTPTransport
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.time.Instant as JavaInstant
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Collections
import java.util.Date
import java.util.IdentityHashMap
import java.util.Properties
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.time.Instant

private const val MAX_IN_FLIGHT: Int = 4
private const val CONNECT_TIMEOUT_MS: Int = 5_000
private const val IO_TIMEOUT_MS: Int = 5_000
// Cap JDK SSLSocketImpl.close() -> deplete() read wait when the peer stalls after QUIT.
private const val CLOSE_READ_TIMEOUT_MS: Int = 250
private const val TOTAL_WAIT_MS: Long = 15_000L
private const val DRAIN_TIMEOUT_MS: Long = TOTAL_WAIT_MS
private const val ABORT_GRACE_MS: Long = 2_000L
private const val SMTP_AUTH_SUCCESS_CODE: Int = 235
private const val SMTP_DATA_ACCEPTED_CODE: Int = 250
private const val INVALID_CIPHER_SUITE: String = "SSL_NULL_WITH_NULL_NULL"
private const val ALLOWED_TLS_PROTOCOLS_PROPERTY: String = "TLSv1.3 TLSv1.2"
// Angus 2.0.5 SocketFetcher.configureSSLSocket sets "LDAPS" when mail.smtp.ssl.checkserveridentity=true.
private const val ENDPOINT_IDENTIFICATION_LDAPS: String = "LDAPS"
private val ALLOWED_TLS_PROTOCOLS: Set<String> = setOf("TLSv1.3", "TLSv1.2")

private val EMAIL_LOCAL_PART: Regex = Regex("""[A-Za-z0-9_+%-]+(\.[A-Za-z0-9_+%-]+)*""")
private val EMAIL_DOMAIN_LABEL: Regex = Regex("[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
private val IPV4_LITERAL: Regex = Regex("""\d{1,3}(\.\d{1,3}){3}""")
private val SMTP_PROTOCOL_URL: URLName = URLName("smtp", null, -1, null, null, null)

/**
 * Forced-STARTTLS SMTP delivery adapter implementing [EmailDeliveryPort].
 *
 * Guarantees at most [MAX_IN_FLIGHT] concurrent blocking attempts on a dedicated daemon pool,
 * strict TLS 1.2+ with system trust store and hostname verification before AUTH, explicit
 * post-connect verification of `isSSL`, `AUTH` extension, and `235` reply, per-phase 5s socket
 * timeouts plus a 15s total deadline that aborts the raw socket immediately without waiting on
 * synchronous `Transport.close()`, single-shot delivery with zero retries, and slot release only
 * after the blocking worker thread actually exits.
 *
 * Never logs or throws credentials, verification codes, email addresses, tokens, or SMTP replies.
 */
internal class SmtpDelivery(
    private val config: SmtpConfig,
) : EmailDeliveryPort, AutoCloseable {
    private val fromAddress: InternetAddress
    private val defaultSslSocketFactory: SSLSocketFactory

    private val lock = Any()
    private var accepting: Boolean = true
    private var drainTimedOut: Boolean = false
    private var executorsShutDown: Boolean = false
    private val activeSlots: MutableSet<Slot> = HashSet()
    private val drained = CompletableDeferred<Unit>()

    private val workerCounter = AtomicInteger()
    private val smtpExecutor = ThreadPoolExecutor(
        MAX_IN_FLIGHT,
        MAX_IN_FLIGHT,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(MAX_IN_FLIGHT),
        ThreadFactory { runnable ->
            Thread(runnable, "kodex-smtp-${workerCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        },
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val deadlineScheduler = ScheduledThreadPoolExecutor(
        1,
        ThreadFactory { runnable ->
            Thread(runnable, "kodex-smtp-deadline").apply {
                isDaemon = true
            }
        },
    ).apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }

    init {
        require(isValidHost(config.host)) { "Invalid SMTP host configuration." }
        require(config.port in 1..65535) { "Invalid SMTP port configuration." }
        fromAddress = parseSingleAddress(config.from)
            ?: throw IllegalArgumentException("Invalid SMTP sender configuration.")
        require(isValidAuthField(config.username) && isValidAuthField(config.password)) {
            "Invalid SMTP credential configuration."
        }
        defaultSslSocketFactory = SSLContext.getDefault().socketFactory
    }

    override fun tryReserve(): EmailDeliverySlot? = synchronized(lock) {
        if (!accepting || activeSlots.size >= MAX_IN_FLIGHT) {
            null
        } else {
            Slot().also(activeSlots::add)
        }
    }

    /**
     * Stops accepting new reservations and waits bounded time for in-flight deliveries to exit.
     * On timeout, aborts remaining sockets (and blocks any unstarted reserved slots from dialing)
     * and waits a short grace period for worker threads to unwind.
     */
    suspend fun drain() {
        val alreadyEmpty = synchronized(lock) {
            accepting = false
            activeSlots.isEmpty()
        }
        if (alreadyEmpty) {
            shutdownExecutorsOnce()
            drained.complete(Unit)
            return
        }
        try {
            val completed = withTimeoutOrNull(DRAIN_TIMEOUT_MS) {
                drained.await()
            }
            if (completed != null) return
            val remainingAfterAbort = abortAllActive()
            if (remainingAfterAbort == 0) return
            val exited = withTimeoutOrNull(ABORT_GRACE_MS) {
                drained.await()
            }
            if (exited == null) {
                val stillActive = synchronized(lock) { activeSlots.size }
                if (stillActive > 0) {
                    serverLogger.warn {
                        "SMTP drain timed out with $stillActive active delivery slot(s) still exiting."
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            abortAllActive()
            throw cancelled
        }
    }

    override fun close() {
        abortAllActive()
    }

    private fun abortAllActive(): Int {
        val handles: List<SmtpAttemptHandle>
        val empty: Boolean
        synchronized(lock) {
            accepting = false
            drainTimedOut = true
            handles = activeSlots.mapNotNull(Slot::handle)
            empty = activeSlots.isEmpty()
        }
        for (handle in handles) {
            handle.abort()
        }
        if (empty) {
            shutdownExecutorsOnce()
            drained.complete(Unit)
            return 0
        }
        return synchronized(lock) { activeSlots.size }
    }

    private fun releaseSlot(slot: Slot) {
        val shouldCompleteDrain: Boolean
        synchronized(lock) {
            if (slot.state == SlotState.Released) return
            slot.state = SlotState.Released
            slot.handle = null
            activeSlots.remove(slot)
            shouldCompleteDrain = !accepting && activeSlots.isEmpty()
        }
        if (shouldCompleteDrain) {
            shutdownExecutorsOnce()
            drained.complete(Unit)
        }
    }

    private fun shutdownExecutorsOnce() {
        val shouldShutdown = synchronized(lock) {
            if (executorsShutDown) {
                false
            } else {
                executorsShutDown = true
                true
            }
        }
        if (shouldShutdown) {
            smtpExecutor.shutdown()
            deadlineScheduler.shutdown()
        }
    }

    private fun executeSmtpAttempt(
        toAddress: InternetAddress,
        code: String,
        purpose: EmailPurpose,
        expiresAt: Instant,
        handle: SmtpAttemptHandle,
    ): EmailDelivery {
        if (handle.isAborted()) return EmailDelivery.DeliveryRejected
        val plainFactory = TrackedPlainSocketFactory(handle, deadlineScheduler)
        val sslFactory = TrackedSslSocketFactory(handle, config.host, defaultSslSocketFactory)
        val session = Session.getInstance(buildSmtpProperties(config, fromAddress, plainFactory, sslFactory)).apply {
            debug = false
        }
        val message = try {
            buildVerificationMessage(session, fromAddress, toAddress, code, purpose, expiresAt)
        } catch (_: Throwable) {
            return EmailDelivery.DeliveryRejected
        }
        if (handle.isAborted()) return EmailDelivery.DeliveryRejected

        val transport = SMTPTransport(session, SMTP_PROTOCOL_URL)
        return try {
            transport.connect(config.host, config.port, config.username, config.password)

            if (handle.isAborted() ||
                !handle.hasVerifiedPlainAndTls() ||
                !transport.isSSL ||
                !transport.supportsExtension("AUTH") ||
                transport.lastReturnCode != SMTP_AUTH_SUCCESS_CODE
            ) {
                return EmailDelivery.DeliveryRejected
            }

            if (!handle.markEnteringSendMessage()) {
                return EmailDelivery.DeliveryRejected
            }

            transport.sendMessage(message, arrayOf<Address>(toAddress))
            if (!handle.isAborted() && transport.lastReturnCode == SMTP_DATA_ACCEPTED_CODE) {
                EmailDelivery.Submitted
            } else {
                EmailDelivery.DeliveryUnknown
            }
        } catch (failure: Throwable) {
            if (handle.hasEnteredSendMessage()) {
                classifySendFailure(failure, handle.isAborted())
            } else {
                EmailDelivery.DeliveryRejected
            }
        } finally {
            // On abort/timeout, handle.abort() already closed the raw socket; do not block on Transport.close().
            if (handle.limitTlsCloseReadTimeout() && !handle.isAborted()) {
                runCatching { transport.close() }
            }
        }
    }

    private enum class SlotState {
        Reserved,
        Starting,
        Running,
        Released,
    }

    private inner class Slot : EmailDeliverySlot {
        var state: SlotState = SlotState.Reserved
        var handle: SmtpAttemptHandle? = null

        override suspend fun send(
            email: String,
            code: String,
            purpose: EmailPurpose,
            expiresAt: Instant,
        ): EmailDelivery {
            val attemptHandle = SmtpAttemptHandle()
            val blockedByDrain: Boolean
            val claimed = synchronized(lock) {
                if (state != SlotState.Reserved) {
                    blockedByDrain = false
                    false
                } else if (drainTimedOut) {
                    blockedByDrain = true
                    state = SlotState.Starting
                    true
                } else {
                    blockedByDrain = false
                    state = SlotState.Starting
                    handle = attemptHandle
                    true
                }
            }
            if (!claimed) {
                throw IllegalStateException("SMTP delivery slot is no longer available.")
            }
            if (blockedByDrain) {
                releaseSlot(this)
                return EmailDelivery.DeliveryRejected
            }

            val toAddress = parseSingleAddress(email)
            if (toAddress == null || !isValidVerificationCode(code)) {
                releaseSlot(this)
                return EmailDelivery.DeliveryRejected
            }

            val completion = CompletableDeferred<EmailDelivery>()
            val deadlineFuture = try {
                deadlineScheduler.schedule(
                    {
                        attemptHandle.abort()
                        completion.complete(attemptHandle.outcomeOnDeadline())
                    },
                    TOTAL_WAIT_MS,
                    TimeUnit.MILLISECONDS,
                )
            } catch (_: RejectedExecutionException) {
                attemptHandle.abort()
                releaseSlot(this)
                return EmailDelivery.DeliveryRejected
            }

            try {
                smtpExecutor.execute {
                    var delivery = EmailDelivery.DeliveryRejected
                    try {
                        synchronized(lock) {
                            if (state == SlotState.Starting) {
                                state = SlotState.Running
                            }
                        }
                        delivery = executeSmtpAttempt(toAddress, code, purpose, expiresAt, attemptHandle)
                    } catch (_: Throwable) {
                        delivery = if (attemptHandle.hasEnteredSendMessage()) {
                            EmailDelivery.DeliveryUnknown
                        } else {
                            EmailDelivery.DeliveryRejected
                        }
                    } finally {
                        deadlineFuture.cancel(false)
                        attemptHandle.closeRemainingSockets()
                        // Release only after the blocking transport call has returned and sockets are closed.
                        releaseSlot(this@Slot)
                        completion.complete(delivery)
                    }
                }
            } catch (_: RejectedExecutionException) {
                deadlineFuture.cancel(false)
                attemptHandle.abort()
                releaseSlot(this)
                return EmailDelivery.DeliveryRejected
            }

            return try {
                completion.await()
            } catch (cancelled: CancellationException) {
                // Abort the raw socket so the worker exits promptly; do not release the slot here.
                attemptHandle.abort()
                throw cancelled
            }
        }

        override fun close() {
            val shouldRelease = synchronized(lock) {
                state == SlotState.Reserved
            }
            if (shouldRelease) {
                releaseSlot(this)
            }
        }
    }
}

private class SmtpAttemptHandle {
    private val lock = Any()
    private var aborted: Boolean = false
    private var enteredSendMessage: Boolean = false
    private var plainSocketCreated: Boolean = false
    private var tlsSocket: SSLSocket? = null
    private val rawSockets: MutableList<Socket> = ArrayList(2)

    fun isAborted(): Boolean = synchronized(lock) { aborted }

    fun hasEnteredSendMessage(): Boolean = synchronized(lock) { enteredSendMessage }

    fun outcomeOnDeadline(): EmailDelivery = synchronized(lock) {
        if (enteredSendMessage) EmailDelivery.DeliveryUnknown else EmailDelivery.DeliveryRejected
    }

    fun registerPlainSocket(socket: Socket) {
        val rejected = synchronized(lock) {
            if (aborted) {
                true
            } else {
                plainSocketCreated = true
                rawSockets.add(socket)
                false
            }
        }
        if (rejected) {
            closeSocketImmediately(socket, reset = true)
            throw IOException("SMTP delivery aborted.")
        }
    }

    fun registerTlsSocket(underlying: Socket, upgraded: SSLSocket) {
        val rejected = synchronized(lock) {
            if (aborted) {
                true
            } else {
                if (rawSockets.isEmpty() && underlying !is SSLSocket) {
                    rawSockets.add(underlying)
                }
                tlsSocket = upgraded
                false
            }
        }
        if (rejected) {
            closeSocketImmediately(underlying, reset = true)
            throw IOException("SMTP delivery aborted.")
        }
    }

    fun hasVerifiedPlainAndTls(): Boolean = synchronized(lock) {
        if (aborted || !plainSocketCreated) return false
        val ssl = tlsSocket ?: return false
        if (ssl.isClosed) return false
        val enabled = ssl.enabledProtocols
        if (enabled.isEmpty() || !enabled.all { it in ALLOWED_TLS_PROTOCOLS }) return false
        if (ssl.sslParameters.endpointIdentificationAlgorithm != ENDPOINT_IDENTIFICATION_LDAPS) return false
        val session = ssl.session ?: return false
        session.protocol in ALLOWED_TLS_PROTOCOLS && session.cipherSuite != INVALID_CIPHER_SUITE
    }

    fun markEnteringSendMessage(): Boolean = synchronized(lock) {
        if (aborted) {
            false
        } else {
            enteredSendMessage = true
            true
        }
    }

    fun abort() {
        val toClose = synchronized(lock) {
            if (aborted) {
                return
            }
            aborted = true
            rawSockets.toList().also { rawSockets.clear() }
        }
        for (socket in toClose) {
            closeSocketImmediately(socket, reset = true)
        }
    }

    fun limitTlsCloseReadTimeout(): Boolean {
        val ssl = synchronized(lock) {
            if (aborted) return false
            tlsSocket
        }
        if (ssl != null && !ssl.isClosed) {
            runCatching { ssl.soTimeout = CLOSE_READ_TIMEOUT_MS }
        }
        return true
    }

    fun closeRemainingSockets() {
        val toClose = synchronized(lock) {
            rawSockets.toList().also { rawSockets.clear() }
        }
        for (socket in toClose) {
            closeSocketImmediately(socket, reset = false)
        }
    }
}

/**
 * Passed directly to Angus `SocketFetcher` via `mail.smtp.socketFactory`, avoiding reflective
 * `getDefault()` lookup (which collides with `SocketFactory.getDefault()` in Kotlin subclasses).
 */
private class TrackedPlainSocketFactory(
    private val handle: SmtpAttemptHandle,
    private val scheduler: ScheduledExecutorService,
) : SocketFactory() {
    override fun createSocket(): Socket {
        val socket = TrackedPlainSocket(handle, scheduler)
        handle.registerPlainSocket(socket)
        return socket
    }

    override fun createSocket(host: String, port: Int): Socket =
        createConnected(InetSocketAddress(host, port), null)

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createConnected(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createConnected(InetSocketAddress(host, port), null)

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createConnected(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))

    private fun createConnected(remote: InetSocketAddress, local: InetSocketAddress?): Socket {
        if (handle.isAborted()) throw IOException("SMTP delivery aborted.")
        val socket = TrackedPlainSocket(handle, scheduler)
        handle.registerPlainSocket(socket)
        try {
            if (local != null) {
                socket.bind(local)
            }
            socket.connect(remote, CONNECT_TIMEOUT_MS)
            return socket
        } catch (failure: Throwable) {
            closeSocketImmediately(socket, reset = true)
            throw failure
        }
    }
}

private class TrackedPlainSocket(
    private val handle: SmtpAttemptHandle,
    private val scheduler: ScheduledExecutorService,
) : Socket() {
    @Volatile
    private var timeoutOut: OutputStream? = null

    override fun connect(endpoint: SocketAddress) {
        connect(endpoint, CONNECT_TIMEOUT_MS)
    }

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        if (handle.isAborted()) throw IOException("SMTP delivery aborted.")
        val bounded = if (timeout <= 0 || timeout > CONNECT_TIMEOUT_MS) CONNECT_TIMEOUT_MS else timeout
        super.setSoTimeout(IO_TIMEOUT_MS)
        super.connect(endpoint, bounded)
        if (handle.isAborted()) throw IOException("SMTP delivery aborted.")
        super.setSoTimeout(IO_TIMEOUT_MS)
    }

    override fun setSoTimeout(timeout: Int) {
        val bounded = if (timeout <= 0 || timeout > IO_TIMEOUT_MS) IO_TIMEOUT_MS else timeout
        super.setSoTimeout(bounded)
    }

    override fun getOutputStream(): OutputStream {
        timeoutOut?.let { return it }
        return TimeoutOutputStream(super.getOutputStream(), handle, scheduler).also { timeoutOut = it }
    }
}

private class TimeoutOutputStream(
    private val delegate: OutputStream,
    private val handle: SmtpAttemptHandle,
    private val scheduler: ScheduledExecutorService,
) : OutputStream() {
    override fun write(b: Int) = withWriteTimeout {
        delegate.write(b)
    }

    override fun write(b: ByteArray) = withWriteTimeout {
        delegate.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) = withWriteTimeout {
        delegate.write(b, off, len)
    }

    override fun flush() = withWriteTimeout {
        delegate.flush()
    }

    override fun close() {
        delegate.close()
    }

    private inline fun withWriteTimeout(block: () -> Unit) {
        if (handle.isAborted()) throw IOException("SMTP delivery aborted.")
        val timer = try {
            scheduler.schedule({ handle.abort() }, IO_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            handle.abort()
            throw IOException("SMTP delivery aborted.")
        }
        try {
            block()
        } finally {
            timer.cancel(false)
        }
    }
}

private class TrackedSslSocketFactory(
    private val handle: SmtpAttemptHandle,
    private val expectedHost: String,
    private val delegate: SSLSocketFactory,
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
        if (handle.isAborted()) throw IOException("SMTP delivery aborted.")
        val upgraded = delegate.createSocket(s, expectedHost, port, autoClose) as SSLSocket
        handle.registerTlsSocket(s, upgraded)
        val allowedProtocols = upgraded.supportedProtocols
            .filter { it in ALLOWED_TLS_PROTOCOLS }
            .toTypedArray()
        if (allowedProtocols.isEmpty()) {
            closeSocketImmediately(s, reset = true)
            throw IOException("TLS 1.2 or higher is required for SMTP.")
        }
        upgraded.enabledProtocols = allowedProtocols
        upgraded.soTimeout = IO_TIMEOUT_MS
        upgraded.sslParameters = upgraded.sslParameters.apply {
            endpointIdentificationAlgorithm = ENDPOINT_IDENTIFICATION_LDAPS
            if (!isIpLiteral(expectedHost)) {
                runCatching { SNIHostName(expectedHost) }.getOrNull()?.let { sni ->
                    serverNames = listOf(sni)
                }
            }
        }
        return upgraded
    }

    override fun createSocket(host: String, port: Int): Socket =
        throw IOException("Unexpected non-STARTTLS socket creation.")

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        throw IOException("Unexpected non-STARTTLS socket creation.")

    override fun createSocket(host: InetAddress, port: Int): Socket =
        throw IOException("Unexpected non-STARTTLS socket creation.")

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        throw IOException("Unexpected non-STARTTLS socket creation.")
}

private fun buildSmtpProperties(
    config: SmtpConfig,
    fromAddress: InternetAddress,
    plainSocketFactory: SocketFactory,
    sslSocketFactory: SSLSocketFactory,
): Properties = Properties().apply {
    put("mail.transport.protocol", "smtp")
    put("mail.smtp.host", config.host)
    put("mail.smtp.port", config.port.toString())
    put("mail.smtp.from", fromAddress.address)
    put("mail.smtp.ehlo", "true")
    put("mail.smtp.auth", "true")
    put("mail.smtp.sasl.enable", "false")
    put("mail.smtp.starttls.enable", "true")
    put("mail.smtp.starttls.required", "true")
    put("mail.smtp.ssl.enable", "false")
    put("mail.smtp.ssl.protocols", ALLOWED_TLS_PROTOCOLS_PROPERTY)
    put("mail.smtp.ssl.checkserveridentity", "true")
    put("mail.smtp.ssl.socketFactory", sslSocketFactory)
    put("mail.smtp.ssl.socketFactory.fallback", "false")
    put("mail.smtp.socketFactory", plainSocketFactory)
    put("mail.smtp.socketFactory.fallback", "false")
    put("mail.smtp.connectiontimeout", CONNECT_TIMEOUT_MS.toString())
    put("mail.smtp.timeout", IO_TIMEOUT_MS.toString())
    put("mail.smtp.sendpartial", "false")
    put("mail.smtp.reportsuccess", "false")
    put("mail.smtp.quitwait", "false")
    put("mail.smtp.allow8bitmime", "false")
    put("mail.smtp.userset", "false")
    put("mail.debug", "false")
    put("mail.debug.auth", "false")
}

private fun buildVerificationMessage(
    session: Session,
    fromAddress: InternetAddress,
    toAddress: InternetAddress,
    code: String,
    purpose: EmailPurpose,
    expiresAt: Instant,
): MimeMessage {
    val purposeText = when (purpose) {
        EmailPurpose.Invite -> "Verify email address for invitation registration"
        EmailPurpose.Account -> "Verify email address for your account"
    }
    val subject = when (purpose) {
        EmailPurpose.Invite -> "Kodex invitation verification code"
        EmailPurpose.Account -> "Kodex email verification code"
    }
    val expiresText = DateTimeFormatter.ISO_INSTANT.format(JavaInstant.ofEpochSecond(expiresAt.epochSeconds))
    val body = buildString {
        append("Purpose: ").append(purposeText).append('\n')
        append("Verification code: ").append(code).append('\n')
        append("Expires at: ").append(expiresText).append("\n\n")
        append("If you did not request this code, ignore this email.\n")
    }
    return MimeMessage(session).apply {
        setFrom(fromAddress)
        setRecipient(Message.RecipientType.TO, toAddress)
        setSubject(subject, Charsets.UTF_8.name())
        setText(body, Charsets.UTF_8.name(), "plain")
        setSentDate(Date.from(JavaInstant.now()))
        saveChanges()
    }
}

private fun classifySendFailure(failure: Throwable, aborted: Boolean): EmailDelivery {
    if (aborted) return EmailDelivery.DeliveryUnknown
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val queue = ArrayDeque<Throwable>()
    queue.addLast(failure)
    var explicitRejectCode: Int? = null
    while (queue.isNotEmpty() && seen.size < 24) {
        val current = queue.removeFirst()
        if (!seen.add(current)) continue
        if (current is IOException || current is SMTPAddressSucceededException) {
            return EmailDelivery.DeliveryUnknown
        }
        if (current is SendFailedException && !current.validSentAddresses.isNullOrEmpty()) {
            return EmailDelivery.DeliveryUnknown
        }
        val code = when (current) {
            is SMTPSendFailedException -> current.returnCode
            is SMTPSenderFailedException -> current.returnCode
            is SMTPAddressFailedException -> current.returnCode
            else -> null
        }
        if (code != null) {
            if (code in 400..599) {
                explicitRejectCode = code
            } else {
                return EmailDelivery.DeliveryUnknown
            }
        }
        if (current is MessagingException) {
            current.nextException?.let(queue::addLast)
        }
        current.cause?.let(queue::addLast)
    }
    if (queue.isNotEmpty()) return EmailDelivery.DeliveryUnknown
    return if (explicitRejectCode != null) {
        EmailDelivery.DeliveryRejected
    } else {
        EmailDelivery.DeliveryUnknown
    }
}

private fun parseSingleAddress(raw: String): InternetAddress? {
    if (raw.length !in 1..254 || raw.any { it !in '!'..'~' }) return null
    val at = raw.indexOf('@')
    if (at !in 1..64 || at != raw.lastIndexOf('@')) return null
    if (!EMAIL_LOCAL_PART.matches(raw.substring(0, at))) return null
    val labels = raw.substring(at + 1).split('.')
    if (labels.size < 2 || !labels.all(EMAIL_DOMAIN_LABEL::matches)) return null
    return try {
        val parsed = InternetAddress(raw, true)
        parsed.validate()
        if (parsed.address == raw && parsed.personal == null) parsed else null
    } catch (_: AddressException) {
        null
    }
}

private fun isValidHost(host: String): Boolean =
    host.length in 1..255 &&
        host.all { it in '!'..'~' } &&
        host.none { it == '/' || it == '\\' || it == '@' || it == '?' || it == '#' }

private fun isValidAuthField(value: String): Boolean =
    value.isNotEmpty() && value.none { it == '\u0000' || it == '\r' || it == '\n' }

private fun isValidVerificationCode(code: String): Boolean =
    code.length == 8 && code.all { it in '0'..'9' }

private fun isIpLiteral(host: String): Boolean =
    ':' in host || IPV4_LITERAL.matches(host)

private fun closeSocketImmediately(socket: Socket, reset: Boolean) {
    if (socket.isClosed) return
    if (reset) {
        runCatching { socket.setSoLinger(true, 0) }
    }
    runCatching { socket.close() }
}
