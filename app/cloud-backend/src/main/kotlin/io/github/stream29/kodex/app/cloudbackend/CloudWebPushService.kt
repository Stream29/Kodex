package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.notification.Notification
import io.github.stream29.kodex.agentsession.notification.resolveNotification
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.app.backend.persistence.PostgresWebPushSubscriptionStore
import io.github.stream29.kodex.app.backend.persistence.PushMaterial
import io.github.stream29.kodex.app.backend.persistence.PushSubscription
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.eventing.router.TurnFact
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KDF
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.HKDFParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal enum class WebPushOutcome {
    OK, HTTP_404, HTTP_410, HTTP_4XX, HTTP_5XX, OTHER_RESPONSE,
    TIMEOUT, PROXY_ERROR, TLS_ERROR, NETWORK_ERROR, LOCAL_ERROR,
    QUEUE_FULL, PREPARE_ERROR, EXPIRE_ERROR,
}

private fun recordPush(outcome: WebPushOutcome) {
    try {
        CloudTelemetry.active()?.recordWebPush(outcome)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    } catch (_: Exception) {
        // Metrics must not affect admission, expiry or delivery to another binding.
    }
}

internal class CloudWebPushService(
    private val config: CloudWebPushConfig,
    private val store: PostgresWebPushSubscriptionStore,
    private val ownerOf: suspend (AgentId) -> UserContext?,
    private val sessions: SessionApplicationService,
) {
    private val queue = Channel<TurnFact.AskCreated>(capacity = 64)
    private val started = AtomicBoolean()
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + Dispatchers.IO)

    fun enqueueAskCreated(fact: TurnFact.AskCreated) {
        if (!started.get()) return
        val result = queue.trySend(fact)
        if (result.isFailure && !result.isClosed) recordPush(WebPushOutcome.QUEUE_FULL)
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        repeat(2) {
            scope.launch {
                for (fact in queue) bestEffort(WebPushOutcome.PREPARE_ERROR) {
                    val agentId = fact.agentId
                    val targets = store.candidates(agentId)
                    if (targets.isEmpty()) return@bestEffort
                    val user = ownerOf(agentId) ?: return@bestEffort
                    val content = withContext(userContextElement(user)) {
                        val question = resolveNotification(sessions, fact) as? Notification.QuestionAsked
                            ?: return@withContext null
                        val rootName = readPushSessionName(sessions, question.rootAgentId)
                        PushQuestionContent(rootName, question.pendingQuestion)
                    } ?: return@bestEffort
                    for (binding in targets) bestEffort(WebPushOutcome.PREPARE_ERROR) send@{
                        val target = store.eligible(agentId, binding) ?: return@send
                        val outcome = withTimeoutOrNull(10_000) {
                            val result = runInterruptible { sendPush(config, target, agentId, content) }
                            currentCoroutineContext().ensureActive()
                            result
                        } ?: WebPushOutcome.TIMEOUT
                        currentCoroutineContext().ensureActive()
                        recordPush(outcome)
                        if (outcome == WebPushOutcome.HTTP_404 || outcome == WebPushOutcome.HTTP_410) {
                            bestEffort(WebPushOutcome.EXPIRE_ERROR) { store.expire(target.binding) }
                        }
                    }
                }
            }
        }
    }

    private suspend inline fun bestEffort(failure: WebPushOutcome, block: () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: StorageHandoff) {
            // Primary storage version fence: exit this item cleanly without recording a push error.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            currentCoroutineContext().ensureActive()
        } catch (_: Exception) {
            // Failures may carry subscription material. Never log, retry or poison the next delivery.
            currentCoroutineContext().ensureActive()
            recordPush(failure)
        }
    }

    suspend fun closeAndJoin() {
        queue.cancel()
        owner.cancelAndJoin()
    }
}

private val endpointPaths = mapOf(
    "fcm.googleapis.com" to Regex("/fcm/send/[a-zA-Z0-9_:-]+"),
    "updates.push.services.mozilla.com" to Regex("/wpush/v[12]/[a-zA-Z0-9_=-]+"),
    "web.push.apple.com" to Regex("/[a-zA-Z0-9_-]+"),
)

internal fun pushEndpoint(raw: String): URI {
    require(raw.length in 1..2048)
    val uri = URI.create(raw)
    require(uri.scheme == "https" && uri.rawQuery == null && uri.rawFragment == null)
    require(uri.rawAuthority == uri.host || uri.rawAuthority == "${uri.host}:443")
    require(endpointPaths[uri.host]?.matches(uri.rawPath) == true)
    return URI.create("https://${uri.host}${uri.rawPath}")
}

