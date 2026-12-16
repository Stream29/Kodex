package io.github.stream29.kodex.app.cloudbackend

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.HexFormat
import java.util.concurrent.TimeUnit

private fun tlsCommand(vararg args: String) {
    val command = args.joinToString(" ")
    println("F0 TLS starting: $command")
    val process = ProcessBuilder(*args)
        .redirectOutput(ProcessBuilder.Redirect.INHERIT)
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .start()
    try {
        process.outputStream.close()
        check(process.waitFor(30, TimeUnit.SECONDS)) { "F0 TLS timed out after 30s: $command" }
        check(process.exitValue() == 0) { "F0 TLS failed (${process.exitValue()}): $command" }
        println("F0 TLS completed: $command")
    } finally {
        if (process.isAlive) {
            process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
            process.destroyForcibly()
            if (!process.waitFor(5, TimeUnit.SECONDS)) System.err.println("F0 TLS still running: $command")
        }
    }
}

/** Use a separate serverAuth leaf: a self-signed CA as the TLS endpoint is not portable to Darwin. */
internal fun createF0Tls(dir: Path): CloudTlsConfig {
    val root = dir.resolve("root.crt").toString()
    val issuer = dir.resolve("root.key").toString()
    val key = dir.resolve("server.key").toString()
    val csr = dir.resolve("server.csr").toString()
    val cert = dir.resolve("server.crt").toString()
    val extensions = Files.writeString(dir.resolve("server.ext"), """
        basicConstraints=critical,CA:FALSE
        keyUsage=critical,digitalSignature,keyEncipherment
        extendedKeyUsage=serverAuth
        subjectAltName=IP:127.0.0.1,DNS:localhost
    """.trimIndent())
    tlsCommand("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-sha256",
        "-subj", "/CN=Kodex F0 loopback CA", "-addext", "basicConstraints=critical,CA:TRUE,pathlen:0",
        "-addext", "keyUsage=critical,keyCertSign,cRLSign", "-keyout", issuer, "-out", root)
    tlsCommand("openssl", "req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=localhost", "-keyout", key, "-out", csr)
    tlsCommand("openssl", "x509", "-req", "-in", csr, "-CA", root, "-CAkey", issuer, "-CAcreateserial",
        "-extfile", extensions.toString(), "-days", "1", "-sha256", "-out", cert)
    Files.delete(Path.of(issuer))
    return CloudTlsConfig(certificatePath = cert, privateKeyPath = key)
}

internal suspend fun withF0Trust(dir: Path, cli: Path, run: suspend (List<String>) -> Unit) {
    val root = dir.resolve("root.crt")
    val command = listOf(cli.toString(), "tui")
    // OS trust-store tools identify certificates by SHA-1 thumbprint (not the signature algorithm).
    val thumbprint = Files.newInputStream(root).use {
        val ca = CertificateFactory.getInstance("X.509").generateCertificate(it)
        HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-1").digest(ca.encoded))
    }
    when (System.getenv("RUNNER_OS")) {
        "Windows" -> {
            // CurrentUser Root prompts on the interactive desktop. The disposable hosted
            // runner is elevated; certutil defaults to LocalMachine.
            AutoCloseable { tlsCommand("certutil", "-delstore", "Root", thumbprint) }.use {
                tlsCommand("certutil", "-f", "-addstore", "Root", root.toString())
                run(command)
            }
        }
        "macOS" -> {
            val keychain = "/Library/Keychains/System.keychain"
            AutoCloseable { tlsCommand("sudo", "-n", "security", "delete-certificate", "-Z", thumbprint, keychain) }.use {
                AutoCloseable { tlsCommand("sudo", "-n", "security", "remove-trusted-cert", "-d", root.toString()) }.use {
                    tlsCommand("sudo", "-n", "security", "add-trusted-cert", "-d", "-r", "trustRoot",
                        "-p", "ssl", "-s", "127.0.0.1", "-k", keychain, root.toString())
                    run(command)
                }
            }
        }
        "Linux" -> {
            // libcurl is linked against the distro CA bundle. Bind only in the child's private
            // mount namespace, then drop back to the hosted runner before invoking the CLI.
            run(listOf(
                "sudo", "-n", "--preserve-env=KODEX_BACKEND_URL,KODEX_BACKEND_TOKEN",
                "unshare", "--mount", "--propagation", "private", "sh", "-ec",
                """
                    mount --bind "${'$'}1" /etc/ssl/certs/ca-certificates.crt
                    shift
                    export HOME="${'$'}PWD"
                    exec setpriv --reuid="${'$'}SUDO_UID" --regid="${'$'}SUDO_GID" --clear-groups "${'$'}@"
                """.trimIndent(),
                "f0-tui", root.toString(),
            ) + command)
        }
        else -> error("Unsupported F0 runner")
    }
}
