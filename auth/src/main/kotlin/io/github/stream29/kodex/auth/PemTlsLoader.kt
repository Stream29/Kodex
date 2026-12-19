package io.github.stream29.kodex.auth

import java.io.File
import java.io.StringReader
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.HexFormat
import javax.crypto.Cipher
import javax.crypto.EncryptedPrivateKeyInfo
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import org.bouncycastle.asn1.edec.EdECObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openssl.PEMEncryptedKeyPair
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.X509TrustedCertificateBlock
import org.bouncycastle.openssl.bc.BcPEMDecryptorProvider
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8DecryptorProviderBuilder
import org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo

public data class CloudTlsConfig(
    public val certificatePath: String,
    public val privateKeyPath: String,
    public val privateKeyPassword: String? = null,
) {
    init {
        require(certificatePath.isNotBlank()) { "TLS certificate path must not be blank." }
        require(privateKeyPath.isNotBlank()) { "TLS private key path must not be blank." }
    }

    override fun toString(): String =
        "CloudTlsConfig(certificatePath=$certificatePath, privateKeyPath=$privateKeyPath, " +
            "privateKeyPassword=${if (privateKeyPassword != null) "<redacted>" else "null"})"
}

public class LoadedTlsKeyStore(
    public val keyStore: KeyStore,
    public val keyAlias: String,
    public val keyStorePassword: CharArray,
    public val privateKeyPassword: CharArray,
)

public fun loadPemKeyStore(config: CloudTlsConfig): LoadedTlsKeyStore {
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

public fun loadPemKeyStoreFromStrings(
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

public fun parseCertificateChain(pem: String): List<Certificate> {
    val converter = JcaX509CertificateConverter()
    val certificates = mutableListOf<Certificate>()
    try {
        PEMParser(StringReader(pem)).use { parser ->
            while (true) {
                val obj = parser.readObject() ?: break
                val holder = when (obj) {
                    is X509CertificateHolder -> obj
                    is X509TrustedCertificateBlock -> obj.certificateHolder
                    else -> null
                }
                if (holder != null) {
                    certificates.add(converter.getCertificate(holder))
                }
            }
        }
    } catch (failure: Exception) {
        throw IllegalArgumentException("Malformed X.509 certificate PEM: ${failure.message}", failure)
    }
    return certificates
}

public fun parsePrivateKey(pem: String, password: String? = null): PrivateKey {
    val converter = JcaPEMKeyConverter()
        .setAlgorithmMapping(EdECObjectIdentifiers.id_Ed25519, "Ed25519")
        .setAlgorithmMapping(EdECObjectIdentifiers.id_Ed448, "Ed448")
    try {
        PEMParser(StringReader(pem)).use { parser ->
            while (true) {
                val obj = parser.readObject() ?: break
                when (obj) {
                    is PrivateKeyInfo -> return converter.getPrivateKey(obj)
                    is PEMKeyPair -> return converter.getPrivateKey(obj.privateKeyInfo)
                    is PKCS8EncryptedPrivateKeyInfo -> {
                        require(!password.isNullOrEmpty()) {
                            "Encrypted PKCS#8 private key requires a non-empty private key password."
                        }
                        return converter.getPrivateKey(decryptPkcs8PrivateKeyInfo(obj, password))
                    }
                    is PEMEncryptedKeyPair -> {
                        require(!password.isNullOrEmpty()) {
                            "Encrypted PEM private key requires a non-empty private key password."
                        }
                        val decryptor = BcPEMDecryptorProvider(password.toCharArray())
                        return converter.getPrivateKey(obj.decryptKeyPair(decryptor).privateKeyInfo)
                    }
                }
            }
        }
    } catch (failure: IllegalArgumentException) {
        throw failure
    } catch (failure: Exception) {
        throw IllegalArgumentException("Unsupported or malformed PEM private key: ${failure.message}", failure)
    }
    throw IllegalArgumentException(
        "TLS private key PEM must contain a PKCS#8 PRIVATE KEY, RSA/EC PRIVATE KEY, or ENCRYPTED PRIVATE KEY block.",
    )
}

private fun decryptPkcs8PrivateKeyInfo(
    encrypted: PKCS8EncryptedPrivateKeyInfo,
    password: String,
): PrivateKeyInfo {
    val chars = password.toCharArray()
    val jdkDecrypted = runCatching {
        val jceEncrypted = EncryptedPrivateKeyInfo(encrypted.encoded)
        val keySpec = PBEKeySpec(chars)
        val secretKey = SecretKeyFactory.getInstance(jceEncrypted.algName).generateSecret(keySpec)
        val cipher = Cipher.getInstance(jceEncrypted.algName)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, jceEncrypted.algParameters)
        PrivateKeyInfo.getInstance(jceEncrypted.getKeySpec(cipher).encoded)
    }.getOrNull()
    if (jdkDecrypted != null) return jdkDecrypted

    val decryptor = JceOpenSSLPKCS8DecryptorProviderBuilder()
        .setProvider(BouncyCastleProvider())
        .build(chars)
    return encrypted.decryptPrivateKeyInfo(decryptor)
}
