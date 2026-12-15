package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.businessProtocolVersion
import io.github.stream29.kodex.env.protocol.EnvironmentCliCore
import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliLauncher
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import kotlinx.serialization.json.Json
import java.io.File
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

internal fun main(args: Array<String>) {
    val version = args[0]
    val out = File(args[1])
    check(out.deleteRecursively() && out.mkdirs()) { "Cannot prepare CLI distribution directory: $out" }
    val checksums = sortedMapOf<String, String>()
    val targets = args.drop(2).chunked(3).associate { (label, archivePath, executablePath) ->
        val launcherArchive = File(archivePath)
        val archive = launcherArchive.copyTo(out.resolve(launcherArchive.name))
        val coreName = "kodex-core-$version-$label" + if (label == "windows-x64") ".exe" else ""
        val gzip = out.resolve("$coreName.gz")
        val coreDigest = MessageDigest.getInstance("SHA-256")
        val rawSize = DigestInputStream(File(executablePath).inputStream(), coreDigest).use { raw ->
            GZIPOutputStream(gzip.outputStream().buffered()).use { raw.copyTo(it) }
        }
        check(rawSize > 0) { "Empty CLI core: $executablePath" }
        checksums[gzip.name] = gzip.sha256()
        val archiveSha = archive.sha256()
        checksums[archive.name] = archiveSha
        label to EnvironmentCliTarget(
            core = EnvironmentCliCore(
                "$EnvironmentCliDownloadPrefix/$coreName", coreDigest.digest().toHexString(), rawSize, gzipAvailable = true,
            ),
            launcher = EnvironmentCliLauncher("$EnvironmentCliDownloadPrefix/${archive.name}", archiveSha),
        )
    }
    val manifest = EnvironmentCliManifest(
        EnvironmentCliManifestSchemaVersion, version, businessProtocolVersion(version), targets,
    )
    out.resolve("manifest.json").writeText(Json.encodeToString(manifest) + "\n")
    out.resolve("kodex-$version-SHA256SUMS.txt").writeText(
        checksums.entries.joinToString("\n", postfix = "\n") { (name, digest) -> "$digest  $name" },
    )
}

private fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(inputStream(), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
    return digest.digest().toHexString()
}
