package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import org.kotlincrypto.hash.sha2.SHA256
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path as NioPath
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission

private const val JvmReadOnlyDetail: String =
    "JVM runtime is library-managed and read-only; native self-updating installation is unsupported."

private const val JvmHashBufferBytes: Int = 64 * 1024

internal actual fun kodexInstallationPlatform(): KodexInstallationPlatformPort =
    JvmReadOnlyKodexInstallationPlatformPort

private object JvmReadOnlyKodexInstallationPlatformPort : KodexInstallationPlatformPort {

    override fun osPlatform(): OsPlatform = currentOsPlatform()

    override fun resolveOfficialDefaultDir(env: (String) -> String?): Path? = when (currentOsPlatform()) {
        OsPlatform.Windows -> {
            env("LOCALAPPDATA")
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.let { localAppData -> Path(Path(Path(localAppData), "kodex"), "bin") }
        }
        OsPlatform.Linux,
        OsPlatform.Macos,
        -> {
            env("HOME")
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.let { home -> Path(Path(Path(home), ".local"), "bin") }
        }
    }

    override suspend fun inspectInstallation(layout: KodexInstallationLayout): KodexInstallationInspection =
        KodexInstallationInspection(
            eligibility = KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.UnsupportedPlatform,
                detail = JvmReadOnlyDetail,
            ),
            targetPlatform = currentLauncherTarget() ?: layout.targetPlatform,
            osPlatform = currentOsPlatform(),
        )

    override suspend fun inspectRunningImage(compiledVersion: String): KodexRunningImageIdentity =
        KodexRunningImageIdentity(
            compiledVersion = compiledVersion,
            evidence = KodexRunningImageEvidence.Unavailable(
                reason = "JVM runtime does not execute a native self-updating kodex binary.",
            ),
        )

    override suspend fun inspectRegularFile(
        path: Path,
        computeSha256: Boolean,
    ): KodexRegularFileInspection = withContext(Dispatchers.IO) {
        if (runCatching { hostProcessPath(path) }.getOrDefault(false)) {
            return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.NonRegularEntry,
                detail = "Process descriptor paths are unsupported.",
            )
        }
        val nioPath = try {
            NioPath.of(path.toString())
        } catch (failure: Exception) {
            return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = failure.message ?: "Invalid file path.",
            )
        }
        val attrs = try {
            Files.readAttributes(nioPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return@withContext KodexRegularFileInspection.Absent
        } catch (_: NotDirectoryException) {
            return@withContext KodexRegularFileInspection.Absent
        } catch (failure: Exception) {
            return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = failure.message ?: "Unable to read file attributes.",
            )
        }
        if (attrs.isSymbolicLink) {
            return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.SymlinkOrReparsePoint,
                detail = "Symbolic links and reparse points are forbidden for installation entries.",
            )
        }
        if (!attrs.isRegularFile) {
            return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.NonRegularEntry,
                detail = "Expected a regular file.",
            )
        }
        val size = attrs.size()
        if (size < 0L || size > MaxKodexInstallationBinaryBytes) {
            return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.NonRegularEntry,
                detail = "Regular file size ($size) exceeds maximum allowed bound ($MaxKodexInstallationBinaryBytes).",
            )
        }

        val identity = readJvmFileIdentity(nioPath, attrs)
        val ownerVerified = isJvmOwnerVerified(nioPath)
        val isExecutable = runCatching { Files.isExecutable(nioPath) }.getOrDefault(false)
        val mtime = attrs.lastModifiedTime().toMillis()

        val sha256 = if (computeSha256) {
            try {
                computeJvmRegularSha256(nioPath, size)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return@withContext KodexRegularFileInspection.Invalid(
                    reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
                    detail = failure.message ?: "Failed to read file bytes for SHA-256 verification.",
                )
            }
        } else {
            null
        }

        KodexRegularFileInspection.Regular(
            size = size,
            sha256 = sha256,
            fileIdentity = identity,
            isExecutable = isExecutable,
            ownerVerified = ownerVerified,
            lastModifiedEpochMs = mtime,
            imageEvidence = null,
        )
    }

    override suspend fun ensureInstallDirectory(
        layout: KodexInstallationLayout,
    ): KodexInstallationEligibility = KodexInstallationEligibility.ReadOnlyOrUnsupported(
        reason = KodexEligibilityRejectionReason.UnsupportedPlatform,
        detail = JvmReadOnlyDetail,
    )

    override suspend fun <T> withInstallationLock(
        lockPath: Path,
        block: suspend () -> T,
    ): T {
        throw UnsupportedOperationException(JvmReadOnlyDetail)
    }

    override suspend fun createExclusiveStagingFile(
        installDir: Path,
        fileName: String,
    ): Path {
        throw UnsupportedOperationException(JvmReadOnlyDetail)
    }

    override suspend fun markExecutableAndSync(path: Path) {
        throw UnsupportedOperationException(JvmReadOnlyDetail)
    }

    override suspend fun readPrivateText(
        path: Path,
        maxBytes: Long,
    ): KodexPrivateTextRead = withContext(Dispatchers.IO) {
        if (maxBytes <= 0L) {
            return@withContext KodexPrivateTextRead.TooLarge(maxBytes)
        }
        if (runCatching { hostProcessPath(path) }.getOrDefault(false)) {
            return@withContext KodexPrivateTextRead.Invalid(
                reason = KodexEligibilityRejectionReason.NonRegularEntry,
                detail = "Process descriptor paths are unsupported.",
            )
        }
        val nioPath = try {
            NioPath.of(path.toString())
        } catch (failure: Exception) {
            return@withContext KodexPrivateTextRead.Invalid(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = failure.message ?: "Invalid receipt path.",
            )
        }
        val attrs = try {
            Files.readAttributes(nioPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return@withContext KodexPrivateTextRead.Absent
        } catch (_: NotDirectoryException) {
            return@withContext KodexPrivateTextRead.Absent
        } catch (failure: Exception) {
            return@withContext KodexPrivateTextRead.Failed(
                detail = failure.message ?: "Unable to inspect private text file.",
            )
        }
        if (attrs.isSymbolicLink) {
            return@withContext KodexPrivateTextRead.Invalid(
                reason = KodexEligibilityRejectionReason.SymlinkOrReparsePoint,
                detail = "Private receipt file must not be a symbolic link.",
            )
        }
        if (!attrs.isRegularFile) {
            return@withContext KodexPrivateTextRead.Invalid(
                reason = KodexEligibilityRejectionReason.NonRegularEntry,
                detail = "Private receipt path must be a regular file.",
            )
        }
        if (attrs.size() > maxBytes) {
            return@withContext KodexPrivateTextRead.TooLarge(maxBytes)
        }
        try {
            openJvmNoFollowInputStream(nioPath).use { input ->
                val bounded = readBoundedBytes(input, maxBytes)
                    ?: return@withContext KodexPrivateTextRead.TooLarge(maxBytes)
                KodexPrivateTextRead.Content(bounded.decodeToString(throwOnInvalidSequence = true))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: CharacterCodingException) {
            KodexPrivateTextRead.Failed(failure.message ?: "Private text file is not valid UTF-8.")
        } catch (failure: Exception) {
            KodexPrivateTextRead.Failed(failure.message ?: "Failed to read private text file.")
        }
    }

    override suspend fun writePrivateTextAtomically(
        dir: Path,
        targetFileName: String,
        content: String,
    ) {
        throw UnsupportedOperationException(JvmReadOnlyDetail)
    }

    override suspend fun createTransactionBackupHardlink(
        entryPath: Path,
        backupPath: Path,
    ): KodexBackupLinkResult = KodexBackupLinkResult.Failed(JvmReadOnlyDetail)

    override suspend fun atomicReplaceFile(
        sourcePath: Path,
        targetPath: Path,
        sharingRetryBudgetMs: Long,
    ): KodexAtomicReplaceResult = KodexAtomicReplaceResult.Failed(JvmReadOnlyDetail)

    override suspend fun deleteOwnedFile(path: Path): KodexDeleteResult =
        KodexDeleteResult.Failed(JvmReadOnlyDetail)

    override suspend fun listDirectoryNames(dir: Path): List<String> = withContext(Dispatchers.IO) {
        val nioDir = NioPath.of(dir.toString())
        val attrs = try {
            Files.readAttributes(nioDir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return@withContext emptyList()
        } catch (_: NotDirectoryException) {
            return@withContext emptyList()
        }
        if (attrs.isSymbolicLink || !attrs.isDirectory) {
            throw IOException("Installation path is not a real directory: $dir")
        }
        Files.list(nioDir).use { stream ->
            val names = mutableListOf<String>()
            val iterator = stream.iterator()
            while (iterator.hasNext()) {
                val child = iterator.next().fileName?.toString()
                if (child != null) names.add(child)
            }
            names
        }
    }

    override fun executeLinuxFdHandoff(
        installDir: Path,
        entryFileName: String,
        expectedTuple: KodexLinuxHandoffDirTuple,
        expectedSha256: String,
        arguments: List<String>,
        environment: Map<String, String?>,
    ): Nothing = throw UnsupportedOperationException("Linux verified fd handoff is unavailable on JVM.")
}

private fun openJvmNoFollowInputStream(path: NioPath): InputStream =
    if (currentOsPlatform() == OsPlatform.Windows) {
        Files.newInputStream(path)
    } else {
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)
    }

private fun readJvmFileIdentity(
    path: NioPath,
    attrs: BasicFileAttributes,
): KodexFileIdentity {
    val unixAttrs = try {
        Files.readAttributes(path, "unix:dev,ino,nlink", LinkOption.NOFOLLOW_LINKS)
    } catch (_: UnsupportedOperationException) {
        null
    } catch (_: IOException) {
        null
    }
    if (unixAttrs != null) {
        val dev = (unixAttrs["dev"] as? Number)?.toLong()
        val ino = (unixAttrs["ino"] as? Number)?.toLong()
        val nlink = (unixAttrs["nlink"] as? Number)?.toLong()
        if (dev != null && ino != null) {
            return KodexFileIdentity(
                volumeId = dev.toString(),
                fileId = ino.toString(),
                hardLinkCount = nlink,
            )
        }
    }
    val fileKey = attrs.fileKey()?.toString()?.takeIf(String::isNotBlank)
        ?: path.toAbsolutePath().normalize().toString()
    return KodexFileIdentity(
        volumeId = "jvm-readonly",
        fileId = fileKey,
        hardLinkCount = null,
    )
}

private fun isJvmOwnerVerified(path: NioPath): Boolean {
    val currentUser = System.getProperty("user.name")?.trim()?.takeIf(String::isNotEmpty) ?: return false
    val ownerName = try {
        Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).name
    } catch (_: UnsupportedOperationException) {
        return false
    } catch (_: IOException) {
        return false
    } catch (_: SecurityException) {
        return false
    }
    val ownerMatches = if (currentOsPlatform() == OsPlatform.Windows) {
        ownerName.equals(currentUser, ignoreCase = true) ||
            ownerName.substringAfterLast('\\').equals(currentUser, ignoreCase = true)
    } else {
        ownerName == currentUser
    }
    if (!ownerMatches) return false
    if (currentOsPlatform() != OsPlatform.Windows) {
        val perms = try {
            Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
        } catch (_: UnsupportedOperationException) {
            return false
        } catch (_: IOException) {
            return false
        }
        if (PosixFilePermission.GROUP_WRITE in perms || PosixFilePermission.OTHERS_WRITE in perms) {
            return false
        }
    }
    return true
}

