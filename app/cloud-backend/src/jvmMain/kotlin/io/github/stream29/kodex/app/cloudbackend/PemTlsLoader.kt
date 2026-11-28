package io.github.stream29.kodex.app.cloudbackend

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.HexFormat
import javax.crypto.Cipher
import javax.crypto.EncryptedPrivateKeyInfo
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal class LoadedTlsKeyStore(
    val keyStore: KeyStore,
    val keyAlias: String,
    val keyStorePassword: CharArray,
    val privateKeyPassword: CharArray,
)

private data class PemBlock(
    val type: String,
    val bytes: ByteArray,
)

private val PemBlockRegex = Regex(
    """-----BEGIN ([A-Z0-9 ]+)-----\s*([A-Za-z0-9+/=\r\n\s]+?)\s*-----END \1-----""",
)

internal fun loadPemKeyStore(config: CloudTlsConfig): LoadedTlsKeyStore {
    val certFile = File(config.certificatePath)
    require(certFile.isFile) { "TLS certificate file does not exist: ${config.certificatePath}" }
    val keyFile = File(config.privateKeyPath)
    require(keyFile.isFile) { "TLS private key file does not exist: ${config.privateKeyPath}" }

    val certPem = certFile.readText(Charsets.UTF_8)
    val keyPem = keyFile.readText(Charsets.UTF_8)
    return loadPemKeyStoreFromStrings(
        certificatePem = certPem,
        privateKeyPem = keyPem,
        privateKeyPassword = config.privateKeyPassword,
    )
}

internal fun loadPemKeyStoreFromStrings(
    certificatePem: String,
    privateKeyPem: String,
    privateKeyPassword: String? = null,
): LoadedTlsKeyStore {
    val certChain = parseCertificateChain(certificatePem)
    require(certChain.isNotEmpty()) { "TLS certificate PEM did not contain any X.509 certificates." }

    val privateKey = parsePrivateKey(privateKeyPem, privateKeyPassword)

    val passwordBytes = ByteArray(24)
    SecureRandom().nextBytes(passwordBytes)
    val storePassword = HexFormat.of().formatHex(passwordBytes).toCharArray()
    val alias = "kodex-tls"

    val keyStore = KeyStore.getInstance("PKCS12")
    keyStore.load(null, storePassword)
    keyStore.setKeyEntry(alias, privateKey, storePassword, certChain.toTypedArray())

    return LoadedTlsKeyStore(
        keyStore = keyStore,
        keyAlias = alias,
        keyStorePassword = storePassword,
        privateKeyPassword = storePassword,
    )
}

internal fun parseCertificateChain(pem: String): List<Certificate> {
    val blocks = extractPemBlocks(pem).filter { it.type == "CERTIFICATE" || it.type == "X509 CERTIFICATE" }
    val factory = CertificateFactory.getInstance("X.509")
    return blocks.map { block ->
        ByteArrayInputStream(block.bytes).use { stream ->
            factory.generateCertificate(stream)
        }
    }
}

internal fun parsePrivateKey(pem: String, password: String? = null): PrivateKey {
    val blocks = extractPemBlocks(pem)
    val block = blocks.firstOrNull {
        it.type == "PRIVATE KEY" ||
            it.type == "RSA PRIVATE KEY" ||
            it.type == "ENCRYPTED PRIVATE KEY"
    } ?: throw IllegalArgumentException(
        "TLS private key PEM must contain a PKCS#8 PRIVATE KEY, RSA PRIVATE KEY, or ENCRYPTED PRIVATE KEY block.",
    )

    val pkcs8Bytes = when (block.type) {
        "PRIVATE KEY" -> block.bytes
        "RSA PRIVATE KEY" -> wrapPkcs1RsaInPkcs8(block.bytes)
        "ENCRYPTED PRIVATE KEY" -> decryptPkcs8(block.bytes, password)
        else -> error("Unsupported PEM block type: ${block.type}")
    }

    val spec = PKCS8EncodedKeySpec(pkcs8Bytes)
    val algorithms = listOf("RSA", "EC", "EdDSA", "Ed25519")
    var lastFailure: Exception? = null
    for (algorithm in algorithms) {
        try {
            return KeyFactory.getInstance(algorithm).generatePrivate(spec)
        } catch (failure: Exception) {
            lastFailure = failure
        }
    }
    throw IllegalArgumentException(
        "Unsupported or malformed PKCS#8 private key (tried ${algorithms.joinToString(", ")}).",
        lastFailure,
    )
}

private fun extractPemBlocks(pem: String): List<PemBlock> {
    val decoder = Base64.getMimeDecoder()
    return PemBlockRegex.findAll(pem).map { match ->
        val type = match.groupValues[1].trim()
        val body = match.groupValues[2].replace("\\s".toRegex(), "")
        PemBlock(type = type, bytes = decoder.decode(body))
    }.toList()
}

private fun decryptPkcs8(encryptedDer: ByteArray, password: String?): ByteArray {
    require(!password.isNullOrEmpty()) {
        "Encrypted PKCS#8 private key requires a non-empty private key password."
    }
    val encryptedInfo = EncryptedPrivateKeyInfo(encryptedDer)
    val pbeKeySpec = PBEKeySpec(password.toCharArray())
    val keyFactory = SecretKeyFactory.getInstance(encryptedInfo.algName)
    val secretKey = keyFactory.generateSecret(pbeKeySpec)
    val cipher = Cipher.getInstance(encryptedInfo.algName)
    cipher.init(Cipher.DECRYPT_MODE, secretKey, encryptedInfo.algParameters)
    return encryptedInfo.getKeySpec(cipher).encoded
}

/** Wraps a PKCS#1 RSAPrivateKey DER structure inside a PKCS#8 PrivateKeyInfo ASN.1 SEQUENCE. */
private fun wrapPkcs1RsaInPkcs8(pkcs1Der: ByteArray): ByteArray {
    // Version = 0 (INTEGER 0)
    val version = byteArrayOf(0x02, 0x01, 0x00)
    // AlgorithmIdentifier = SEQUENCE { OID 1.2.840.113549.1.1.1 (rsaEncryption), NULL }
    val rsaAlgorithmId = byteArrayOf(
        0x30, 0x0D,
        0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
        0x05, 0x00,
    )
    val privateKeyOctet = derWrap(0x04, pkcs1Der)
    val body = ByteArrayOutputStream().apply {
        write(version)
        write(rsaAlgorithmId)
        write(privateKeyOctet)
    }.toByteArray()
    return derWrap(0x30, body)
}

private fun derWrap(tag: Int, content: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(tag)
    val len = content.size
    when {
        len < 0x80 -> out.write(len)
        len <= 0xFF -> {
            out.write(0x81)
            out.write(len)
        }
        len <= 0xFFFF -> {
            out.write(0x82)
            out.write((len shr 8) and 0xFF)
            out.write(len and 0xFF)
        }
        else -> {
            out.write(0x83)
            out.write((len shr 16) and 0xFF)
            out.write((len shr 8) and 0xFF)
            out.write(len and 0xFF)
        }
    }
    out.write(content)
    return out.toByteArray()
}
