package io.github.stream29.kodex.app.cloudbackend

import com.github.luben.zstd.ZstdOutputStream
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestSchemaVersion
import io.github.stream29.kodex.env.protocol.EnvironmentCliTarget
import io.github.stream29.kodex.env.protocol.EnvironmentCliTargetLabels
import io.github.stream29.kodex.env.protocol.environmentCliBinaryName
import io.github.stream29.kodex.env.protocol.environmentCliBinaryPath
import io.github.stream29.kodex.env.protocol.environmentCliChecksumsName
import kotlinx.serialization.json.Json
import java.io.File
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors

private const val CliBinaryZstdLevel = 19

private data class PackagedTargetResult(
    val label: String,
    val target: EnvironmentCliTarget,
    val zstName: String,
    val zstSha256: String,
)

internal fun main(args: Array<String>) {
    require(args.size >= 4 && (args.size - 2) % 2 == 0) {
        "Expected <version> <outputDir> (<label> <executablePath>)..."
    }
    val version = args[0]
    val out = File(args[1])
    check(out.deleteRecursively() && out.mkdirs()) { "Cannot prepare CLI distribution directory: $out" }
    val targetInputs = args.drop(2).chunked(2).map { (label, executablePath) -> label to executablePath }
    val providedLabels = targetInputs.map { it.first }
    require(providedLabels.size == providedLabels.distinct().size) {
        "Duplicate CLI target labels: $providedLabels"
    }
    require(providedLabels.toSet() == EnvironmentCliTargetLabels.toSet()) {
        "CLI targets $providedLabels must match expected $EnvironmentCliTargetLabels"
    }
    val packaged = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
        val futures = targetInputs.map { (label, executablePath) ->
            executor.submit(
                Callable {
                    val binaryName = environmentCliBinaryName(version, label)
                    val zst = out.resolve("$binaryName.zst")
                    val rawDigest = MessageDigest.getInstance("SHA-256")
                    val rawSize = DigestInputStream(File(executablePath).inputStream().buffered(), rawDigest).use { raw ->
                        ZstdOutputStream(zst.outputStream().buffered(), CliBinaryZstdLevel).use { raw.copyTo(it) }
                    }
                    check(rawSize > 0) { "Empty CLI executable: $executablePath" }
                    val zstSha = zst.sha256()
                    PackagedTargetResult(
                        label = label,
                        target = EnvironmentCliTarget(
                            path = environmentCliBinaryPath(version, label),
                            size = rawSize,
                            sha256 = rawDigest.digest().toHexString(),
                            gzipAvailable = true,
                        ),
                        zstName = zst.name,
                        zstSha256 = zstSha,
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
        checksums[item.zstName] = item.zstSha256
    }
    val manifest = EnvironmentCliManifest(
        schemaVersion = EnvironmentCliManifestSchemaVersion,
        version = version,
        businessProtocol = version,
        targets = targets,
    )
    out.resolve("manifest.json").writeText(Json.encodeToString(manifest) + "\n")
    out.resolve(environmentCliChecksumsName(version)).writeText(
        checksums.entries.joinToString("\n", postfix = "\n") { (name, digest) -> "$digest  $name" },
    )
}

private fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(inputStream(), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
    return digest.digest().toHexString()
}
