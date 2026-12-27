package io.github.stream29.kodex.app.cloudbackend

import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.URI
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64

internal val pushCurve: ECParameterSpec by lazy {
    AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
        .getParameterSpec(ECParameterSpec::class.java)
}

internal fun ByteArray.pushBase64(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)

internal fun String.pushBytes(size: Int): ByteArray = Base64.getUrlDecoder().decode(this).also {
    require(it.size == size && it.pushBase64() == this)
}

internal fun pushPublicKey(bytes: ByteArray): PublicKey {
    require(bytes.size == 65 && bytes[0] == 4.toByte())
    val point = ECPoint(BigInteger(1, bytes, 1, 32), BigInteger(1, bytes, 33, 32))
    return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, pushCurve))
}

// Parse a literal, never a DNS name. Private unicast is allowed only for the operator's proxy.
private fun pushProxy(raw: String): InetSocketAddress {
    val uri = URI(raw)
    val address = Inet4Address.ofLiteral(requireNotNull(uri.host))
    require(uri.port in 1..65535 && raw == "http://${address.hostAddress}:${uri.port}")
    require((address.address[0].toInt() and 255) in 1..223 && !address.isLoopbackAddress && !address.isLinkLocalAddress)
    return InetSocketAddress(address, uri.port)
}

internal class CloudWebPushConfig private constructor(
    val publicKey: String,
    private val signingKey: PrivateKey,
    val subject: String,
    val proxy: InetSocketAddress?,
) {
    fun sign(bytes: ByteArray): ByteArray = Signature.getInstance(SignatureAlgorithm).run {
        initSign(signingKey)
        update(bytes)
        sign()
    }

    companion object {
        private const val SignatureAlgorithm = "SHA256withECDSAinP1363Format"

        /** CLI overrides use the same unpadded base64url format as PushSubscription. Never log configuration. */
        fun load(
            publicKey: String?,
            privateKey: String?,
            subject: String?,
            proxyUrl: String?,
        ): CloudWebPushConfig? {
            if (publicKey.isNullOrBlank() || privateKey.isNullOrBlank() || subject.isNullOrBlank()) return null
            return try {
                val uri = URI(subject)
                require(subject.length <= 512 && (uri.scheme == "mailto" && '@' in uri.schemeSpecificPart ||
                    uri.scheme == "https" && uri.host != null && uri.userInfo == null))
                val public = pushPublicKey(publicKey.pushBytes(65))
                val scalar = BigInteger(1, privateKey.pushBytes(32))
                require(scalar.signum() > 0 && scalar < pushCurve.order)
                val private = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(scalar, pushCurve))
                val config = CloudWebPushConfig(publicKey, private, subject, proxyUrl?.let(::pushProxy))
                val challenge = public.encoded
                val verifier = Signature.getInstance(SignatureAlgorithm)
                verifier.initVerify(public)
                verifier.update(challenge)
                config.takeIf { verifier.verify(config.sign(challenge)) }
            } catch (_: Exception) {
                null
            }
        }
    }
}