internal fun verifiedPushMaterial(endpoint: String, p256dh: String, auth: String): PushMaterial {
    val material = PushMaterial(pushEndpoint(endpoint).toASCIIString(), p256dh, auth)
    material.authSecret.pushBytes(16)
    // SunEC validates the peer point during ECDH, not necessarily during KeyFactory construction.
    keyAgreement(material.p256dh.pushBytes(65))
    return material
}

private fun keyAgreement(peer: ByteArray): Pair<ByteArray, ByteArray> {
    val key = KeyPairGenerator.getInstance("EC").apply { initialize(pushCurve) }.generateKeyPair()
    val secret = KeyAgreement.getInstance("ECDH").run {
        init(key.private)
        doPhase(pushPublicKey(peer), true)
        generateSecret()
    }
    fun BigInteger.coordinate(): ByteArray = toByteArray().let { bytes ->
        ByteArray(32).also { bytes.copyInto(it, maxOf(32 - bytes.size, 0), maxOf(bytes.size - 32, 0)) }
    }
    val point = (key.public as ECPublicKey).w
    return (byteArrayOf(4) + point.affineX.coordinate() + point.affineY.coordinate()) to secret
}

private val pushRandom = SecureRandom()

// RFC 8291 §3.4 and RFC 8188: a single, final aes128gcm record.
private fun encryptPush(material: PushMaterial, payload: ByteArray): ByteArray {
    val receiver = material.p256dh.pushBytes(65)
    val (sender, shared) = keyAgreement(receiver)
    val salt = ByteArray(16).also(pushRandom::nextBytes)
    val hkdf = KDF.getInstance("HKDF-SHA256")
    fun derive(key: ByteArray, saltBytes: ByteArray, info: ByteArray, size: Int): ByteArray =
        hkdf.deriveData(HKDFParameterSpec.ofExtract().addIKM(key).addSalt(saltBytes).thenExpand(info, size))
    val info = "WebPush: info\u0000".encodeToByteArray() + receiver + sender
    val ikm = derive(shared, material.authSecret.pushBytes(16), info, 32)
    val cek = derive(ikm, salt, "Content-Encoding: aes128gcm\u0000".encodeToByteArray(), 16)
    val nonce = derive(ikm, salt, "Content-Encoding: nonce\u0000".encodeToByteArray(), 12)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
    val header = ByteBuffer.allocate(86).put(salt).putInt(4096).put(sender.size.toByte()).put(sender).array()
    return (header + cipher.doFinal(payload + 2.toByte())).also { require(it.size <= 4096) }
}

private fun CloudWebPushConfig.authorization(host: String): String {
    val header = """{"typ":"JWT","alg":"ES256"}""".encodeToByteArray().pushBase64()
    val claims = buildJsonObject {
        put("aud", "https://$host")
        put("exp", Instant.now().epochSecond + 3600)
        put("sub", subject)
    }.toString().encodeToByteArray().pushBase64()
    val token = "$header.$claims"
    return "vapid t=$token.${sign(token.encodeToByteArray()).pushBase64()}, k=$publicKey"
}

// Use only globally routable IPv4. Never pass an unresolved hostname to the actual connector.
private fun publicAddress(address: InetAddress): Boolean {
    if (address !is Inet4Address || address.isSiteLocalAddress || address.isLinkLocalAddress || address.isLoopbackAddress) return false
    val (a, b, c) = address.address.map { it.toInt() and 255 }
    return a in 1..223 && !(a == 100 && b in 64..127) && !(a == 192 && (b == 0 || b == 88 && c == 99)) &&
        !(a == 198 && (b in 18..19 || b == 51 && c == 100)) && !(a == 203 && b == 0 && c == 113)
}

private val headerName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")

// One byte budget for the status line and all CONNECT headers. Never buffer into the tunnel.
private class PushResponse(private val input: InputStream) {
    private var remaining = 8192

    private fun line(): String? {
        val text = StringBuilder()
        while (remaining > 0) {
            remaining--
            when (val byte = input.read()) {
                -1 -> throw EOFException()
                13 -> {
                    if (remaining == 0) return null
                    remaining--
                    return when (input.read()) {
                        10 -> text.toString()
                        -1 -> throw EOFException()
                        else -> null
                    }
                }
                9, in 32..126, in 128..255 -> text.append(byte.toChar())
                else -> return null
            }
        }
        return null
    }

    private fun status(): Int? {
        val line = line() ?: return null
        if (!line.startsWith("HTTP/1.1 ") || line.length < 13 || line[12] != ' ' ||
            (9..11).any { line[it] !in '0'..'9' }) return null
        return line.substring(9, 12).toInt()
    }

