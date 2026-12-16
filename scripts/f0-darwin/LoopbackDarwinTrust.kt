@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.engine.darwin.DarwinClientEngineConfig
import kotlinx.cinterop.*
import platform.CoreFoundation.*
import platform.Foundation.*
import platform.Security.*
import platform.posix.fputs
import platform.posix.getenv
import platform.posix.stderr

// Only f0-tui-h2.init.gradle includes this file. Use the NSURLSession trust object with
// its original SSL/hostname policy and this single, ephemeral CA, never the keychain.
internal fun DarwinClientEngineConfig.configureDarwinTrust() {
    check(getenv("RUNNER_ENVIRONMENT")?.toKString() == "github-hosted")
    val endpoint = checkNotNull(getenv("KODEX_BACKEND_URL")?.toKString())
    handleChallenge { _, _, challenge, complete ->
        val space = challenge.protectionSpace
        val trust = space.serverTrust
        if (space.authenticationMethod != NSURLAuthenticationMethodServerTrust || trust == null ||
            space.host != "127.0.0.1" || endpoint != "https://127.0.0.1:${space.port}"
        ) {
            complete(NSURLSessionAuthChallengeCancelAuthenticationChallenge, null)
            return@handleChallenge
        }
        val verified = runCatching {
            val bytes = checkNotNull(NSData.create(contentsOfFile = "f0-ca.der"))
            val data = checkNotNull(CFDataCreate(null, bytes.bytes?.reinterpret(), bytes.length.toLong()))
            val ca = try {
                checkNotNull(SecCertificateCreateWithData(null, data))
            } finally {
                CFRelease(data)
            }
            try {
                val roots = memScoped {
                    val anchor = alloc<COpaquePointerVar>()
                    anchor.value = ca
                    checkNotNull(CFArrayCreate(null, anchor.ptr, 1, null))
                }
                try {
                    SecTrustSetAnchorCertificates(trust, roots) == errSecSuccess &&
                        SecTrustSetAnchorCertificatesOnly(trust, true) == errSecSuccess &&
                        SecTrustEvaluateWithError(trust, null)
                } finally {
                    CFRelease(roots)
                }
            } finally {
                CFRelease(ca)
            }
        }.getOrElse { it.printStackTrace(); false }
        if (verified) {
            fputs("F0 Darwin verified loopback chain\n", stderr)
            complete(NSURLSessionAuthChallengeUseCredential, NSURLCredential.credentialForTrust(trust))
        } else {
            complete(NSURLSessionAuthChallengeCancelAuthenticationChallenge, null)
        }
    }
}