private fun computeJvmRegularSha256(
    path: NioPath,
    expectedSize: Long,
): String {
    val digest = SHA256()
    val buffer = ByteArray(JvmHashBufferBytes)
    var total = 0L
    openJvmNoFollowInputStream(path).use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read.toLong()
            if (total > MaxKodexInstallationBinaryBytes || total > expectedSize) {
                throw IOException("File grew while computing SHA-256.")
            }
            digest.update(buffer, 0, read)
        }
    }
    if (total != expectedSize) {
        throw IOException("File size changed while computing SHA-256 (expected $expectedSize, read $total).")
    }
    return digest.digest().toHexString()
}

private fun readBoundedBytes(
    input: InputStream,
    maxBytes: Long,
): ByteArray? {
    val limit = minOf(maxBytes, Int.MAX_VALUE.toLong()).toInt()
    val chunks = ArrayList<ByteArray>()
    var total = 0
    val buffer = ByteArray(minOf(8192, limit + 1))
    while (true) {
        val toRead = minOf(buffer.size, (limit - total) + 1)
        val count = input.read(buffer, 0, toRead)
        if (count < 0) break
        if (count == 0) continue
        if (total + count > limit) return null
        chunks.add(buffer.copyOf(count))
        total += count
    }
    val result = ByteArray(total)
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(result, destinationOffset = offset)
        offset += chunk.size
    }
    return result
}