    fun connected(): Boolean {
        if (status() != 200) return false
        while (true) {
            val header = line() ?: return false
            if (header.isEmpty()) return true
            val colon = header.indexOf(':')
            if (colon <= 0 || !headerName.matches(header.substring(0, colon))) return false
        }
    }

    fun outcome(): WebPushOutcome = when (status()) {
        in 200..299 -> WebPushOutcome.OK
        404 -> WebPushOutcome.HTTP_404
        410 -> WebPushOutcome.HTTP_410
        in 400..499 -> WebPushOutcome.HTTP_4XX
        in 500..599 -> WebPushOutcome.HTTP_5XX
        else -> WebPushOutcome.OTHER_RESPONSE
    }
}

private fun OutputStream.connectPush(host: String) {
    write("CONNECT $host:443 HTTP/1.1\r\nHost: $host:443\r\n\r\n".encodeToByteArray())
    flush()
}

private fun OutputStream.postPush(uri: URI, authorization: String, body: ByteArray) {
    val headers = listOf(
        "POST ${uri.rawPath} HTTP/1.1", "Host: ${uri.host}", "Authorization: $authorization",
        "TTL: 120", "Content-Type: application/octet-stream", "Content-Encoding: aes128gcm",
        "Content-Length: ${body.size}", "Connection: close", "", "",
    ).joinToString("\r\n")
    write(headers.encodeToByteArray() + body)
    flush()
}

private const val DEFAULT_PUSH_TITLE = "Kodex"
private const val MAX_PUSH_PAYLOAD_BYTES = 4096 - 86 - 1 - 16
private const val MIN_PART_BUDGET = 9L
private const val ELLIPSIS = "…"
private const val ELLIPSIS_BYTES = 3L
private const val NEWLINE_ESCAPED_BYTES = 2L
private const val QUESTION_PREFIX = "- "
private const val QUESTION_PREFIX_BYTES = 2L
private const val HEADER_SEPARATOR = ": "
private const val HEADER_SEPARATOR_BYTES = 2L
private const val OPTIONS_PREFIX = "（选项："
private const val OPTIONS_SUFFIX = "）"
private const val OPTIONS_AFFORDANCE_BYTES = 15L
private const val LABEL_SEPARATOR = " / "
private const val LABEL_SEPARATOR_BYTES = 3L

private class PushQuestionContent(
    val title: String,
    val pendingQuestion: AskUserEntry,
)

private class PushQuestionParts(
    val header: String?,
    val question: String,
    val labels: List<String>?,
) {
    val fixedBytes: Long = QUESTION_PREFIX_BYTES +
        (if (header != null) HEADER_SEPARATOR_BYTES else 0L) +
        (if (labels != null) OPTIONS_AFFORDANCE_BYTES else 0L)
}

private fun isJsBlank(text: String): Boolean = text.all { it.isWhitespace() || it == '\uFEFF' }

