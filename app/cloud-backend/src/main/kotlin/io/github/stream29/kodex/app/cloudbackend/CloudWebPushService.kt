package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.backend.persistence.PostgresWebPushSubscriptionStore
import io.github.stream29.kodex.app.backend.persistence.PushMaterial
import io.github.stream29.kodex.app.backend.persistence.PushSubscription
import io.github.stream29.kodex.eventing.router.TurnFact
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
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
    private val resolvePendingQuestion: suspend (TurnFact.AskCreated) -> Boolean,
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
                    val pending = withContext(userContextElement(user)) {
                        resolvePendingQuestion(fact)
                    }
                    if (!pending) return@bestEffort
                    for (binding in targets) bestEffort(WebPushOutcome.PREPARE_ERROR) send@{
                        val target = store.eligible(agentId, binding) ?: return@send
                        val outcome = withTimeoutOrNull(10_000) {
                            val result = runInterruptible { sendPush(config, target, agentId) }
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

private fun sendPush(config: CloudWebPushConfig, subscription: PushSubscription, root: AgentId): WebPushOutcome {
    var failure = WebPushOutcome.LOCAL_ERROR
    return try {
        sendOnce(config, subscription, root) { failure = it }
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
    config: CloudWebPushConfig, subscription: PushSubscription, root: AgentId,
    classifyFailureAs: (WebPushOutcome) -> Unit,
): WebPushOutcome {
    val material = requireNotNull(subscription.material)
    val uri = pushEndpoint(material.endpoint)
    val payload = buildJsonObject {
        put("root", root.value)
        put("binding", subscription.binding.id)
        put("version", subscription.binding.version.toString())
        put("scope", subscription.scopeUrl)
    }.toString().encodeToByteArray()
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
