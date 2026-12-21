package io.github.stream29.kodex.app.cloudbackend

import com.github.luben.zstd.ZstdOutputStream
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
import java.util.concurrent.Callable
import java.util.concurrent.Executors

private const val CliCoreZstdLevel = 19

private data class PackagedTargetResult(
    val label: String,
    val target: EnvironmentCliTarget,
    val checksums: List<Pair<String, String>>,
)

internal fun main(args: Array<String>) {
    val version = args[0]
    val out = File(args[1])
    check(out.deleteRecursively() && out.mkdirs()) { "Cannot prepare CLI distribution directory: $out" }
    val targetInputs = args.drop(2).chunked(3)
    val packaged = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
        val futures = targetInputs.map { (label, archivePath, executablePath) ->
            executor.submit(
                Callable {
                    val launcherArchive = File(archivePath)
                    val archive = launcherArchive.copyTo(out.resolve(launcherArchive.name))
                    val coreName = "kodex-core-$version-$label" + if (label == "windows-x64") ".exe" else ""
                    val zst = out.resolve("$coreName.zst")
                    val coreDigest = MessageDigest.getInstance("SHA-256")
                    val rawSize = DigestInputStream(File(executablePath).inputStream().buffered(), coreDigest).use { raw ->
                        ZstdOutputStream(zst.outputStream().buffered(), CliCoreZstdLevel).use { raw.copyTo(it) }
                    }
                    check(rawSize > 0) { "Empty CLI core: $executablePath" }
                    val zstSha = zst.sha256()
                    val archiveSha = archive.sha256()
                    PackagedTargetResult(
                        label = label,
                        target = EnvironmentCliTarget(
                            core = EnvironmentCliCore(
                                "$EnvironmentCliDownloadPrefix/$coreName",
                                coreDigest.digest().toHexString(),
                                rawSize,
                                gzipAvailable = true,
                            ),
                            launcher = EnvironmentCliLauncher("$EnvironmentCliDownloadPrefix/${archive.name}", archiveSha),
                        ),
                        checksums = listOf(zst.name to zstSha, archive.name to archiveSha),
                    )
                },
            )
        }
        futures.map { it.get() }
    }
    val checksums = sortedMapOf<String, String>()
    val targets = linkedMapOf<String, EnvironmentCliTarget>()
    for (item in packaged) {
        targets[item.label] = item.target
        for ((name, digest) in item.checksums) {
            checksums[name] = digest
        }
    }
    val manifest = EnvironmentCliManifest(
        EnvironmentCliManifestSchemaVersion, version, version, targets,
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