private suspend fun readPushSessionName(sessions: SessionApplicationService, rootAgentId: AgentId): String {
    val raw = try {
        sessions.getSessionName(rootAgentId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (handoff: StorageHandoff) {
        throw handoff
    } catch (interrupted: InterruptedException) {
        throw interrupted
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
    return raw?.takeUnless(::isJsBlank) ?: DEFAULT_PUSH_TITLE
}

private fun exactStringBytesOrNull(text: String, limit: Long): Long? {
    val prefix = BusinessJson.stringPrefix(text, 0, limit)
    return if (prefix.endExclusive == text.length) prefix.bytes else null
}

private fun exactLabelsBytesOrNull(labels: List<String>, limit: Long): Long? {
    var used = 0L
    for ((index, label) in labels.withIndex()) {
        if (index > 0) {
            if (limit - used < LABEL_SEPARATOR_BYTES) return null
            used += LABEL_SEPARATOR_BYTES
        }
        val prefix = BusinessJson.stringPrefix(label, 0, limit - used)
        if (prefix.endExclusive < label.length) return null
        used += prefix.bytes
    }
    return used
}

private fun measureStringPart(text: String, limit: Long): Long = exactStringBytesOrNull(text, limit) ?: limit

private fun measureLabelsPart(labels: List<String>, limit: Long): Long = exactLabelsBytesOrNull(labels, limit) ?: limit

private fun renderStringPart(text: String, limit: Long): String {
    if (exactStringBytesOrNull(text, limit) != null) return text
    val prefix = BusinessJson.stringPrefix(text, 0, limit - ELLIPSIS_BYTES)
    return text.substring(0, prefix.endExclusive) + ELLIPSIS
}

private fun renderLabelsPart(labels: List<String>, limit: Long): String {
    if (exactLabelsBytesOrNull(labels, limit) != null) return labels.joinToString(LABEL_SEPARATOR)
    val budget = limit - ELLIPSIS_BYTES
    var used = 0L
    return buildString {
        for ((index, label) in labels.withIndex()) {
            if (index > 0) {
                val sep = BusinessJson.stringPrefix(LABEL_SEPARATOR, 0, budget - used)
                append(LABEL_SEPARATOR, 0, sep.endExclusive)
                used += sep.bytes
                if (sep.endExclusive < LABEL_SEPARATOR.length) break
            }
            val part = BusinessJson.stringPrefix(label, 0, budget - used)
            append(label, 0, part.endExclusive)
            used += part.bytes
            if (part.endExclusive < label.length) break
        }
        append(ELLIPSIS)
    }
}

private fun buildPushBody(
    items: List<PushQuestionParts>,
    count: Int,
    truncatedQuestions: Boolean,
    partLimit: Long?,
): String = buildString {
    for (i in 0 until count) {
        if (i > 0) append('\n')
        val item = items[i]
        append(QUESTION_PREFIX)
        if (item.header != null) {
            append(if (partLimit == null) item.header else renderStringPart(item.header, partLimit))
            append(HEADER_SEPARATOR)
        }
        append(if (partLimit == null) item.question else renderStringPart(item.question, partLimit))
        if (item.labels != null) {
            append(OPTIONS_PREFIX)
            if (partLimit == null) {
                for ((index, label) in item.labels.withIndex()) {
                    if (index > 0) append(LABEL_SEPARATOR)
                    append(label)
                }
            } else {
                append(renderLabelsPart(item.labels, partLimit))
            }
            append(OPTIONS_SUFFIX)
        }
    }
    if (truncatedQuestions) {
        append('\n')
        append(ELLIPSIS)
    }
}

private fun encodeJsonObject(obj: JsonObject): ByteArray =
    BusinessJson.encode(JsonObject.serializer(), obj).encodeToByteArray()

private fun encodePushPayload(
    root: AgentId,
    subscription: PushSubscription,
    content: PushQuestionContent,
): ByteArray {
    val base = buildJsonObject {
        put("root", root.value)
        put("binding", subscription.binding.id)
        put("version", subscription.binding.version.toString())
        put("scope", subscription.scopeUrl)
    }
    val baseBytes by lazy(LazyThreadSafetyMode.NONE) { encodeJsonObject(base) }
    val items = content.pendingQuestion.questions.questions.map { q ->
        PushQuestionParts(
            header = q.header.takeIf(String::isNotBlank),
            question = q.question,
            labels = q.options?.takeIf { it.isNotEmpty() }?.map { it.label },
        )
    }
    if (items.isEmpty()) return baseBytes

    val baseEmptyBytes = encodeJsonObject(
        JsonObject(base + mapOf("title" to JsonPrimitive(""), "body" to JsonPrimitive(""))),
    ).size.toLong()
    val fixedPrefix = LongArray(items.size + 1)
    for (i in items.indices) {
        fixedPrefix[i + 1] = fixedPrefix[i] + items[i].fixedBytes
    }

    fun remainingBytes(count: Int, truncatedQuestions: Boolean): Long {
        val suffixBytes = if (truncatedQuestions) NEWLINE_ESCAPED_BYTES + ELLIPSIS_BYTES else 0L
        val fixed = baseEmptyBytes + (count - 1) * NEWLINE_ESCAPED_BYTES + fixedPrefix[count] + suffixBytes
        return MAX_PUSH_PAYLOAD_BYTES - fixed
    }

    fun fitsFull(count: Int, truncatedQuestions: Boolean): Boolean {
        val remaining = remainingBytes(count, truncatedQuestions)
        if (remaining < 0L) return false
        var used = exactStringBytesOrNull(content.title, remaining) ?: return false
        for (i in 0 until count) {
            val item = items[i]
            if (item.header != null) {
                val h = exactStringBytesOrNull(item.header, remaining - used) ?: return false
                used += h
            }
            val q = exactStringBytesOrNull(item.question, remaining - used) ?: return false
            used += q
            if (item.labels != null) {
                val l = exactLabelsBytesOrNull(item.labels, remaining - used) ?: return false
                used += l
            }
        }
        return true
    }

    fun fitsPartLimit(count: Int, truncatedQuestions: Boolean, q: Long): Boolean {
        val remaining = remainingBytes(count, truncatedQuestions)
        if (remaining < 0L) return false
        var used = measureStringPart(content.title, q)
        if (used > remaining) return false
        for (i in 0 until count) {
            val item = items[i]
            if (item.header != null) {
                used += measureStringPart(item.header, q)
                if (used > remaining) return false
            }
            used += measureStringPart(item.question, q)
            if (used > remaining) return false
            if (item.labels != null) {
                used += measureLabelsPart(item.labels, q)
                if (used > remaining) return false
            }
        }
        return true
    }

    fun encodeOrFallback(title: String, body: String): ByteArray {
        val encoded = encodeJsonObject(
            JsonObject(base + mapOf("title" to JsonPrimitive(title), "body" to JsonPrimitive(body))),
        )
        return if (encoded.size <= MAX_PUSH_PAYLOAD_BYTES) encoded else baseBytes
    }

    if (fitsFull(items.size, truncatedQuestions = false)) {
        return encodeOrFallback(
            content.title,
            buildPushBody(items, items.size, truncatedQuestions = false, partLimit = null),
        )
    }

    val keptCount: Int
    val truncatedQuestions: Boolean
    if (fitsPartLimit(items.size, truncatedQuestions = false, MIN_PART_BUDGET)) {
        keptCount = items.size
        truncatedQuestions = false
    } else {
        truncatedQuestions = true
        keptCount = ((items.size - 1) downTo 1).firstOrNull {
            fitsPartLimit(it, truncatedQuestions = true, MIN_PART_BUDGET)
        } ?: return baseBytes
        if (fitsFull(keptCount, truncatedQuestions = true)) {
            return encodeOrFallback(
                content.title,
                buildPushBody(items, keptCount, truncatedQuestions = true, partLimit = null),
            )
        }
    }

    val remaining = remainingBytes(keptCount, truncatedQuestions)
    if (remaining < MIN_PART_BUDGET) return baseBytes
    var lo = MIN_PART_BUDGET
    var hi = remaining
    while (lo < hi) {
        val mid = (lo + hi + 1L) ushr 1
        if (fitsPartLimit(keptCount, truncatedQuestions, mid)) {
            lo = mid
        } else {
            hi = mid - 1L
        }
    }
    return encodeOrFallback(
        renderStringPart(content.title, lo),
        buildPushBody(items, keptCount, truncatedQuestions, partLimit = lo),
    )
}

private fun sendPush(
    config: CloudWebPushConfig,
    subscription: PushSubscription,
    root: AgentId,
    content: PushQuestionContent,
): WebPushOutcome {
    var failure = WebPushOutcome.LOCAL_ERROR
    return try {
        sendOnce(config, subscription, root, content) { failure = it }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (interrupted: InterruptedException) {
        throw interrupted
    } catch (_: SocketTimeoutException) {
        WebPushOutcome.TIMEOUT
    } catch (_: Exception) {
        failure
    }
}

private inline fun sendOnce(
    config: CloudWebPushConfig,
    subscription: PushSubscription,
    root: AgentId,
    content: PushQuestionContent,
    classifyFailureAs: (WebPushOutcome) -> Unit,
): WebPushOutcome {
    val material = requireNotNull(subscription.material)
    val uri = pushEndpoint(material.endpoint)
    val payload = encodePushPayload(root, subscription, content)
    val body = encryptPush(material, payload)
    val authorization = config.authorization(uri.host)
    val proxy = config.proxy
    classifyFailureAs(if (proxy == null) WebPushOutcome.NETWORK_ERROR else WebPushOutcome.PROXY_ERROR)
    val address = proxy ?: InetSocketAddress(InetAddress.getAllByName(uri.host).first(::publicAddress), 443)
    return SocketChannel.open().use { channel ->
        val socket = channel.socket()
        socket.connect(address, 3000)
        socket.soTimeout = 5000
        if (proxy != null) {
            socket.outputStream.connectPush(uri.host)
            if (!PushResponse(socket.inputStream).connected()) return WebPushOutcome.PROXY_ERROR
        }
        classifyFailureAs(WebPushOutcome.TLS_ERROR)
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        (factory.createSocket(socket, uri.host, 443, true) as SSLSocket).use { tls ->
            tls.soTimeout = 5000
            tls.sslParameters = tls.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                serverNames = listOf(SNIHostName(uri.host))
            }
            tls.startHandshake()
            classifyFailureAs(WebPushOutcome.NETWORK_ERROR)
            tls.outputStream.postPush(uri, authorization, body)
            PushResponse(tls.inputStream).outcome()
        }
    }
}
