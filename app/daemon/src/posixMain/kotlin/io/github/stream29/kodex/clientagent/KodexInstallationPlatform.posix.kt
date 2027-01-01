@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.kotlincrypto.hash.sha2.SHA256
import platform.posix.DIR
import platform.posix.EACCES
import platform.posix.EAGAIN
import platform.posix.EBUSY
import platform.posix.EEXIST
import platform.posix.EINTR
import platform.posix.EIO
import platform.posix.ELOOP
import platform.posix.EMFILE
import platform.posix.ENFILE
import platform.posix.ENOENT
import platform.posix.ENOMEM
import platform.posix.ENOTDIR
import platform.posix.ENXIO
import platform.posix.EOPNOTSUPP
import platform.posix.EPERM
import platform.posix.ETXTBSY
import platform.posix.EWOULDBLOCK
import platform.posix.O_CLOEXEC
import platform.posix.O_CREAT
import platform.posix.O_DIRECTORY
import platform.posix.O_EXCL
import platform.posix.O_NOFOLLOW
import platform.posix.O_NONBLOCK
import platform.posix.O_RDONLY
import platform.posix.O_RDWR
import platform.posix.O_WRONLY
import platform.posix.R_OK
import platform.posix.S_IFDIR
import platform.posix.S_IFLNK
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.S_IRUSR
import platform.posix.S_IRWXG
import platform.posix.S_IRWXO
import platform.posix.S_IRWXU
import platform.posix.S_ISGID
import platform.posix.S_ISUID
import platform.posix.S_ISVTX
import platform.posix.S_IWGRP
import platform.posix.S_IWOTH
import platform.posix.S_IXUSR
import platform.posix.W_OK
import platform.posix.X_OK
import platform.posix.access
import platform.posix.close
import platform.posix.closedir
import platform.posix.dup
import platform.posix.errno
import platform.posix.fchmod
import platform.posix.fdopendir
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.getuid
import platform.posix.open
import platform.posix.read
import platform.posix.readdir
import platform.posix.rewinddir
import platform.posix.set_posix_errno
import platform.posix.strerror
import platform.posix.write
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.random.Random
import kotlin.time.TimeSource

private const val PosixIoBufferBytes: Int = 64 * 1024
private const val PosixPrivateFileMode: Int = 0x180 // 0600
private const val PosixPrivateDirMode: Int = 0x1C0 // 0700
private const val PosixExecutableFileMode: Int = 0x1ED // 0755
private const val PosixLockPollDelayMillis: Long = 20L
private const val PosixLockBusyBudgetMillis: Long = 2_000L
private const val PosixMaxLockAcquireAttempts: Int = 8
private const val PosixMaxTempCreateAttempts: Int = 16
private const val PosixMaxPathDepth: Int = 128

private val PosixTemporaryOrSharedPrefixes: List<String> = listOf(
    "/tmp",
    "/var/tmp",
    "/private/tmp",
    "/private/var/tmp",
    "/var/folders",
    "/private/var/folders",
    "/dev",
    "/dev/shm",
    "/proc",
    "/sys",
    "/run",
    "/var/run",
    "/Users/Shared",
)

private val PosixTempEnvVariables: List<String> = listOf(
    "TMPDIR",
    "TEMP",
    "TMP",
    "XDG_RUNTIME_DIR",
)

private val posixProcessLockRegistryMutex: Mutex = Mutex()
private val posixProcessLocks: MutableMap<String, Mutex> = mutableMapOf()

internal data class PosixStatSnapshot(
    val dev: ULong,
    val ino: ULong,
    val mode: Int,
    val nlink: Long,
    val uid: UInt,
    val gid: UInt,
    val size: Long,
    val mtimeEpochMs: Long,
    val hasImmutableOrAppendFlag: Boolean,
) {
    val fileType: Int get() = mode and S_IFMT
    val isRegularFile: Boolean get() = fileType == S_IFREG
    val isDirectory: Boolean get() = fileType == S_IFDIR
    val isSymlink: Boolean get() = fileType == S_IFLNK
}

internal sealed interface PosixFsCheckResult {
    data object LocalSupported : PosixFsCheckResult
    data class Rejected(
        val reason: KodexEligibilityRejectionReason,
        val detail: String,
    ) : PosixFsCheckResult
}

internal sealed interface PosixAclCheckResult {
    data object Ok : PosixAclCheckResult
    data class Violation(val detail: String) : PosixAclCheckResult
}

internal sealed interface PosixFdPathResult {
    data class Resolved(val path: String) : PosixFdPathResult
    data object DeletedOrInvalid : PosixFdPathResult
    data object Unavailable : PosixFdPathResult
}

internal sealed interface PosixFstatAtResult {
    data class Found(val stat: PosixStatSnapshot) : PosixFstatAtResult
    data object Absent : PosixFstatAtResult
    data class Failed(val errnoCode: Int) : PosixFstatAtResult
}

internal interface PosixImageEvidenceCollector {
    fun onChunk(buffer: ByteArray, length: Int)
    fun finish(): KodexFileImageEvidence?
}

internal data class PosixLinuxDirVolumeInfo(
    val mountId: Long?,
    val evidence: KodexLinuxVolumeEvidence,
)

internal interface PosixInstallationHost {
    val osPlatform: OsPlatform
    val caseInsensitivePathMatch: Boolean
    val supportsStagingSlotLock: Boolean get() = false

    fun isElevatedProcess(): Boolean
    fun statFd(fd: Int): PosixStatSnapshot?
    fun lstatPath(path: String): PosixStatSnapshot?
    fun openAtNoFollow(dirFd: Int, parentCanonicalPath: String, name: String, flags: Int, mode: Int? = null): Int
    fun fstatAtNoFollow(dirFd: Int, parentCanonicalPath: String, name: String): PosixFstatAtResult
    fun mkdirAt(dirFd: Int, parentCanonicalPath: String, name: String, mode: Int): Int
    fun checkFilesystemFd(fd: Int): PosixFsCheckResult
    fun isExecutableMount(fd: Int): Boolean
    fun checkAclFd(
        fd: Int,
        currentUid: UInt,
        requirePrivate: Boolean,
        isDirectory: Boolean,
    ): PosixAclCheckResult

    fun flockNonBlocking(fd: Int): Int
    fun funlockFd(fd: Int): Int
    fun syncFd(fd: Int): Int
    fun linkNoFollow(
        parentDirFd: Int,
        entryPath: String,
        entryName: String,
        backupPath: String,
        backupName: String,
    ): Int

    fun renameInDir(
        parentDirFd: Int,
        sourcePath: String,
        sourceName: String,
        targetPath: String,
        targetName: String,
    ): Int

    fun unlinkInDir(
        parentDirFd: Int,
        path: String,
        name: String,
    ): Int

    fun canonicalPathOfFd(fd: Int): PosixFdPathResult
    fun mountIdOfFd(fd: Int): Long? = null
    fun inspectLinuxVolumeEvidence(
        dirFd: Int,
        dirStat: PosixStatSnapshot,
        canonicalInstallDir: String,
    ): PosixLinuxDirVolumeInfo? = null

    fun inspectRunningImage(compiledVersion: String): KodexRunningImageIdentity
    fun createImageEvidenceCollector(): PosixImageEvidenceCollector?
    fun readImageEvidenceFromFd(fd: Int, fileSize: Long): KodexFileImageEvidence?

    fun executeVerifiedLinuxFdHandoff(
        dirFd: Int,
        dirCanonicalPath: String,
        dirStat: PosixStatSnapshot,
        dirMountId: Long?,
        entryFileName: String,
        expectedTuple: KodexLinuxHandoffDirTuple,
        expectedSha256: String,
        arguments: List<String>,
        environment: Map<String, String?>,
    ): Nothing = throw UnsupportedOperationException("Linux verified fd handoff is unavailable on this platform.")
}

internal fun isTransientPosixErrno(code: Int): Boolean =
    code == EIO || code == EAGAIN || code == EWOULDBLOCK || code == ENOMEM || code == EMFILE || code == ENFILE

internal fun formatPosixVolumeId(dev: ULong): String = "posix-dev:${dev.toString(16)}"

internal fun formatPosixNodeId(ino: ULong): String = "posix-ino:${ino.toString(16)}"

internal fun formatPosixErrno(code: Int): String {
    val text = strerror(code)?.toKString()
    return if (text != null) "errno $code ($text)" else "errno $code"
}

internal fun openRetryEintr(path: String, flags: Int, mode: Int? = null): Int {
    while (true) {
        val fd = if (mode != null) open(path, flags, mode) else open(path, flags)
        if (fd >= 0 || errno != EINTR) return fd
    }
}

internal fun closeRetryEintr(fd: Int): Int {
    while (true) {
        val rc = close(fd)
        if (rc == 0 || errno != EINTR) return rc
    }
}

internal fun readChunkRetryEintr(fd: Int, buffer: ByteArray, offset: Int, count: Int): Long {
    if (count <= 0) return 0L
    while (true) {
        val got = buffer.usePinned { pinned ->
            read(fd, pinned.addressOf(offset), count.toULong())
        }
        if (got >= 0L || errno != EINTR) return got
    }
}

internal fun writeAllRetryEintr(fd: Int, bytes: ByteArray): Int {
    var written = 0
    while (written < bytes.size) {
        val rc = bytes.usePinned { pinned ->
            write(fd, pinned.addressOf(written), (bytes.size - written).toULong())
        }
        if (rc < 0L) {
            if (errno == EINTR) continue
            return errno
        }
        if (rc == 0L) return EAGAIN
        written += rc.toInt()
    }
    return 0
}

internal fun readExactBoundedFromFd(fd: Int, maxBytes: Int): ByteArray? {
    if (maxBytes <= 0) return ByteArray(0)
    val result = ByteArray(maxBytes)
    var total = 0
    while (total < maxBytes) {
        val got = readChunkRetryEintr(fd, result, total, maxBytes - total)
        if (got < 0L) return null
        if (got == 0L) break
        total += got.toInt()
    }
    return if (total == maxBytes) result else result.copyOf(total)
}

