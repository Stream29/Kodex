package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.backend.persistence.PostgresWebPushSubscriptionStore
import io.github.stream29.kodex.app.backend.persistence.PushMaterial
import io.github.stream29.kodex.app.backend.persistence.PushSubscription
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.userContextElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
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
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal class CloudWebPushService(
    private val config: CloudWebPushConfig?,
    private val store: PostgresWebPushSubscriptionStore,
    private val ownerOf: suspend (AgentId) -> UserContext?,
    private val resolvePendingQuestion: suspend (AgentId, RevertClock, AskId) -> Boolean,
) : AutoCloseable {
    private class Ask(val agent: AgentId, val clock: RevertClock, val id: AskId)
    private val queue = Channel<Ask>(capacity = 64)
    private val started = AtomicBoolean()
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + Dispatchers.IO)

    fun enqueueAskCreated(agentId: AgentId, revertClock: RevertClock, askId: AskId) {
        if (started.get()) queue.trySend(Ask(agentId, revertClock, askId))
    }

    fun start() {
        if (config == null || !started.compareAndSet(false, true)) return
        repeat(2) {
            scope.launch {
                for (ask in queue) bestEffort {
                    val targets = store.candidates(ask.agent)
                    if (targets.isEmpty()) return@bestEffort
                    val user = ownerOf(ask.agent) ?: return@bestEffort
                    val pending = withContext(userContextElement(user)) {
                        resolvePendingQuestion(ask.agent, ask.clock, ask.id)
                    }
                    if (!pending) return@bestEffort
                    for (binding in targets) bestEffort send@{
                        val target = store.eligible(ask.agent, binding) ?: return@send
                        val status = withTimeoutOrNull(10_000) {
                            runInterruptible { sendPush(config, target, ask.agent) }
                        }
                        if (status == 404 || status == 410) store.expire(ask.agent, binding)
                    }
                }
            }
        }
    }

    private suspend inline fun bestEffort(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            // Failures may carry subscription material. Never log, retry or poison the next delivery.
            currentCoroutineContext().ensureActive()
        }
    }

    override fun close() {
        queue.cancel()
        runBlocking { owner.cancelAndJoin() }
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

private fun sendPush(config: CloudWebPushConfig, subscription: PushSubscription, root: AgentId): Int {
    val material = requireNotNull(subscription.material)
    val uri = pushEndpoint(material.endpoint)
    val payload = buildJsonObject {
        put("root", root.value)
        put("binding", subscription.binding.id)
        put("version", subscription.binding.version.toString())
        put("scope", subscription.scopeUrl)
    }.toString().encodeToByteArray()
    val body = encryptPush(material, payload)
    val address = InetAddress.getAllByName(uri.host).first(::publicAddress)
    // One interruptible, pinned connection. Only parse the status, never follow a redirect or resend.
    return SocketChannel.open().use { channel ->
        val socket = channel.socket()
        socket.connect(InetSocketAddress(address, 443), 3000)
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        (factory.createSocket(socket, uri.host, 443, true) as SSLSocket).use { tls ->
            tls.soTimeout = 5000
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            tls.startHandshake()
            val headers = listOf(
                "POST ${uri.rawPath} HTTP/1.1", "Host: ${uri.host}", "Authorization: ${config.authorization(uri.host)}",
                "TTL: 120", "Content-Type: application/octet-stream", "Content-Encoding: aes128gcm",
                "Content-Length: ${body.size}", "Connection: close", "", "",
            ).joinToString("\r\n")
            tls.outputStream.write(headers.encodeToByteArray() + body)
            tls.outputStream.flush()
            val status = tls.inputStream.readNBytes(13).decodeToString()
            require(status.startsWith("HTTP/1.1 ") && status.endsWith(' '))
            status.substring(9, 12).toInt()
        }
    }
}