internal class PosixKodexInstallationPlatformPort(
    private val host: PosixInstallationHost,
) : KodexInstallationPlatformPort {

    override fun osPlatform(): OsPlatform = host.osPlatform

    override fun resolveOfficialDefaultDir(env: (String) -> String?): Path? {
        val rawHome = env("HOME") ?: return null
        if (rawHome.isBlank() || '\u0000' in rawHome || !rawHome.startsWith('/')) return null
        val normalizedHome = normalizeAbsolutePosixPath(rawHome) ?: return null
        if (normalizedHome == "/") return null
        return Path("$normalizedHome/.local/bin")
    }

    override suspend fun inspectInstallation(
        layout: KodexInstallationLayout,
    ): KodexInstallationInspection = withContext(Dispatchers.IO) {
        inspectInstallationBlocking(layout)
    }

    private fun inspectInstallationBlocking(
        layout: KodexInstallationLayout,
    ): KodexInstallationInspection {
        val hostTarget = currentLauncherTarget()
        if (hostTarget == null) {
            return KodexInstallationInspection(
                eligibility = KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.UnsupportedPlatform,
                    detail = "Current host architecture is not supported for self-updating Kodex installations.",
                ),
                targetPlatform = layout.targetPlatform,
                osPlatform = host.osPlatform,
            )
        }
        if (hostTarget != layout.targetPlatform) {
            return KodexInstallationInspection(
                eligibility = KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.UnsupportedPlatform,
                    detail = "Host target platform '$hostTarget' does not match requested '${layout.targetPlatform}'.",
                ),
                targetPlatform = hostTarget,
                osPlatform = host.osPlatform,
            )
        }
        val eligibility = inspectDirectoryEligibilityBlocking(layout.installDir)
        return KodexInstallationInspection(
            eligibility = eligibility,
            targetPlatform = hostTarget,
            osPlatform = host.osPlatform,
        )
    }

    override suspend fun inspectRunningImage(
        compiledVersion: String,
    ): KodexRunningImageIdentity = withContext(Dispatchers.IO) {
        host.inspectRunningImage(compiledVersion)
    }

    override suspend fun inspectRegularFile(
        path: Path,
        computeSha256: Boolean,
    ): KodexRegularFileInspection = withContext(Dispatchers.IO) {
        val parsed = splitAbsoluteFilePath(path)
            ?: return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Installation file path must be an absolute non-empty path without '..': $path",
            )
        if (hostProcessPath(path)) {
            return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.NonRegularEntry,
                detail = "Process file descriptor paths are unsupported: $path",
            )
        }

        val parentResult = openVerifiedParentChainReadOnly(parsed.parentPath)
        val parent = when (parentResult) {
            is ParentChainOpenResult.Absent -> return@withContext KodexRegularFileInspection.Absent
            is ParentChainOpenResult.Rejected -> return@withContext KodexRegularFileInspection.Invalid(
                reason = parentResult.reason,
                detail = parentResult.detail,
            )
            is ParentChainOpenResult.Opened -> parentResult
        }

        try {
            inspectRegularFileInOpenedParent(
                parent = parent,
                fileName = parsed.fileName,
                expectedMountId = null,
                forbidCrossMount = false,
                computeSha256 = computeSha256,
            )
        } finally {
            closeRetryEintr(parent.fd)
        }
    }

    override suspend fun inspectRegularFileInDirectory(
        installDir: Path,
        fileName: String,
        expectedDirIdentity: KodexDirectoryIdentity?,
        expectedMountId: Long?,
        computeSha256: Boolean,
    ): KodexRegularFileInspection = withContext(Dispatchers.IO) {
        if (!isValidSingleFileName(fileName)) {
            return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "File name must be a single path segment without separators: $fileName",
            )
        }
        if (hostProcessPath(installDir)) {
            return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.NonRegularEntry,
                detail = "Process file descriptor paths are unsupported: $installDir",
            )
        }
        val normalizedDir = normalizeAbsolutePosixPath(installDir.toString())
            ?: return@withContext KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Installation directory must be an absolute path without '..': $installDir",
            )
        val parentResult = openVerifiedParentChainReadOnly(normalizedDir)
        val parent = when (parentResult) {
            is ParentChainOpenResult.Absent -> return@withContext KodexRegularFileInspection.Absent
            is ParentChainOpenResult.Rejected -> return@withContext KodexRegularFileInspection.Invalid(
                reason = parentResult.reason,
                detail = parentResult.detail,
            )
            is ParentChainOpenResult.Opened -> parentResult
        }
        try {
            if (expectedDirIdentity != null) {
                val dirMatchFailure = verifyDirectoryMatchesExpectedIdentity(
                    dirFd = parent.fd,
                    dirStat = parent.stat,
                    dirCanonicalPath = parent.canonicalPath,
                    dirMountId = parent.mountId,
                    expectedDirIdentity = expectedDirIdentity,
                    expectedMountId = expectedMountId,
                )
                if (dirMatchFailure != null) {
                    return@withContext KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = dirMatchFailure,
                    )
                }
            }
            if (expectedMountId != null && parent.mountId != expectedMountId) {
                return@withContext KodexRegularFileInspection.Invalid(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Installation directory mount ID changed before inspecting '$fileName'.",
                )
            }
            inspectRegularFileInOpenedParent(
                parent = parent,
                fileName = fileName,
                expectedMountId = expectedMountId ?: parent.mountId,
                forbidCrossMount = true,
                computeSha256 = computeSha256,
            )
        } finally {
            closeRetryEintr(parent.fd)
        }
    }

    private fun inspectRegularFileInOpenedParent(
        parent: ParentChainOpenResult.Opened,
        fileName: String,
        expectedMountId: Long?,
        forbidCrossMount: Boolean,
        computeSha256: Boolean,
    ): KodexRegularFileInspection {
        val filePath = joinPosixChild(parent.canonicalPath, fileName)
        val fd = host.openAtNoFollow(parent.fd, parent.canonicalPath, fileName, O_RDONLY or O_NONBLOCK)
        if (fd < 0) {
            val code = errno
            return when {
                code == ENOENT -> KodexRegularFileInspection.Absent
                code == ELOOP -> KodexRegularFileInspection.Invalid(
                    reason = KodexEligibilityRejectionReason.SymlinkOrReparsePoint,
                    detail = "Symbolic link is forbidden at $filePath.",
                )
                code == ENOTDIR || code == ENXIO || code == EOPNOTSUPP -> KodexRegularFileInspection.Invalid(
                    reason = KodexEligibilityRejectionReason.NonRegularEntry,
                    detail = "Non-regular file at $filePath (${formatPosixErrno(code)}).",
                )
                code == EACCES || code == EPERM -> KodexRegularFileInspection.Invalid(
                    reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                    detail = "Access denied opening $filePath (${formatPosixErrno(code)}).",
                )
                isTransientPosixErrno(code) -> KodexRegularFileInspection.Invalid(
                    reason = KodexEligibilityRejectionReason.TransientIoFailure,
                    detail = "Transient I/O failure opening $filePath (${formatPosixErrno(code)}).",
                )
                else -> KodexRegularFileInspection.Invalid(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Failed to open $filePath (${formatPosixErrno(code)}).",
                )
            }
        }

        try {
            val before = host.statFd(fd)
                ?: return KodexRegularFileInspection.Invalid(
                    reason = if (isTransientPosixErrno(errno)) {
                        KodexEligibilityRejectionReason.TransientIoFailure
                    } else {
                        KodexEligibilityRejectionReason.PathResolutionFailed
                    },
                    detail = "fstat failed for $filePath (${formatPosixErrno(errno)}).",
                )
            if (!before.isRegularFile) {
                return KodexRegularFileInspection.Invalid(
                    reason = KodexEligibilityRejectionReason.NonRegularEntry,
                    detail = "Expected a regular file at $filePath.",
                )
            }
            val childMountId = host.mountIdOfFd(fd)
            if (forbidCrossMount) {
                if (before.dev != parent.stat.dev) {
                    return KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                        detail = "File crosses a filesystem device boundary inside installation directory: $filePath.",
                    )
                }
                if (parent.mountId != null && (childMountId == null || childMountId != parent.mountId)) {
                    return KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                        detail = "File crosses a mount boundary inside installation directory: $filePath.",
                    )
                }
                if (expectedMountId != null && childMountId != expectedMountId) {
                    return KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                        detail = "File mount ID does not match expected installation mount: $filePath.",
                    )
                }
            }
            if (before.size < 0L || (computeSha256 && before.size > MaxKodexInstallationBinaryBytes)) {
                return KodexRegularFileInspection.Invalid(
                    reason = KodexEligibilityRejectionReason.NonRegularEntry,
                    detail = "Regular file size (${before.size}) is outside valid bounds at $filePath.",
                )
            }

            val currentUid = getuid()
            val aclResult = host.checkAclFd(
                fd = fd,
                currentUid = currentUid,
                requirePrivate = false,
                isDirectory = false,
            )
            val ownerVerified = !host.isElevatedProcess() &&
                before.uid == currentUid &&
                (before.mode and (S_ISUID or S_ISGID or S_IWGRP or S_IWOTH)) == 0 &&
                (before.mode and S_IRUSR) != 0 &&
                !before.hasImmutableOrAppendFlag &&
                aclResult is PosixAclCheckResult.Ok

            val isExecutable = (before.mode and S_IXUSR) != 0 && host.isExecutableMount(fd)

            val sha256: String?
            val imageEvidence: KodexFileImageEvidence?
            if (computeSha256) {
                val digest = SHA256()
                val collector = host.createImageEvidenceCollector()
                val buffer = ByteArray(PosixIoBufferBytes)
                var totalRead = 0L
                while (true) {
                    val remainingAllowance = MaxKodexInstallationBinaryBytes - totalRead
                    val toRead = minOf(buffer.size.toLong(), remainingAllowance + 1L).toInt()
                    val got = readChunkRetryEintr(fd, buffer, 0, toRead)
                    if (got < 0L) {
                        val code = errno
                        return KodexRegularFileInspection.Invalid(
                            reason = if (isTransientPosixErrno(code)) {
                                KodexEligibilityRejectionReason.TransientIoFailure
                            } else {
                                KodexEligibilityRejectionReason.PathResolutionFailed
                            },
                            detail = "Read failed for $filePath (${formatPosixErrno(code)}).",
                        )
                    }
                    if (got == 0L) break
                    totalRead += got
                    if (totalRead > MaxKodexInstallationBinaryBytes) {
                        return KodexRegularFileInspection.Invalid(
                            reason = KodexEligibilityRejectionReason.NonRegularEntry,
                            detail = "File exceeded maximum allowed binary size ($MaxKodexInstallationBinaryBytes bytes) during read.",
                        )
                    }
                    val count = got.toInt()
                    digest.update(buffer, 0, count)
                    collector?.onChunk(buffer, count)
                }
                val after = host.statFd(fd)
                    ?: return KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = "Post-read fstat failed for $filePath (${formatPosixErrno(errno)}).",
                    )
                if (!after.isRegularFile || after.dev != before.dev || after.ino != before.ino ||
                    after.size != before.size || totalRead != after.size
                ) {
                    return KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.NonRegularEntry,
                        detail = "File changed while being inspected: $filePath.",
                    )
                }
                sha256 = digest.digest().toHexString()
                imageEvidence = collector?.finish()
            } else {
                sha256 = null
                imageEvidence = host.readImageEvidenceFromFd(fd, before.size)
                val after = host.statFd(fd)
                    ?: return KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = "Post-inspect fstat failed for $filePath (${formatPosixErrno(errno)}).",
                    )
                if (!after.isRegularFile || after.dev != before.dev || after.ino != before.ino || after.size != before.size) {
                    return KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.NonRegularEntry,
                        detail = "File changed during metadata inspection: $filePath.",
                    )
                }
            }

            if (forbidCrossMount) {
                val parentNow = host.statFd(parent.fd)
                if (parentNow == null || parentNow.dev != parent.stat.dev || parentNow.ino != parent.stat.ino) {
                    return KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = "Installation directory changed while inspecting '$fileName'.",
                    )
                }
                if (parent.mountId != null && host.mountIdOfFd(parent.fd) != parent.mountId) {
                    return KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                        detail = "Installation directory mount changed while inspecting '$fileName'.",
                    )
                }
                if (childMountId != null && host.mountIdOfFd(fd) != childMountId) {
                    return KodexRegularFileInspection.Invalid(
                        reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                        detail = "File mount changed while inspecting '$fileName'.",
                    )
                }
            }

            val liveDevId = if (host.osPlatform == OsPlatform.Linux) formatPosixVolumeId(before.dev) else null
            return KodexRegularFileInspection.Regular(
                size = before.size,
                sha256 = sha256,
                fileIdentity = KodexFileIdentity(
                    volumeId = formatPosixVolumeId(before.dev),
                    fileId = formatPosixNodeId(before.ino),
                    hardLinkCount = before.nlink,
                ),
                isExecutable = isExecutable,
                ownerVerified = ownerVerified,
                lastModifiedEpochMs = before.mtimeEpochMs,
                imageEvidence = imageEvidence,
                liveMountId = childMountId,
                liveDeviceId = liveDevId,
            )
        } finally {
            closeRetryEintr(fd)
        }
    }

    override suspend fun ensureInstallDirectory(
        layout: KodexInstallationLayout,
    ): KodexInstallationEligibility = withContext(Dispatchers.IO) {
        val current = inspectInstallationBlocking(layout).eligibility
        when (current) {
            is KodexInstallationEligibility.Ready -> return@withContext current
            is KodexInstallationEligibility.ReadOnlyOrUnsupported -> return@withContext current
            is KodexInstallationEligibility.Creatable -> Unit
        }

        val normalized = normalizeAbsolutePosixPath(current.canonicalInstallDir.toString())
            ?: return@withContext KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Cannot normalize creatable installation directory: ${current.canonicalInstallDir}",
            )
        val segments = splitPathSegments(normalized)
        if (segments.isEmpty()) {
            return@withContext KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Refusing to create root installation directory.",
            )
        }

        val currentUid = getuid()
        var currentFd = openRetryEintr("/", O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
        if (currentFd < 0) {
            return@withContext KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Cannot open root directory (${formatPosixErrno(errno)}).",
            )
        }
        try {
            var builtPath = "/"
            for (segment in segments) {
                val parentPath = builtPath
                val nextPath = joinPosixChild(parentPath, segment)
                val opened = host.openAtNoFollow(currentFd, parentPath, segment, O_RDONLY or O_DIRECTORY)
                if (opened >= 0) {
                    val st = host.statFd(opened)
                    if (st == null || !st.isDirectory) {
                        closeRetryEintr(opened)
                        return@withContext KodexInstallationEligibility.ReadOnlyOrUnsupported(
                            reason = KodexEligibilityRejectionReason.NonRegularEntry,
                            detail = "Existing path component is not a directory: $nextPath",
                        )
                    }
                    closeRetryEintr(currentFd)
                    currentFd = opened
                    builtPath = nextPath
                    continue
                }
                val openErr = errno
                if (openErr != ENOENT) {
                    return@withContext mapDirectoryOpenFailure(nextPath, openErr)
                }

                val parentStat = host.statFd(currentFd)
                if (parentStat == null || !parentStat.isDirectory || parentStat.uid != currentUid) {
                    return@withContext KodexInstallationEligibility.ReadOnlyOrUnsupported(
                        reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                        detail = "Parent directory is not owned by the current user for creating $nextPath.",
                    )
                }
                val createdHere = host.mkdirAt(currentFd, parentPath, segment, PosixPrivateDirMode) == 0
                if (!createdHere) {
                    val mkErr = errno
                    if (mkErr != EEXIST) {
                        return@withContext KodexInstallationEligibility.ReadOnlyOrUnsupported(
                            reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
                            detail = "Failed to create installation directory '$nextPath' (${formatPosixErrno(mkErr)}).",
                        )
                    }
                }
                if (host.syncFd(currentFd) != 0) {
                    return@withContext KodexInstallationEligibility.ReadOnlyOrUnsupported(
                        reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
                        detail = "Failed to sync parent directory after creating '$nextPath' (${formatPosixErrno(errno)}).",
                    )
                }
                val childFd = host.openAtNoFollow(currentFd, parentPath, segment, O_RDONLY or O_DIRECTORY)
                if (childFd < 0) {
                    return@withContext mapDirectoryOpenFailure(nextPath, errno)
                }
                val childStat = host.statFd(childFd)
                if (childStat == null || !childStat.isDirectory || childStat.uid != currentUid) {
                    closeRetryEintr(childFd)
                    return@withContext KodexInstallationEligibility.ReadOnlyOrUnsupported(
                        reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                        detail = "Created directory '$nextPath' failed ownership verification.",
                    )
                }
                if (createdHere && fchmod(childFd, PosixPrivateDirMode.convert()) != 0) {
                    val chmodErr = errno
                    closeRetryEintr(childFd)
                    return@withContext KodexInstallationEligibility.ReadOnlyOrUnsupported(
                        reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
                        detail = "Failed to set private permissions on '$nextPath' (${formatPosixErrno(chmodErr)}).",
                    )
                }
                closeRetryEintr(currentFd)
                currentFd = childFd
                builtPath = nextPath
            }
        } finally {
            closeRetryEintr(currentFd)
        }

        inspectInstallationBlocking(layout).eligibility
    }

    override suspend fun <T> withInstallationLock(
        lockPath: Path,
        block: suspend () -> T,
    ): T {
        val parsed = splitAbsoluteFilePath(lockPath)
            ?: throw IOException("Invalid installation lock path: $lockPath")
        val lockKey = withContext(Dispatchers.IO) {
            val dir = openVerifiedInstallDirForMutation(parsed.parentPath)
            try {
                "${formatPosixVolumeId(dir.stat.dev)}:${formatPosixNodeId(dir.stat.ino)}/${parsed.fileName}"
            } finally {
                closeRetryEintr(dir.fd)
            }
        }

        val processMutex = posixProcessLockRegistryMutex.withLock {
            posixProcessLocks.getOrPut(lockKey) { Mutex() }
        }
        val acquireClock = TimeSource.Monotonic.markNow()
        while (!processMutex.tryLock()) {
            currentCoroutineContext().ensureActive()
            if (acquireClock.elapsedNow().inWholeMilliseconds >= PosixLockBusyBudgetMillis) {
                throw KodexInstallationLockBusyException(
                    "Installation lock '$lockPath' is busy within this process.",
                )
            }
            delay(PosixLockPollDelayMillis)
        }
        return try {
            val lockedFd = acquireInterProcessLockFd(parsed.parentPath, parsed.fileName, acquireClock)
            try {
                block()
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    host.funlockFd(lockedFd)
                    closeRetryEintr(lockedFd)
                }
            }
        } finally {
            processMutex.unlock()
        }
    }

    override suspend fun createExclusiveStagingFile(
        installDir: Path,
        fileName: String,
    ): Path = withContext(Dispatchers.IO) {
        requireValidSingleFileName(fileName)
        require(isOwnedKodexStagingFileName(fileName)) {
            "Staging filename does not match owned pattern: $fileName"
        }
        val dir = openVerifiedInstallDirForMutation(installDir.toString())
        try {
            val targetPath = joinPosixChild(dir.canonicalPath, fileName)
            val fd = host.openAtNoFollow(
                dir.fd,
                dir.canonicalPath,
                fileName,
                O_CREAT or O_EXCL or O_WRONLY,
                PosixPrivateFileMode,
            )
            if (fd < 0) {
                throw IOException("Failed to create exclusive staging file '$targetPath' (${formatPosixErrno(errno)}).")
            }
            var closed = false
            try {
                val st = host.statFd(fd)
                    ?: throw IOException("fstat failed on newly created staging file '$targetPath' (${formatPosixErrno(errno)}).")
                val currentUid = getuid()
                val childMountId = host.mountIdOfFd(fd)
                if (!st.isRegularFile || st.uid != currentUid || st.dev != dir.stat.dev || st.size != 0L ||
                    (dir.mountId != null && childMountId != dir.mountId)
                ) {
                    throw IOException("Newly created staging file failed regular/owner/volume check: $targetPath.")
                }
                if (fchmod(fd, PosixPrivateFileMode.convert()) != 0) {
                    throw IOException("fchmod 0600 failed on staging file '$targetPath' (${formatPosixErrno(errno)}).")
                }
                closed = true
                if (closeRetryEintr(fd) != 0) {
                    throw IOException("close failed on staging file '$targetPath' (${formatPosixErrno(errno)}).")
                }
            } catch (failure: Throwable) {
                if (!closed) closeRetryEintr(fd)
                host.unlinkInDir(dir.fd, targetPath, fileName)
                throw failure
            }
            if (host.syncFd(dir.fd) != 0) {
                throw IOException("Parent directory sync failed after creating staging file '$targetPath' (${formatPosixErrno(errno)}).")
            }
            Path(targetPath)
        } finally {
            closeRetryEintr(dir.fd)
        }
    }

    override suspend fun markExecutableAndSync(path: Path) {
        withContext(Dispatchers.IO) {
            val parsed = splitAbsoluteFilePath(path)
                ?: throw IOException("Invalid executable path: $path")
            val dir = openVerifiedInstallDirForMutation(parsed.parentPath)
            try {
                val filePath = joinPosixChild(dir.canonicalPath, parsed.fileName)
                var fd = host.openAtNoFollow(dir.fd, dir.canonicalPath, parsed.fileName, O_RDWR or O_NONBLOCK)
                if (fd < 0 && errno == EACCES) {
                    fd = host.openAtNoFollow(dir.fd, dir.canonicalPath, parsed.fileName, O_RDONLY or O_NONBLOCK)
                }
                if (fd < 0) {
                    throw IOException("Could not open '$filePath' to mark executable (${formatPosixErrno(errno)}).")
                }
                var closed = false
                try {
                    val st = host.statFd(fd)
                        ?: throw IOException("fstat failed for '$filePath' (${formatPosixErrno(errno)}).")
                    val currentUid = getuid()
                    val childMountId = host.mountIdOfFd(fd)
                    if (!st.isRegularFile || st.uid != currentUid || st.dev != dir.stat.dev ||
                        (dir.mountId != null && childMountId != dir.mountId)
                    ) {
                        throw IOException("Refusing to mark non-owned or cross-volume file executable: $filePath.")
                    }
                    if ((st.mode and (S_ISUID or S_ISGID or S_IWGRP or S_IWOTH)) != 0 || st.hasImmutableOrAppendFlag) {
                        throw IOException("Refusing to mark file with unsafe mode or immutable flags executable: $filePath.")
                    }
                    val aclCheck = host.checkAclFd(fd, currentUid, requirePrivate = false, isDirectory = false)
                    if (aclCheck is PosixAclCheckResult.Violation) {
                        throw IOException("Refusing to mark file executable due to ACL violation: ${aclCheck.detail}")
                    }
                    if (fchmod(fd, PosixExecutableFileMode.convert()) != 0) {
                        throw IOException("fchmod failed for '$filePath' (${formatPosixErrno(errno)}).")
                    }
                    if (host.syncFd(fd) != 0) {
                        throw IOException("fsync failed for '$filePath' (${formatPosixErrno(errno)}).")
                    }
                    closed = true
                    if (closeRetryEintr(fd) != 0) {
                        throw IOException("close failed for '$filePath' (${formatPosixErrno(errno)}).")
                    }
                } catch (failure: Throwable) {
                    if (!closed) closeRetryEintr(fd)
                    throw failure
                }
                if (host.syncFd(dir.fd) != 0) {
                    throw IOException("Parent directory sync failed for '$filePath' (${formatPosixErrno(errno)}).")
                }
            } finally {
                closeRetryEintr(dir.fd)
            }
        }
    }

    override suspend fun readPrivateText(
        path: Path,
        maxBytes: Long,
    ): KodexPrivateTextRead = withContext(Dispatchers.IO) {
        if (maxBytes < 0L || maxBytes > Int.MAX_VALUE.toLong() - 1L) {
            return@withContext KodexPrivateTextRead.Failed("Invalid maxBytes limit: $maxBytes.")
        }
        val parsed = splitAbsoluteFilePath(path)
            ?: return@withContext KodexPrivateTextRead.Invalid(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Private file path must be absolute without '..': $path",
            )
        if (hostProcessPath(path)) {
            return@withContext KodexPrivateTextRead.Invalid(
                reason = KodexEligibilityRejectionReason.NonRegularEntry,
                detail = "Process file descriptor paths are unsupported: $path",
            )
        }
        val parentResult = openVerifiedParentChainReadOnly(parsed.parentPath)
        val parent = when (parentResult) {
            is ParentChainOpenResult.Absent -> return@withContext KodexPrivateTextRead.Absent
            is ParentChainOpenResult.Rejected -> return@withContext KodexPrivateTextRead.Invalid(
                reason = parentResult.reason,
                detail = parentResult.detail,
            )
            is ParentChainOpenResult.Opened -> parentResult
        }

        try {
            val filePath = joinPosixChild(parent.canonicalPath, parsed.fileName)
            val fd = host.openAtNoFollow(parent.fd, parent.canonicalPath, parsed.fileName, O_RDONLY or O_NONBLOCK)
            if (fd < 0) {
                val code = errno
                return@withContext when (code) {
                    ENOENT -> KodexPrivateTextRead.Absent
                    ELOOP -> KodexPrivateTextRead.Invalid(
                        reason = KodexEligibilityRejectionReason.SymlinkOrReparsePoint,
                        detail = "Symbolic link is forbidden for private file: $filePath",
                    )
                    ENOTDIR, ENXIO, EOPNOTSUPP -> KodexPrivateTextRead.Invalid(
                        reason = KodexEligibilityRejectionReason.NonRegularEntry,
                        detail = "Non-regular private file: $filePath (${formatPosixErrno(code)}).",
                    )
                    EACCES, EPERM -> KodexPrivateTextRead.Invalid(
                        reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                        detail = "Permission denied opening private file: $filePath (${formatPosixErrno(code)}).",
                    )
                    else -> KodexPrivateTextRead.Failed("Could not open private file '$filePath' (${formatPosixErrno(code)}).")
                }
            }

            try {
                val before = host.statFd(fd)
                    ?: return@withContext KodexPrivateTextRead.Failed(
                        "fstat failed for private file '$filePath' (${formatPosixErrno(errno)}).",
                    )
                if (!before.isRegularFile) {
                    return@withContext KodexPrivateTextRead.Invalid(
                        reason = KodexEligibilityRejectionReason.NonRegularEntry,
                        detail = "Private file is not a regular file: $filePath",
                    )
                }
                val childMountId = host.mountIdOfFd(fd)
                if (before.dev != parent.stat.dev || (parent.mountId != null && (childMountId == null || childMountId != parent.mountId))) {
                    return@withContext KodexPrivateTextRead.Invalid(
                        reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                        detail = "Private file crosses a mount or device boundary: $filePath",
                    )
                }
                if (host.isElevatedProcess()) {
                    return@withContext KodexPrivateTextRead.Invalid(
                        reason = KodexEligibilityRejectionReason.ElevatedProcess,
                        detail = "Elevated process cannot trust user private receipt: $filePath",
                    )
                }
                val currentUid = getuid()
                if (before.uid != currentUid) {
                    return@withContext KodexPrivateTextRead.Invalid(
                        reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                        detail = "Private file is not owned by the current user: $filePath",
                    )
                }
                if ((before.mode and (S_ISUID or S_ISGID or S_IRWXG or S_IRWXO)) != 0) {
                    return@withContext KodexPrivateTextRead.Invalid(
                        reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                        detail = "Private file permissions expose access beyond the current user: $filePath",
                    )
                }
                val acl = host.checkAclFd(fd, currentUid, requirePrivate = true, isDirectory = false)
                if (acl is PosixAclCheckResult.Violation) {
                    return@withContext KodexPrivateTextRead.Invalid(
                        reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                        detail = "Private file ACL violation: ${acl.detail}",
                    )
                }
                if (before.size > maxBytes) {
                    return@withContext KodexPrivateTextRead.TooLarge(maxBytes)
                }

                val limitPlusOne = maxBytes.toInt() + 1
                val raw = readExactBoundedFromFd(fd, limitPlusOne)
                    ?: return@withContext KodexPrivateTextRead.Failed(
                        "Read failed for private file '$filePath' (${formatPosixErrno(errno)}).",
                    )
                if (raw.size.toLong() > maxBytes) {
                    return@withContext KodexPrivateTextRead.TooLarge(maxBytes)
                }
                val after = host.statFd(fd)
                    ?: return@withContext KodexPrivateTextRead.Failed(
                        "Post-read fstat failed for private file '$filePath' (${formatPosixErrno(errno)}).",
                    )
                if (!after.isRegularFile || after.dev != before.dev || after.ino != before.ino ||
                    after.size != before.size || raw.size.toLong() != after.size
                ) {
                    return@withContext KodexPrivateTextRead.Failed("Private file mutated while being read: $filePath.")
                }

                val decoded = try {
                    raw.decodeToString(throwOnInvalidSequence = true)
                } catch (_: CharacterCodingException) {
                    return@withContext KodexPrivateTextRead.Failed("Private file is not valid UTF-8: $filePath.")
                }
                KodexPrivateTextRead.Content(decoded)
            } finally {
                closeRetryEintr(fd)
            }
        } finally {
            closeRetryEintr(parent.fd)
        }
    }

    override suspend fun writePrivateTextAtomically(
        dir: Path,
        targetFileName: String,
        content: String,
    ) {
        withContext(Dispatchers.IO) {
            requireValidSingleFileName(targetFileName)
            val verifiedDir = openVerifiedInstallDirForMutation(dir.toString())
            try {
                val contentBytes = content.encodeToByteArray()
                val currentUid = getuid()
                val pid = getpid()
                var tempName: String? = null
                var tempPath: String? = null
                var tempFd = -1
                var attempt = 0
                while (attempt < PosixMaxTempCreateAttempts) {
                    attempt++
                    val candidateName = ".kodex-tmp.$pid.${Random.nextBytes(12).toHexString()}"
                    val candidatePath = joinPosixChild(verifiedDir.canonicalPath, candidateName)
                    val fd = host.openAtNoFollow(
                        verifiedDir.fd,
                        verifiedDir.canonicalPath,
                        candidateName,
                        O_CREAT or O_EXCL or O_WRONLY,
                        PosixPrivateFileMode,
                    )
                    if (fd >= 0) {
                        tempName = candidateName
                        tempPath = candidatePath
                        tempFd = fd
                        break
                    }
                    if (errno != EEXIST) {
                        throw IOException("Could not create private temp file '$candidatePath' (${formatPosixErrno(errno)}).")
                    }
                }
                if (tempFd < 0 || tempName == null || tempPath == null) {
                    throw IOException("Exhausted attempts creating unique private temp file in '${verifiedDir.canonicalPath}'.")
                }

                var fdClosed = false
                var renamed = false
                try {
                    val st = host.statFd(tempFd)
                        ?: throw IOException("fstat failed on private temp file '$tempPath' (${formatPosixErrno(errno)}).")
                    val tempMountId = host.mountIdOfFd(tempFd)
                    if (!st.isRegularFile || st.uid != currentUid || st.dev != verifiedDir.stat.dev ||
                        (verifiedDir.mountId != null && tempMountId != verifiedDir.mountId)
                    ) {
                        throw IOException("Private temp file failed regular/owner/volume verification: $tempPath.")
                    }
                    if (fchmod(tempFd, PosixPrivateFileMode.convert()) != 0) {
                        throw IOException("fchmod 0600 failed on private temp file '$tempPath' (${formatPosixErrno(errno)}).")
                    }
                    val writeErr = writeAllRetryEintr(tempFd, contentBytes)
                    if (writeErr != 0) {
                        throw IOException("Write failed on private temp file '$tempPath' (${formatPosixErrno(writeErr)}).")
                    }
                    if (host.syncFd(tempFd) != 0) {
                        throw IOException("fsync failed on private temp file '$tempPath' (${formatPosixErrno(errno)}).")
                    }
                    fdClosed = true
                    if (closeRetryEintr(tempFd) != 0) {
                        throw IOException("close failed on private temp file '$tempPath' (${formatPosixErrno(errno)}).")
                    }

                    val targetPath = joinPosixChild(verifiedDir.canonicalPath, targetFileName)
                    when (val existingTargetRes = host.fstatAtNoFollow(verifiedDir.fd, verifiedDir.canonicalPath, targetFileName)) {
                        PosixFstatAtResult.Absent -> Unit
                        is PosixFstatAtResult.Failed -> {
                            throw IOException(
                                "Could not inspect existing target '$targetPath' (${formatPosixErrno(existingTargetRes.errnoCode)}).",
                            )
                        }
                        is PosixFstatAtResult.Found -> {
                            val existingTarget = existingTargetRes.stat
                            if (!existingTarget.isRegularFile) {
                                throw IOException("Refusing to atomically overwrite non-regular target: $targetPath.")
                            }
                            if (existingTarget.uid != currentUid || existingTarget.dev != verifiedDir.stat.dev) {
                                throw IOException("Refusing to overwrite target with mismatched owner or volume: $targetPath.")
                            }
                        }
                    }
                    verifyOpenDirectoryStillPinned(verifiedDir)

                    if (host.renameInDir(verifiedDir.fd, tempPath, tempName, targetPath, targetFileName) != 0) {
                        throw IOException("Atomic rename failed for '$targetPath' (${formatPosixErrno(errno)}).")
                    }
                    renamed = true
                    if (host.syncFd(verifiedDir.fd) != 0) {
                        throw IOException("Parent directory sync failed after writing '$targetPath' (${formatPosixErrno(errno)}).")
                    }
                } catch (failure: Throwable) {
                    if (!fdClosed) closeRetryEintr(tempFd)
                    if (!renamed) host.unlinkInDir(verifiedDir.fd, tempPath, tempName)
                    throw failure
                }
            } finally {
                closeRetryEintr(verifiedDir.fd)
            }
        }
    }

    override suspend fun createTransactionBackupHardlink(
        entryPath: Path,
        backupPath: Path,
    ): KodexBackupLinkResult = withContext(Dispatchers.IO) {
        val entry = splitAbsoluteFilePath(entryPath)
            ?: return@withContext KodexBackupLinkResult.Failed("Invalid entry path: $entryPath.")
        val backup = splitAbsoluteFilePath(backupPath)
            ?: return@withContext KodexBackupLinkResult.Failed("Invalid backup path: $backupPath.")
        if (!samePosixParentPath(entry.parentPath, backup.parentPath)) {
            return@withContext KodexBackupLinkResult.Failed("Backup hardlink must reside in the same directory as entry.")
        }
        if (entry.fileName == backup.fileName) {
            return@withContext KodexBackupLinkResult.Failed("Backup hardlink name must differ from entry name.")
        }

        val dir = try {
            openVerifiedInstallDirForMutation(entry.parentPath)
        } catch (failure: IOException) {
            return@withContext KodexBackupLinkResult.Failed(failure.message ?: "Installation directory ineligible for backup hardlink.")
        }
        try {
            val canonicalEntryPath = joinPosixChild(dir.canonicalPath, entry.fileName)
            val canonicalBackupPath = joinPosixChild(dir.canonicalPath, backup.fileName)
            val currentUid = getuid()

            val entryFd = host.openAtNoFollow(dir.fd, dir.canonicalPath, entry.fileName, O_RDONLY or O_NONBLOCK)
            if (entryFd < 0) {
                return@withContext KodexBackupLinkResult.Failed(
                    "Could not open live entry '$canonicalEntryPath' for backup hardlink (${formatPosixErrno(errno)}).",
                )
            }
            val entryStat = try {
                val st = host.statFd(entryFd)
                    ?: return@withContext KodexBackupLinkResult.Failed("fstat failed on '$canonicalEntryPath' (${formatPosixErrno(errno)}).")
                val entryMountId = host.mountIdOfFd(entryFd)
                if (!st.isRegularFile || st.uid != currentUid || st.dev != dir.stat.dev ||
                    (dir.mountId != null && entryMountId != dir.mountId)
                ) {
                    return@withContext KodexBackupLinkResult.Failed("Live entry failed regular/owner/volume verification before hardlink.")
                }
                if ((st.mode and (S_ISUID or S_ISGID or S_IWGRP or S_IWOTH)) != 0) {
                    return@withContext KodexBackupLinkResult.Failed("Live entry has unsafe mode bits before hardlink.")
                }
                val acl = host.checkAclFd(entryFd, currentUid, requirePrivate = false, isDirectory = false)
                if (acl is PosixAclCheckResult.Violation) {
                    return@withContext KodexBackupLinkResult.Failed("Live entry ACL violation: ${acl.detail}")
                }
                st
            } finally {
                closeRetryEintr(entryFd)
            }

            try {
                verifyOpenDirectoryStillPinned(dir)
            } catch (failure: IOException) {
                return@withContext KodexBackupLinkResult.Failed(failure.message ?: "Directory changed before hardlink.")
            }

            if (host.linkNoFollow(dir.fd, canonicalEntryPath, entry.fileName, canonicalBackupPath, backup.fileName) != 0) {
                return@withContext KodexBackupLinkResult.Failed(
                    "Hardlink creation failed from '$canonicalEntryPath' to '$canonicalBackupPath' (${formatPosixErrno(errno)}).",
                )
            }

            val backupFd = host.openAtNoFollow(dir.fd, dir.canonicalPath, backup.fileName, O_RDONLY or O_NONBLOCK)
            if (backupFd < 0) {
                return@withContext KodexBackupLinkResult.Failed(
                    "Could not verify newly created backup hardlink '$canonicalBackupPath' (${formatPosixErrno(errno)}).",
                )
            }
            try {
                val backupStat = host.statFd(backupFd)
                    ?: return@withContext KodexBackupLinkResult.Failed("fstat failed on backup hardlink '${canonicalBackupPath}'.")
                val backupMountId = host.mountIdOfFd(backupFd)
                if (!backupStat.isRegularFile ||
                    backupStat.dev != entryStat.dev ||
                    backupStat.ino != entryStat.ino ||
                    backupStat.size != entryStat.size ||
                    backupStat.uid != currentUid ||
                    (dir.mountId != null && backupMountId != dir.mountId)
                ) {
                    return@withContext KodexBackupLinkResult.Failed("Backup hardlink inode identity does not match live entry.")
                }
            } finally {
                closeRetryEintr(backupFd)
            }

            if (host.syncFd(dir.fd) != 0) {
                return@withContext KodexBackupLinkResult.Failed(
                    "Parent directory sync failed after creating backup hardlink (${formatPosixErrno(errno)}).",
                )
            }
            KodexBackupLinkResult.Created
        } finally {
            closeRetryEintr(dir.fd)
        }
    }

    override suspend fun atomicReplaceFile(
        sourcePath: Path,
        targetPath: Path,
        sharingRetryBudgetMs: Long,
    ): KodexAtomicReplaceResult = withContext(Dispatchers.IO) {
        if (sharingRetryBudgetMs < 0L) {
            return@withContext KodexAtomicReplaceResult.Failed("sharingRetryBudgetMs must be non-negative: $sharingRetryBudgetMs.")
        }
        val source = splitAbsoluteFilePath(sourcePath)
            ?: return@withContext KodexAtomicReplaceResult.Failed("Invalid source path: $sourcePath.")
        val target = splitAbsoluteFilePath(targetPath)
            ?: return@withContext KodexAtomicReplaceResult.Failed("Invalid target path: $targetPath.")
        if (!samePosixParentPath(source.parentPath, target.parentPath)) {
            return@withContext KodexAtomicReplaceResult.Failed("Atomic replace requires source and target in the same directory.")
        }
        if (source.fileName == target.fileName) {
            return@withContext KodexAtomicReplaceResult.Failed("Atomic replace source and target filenames must differ.")
        }

        val dir = try {
            openVerifiedInstallDirForMutation(source.parentPath)
        } catch (failure: IOException) {
            return@withContext KodexAtomicReplaceResult.Failed(failure.message ?: "Installation directory ineligible for atomic replace.")
        }
        try {
            val canonicalSourcePath = joinPosixChild(dir.canonicalPath, source.fileName)
            val canonicalTargetPath = joinPosixChild(dir.canonicalPath, target.fileName)
            val currentUid = getuid()

            val srcFd = host.openAtNoFollow(dir.fd, dir.canonicalPath, source.fileName, O_RDONLY or O_NONBLOCK)
            if (srcFd < 0) {
                return@withContext KodexAtomicReplaceResult.Failed(
                    "Could not open staged source '$canonicalSourcePath' (${formatPosixErrno(errno)}).",
                )
            }
            try {
                val srcStat = host.statFd(srcFd)
                    ?: return@withContext KodexAtomicReplaceResult.Failed("fstat failed on '$canonicalSourcePath' (${formatPosixErrno(errno)}).")
                val srcMountId = host.mountIdOfFd(srcFd)
                if (!srcStat.isRegularFile || srcStat.uid != currentUid || srcStat.dev != dir.stat.dev ||
                    (dir.mountId != null && srcMountId != dir.mountId)
                ) {
                    return@withContext KodexAtomicReplaceResult.Failed("Staged source failed regular/owner/volume check.")
                }
                if ((srcStat.mode and S_IXUSR) == 0 ||
                    (srcStat.mode and (S_ISUID or S_ISGID or S_IWGRP or S_IWOTH)) != 0 ||
                    srcStat.hasImmutableOrAppendFlag
                ) {
                    return@withContext KodexAtomicReplaceResult.Failed("Staged source failed executable/mode safety check.")
                }
                val acl = host.checkAclFd(srcFd, currentUid, requirePrivate = false, isDirectory = false)
                if (acl is PosixAclCheckResult.Violation) {
                    return@withContext KodexAtomicReplaceResult.Failed("Staged source ACL violation: ${acl.detail}")
                }
                if (host.syncFd(srcFd) != 0) {
                    return@withContext KodexAtomicReplaceResult.Failed(
                        "Failed to sync staged source before rename (${formatPosixErrno(errno)}).",
                    )
                }
            } finally {
                closeRetryEintr(srcFd)
            }

            when (val existingTargetRes = host.fstatAtNoFollow(dir.fd, dir.canonicalPath, target.fileName)) {
                PosixFstatAtResult.Absent -> Unit
                is PosixFstatAtResult.Failed -> {
                    return@withContext KodexAtomicReplaceResult.Failed(
                        "fstatat failed on target '$canonicalTargetPath' before replace (${formatPosixErrno(existingTargetRes.errnoCode)}).",
                    )
                }
                is PosixFstatAtResult.Found -> {
                    val existingTarget = existingTargetRes.stat
                    if (!existingTarget.isRegularFile) {
                        return@withContext KodexAtomicReplaceResult.Failed("Refusing to replace non-regular entry at '$canonicalTargetPath'.")
                    }
                    if (existingTarget.dev != dir.stat.dev || existingTarget.uid != currentUid) {
                        return@withContext KodexAtomicReplaceResult.Failed("Existing entry failed owner/volume verification before replace.")
                    }
                }
            }

            try {
                verifyOpenDirectoryStillPinned(dir)
            } catch (failure: IOException) {
                return@withContext KodexAtomicReplaceResult.Failed(failure.message ?: "Directory changed before atomic replace.")
            }

            if (host.renameInDir(dir.fd, canonicalSourcePath, source.fileName, canonicalTargetPath, target.fileName) != 0) {
                val code = errno
                return@withContext if (code == EBUSY || code == ETXTBSY) {
                    KodexAtomicReplaceResult.Busy("Atomic replace busy for '$canonicalTargetPath' (${formatPosixErrno(code)}).")
                } else {
                    KodexAtomicReplaceResult.Failed("Atomic rename failed for '$canonicalTargetPath' (${formatPosixErrno(code)}).")
                }
            }

            if (host.syncFd(dir.fd) != 0) {
                return@withContext KodexAtomicReplaceResult.Failed(
                    "Parent directory fsync failed after atomic rename (${formatPosixErrno(errno)}).",
                )
            }
            KodexAtomicReplaceResult.Replaced
        } finally {
            closeRetryEintr(dir.fd)
        }
    }

    override suspend fun deleteOwnedFile(path: Path): KodexDeleteResult = withContext(Dispatchers.IO) {
        val parsed = splitAbsoluteFilePath(path)
            ?: return@withContext KodexDeleteResult.Failed("Invalid file path for deletion: $path.")
        val dir = when (val parentRes = openVerifiedInstallDirIfPresent(parsed.parentPath)) {
            is OptionalDirOpenResult.Absent -> return@withContext KodexDeleteResult.AlreadyAbsent
            is OptionalDirOpenResult.Rejected -> return@withContext KodexDeleteResult.Failed(parentRes.detail)
            is OptionalDirOpenResult.Opened -> parentRes.dir
        }
        try {
            val filePath = joinPosixChild(dir.canonicalPath, parsed.fileName)
            val currentUid = getuid()
            val fd = host.openAtNoFollow(dir.fd, dir.canonicalPath, parsed.fileName, O_RDONLY or O_NONBLOCK)
            if (fd < 0) {
                val code = errno
                return@withContext when (code) {
                    ENOENT -> KodexDeleteResult.AlreadyAbsent
                    ELOOP -> KodexDeleteResult.Failed("Refusing to delete symbolic link at '$filePath'.")
                    else -> KodexDeleteResult.Failed("Could not open '$filePath' for verified deletion (${formatPosixErrno(code)}).")
                }
            }
            val expectedStat = try {
                val st = host.statFd(fd)
                    ?: return@withContext KodexDeleteResult.Failed("fstat failed on '$filePath' (${formatPosixErrno(errno)}).")
                val childMountId = host.mountIdOfFd(fd)
                if (!st.isRegularFile || st.uid != currentUid || st.dev != dir.stat.dev ||
                    (dir.mountId != null && childMountId != dir.mountId)
                ) {
                    return@withContext KodexDeleteResult.Failed("Refusing to delete non-regular, non-owned, or cross-volume file: $filePath.")
                }
                st
            } finally {
                closeRetryEintr(fd)
            }

            val currentLstat = when (val statRes = host.fstatAtNoFollow(dir.fd, dir.canonicalPath, parsed.fileName)) {
                PosixFstatAtResult.Absent -> return@withContext KodexDeleteResult.AlreadyAbsent
                is PosixFstatAtResult.Failed -> return@withContext KodexDeleteResult.Failed(
                    "fstatat failed before deleting '$filePath' (${formatPosixErrno(statRes.errnoCode)}).",
                )
                is PosixFstatAtResult.Found -> statRes.stat
            }
            if (!currentLstat.isRegularFile || currentLstat.dev != expectedStat.dev || currentLstat.ino != expectedStat.ino) {
                return@withContext KodexDeleteResult.Failed("Target file identity changed before deletion: $filePath.")
            }

            try {
                verifyOpenDirectoryStillPinned(dir)
            } catch (failure: IOException) {
                return@withContext KodexDeleteResult.Failed(failure.message ?: "Parent directory changed before deletion.")
            }

            if (host.unlinkInDir(dir.fd, filePath, parsed.fileName) != 0) {
                val code = errno
                return@withContext when (code) {
                    ENOENT -> KodexDeleteResult.AlreadyAbsent
                    EBUSY, ETXTBSY -> KodexDeleteResult.Busy("File busy during deletion '$filePath' (${formatPosixErrno(code)}).")
                    else -> KodexDeleteResult.Failed("Failed to delete '$filePath' (${formatPosixErrno(code)}).")
                }
            }
            host.syncFd(dir.fd)
            KodexDeleteResult.Deleted
        } finally {
            closeRetryEintr(dir.fd)
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    override suspend fun holdStagingSlotLock(slot: KodexStagingSlot): AutoCloseable? {
        if (!host.supportsStagingSlotLock) return null
        return withContext(Dispatchers.IO) {
            if (!isOwnedKodexStagingFileName(slot.fileName)) {
                throw IOException("Refusing to hold slot lock on non-staging filename: ${slot.fileName}")
            }
            val parsed = splitAbsoluteFilePath(slot.path)
                ?: throw IOException("Invalid staging slot path: ${slot.path}")
            if (parsed.fileName != slot.fileName) {
                throw IOException("Staging slot path '${slot.path}' does not match slot filename '${slot.fileName}'.")
            }
            val dir = openVerifiedInstallDirForMutation(parsed.parentPath)
            var slotFd = -1
            var locked = false
            try {
                val mismatch = verifyDirectoryMatchesExpectedIdentity(
                    dirFd = dir.fd,
                    dirStat = dir.stat,
                    dirCanonicalPath = dir.canonicalPath,
                    dirMountId = dir.mountId,
                    expectedDirIdentity = slot.directoryIdentity,
                    expectedMountId = dir.mountId,
                )
                if (mismatch != null) {
                    throw IOException(mismatch)
                }
                val filePath = joinPosixChild(dir.canonicalPath, slot.fileName)
                slotFd = host.openAtNoFollow(dir.fd, dir.canonicalPath, slot.fileName, O_RDWR or O_NONBLOCK)
                if (slotFd < 0) {
                    throw IOException("Could not open staging slot '$filePath' for slot lock (${formatPosixErrno(errno)}).")
                }
                val currentUid = getuid()
                val st = host.statFd(slotFd)
                    ?: throw IOException("fstat failed on staging slot '$filePath' (${formatPosixErrno(errno)}).")
                val childMountId = host.mountIdOfFd(slotFd)
                if (!st.isRegularFile || st.uid != currentUid || st.dev != dir.stat.dev ||
                    (dir.mountId != null && childMountId != dir.mountId)
                ) {
                    throw IOException("Staging slot failed regular/owner/volume verification: $filePath.")
                }
                if ((st.mode and (S_ISUID or S_ISGID or S_IWGRP or S_IWOTH)) != 0 || st.hasImmutableOrAppendFlag) {
                    throw IOException("Staging slot has unsafe permissions or flags: $filePath.")
                }
                val acl = host.checkAclFd(slotFd, currentUid, requirePrivate = true, isDirectory = false)
                if (acl is PosixAclCheckResult.Violation) {
                    throw IOException("Staging slot ACL violation: ${acl.detail}")
                }
                when (val flockRc = host.flockNonBlocking(slotFd)) {
                    0 -> locked = true
                    -1 -> throw KodexInstallationLockBusyException(
                        "Staging slot '${slot.fileName}' is currently locked by another active download.",
                    )
                    else -> throw IOException("Failed acquiring staging slot lock on '$filePath' (${formatPosixErrno(flockRc)}).")
                }
                val live = (host.fstatAtNoFollow(dir.fd, dir.canonicalPath, slot.fileName) as? PosixFstatAtResult.Found)?.stat
                if (live == null || !live.isRegularFile || live.dev != st.dev || live.ino != st.ino) {
                    throw IOException("Staging slot disappeared or changed while acquiring slot lock: $filePath.")
                }
                verifyOpenDirectoryStillPinned(dir)
                val heldFd = AtomicReference<Int?>(slotFd)
                slotFd = -1
                object : AutoCloseable {
                    override fun close() {
                        val fdToClose = heldFd.exchange(null) ?: return
                        host.funlockFd(fdToClose)
                        closeRetryEintr(fdToClose)
                    }
                }
            } catch (failure: Throwable) {
                if (slotFd >= 0) {
                    if (locked) host.funlockFd(slotFd)
                    closeRetryEintr(slotFd)
                }
                throw failure
            } finally {
                closeRetryEintr(dir.fd)
            }
        }
    }

    override suspend fun trySweepUnreferencedStagingFile(
        installDir: Path,
        fileName: String,
    ): KodexDeleteResult {
        if (!isValidSingleFileName(fileName) || !isOwnedKodexStagingFileName(fileName)) {
            return KodexDeleteResult.Failed("Refusing to sweep non-staging filename: $fileName")
        }
        if (!host.supportsStagingSlotLock) {
            return deleteOwnedFile(Path(installDir, fileName))
        }
        return withContext(Dispatchers.IO) {
            val dir = when (val parentRes = openVerifiedInstallDirIfPresent(installDir.toString())) {
                is OptionalDirOpenResult.Absent -> return@withContext KodexDeleteResult.AlreadyAbsent
                is OptionalDirOpenResult.Rejected -> return@withContext KodexDeleteResult.Failed(parentRes.detail)
                is OptionalDirOpenResult.Opened -> parentRes.dir
            }
            var slotFd = -1
            var locked = false
            try {
                val filePath = joinPosixChild(dir.canonicalPath, fileName)
                slotFd = host.openAtNoFollow(dir.fd, dir.canonicalPath, fileName, O_RDONLY or O_NONBLOCK)
                if (slotFd < 0) {
                    val code = errno
                    return@withContext when (code) {
                        ENOENT -> KodexDeleteResult.AlreadyAbsent
                        ELOOP -> KodexDeleteResult.Failed("Refusing to sweep symbolic link at '$filePath'.")
                        else -> KodexDeleteResult.Failed("Could not open staging file '$filePath' (${formatPosixErrno(code)}).")
                    }
                }
                val currentUid = getuid()
                val st = host.statFd(slotFd)
                    ?: return@withContext KodexDeleteResult.Failed("fstat failed on '$filePath' (${formatPosixErrno(errno)}).")
                val childMountId = host.mountIdOfFd(slotFd)
                if (!st.isRegularFile || st.uid != currentUid || st.dev != dir.stat.dev ||
                    (dir.mountId != null && childMountId != dir.mountId)
                ) {
                    return@withContext KodexDeleteResult.Failed("Refusing to sweep non-regular, non-owned, or cross-mount staging file: $filePath.")
                }
                when (val flockRc = host.flockNonBlocking(slotFd)) {
                    0 -> locked = true
                    -1 -> return@withContext KodexDeleteResult.Busy(
                        "Staging file '$fileName' holds an active non-blocking slot lock; skipping sweep.",
                    )
                    else -> return@withContext KodexDeleteResult.Failed(
                        "Failed probing staging slot lock on '$filePath' (${formatPosixErrno(flockRc)}).",
                    )
                }
                val live = when (val statRes = host.fstatAtNoFollow(dir.fd, dir.canonicalPath, fileName)) {
                    PosixFstatAtResult.Absent -> return@withContext KodexDeleteResult.AlreadyAbsent
                    is PosixFstatAtResult.Failed -> return@withContext KodexDeleteResult.Failed(
                        "fstatat failed before sweeping '$filePath' (${formatPosixErrno(statRes.errnoCode)}).",
                    )
                    is PosixFstatAtResult.Found -> statRes.stat
                }
                if (!live.isRegularFile || live.dev != st.dev || live.ino != st.ino) {
                    return@withContext KodexDeleteResult.Failed("Staging file identity changed before sweep: $filePath.")
                }
                try {
                    verifyOpenDirectoryStillPinned(dir)
                } catch (failure: IOException) {
                    return@withContext KodexDeleteResult.Failed(failure.message ?: "Parent directory changed before sweep.")
                }
                if (host.unlinkInDir(dir.fd, filePath, fileName) != 0) {
                    val code = errno
                    return@withContext when (code) {
                        ENOENT -> KodexDeleteResult.AlreadyAbsent
                        EBUSY, ETXTBSY -> KodexDeleteResult.Busy("Staging file busy during sweep '$filePath' (${formatPosixErrno(code)}).")
                        else -> KodexDeleteResult.Failed("Failed sweeping staging file '$filePath' (${formatPosixErrno(code)}).")
                    }
                }
                host.syncFd(dir.fd)
                KodexDeleteResult.Deleted
            } finally {
                if (slotFd >= 0) {
                    if (locked) host.funlockFd(slotFd)
                    closeRetryEintr(slotFd)
                }
                closeRetryEintr(dir.fd)
            }
        }
    }

    override fun executeLinuxFdHandoff(
        installDir: Path,
        entryFileName: String,
        expectedTuple: KodexLinuxHandoffDirTuple,
        expectedSha256: String,
        arguments: List<String>,
        environment: Map<String, String?>,
    ): Nothing {
        if (host.osPlatform != OsPlatform.Linux) {
            throw UnsupportedOperationException("Linux verified fd handoff is unavailable on ${host.osPlatform}.")
        }
        require(installDir.isAbsolute) { "installDir must be absolute." }
        requireValidSingleFileName(entryFileName)
        require(isValidKodexSha256(expectedSha256)) { "expectedSha256 must be 64 lowercase hex characters." }
        for (arg in arguments) {
            require('\u0000' !in arg) { "Handoff argument must not contain NUL." }
        }
        for ((key, value) in environment) {
            require(key.isNotEmpty() && '=' !in key && '\u0000' !in key) { "Invalid handoff environment variable name." }
            require(value == null || '\u0000' !in value) { "Handoff environment variable value must not contain NUL." }
        }
        val dir = openVerifiedInstallDirForMutation(installDir.toString())
        try {
            val liveDev = formatPosixVolumeId(dir.stat.dev)
            val liveIno = formatPosixNodeId(dir.stat.ino)
            if (liveDev != expectedTuple.deviceId || liveIno != expectedTuple.directoryId ||
                dir.mountId == null || dir.mountId != expectedTuple.mountId
            ) {
                throw IllegalStateException("Installation directory identity or mount ID changed before Linux fd handoff.")
            }
            host.executeVerifiedLinuxFdHandoff(
                dirFd = dir.fd,
                dirCanonicalPath = dir.canonicalPath,
                dirStat = dir.stat,
                dirMountId = dir.mountId,
                entryFileName = entryFileName,
                expectedTuple = expectedTuple,
                expectedSha256 = expectedSha256,
                arguments = arguments,
                environment = environment,
            )
        } finally {
            closeRetryEintr(dir.fd)
        }
    }

    override suspend fun listDirectoryNames(dir: Path): List<String> = withContext(Dispatchers.IO) {
        val verified = openVerifiedInstallDirForMutation(dir.toString())
        val stream: CPointer<DIR> = fdopendir(verified.fd) ?: run {
            val code = errno
            closeRetryEintr(verified.fd)
            throw IOException("fdopendir failed for '${verified.canonicalPath}' (${formatPosixErrno(code)}).")
        }
        try {
            val names = mutableListOf<String>()
            while (true) {
                set_posix_errno(0)
                val entry = readdir(stream)
                if (entry == null) {
                    val code = errno
                    if (code != 0) {
                        throw IOException("readdir failed for '${verified.canonicalPath}' (${formatPosixErrno(code)}).")
                    }
                    break
                }
                val name = entry.pointed.d_name.toKString()
                if (name != "." && name != "..") {
                    names.add(name)
                }
            }
            names
        } finally {
            closedir(stream)
        }
    }

    private suspend fun acquireInterProcessLockFd(
        parentDirPath: String,
        lockFileName: String,
        acquireClock: TimeSource.Monotonic.ValueTimeMark,
    ): Int = withContext(Dispatchers.IO) {
        val currentUid = getuid()
        var attempt = 0
        while (attempt < PosixMaxLockAcquireAttempts) {
            attempt++
            currentCoroutineContext().ensureActive()
            val dir = openVerifiedInstallDirForMutation(parentDirPath)
            val lockPathStr = joinPosixChild(dir.canonicalPath, lockFileName)
            val dirStat = dir.stat
            var fd = -1
            var acquired = false
            var locked = false
            try {
                var createdNow = false
                fd = host.openAtNoFollow(dir.fd, dir.canonicalPath, lockFileName, O_RDWR)
                if (fd < 0) {
                    val openCode = errno
                    if (openCode != ENOENT) {
                        throw IOException("Could not open installation lock '$lockPathStr' (${formatPosixErrno(openCode)}).")
                    }
                    // Never fabricate a sidecar lock when a receipt or backup artifact already exists.
                    when (host.fstatAtNoFollow(dir.fd, dir.canonicalPath, KodexInstallationReceiptFileName)) {
                        PosixFstatAtResult.Absent -> Unit
                        is PosixFstatAtResult.Found,
                        is PosixFstatAtResult.Failed,
                        -> throw IOException(
                            "Installation lock '$lockPathStr' is missing while receipt exists or is unreadable; refusing to create a sidecar lock.",
                        )
                    }
                    if (hasOwnedBackupArtifactsInOpenDir(dir.fd)) {
                        throw IOException(
                            "Installation lock '$lockPathStr' is missing while backup artifacts exist; refusing to create a sidecar lock.",
                        )
                    }
                    fd = host.openAtNoFollow(
                        dir.fd,
                        dir.canonicalPath,
                        lockFileName,
                        O_CREAT or O_EXCL or O_RDWR,
                        PosixPrivateFileMode,
                    )
                    if (fd < 0) {
                        val createCode = errno
                        if (createCode == EEXIST) {
                            if (acquireClock.elapsedNow().inWholeMilliseconds >= PosixLockBusyBudgetMillis) {
                                throw KodexInstallationLockBusyException(
                                    "Concurrent installation lock creation contention at '$lockPathStr'.",
                                )
                            }
                            delay(PosixLockPollDelayMillis)
                            continue
                        }
                        throw IOException("Could not create exclusive installation lock '$lockPathStr' (${formatPosixErrno(createCode)}).")
                    }
                    createdNow = true
                }

                val st = host.statFd(fd)
                    ?: throw IOException("fstat failed on installation lock '$lockPathStr' (${formatPosixErrno(errno)}).")
                val lockMountId = host.mountIdOfFd(fd)
                if (!st.isRegularFile || st.uid != currentUid || st.dev != dirStat.dev ||
                    (dir.mountId != null && lockMountId != dir.mountId)
                ) {
                    throw IOException("Unsafe installation lock file (non-regular, non-owned, or cross-mount): $lockPathStr.")
                }
                if (st.hasImmutableOrAppendFlag) {
                    throw IOException("Installation lock file has immutable or append-only flags: $lockPathStr.")
                }
                if (createdNow) {
                    if (fchmod(fd, PosixPrivateFileMode.convert()) != 0) {
                        throw IOException("Could not enforce 0600 permissions on new installation lock '$lockPathStr' (${formatPosixErrno(errno)}).")
                    }
                } else if ((st.mode and (S_ISUID or S_ISGID or S_IRWXG or S_IRWXO)) != 0) {
                    throw IOException("Existing installation lock file has unsafe permissions (refusing to repair): $lockPathStr.")
                }
                val acl = host.checkAclFd(fd, currentUid, requirePrivate = true, isDirectory = false)
                if (acl is PosixAclCheckResult.Violation) {
                    throw IOException("ACL violation on installation lock file '$lockPathStr': ${acl.detail}")
                }
                if (createdNow) {
                    if (host.syncFd(fd) != 0 || host.syncFd(dir.fd) != 0) {
                        throw IOException("Could not sync newly created installation lock '$lockPathStr' (${formatPosixErrno(errno)}).")
                    }
                }

                while (true) {
                    currentCoroutineContext().ensureActive()
                    when (val rc = host.flockNonBlocking(fd)) {
                        0 -> {
                            locked = true
                            break
                        }
                        -1 -> {
                            if (acquireClock.elapsedNow().inWholeMilliseconds >= PosixLockBusyBudgetMillis) {
                                throw KodexInstallationLockBusyException(
                                    "Installation lock '$lockPathStr' is currently held by another process.",
                                )
                            }
                            delay(PosixLockPollDelayMillis)
                        }
                        else -> throw IOException(
                            "Could not acquire flock on installation lock '$lockPathStr' (${formatPosixErrno(rc)}).",
                        )
                    }
                }

                // Re-verify under lock that neither lock file nor directory/mount changed while waiting.
                val live = (host.fstatAtNoFollow(dir.fd, dir.canonicalPath, lockFileName) as? PosixFstatAtResult.Found)?.stat
                val dirNow = host.statFd(dir.fd)
                val dirMountNow = if (dir.mountId != null) host.mountIdOfFd(dir.fd) else null
                val lockMountNow = if (dir.mountId != null) host.mountIdOfFd(fd) else null
                if (live != null && live.isRegularFile && live.dev == st.dev && live.ino == st.ino &&
                    dirNow != null && dirNow.dev == dirStat.dev && dirNow.ino == dirStat.ino &&
                    (dir.mountId == null || (dirMountNow == dir.mountId && lockMountNow == dir.mountId))
                ) {
                    acquired = true
                    return@withContext fd
                }
                host.funlockFd(fd)
                locked = false
                closeRetryEintr(fd)
                fd = -1
            } catch (failure: Throwable) {
                if (fd >= 0 && !acquired) {
                    if (locked) host.funlockFd(fd)
                    closeRetryEintr(fd)
                }
                throw failure
            } finally {
                closeRetryEintr(dir.fd)
            }
        }
        throw KodexInstallationLockBusyException(
            "Installation lock file '$parentDirPath/$lockFileName' changed repeatedly during acquisition.",
        )
    }

    private fun hasOwnedBackupArtifactsInOpenDir(dirFd: Int): Boolean {
        val dupFd = dup(dirFd)
        if (dupFd < 0) return true
        val stream: CPointer<DIR> = fdopendir(dupFd) ?: run {
            closeRetryEintr(dupFd)
            return true
        }
        try {
            rewinddir(stream)
            while (true) {
                set_posix_errno(0)
                val entry = readdir(stream)
                if (entry == null) {
                    return errno != 0
                }
                val name = entry.pointed.d_name.toKString()
                if (isOwnedKodexBackupFileName(name)) {
                    return true
                }
            }
        } finally {
            closedir(stream)
        }
    }

    private fun inspectDirectoryEligibilityBlocking(installDir: Path): KodexInstallationEligibility {
        if (host.isElevatedProcess()) {
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.ElevatedProcess,
                detail = "Elevated or privileged process cannot host managed single-binary updates.",
            )
        }
        val rawPath = installDir.toString()
        if (hostProcessPath(installDir)) {
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.NonRegularEntry,
                detail = "Process descriptor paths are forbidden: $rawPath",
            )
        }
        val normalized = normalizeAbsolutePosixPath(rawPath)
            ?: return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Installation directory must be an absolute path without '..' or NUL: $rawPath",
            )
        if (normalized == "/") {
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                detail = "Root directory '/' cannot be used as a user installation directory.",
            )
        }
        isTemporaryOrSharedPathReason(normalized)?.let { detail ->
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.TemporaryOrSharedLocation,
                detail = detail,
            )
        }

        val segments = splitPathSegments(normalized)
        if (segments.isEmpty() || segments.size > PosixMaxPathDepth) {
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Installation directory path depth is invalid: $normalized",
            )
        }

        val currentUid = getuid()
        val rootFd = openRetryEintr("/", O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
        if (rootFd < 0) {
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Cannot open root directory '/' (${formatPosixErrno(errno)}).",
            )
        }
        var deepestFd = rootFd
        var deepestStat: PosixStatSnapshot
        var deepestPath = "/"
        try {
            val rootStat = host.statFd(rootFd)
                ?: return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "fstat failed on '/' (${formatPosixErrno(errno)}).",
                )
            validateDirectoryNode(
                fd = rootFd,
                stat = rootStat,
                path = "/",
                currentUid = currentUid,
                isLeafInstallDir = false,
            )?.let { return it }
            deepestStat = rootStat

            var firstMissingIndex = -1
            for (index in segments.indices) {
                val segment = segments[index]
                val nextPath = joinPosixChild(deepestPath, segment)
                val isLeaf = index == segments.lastIndex
                val fd = host.openAtNoFollow(deepestFd, deepestPath, segment, O_RDONLY or O_DIRECTORY)
                if (fd < 0) {
                    val code = errno
                    if (code == ENOENT) {
                        firstMissingIndex = index
                        break
                    }
                    return mapDirectoryOpenFailure(nextPath, code)
                }
                val st = host.statFd(fd)
                if (st == null) {
                    val code = errno
                    closeRetryEintr(fd)
                    return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                        reason = if (isTransientPosixErrno(code)) {
                            KodexEligibilityRejectionReason.TransientIoFailure
                        } else {
                            KodexEligibilityRejectionReason.PathResolutionFailed
                        },
                        detail = "fstat failed on '$nextPath' (${formatPosixErrno(code)}).",
                    )
                }
                val nodeError = validateDirectoryNode(
                    fd = fd,
                    stat = st,
                    path = nextPath,
                    currentUid = currentUid,
                    isLeafInstallDir = isLeaf,
                )
                if (nodeError != null) {
                    closeRetryEintr(fd)
                    return nodeError
                }
                closeRetryEintr(deepestFd)
                deepestFd = fd
                deepestStat = st
                deepestPath = nextPath
            }

            val resolvedDeepestPath = resolveAndVerifyOpenDirPath(deepestFd, deepestPath, requireKernelPath = true)
                ?: return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Open directory path verification failed for '$deepestPath'.",
                )

            if (firstMissingIndex < 0) {
                isTemporaryOrSharedPathReason(resolvedDeepestPath)?.let { detail ->
                    return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                        reason = KodexEligibilityRejectionReason.TemporaryOrSharedLocation,
                        detail = detail,
                    )
                }
                if (deepestStat.hasImmutableOrAppendFlag) {
                    return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                        reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
                        detail = "Installation directory has immutable or append-only flags: $resolvedDeepestPath",
                    )
                }
                if ((deepestStat.mode and S_IRWXU) != S_IRWXU || access(resolvedDeepestPath, R_OK or W_OK or X_OK) != 0) {
                    return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                        reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
                        detail = "Installation directory is not readable, writable, and searchable by the current user: $resolvedDeepestPath",
                    )
                }
                when (val fs = host.checkFilesystemFd(deepestFd)) {
                    PosixFsCheckResult.LocalSupported -> Unit
                    is PosixFsCheckResult.Rejected -> {
                        return KodexInstallationEligibility.ReadOnlyOrUnsupported(fs.reason, fs.detail)
                    }
                }
                val dirIdentity = KodexDirectoryIdentity(
                    volumeId = formatPosixVolumeId(deepestStat.dev),
                    directoryId = formatPosixNodeId(deepestStat.ino),
                )
                val isOfficial = isOfficialDefaultDirectoryMatch(
                    canonicalInstallDir = resolvedDeepestPath,
                    existingDirStat = deepestStat,
                )
                val linuxVolumeInfo = host.inspectLinuxVolumeEvidence(
                    dirFd = deepestFd,
                    dirStat = deepestStat,
                    canonicalInstallDir = resolvedDeepestPath,
                )
                val liveDeviceId = if (host.osPlatform == OsPlatform.Linux) {
                    formatPosixVolumeId(deepestStat.dev)
                } else {
                    null
                }
                return KodexInstallationEligibility.Ready(
                    directoryIdentity = dirIdentity,
                    canonicalInstallDir = Path(resolvedDeepestPath),
                    isOfficialDefaultDirectory = isOfficial,
                    linuxVolumeEvidence = linuxVolumeInfo?.evidence,
                    liveMountId = linuxVolumeInfo?.mountId,
                    liveDeviceId = liveDeviceId,
                )
            }

            // Creatable path: verify deepest existing ancestor is owned by current user, writable, and on supported local fs.
            if (deepestStat.uid != currentUid) {
                return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                    detail = "Deepest existing ancestor '$resolvedDeepestPath' is not owned by the current user.",
                )
            }
            if (deepestStat.hasImmutableOrAppendFlag) {
                return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
                    detail = "Deepest existing ancestor has immutable or append-only flags: $resolvedDeepestPath",
                )
            }
            if ((deepestStat.mode and S_IRWXU) != S_IRWXU || access(resolvedDeepestPath, R_OK or W_OK or X_OK) != 0) {
                return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
                    detail = "Deepest existing ancestor is not writable by the current user: $resolvedDeepestPath",
                )
            }
            when (val fs = host.checkFilesystemFd(deepestFd)) {
                PosixFsCheckResult.LocalSupported -> Unit
                is PosixFsCheckResult.Rejected -> {
                    return KodexInstallationEligibility.ReadOnlyOrUnsupported(fs.reason, fs.detail)
                }
            }
            val remainingTail = segments.subList(firstMissingIndex, segments.size).joinToString("/")
            val canonicalCreatable = if (resolvedDeepestPath == "/") {
                "/$remainingTail"
            } else {
                "$resolvedDeepestPath/$remainingTail"
            }
            isTemporaryOrSharedPathReason(canonicalCreatable)?.let { detail ->
                return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.TemporaryOrSharedLocation,
                    detail = detail,
                )
            }
            val isOfficial = isOfficialDefaultDirectoryMatch(
                canonicalInstallDir = canonicalCreatable,
                existingDirStat = null,
            )
            return KodexInstallationEligibility.Creatable(
                canonicalInstallDir = Path(canonicalCreatable),
                isOfficialDefaultDirectory = isOfficial,
            )
        } finally {
            closeRetryEintr(deepestFd)
        }
    }

    private fun openVerifiedInstallDirForMutation(dirPath: String): VerifiedOpenDirectory {
        return when (val result = openVerifiedInstallDirIfPresent(dirPath)) {
            is OptionalDirOpenResult.Opened -> result.dir
            is OptionalDirOpenResult.Absent -> throw IOException("Installation directory does not exist: $dirPath")
            is OptionalDirOpenResult.Rejected -> throw IOException(result.detail)
        }
    }

    private fun openVerifiedInstallDirIfPresent(dirPath: String): OptionalDirOpenResult {
        if (host.isElevatedProcess()) {
            return OptionalDirOpenResult.Rejected("Elevated process cannot mutate Kodex installation directory.")
        }
        val normalized = normalizeAbsolutePosixPath(dirPath)
            ?: return OptionalDirOpenResult.Rejected("Invalid installation directory path: $dirPath")
        if (normalized == "/") {
            return OptionalDirOpenResult.Rejected("Root directory '/' cannot be mutated as an installation directory.")
        }
        isTemporaryOrSharedPathReason(normalized)?.let { detail ->
            return OptionalDirOpenResult.Rejected(detail)
        }
        val segments = splitPathSegments(normalized)
        if (segments.isEmpty() || segments.size > PosixMaxPathDepth) {
            return OptionalDirOpenResult.Rejected("Invalid directory path depth: $normalized")
        }

        val currentUid = getuid()
        val rootFd = openRetryEintr("/", O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
        if (rootFd < 0) {
            return OptionalDirOpenResult.Rejected("Cannot open '/' (${formatPosixErrno(errno)}).")
        }
        var currentFd = rootFd
        var currentStat: PosixStatSnapshot
        var currentPath = "/"
        var handedOff = false
        try {
            val rootStat = host.statFd(rootFd)
                ?: return OptionalDirOpenResult.Rejected("fstat failed on '/' (${formatPosixErrno(errno)}).")
            validateDirectoryNode(rootFd, rootStat, "/", currentUid, isLeafInstallDir = false)?.let { rejected ->
                return OptionalDirOpenResult.Rejected(rejected.detail)
            }
            currentStat = rootStat

            for (index in segments.indices) {
                val segment = segments[index]
                val nextPath = joinPosixChild(currentPath, segment)
                val isLeaf = index == segments.lastIndex
                val fd = host.openAtNoFollow(currentFd, currentPath, segment, O_RDONLY or O_DIRECTORY)
                if (fd < 0) {
                    val code = errno
                    if (code == ENOENT) return OptionalDirOpenResult.Absent
                    return OptionalDirOpenResult.Rejected(mapDirectoryOpenFailure(nextPath, code).detail)
                }
                val st = host.statFd(fd)
                if (st == null) {
                    val code = errno
                    closeRetryEintr(fd)
                    return OptionalDirOpenResult.Rejected("fstat failed on '$nextPath' (${formatPosixErrno(code)}).")
                }
                val err = validateDirectoryNode(fd, st, nextPath, currentUid, isLeafInstallDir = isLeaf)
                if (err != null) {
                    closeRetryEintr(fd)
                    return OptionalDirOpenResult.Rejected(err.detail)
                }
                closeRetryEintr(currentFd)
                currentFd = fd
                currentStat = st
                currentPath = nextPath
            }

            val canonical = resolveAndVerifyOpenDirPath(currentFd, currentPath, requireKernelPath = true)
                ?: return OptionalDirOpenResult.Rejected("Open directory verification failed for '$currentPath'.")
            isTemporaryOrSharedPathReason(canonical)?.let { detail ->
                return OptionalDirOpenResult.Rejected(detail)
            }
            if (currentStat.hasImmutableOrAppendFlag) {
                return OptionalDirOpenResult.Rejected("Installation directory has immutable or append-only flags: $canonical")
            }
            if ((currentStat.mode and S_IRWXU) != S_IRWXU || access(canonical, R_OK or W_OK or X_OK) != 0) {
                return OptionalDirOpenResult.Rejected("Installation directory is not writable by current user: $canonical")
            }
            when (val fs = host.checkFilesystemFd(currentFd)) {
                PosixFsCheckResult.LocalSupported -> Unit
                is PosixFsCheckResult.Rejected -> return OptionalDirOpenResult.Rejected(fs.detail)
            }
            val dirMountId = host.mountIdOfFd(currentFd)
            if (host.osPlatform == OsPlatform.Linux && dirMountId == null) {
                return OptionalDirOpenResult.Rejected("Unable to read verified mount ID for open installation directory: $canonical")
            }
            handedOff = true
            return OptionalDirOpenResult.Opened(
                VerifiedOpenDirectory(
                    fd = currentFd,
                    stat = currentStat,
                    canonicalPath = canonical,
                    mountId = dirMountId,
                ),
            )
        } finally {
            if (!handedOff) closeRetryEintr(currentFd)
        }
    }

    private fun openVerifiedParentChainReadOnly(parentPath: String): ParentChainOpenResult {
        val normalized = normalizeAbsolutePosixPath(parentPath)
            ?: return ParentChainOpenResult.Rejected(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Invalid parent path: $parentPath",
            )
        val segments = splitPathSegments(normalized)
        if (segments.size > PosixMaxPathDepth) {
            return ParentChainOpenResult.Rejected(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Parent path depth exceeded: $normalized",
            )
        }
        val rootFd = openRetryEintr("/", O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
        if (rootFd < 0) {
            val code = errno
            return ParentChainOpenResult.Rejected(
                reason = if (isTransientPosixErrno(code)) {
                    KodexEligibilityRejectionReason.TransientIoFailure
                } else {
                    KodexEligibilityRejectionReason.PathResolutionFailed
                },
                detail = "Cannot open '/' (${formatPosixErrno(code)}).",
            )
        }
        var currentFd = rootFd
        var currentStat = host.statFd(rootFd) ?: run {
            val code = errno
            closeRetryEintr(rootFd)
            return ParentChainOpenResult.Rejected(
                reason = if (isTransientPosixErrno(code)) {
                    KodexEligibilityRejectionReason.TransientIoFailure
                } else {
                    KodexEligibilityRejectionReason.PathResolutionFailed
                },
                detail = "fstat failed on '/' (${formatPosixErrno(code)}).",
            )
        }
        var currentPath = "/"
        var handedOff = false
        try {
            for (segment in segments) {
                val nextPath = joinPosixChild(currentPath, segment)
                val fd = host.openAtNoFollow(currentFd, currentPath, segment, O_RDONLY or O_DIRECTORY)
                if (fd < 0) {
                    val code = errno
                    if (code == ENOENT) return ParentChainOpenResult.Absent
                    val mapped = mapDirectoryOpenFailure(nextPath, code)
                    return ParentChainOpenResult.Rejected(mapped.reason, mapped.detail)
                }
                val st = host.statFd(fd)
                if (st == null || !st.isDirectory) {
                    closeRetryEintr(fd)
                    return ParentChainOpenResult.Rejected(
                        reason = KodexEligibilityRejectionReason.NonRegularEntry,
                        detail = "Parent path component is not a directory: $nextPath",
                    )
                }
                closeRetryEintr(currentFd)
                currentFd = fd
                currentStat = st
                currentPath = nextPath
            }
            val canonical = resolveAndVerifyOpenDirPath(currentFd, currentPath, requireKernelPath = false)
                ?: return ParentChainOpenResult.Rejected(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Could not verify open parent directory path: $currentPath",
                )
            val mountId = host.mountIdOfFd(currentFd)
            handedOff = true
            return ParentChainOpenResult.Opened(
                fd = currentFd,
                stat = currentStat,
                canonicalPath = canonical,
                mountId = mountId,
            )
        } finally {
            if (!handedOff) closeRetryEintr(currentFd)
        }
    }

    private fun verifyDirectoryMatchesExpectedIdentity(
        dirFd: Int,
        dirStat: PosixStatSnapshot,
        dirCanonicalPath: String,
        dirMountId: Long?,
        expectedDirIdentity: KodexDirectoryIdentity,
        expectedMountId: Long?,
    ): String? {
        if (formatPosixNodeId(dirStat.ino) != expectedDirIdentity.directoryId) {
            return "Installation directory inode no longer matches expected directory identity."
        }
        if (expectedMountId != null && dirMountId != expectedMountId) {
            return "Installation directory mount ID changed from expected mount."
        }
        return if (expectedDirIdentity.volumeId.startsWith(LinuxExt4VolumeIdPrefix)) {
            if (host.osPlatform != OsPlatform.Linux) {
                return "Linux ext4 volume identity is unsupported on ${host.osPlatform}."
            }
            val volInfo = host.inspectLinuxVolumeEvidence(dirFd, dirStat, dirCanonicalPath)
            val ext4 = volInfo?.evidence as? KodexLinuxVolumeEvidence.Ext4Uuid
                ?: return "Unable to re-verify Linux ext4 filesystem UUID on installation directory."
            if (ext4.volumeId != expectedDirIdentity.volumeId) {
                "Installation directory ext4 filesystem UUID does not match expected volume."
            } else if (expectedMountId != null && ext4.mountId != expectedMountId) {
                "Installation directory mount ID changed during ext4 volume verification."
            } else {
                null
            }
        } else if (formatPosixVolumeId(dirStat.dev) != expectedDirIdentity.volumeId) {
            "Installation directory device ID no longer matches expected volume identity."
        } else {
            null
        }
    }

    private fun validateDirectoryNode(
        fd: Int,
        stat: PosixStatSnapshot,
        path: String,
        currentUid: UInt,
        isLeafInstallDir: Boolean,
    ): KodexInstallationEligibility.ReadOnlyOrUnsupported? {
        if (!stat.isDirectory) {
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.NonRegularEntry,
                detail = "Path component is not a directory: $path",
            )
        }
        if (isLeafInstallDir) {
            if (stat.uid != currentUid) {
                return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                    detail = "Installation directory '$path' must be owned by the current user.",
                )
            }
            if ((stat.mode and (S_ISUID or S_ISGID or S_ISVTX)) != 0) {
                return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                    detail = "Installation directory '$path' has forbidden setuid, setgid, or sticky bits.",
                )
            }
        } else {
            if (stat.uid != 0u && stat.uid != currentUid) {
                return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                    detail = "Ancestor directory '$path' is owned by another non-root user (uid ${stat.uid}).",
                )
            }
        }

        if ((stat.mode and S_IWOTH) != 0) {
            val reason = if ((stat.mode and S_ISVTX) != 0) {
                KodexEligibilityRejectionReason.TemporaryOrSharedLocation
            } else {
                KodexEligibilityRejectionReason.OwnerOrAclViolation
            }
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = reason,
                detail = "Directory '$path' is world-writable.",
            )
        }
        if ((stat.mode and S_IWGRP) != 0) {
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                detail = "Directory '$path' is group-writable and could be replaced by another user.",
            )
        }
        val acl = host.checkAclFd(
            fd = fd,
            currentUid = currentUid,
            requirePrivate = false,
            isDirectory = true,
        )
        if (acl is PosixAclCheckResult.Violation) {
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                detail = "ACL violation on '$path': ${acl.detail}",
            )
        }
        return null
    }

    private fun resolveAndVerifyOpenDirPath(
        fd: Int,
        walkedPath: String,
        requireKernelPath: Boolean,
    ): String? {
        val fdPath = when (val resolved = host.canonicalPathOfFd(fd)) {
            is PosixFdPathResult.Resolved -> resolved.path
            PosixFdPathResult.DeletedOrInvalid -> return null
            PosixFdPathResult.Unavailable -> return if (requireKernelPath) null else walkedPath
        }
        if (fdPath.isEmpty() || '\u0000' in fdPath || !fdPath.startsWith('/')) return null
        val normalizedFdPath = normalizeAbsolutePosixPath(fdPath) ?: return null
        val matches = if (host.caseInsensitivePathMatch) {
            normalizedFdPath.equals(walkedPath, ignoreCase = true)
        } else {
            normalizedFdPath == walkedPath
        }
        return if (matches) normalizedFdPath else null
    }

    private fun verifyOpenDirectoryStillPinned(dir: VerifiedOpenDirectory) {
        val now = host.statFd(dir.fd)
            ?: throw IOException("fstat failed on verified directory '${dir.canonicalPath}' (${formatPosixErrno(errno)}).")
        if (!now.isDirectory || now.dev != dir.stat.dev || now.ino != dir.stat.ino) {
            throw IOException("Verified directory descriptor identity changed: ${dir.canonicalPath}")
        }
        if (dir.mountId != null && host.mountIdOfFd(dir.fd) != dir.mountId) {
            throw IOException("Verified directory mount ID changed concurrently: ${dir.canonicalPath}")
        }
        val fdPath = when (val resolved = host.canonicalPathOfFd(dir.fd)) {
            is PosixFdPathResult.Resolved -> resolved.path
            PosixFdPathResult.DeletedOrInvalid,
            PosixFdPathResult.Unavailable,
            -> throw IOException("Could not verify kernel path of open directory: ${dir.canonicalPath}")
        }
        val normalized = normalizeAbsolutePosixPath(fdPath)
        val matches = normalized != null && if (host.caseInsensitivePathMatch) {
            normalized.equals(dir.canonicalPath, ignoreCase = true)
        } else {
            normalized == dir.canonicalPath
        }
        if (!matches) {
            throw IOException("Verified directory was moved or unlinked concurrently: ${dir.canonicalPath}")
        }
    }

    private fun mapDirectoryOpenFailure(
        path: String,
        code: Int,
    ): KodexInstallationEligibility.ReadOnlyOrUnsupported = when (code) {
        ELOOP -> KodexInstallationEligibility.ReadOnlyOrUnsupported(
            reason = KodexEligibilityRejectionReason.SymlinkOrReparsePoint,
            detail = "Symbolic link encountered in installation path: $path",
        )
        ENOTDIR -> {
            val st = host.lstatPath(path)
            if (st != null && st.isSymlink) {
                KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.SymlinkOrReparsePoint,
                    detail = "Symbolic link encountered in installation path: $path",
                )
            } else {
                KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.NonRegularEntry,
                    detail = "Non-directory path component encountered: $path",
                )
            }
        }
        EACCES, EPERM -> KodexInstallationEligibility.ReadOnlyOrUnsupported(
            reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
            detail = "Permission denied traversing installation path '$path' (${formatPosixErrno(code)}).",
        )
        else -> KodexInstallationEligibility.ReadOnlyOrUnsupported(
            reason = if (isTransientPosixErrno(code)) {
                KodexEligibilityRejectionReason.TransientIoFailure
            } else {
                KodexEligibilityRejectionReason.PathResolutionFailed
            },
            detail = "Failed to inspect path component '$path' (${formatPosixErrno(code)}).",
        )
    }

    private fun isTemporaryOrSharedPathReason(normalizedPath: String): String? {
        for (prefix in PosixTemporaryOrSharedPrefixes) {
            if (isSameOrUnderPath(normalizedPath, prefix)) {
                return "Installation path '$normalizedPath' resides in temporary or shared location '$prefix'."
            }
        }
        for (envName in PosixTempEnvVariables) {
            val raw = getenv(envName)?.toKString() ?: continue
            val normalizedEnv = normalizeAbsolutePosixPath(raw) ?: continue
            if (normalizedEnv != "/" && isSameOrUnderPath(normalizedPath, normalizedEnv)) {
                return "Installation path '$normalizedPath' resides in temporary directory $envName ('$normalizedEnv')."
            }
            val envFd = openRetryEintr(normalizedEnv, O_RDONLY or O_DIRECTORY or O_CLOEXEC)
            if (envFd >= 0) {
                val resolvedEnv = try {
                    (host.canonicalPathOfFd(envFd) as? PosixFdPathResult.Resolved)
                        ?.path
                        ?.let(::normalizeAbsolutePosixPath)
                } finally {
                    closeRetryEintr(envFd)
                }
                if (resolvedEnv != null && resolvedEnv != "/" && isSameOrUnderPath(normalizedPath, resolvedEnv)) {
                    return "Installation path '$normalizedPath' resides in resolved temporary directory $envName ('$resolvedEnv')."
                }
            }
        }
        return null
    }

    private fun isOfficialDefaultDirectoryMatch(
        canonicalInstallDir: String,
        existingDirStat: PosixStatSnapshot?,
    ): Boolean {
        val officialPath = resolveOfficialDefaultDir { name -> getenv(name)?.toKString() } ?: return false
        val normalizedOfficial = normalizeAbsolutePosixPath(officialPath.toString()) ?: return false

        // Always compare live kernel (st_dev, st_ino) directly without mount ID or receipt keys so
        // bind-mount aliases of the official directory cannot bypass official-path exclusivity.
        val officialFd = openRetryEintr(normalizedOfficial, O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
        if (officialFd >= 0) {
            try {
                val st = host.statFd(officialFd)
                if (st != null && st.isDirectory) {
                    if (existingDirStat != null) {
                        return existingDirStat.dev == st.dev && existingDirStat.ino == st.ino
                    }
                    val officialCanonical = (host.canonicalPathOfFd(officialFd) as? PosixFdPathResult.Resolved)
                        ?.path
                        ?.let(::normalizeAbsolutePosixPath)
                        ?: normalizedOfficial
                    return samePosixPath(canonicalInstallDir, officialCanonical)
                }
            } finally {
                closeRetryEintr(officialFd)
            }
        }

        val canonicalOfficial = canonicalizeExistingAncestorPrefix(normalizedOfficial)
        return samePosixPath(canonicalInstallDir, canonicalOfficial)
    }

    private fun canonicalizeExistingAncestorPrefix(normalizedPath: String): String {
        val segments = splitPathSegments(normalizedPath)
        var deepestFd = -1
        var firstMissing = segments.size
        var builtPath = ""
        try {
            for (index in segments.indices) {
                builtPath = "$builtPath/${segments[index]}"
                val fd = openRetryEintr(builtPath, O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
                if (fd < 0) {
                    firstMissing = index
                    break
                }
                if (deepestFd >= 0) closeRetryEintr(deepestFd)
                deepestFd = fd
            }
            if (deepestFd < 0) return normalizedPath
            val resolvedPrefix = (host.canonicalPathOfFd(deepestFd) as? PosixFdPathResult.Resolved)
                ?.path
                ?.let(::normalizeAbsolutePosixPath)
                ?: return normalizedPath
            if (firstMissing >= segments.size) return resolvedPrefix
            val tail = segments.subList(firstMissing, segments.size).joinToString("/")
            return if (resolvedPrefix == "/") "/$tail" else "$resolvedPrefix/$tail"
        } finally {
            if (deepestFd >= 0) closeRetryEintr(deepestFd)
        }
    }

    private fun isSameOrUnderPath(candidate: String, prefix: String): Boolean {
        if (samePosixPath(candidate, prefix)) return true
        val prefixSlash = if (prefix == "/") "/" else "$prefix/"
        return if (host.caseInsensitivePathMatch) {
            candidate.startsWith(prefixSlash, ignoreCase = true)
        } else {
            candidate.startsWith(prefixSlash)
        }
    }

    private fun samePosixPath(left: String, right: String): Boolean =
        if (host.caseInsensitivePathMatch) left.equals(right, ignoreCase = true) else left == right

    private fun samePosixParentPath(left: String, right: String): Boolean {
        val normLeft = normalizeAbsolutePosixPath(left) ?: return false
        val normRight = normalizeAbsolutePosixPath(right) ?: return false
        return samePosixPath(normLeft, normRight)
    }
}

private data class SplitAbsoluteFilePath(
    val parentPath: String,
    val fileName: String,
)

private data class VerifiedOpenDirectory(
    val fd: Int,
    val stat: PosixStatSnapshot,
    val canonicalPath: String,
    val mountId: Long?,
)

private sealed interface OptionalDirOpenResult {
    data object Absent : OptionalDirOpenResult
    data class Opened(val dir: VerifiedOpenDirectory) : OptionalDirOpenResult
    data class Rejected(val detail: String) : OptionalDirOpenResult
}

private sealed interface ParentChainOpenResult {
    data object Absent : ParentChainOpenResult
    data class Opened(
        val fd: Int,
        val stat: PosixStatSnapshot,
        val canonicalPath: String,
        val mountId: Long?,
    ) : ParentChainOpenResult
    data class Rejected(
        val reason: KodexEligibilityRejectionReason,
        val detail: String,
    ) : ParentChainOpenResult
}

private fun isValidSingleFileName(fileName: String): Boolean =
    fileName.isNotEmpty() && fileName != "." && fileName != ".." && '/' !in fileName && '\u0000' !in fileName

private fun requireValidSingleFileName(fileName: String) {
    require(isValidSingleFileName(fileName)) {
        "Invalid single-segment POSIX filename: $fileName"
    }
}

internal fun normalizeAbsolutePosixPath(raw: String): String? {
    if (raw.isEmpty() || '\u0000' in raw || !raw.startsWith('/')) return null
    val parts = raw.split('/')
    val clean = mutableListOf<String>()
    for (part in parts) {
        if (part.isEmpty() || part == ".") continue
        if (part == "..") return null
        clean.add(part)
    }
    return if (clean.isEmpty()) "/" else "/" + clean.joinToString("/")
}

private fun splitPathSegments(normalizedAbsolutePath: String): List<String> =
    if (normalizedAbsolutePath == "/") emptyList() else normalizedAbsolutePath.substring(1).split('/')

private fun splitAbsoluteFilePath(path: Path): SplitAbsoluteFilePath? {
    val normalized = normalizeAbsolutePosixPath(path.toString()) ?: return null
    if (normalized == "/") return null
    val lastSlash = normalized.lastIndexOf('/')
    if (lastSlash < 0) return null
    val fileName = normalized.substring(lastSlash + 1)
    if (fileName.isEmpty() || fileName == "." || fileName == "..") return null
    val parent = if (lastSlash == 0) "/" else normalized.substring(0, lastSlash)
    return SplitAbsoluteFilePath(parentPath = parent, fileName = fileName)
}

internal fun joinPosixChild(parentCanonical: String, childName: String): String =
    if (parentCanonical == "/") "/$childName" else "$parentCanonical/$childName"
