@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import org.kotlincrypto.hash.sha2.SHA256
import platform.linux.AT_SECURE
import platform.linux.ST_RDONLY
import platform.linux.fgetxattr
import platform.linux.flock
import platform.linux.fstatfs
import platform.linux.fstatvfs
import platform.linux.getauxval
import platform.linux.statfs
import platform.linux.statvfs
import platform.posix.EINTR
import platform.posix.ENODATA
import platform.posix.ENOTSUP
import platform.posix.EOPNOTSUPP
import platform.posix.O_CLOEXEC
import platform.posix.O_DIRECTORY
import platform.posix.O_NOFOLLOW
import platform.posix.O_RDONLY
import platform.posix.errno
import platform.posix.fstat
import platform.posix.fsync
import platform.posix.getegid
import platform.posix.geteuid
import platform.posix.getgid
import platform.posix.getuid
import platform.posix.link
import platform.posix.lstat
import platform.posix.readlink
import platform.posix.rename
import platform.posix.stat
import platform.posix.unlink

private const val LinuxProcSuperMagic: Long = 0x9FA0L
private const val LinuxTmpfsMagic: Long = 0x01021994L
private const val LinuxRamfsMagic: Long = 0x858458F6L

// Linux kernel UAPI ST_NOEXEC (0x8) from <bits/statvfs.h>, omitted by platform.linux without _GNU_SOURCE.
private const val LinuxStNoExecFlag: ULong = 0x8UL

// Verified local POSIX filesystems supporting ownership, hardlinks, fsync, and atomic rename.
private val LinuxSupportedLocalFsMagics: Set<Long> = setOf(
    0xEF53L, // ext2 / ext3 / ext4
    0x58465342L, // xfs
    0x9123683EL, // btrfs
    0x2FC12FC1L, // zfs
    0xF2F52010L, // f2fs
    0xCA451A4EL, // bcachefs
    0x3153464AL, // jfs
    0x52654973L, // reiserfs
)

private const val LinuxAclVersion2: Int = 2
private const val LinuxAclTagUserObj: Int = 0x01
private const val LinuxAclTagUser: Int = 0x02
private const val LinuxAclTagGroupObj: Int = 0x04
private const val LinuxAclTagGroup: Int = 0x08
private const val LinuxAclTagMask: Int = 0x10
private const val LinuxAclTagOther: Int = 0x20
private const val LinuxAclPermRead: Int = 0x04
private const val LinuxAclPermWrite: Int = 0x02
private const val LinuxAclPermExec: Int = 0x01
private const val LinuxMaxAclXattrBytes: Int = 64 * 1024
private const val LinuxProcStatusMaxBytes: Int = 64 * 1024
private const val LinuxProcExeReadBufferBytes: Int = 64 * 1024
private const val LinuxReadlinkBufferBytes: Int = 4096

private val LinuxKodexInstallationPlatformPort: KodexInstallationPlatformPort =
    PosixKodexInstallationPlatformPort(LinuxKodexInstallationHost)

internal actual fun kodexInstallationPlatform(): KodexInstallationPlatformPort =
    LinuxKodexInstallationPlatformPort

private object LinuxKodexInstallationHost : PosixInstallationHost {

    override val osPlatform: OsPlatform = OsPlatform.Linux
    override val caseInsensitivePathMatch: Boolean = false

    override fun isElevatedProcess(): Boolean {
        val uid = getuid()
        val euid = geteuid()
        val gid = getgid()
        val egid = getegid()
        if (uid == 0u || euid == 0u || uid != euid || gid != egid) return true
        if (getauxval(AT_SECURE.toULong()) != 0UL) return true
        return hasNonZeroOrUnverifiableEffectiveCapabilities()
    }

    override fun statFd(fd: Int): PosixStatSnapshot? = memScoped {
        val st = alloc<stat>()
        while (true) {
            if (fstat(fd, st.ptr) == 0) break
            if (errno != EINTR) return@memScoped null
        }
        st.toPosixSnapshot()
    }

    override fun lstatPath(path: String): PosixStatSnapshot? = memScoped {
        val st = alloc<stat>()
        while (true) {
            if (lstat(path, st.ptr) == 0) break
            if (errno != EINTR) return@memScoped null
        }
        st.toPosixSnapshot()
    }

    override fun checkFilesystemFd(fd: Int): PosixFsCheckResult = memScoped {
        val fs = alloc<statfs>()
        while (true) {
            if (fstatfs(fd, fs.ptr) == 0) break
            if (errno != EINTR) {
                return@memScoped PosixFsCheckResult.Rejected(
                    reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                    detail = "fstatfs failed on installation directory (${formatPosixErrno(errno)}).",
                )
            }
        }
        val vfs = alloc<statvfs>()
        while (true) {
            if (fstatvfs(fd, vfs.ptr) == 0) break
            if (errno != EINTR) {
                return@memScoped PosixFsCheckResult.Rejected(
                    reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                    detail = "fstatvfs failed on installation directory (${formatPosixErrno(errno)}).",
                )
            }
        }
        if ((vfs.f_flag and ST_RDONLY.toULong()) != 0UL) {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
                detail = "Installation filesystem is mounted read-only.",
            )
        }
        if ((vfs.f_flag and LinuxStNoExecFlag) != 0UL) {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                detail = "Installation filesystem is mounted noexec.",
            )
        }
        if (fs.f_type == LinuxTmpfsMagic || fs.f_type == LinuxRamfsMagic) {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.TemporaryOrSharedLocation,
                detail = "Memory-backed temporary filesystem (magic 0x${fs.f_type.toULong().toString(16)}) cannot host managed installations.",
            )
        }
        if (fs.f_type !in LinuxSupportedLocalFsMagics) {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                detail = "Filesystem type 0x${fs.f_type.toULong().toString(16)} is not a verified local POSIX filesystem.",
            )
        }
        PosixFsCheckResult.LocalSupported
    }

    override fun isExecutableMount(fd: Int): Boolean = memScoped {
        val vfs = alloc<statvfs>()
        while (true) {
            if (fstatvfs(fd, vfs.ptr) == 0) break
            if (errno != EINTR) return@memScoped false
        }
        (vfs.f_flag and LinuxStNoExecFlag) == 0UL
    }

    override fun checkAclFd(
        fd: Int,
        currentUid: UInt,
        requirePrivate: Boolean,
        isDirectory: Boolean,
    ): PosixAclCheckResult {
        val accessCheck = checkLinuxPosixAclXattr(
            fd = fd,
            xattrName = "system.posix_acl_access",
            currentUid = currentUid,
            requirePrivate = requirePrivate,
        )
        if (accessCheck !is PosixAclCheckResult.Ok) return accessCheck
        if (isDirectory) {
            val defaultCheck = checkLinuxPosixAclXattr(
                fd = fd,
                xattrName = "system.posix_acl_default",
                currentUid = currentUid,
                requirePrivate = requirePrivate,
            )
            if (defaultCheck !is PosixAclCheckResult.Ok) return defaultCheck
        }
        return PosixAclCheckResult.Ok
    }

    override fun flockFd(fd: Int, operation: Int): Int = flock(fd, operation)

    override fun syncFd(fd: Int): Int {
        while (true) {
            val rc = fsync(fd)
            if (rc == 0 || errno != EINTR) return rc
        }
    }

    override fun linkNoFollow(
        parentDirFd: Int,
        entryPath: String,
        entryName: String,
        backupPath: String,
        backupName: String,
    ): Int {
        // On Linux, link(2) never follows a symbolic link in the source path.
        return link(entryPath, backupPath)
    }

    override fun renameInDir(
        parentDirFd: Int,
        sourcePath: String,
        sourceName: String,
        targetPath: String,
        targetName: String,
    ): Int = rename(sourcePath, targetPath)

    override fun unlinkInDir(
        parentDirFd: Int,
        path: String,
        name: String,
    ): Int = unlink(path)

    override fun canonicalPathOfFd(fd: Int): PosixFdPathResult {
        if (!verifyRealLinuxProcfs()) return PosixFdPathResult.Unavailable
        return memScoped {
            val buffer = allocArray<ByteVar>(LinuxReadlinkBufferBytes)
            val length = readlink("/proc/self/fd/$fd", buffer, (LinuxReadlinkBufferBytes - 1).toULong())
            if (length <= 0L || length >= (LinuxReadlinkBufferBytes - 1).toLong()) {
                return@memScoped PosixFdPathResult.DeletedOrInvalid
            }
            buffer[length.toInt()] = 0
            val resolved = buffer.toKString()
            if (resolved.isEmpty() || resolved.endsWith(" (deleted)")) {
                PosixFdPathResult.DeletedOrInvalid
            } else {
                PosixFdPathResult.Resolved(resolved)
            }
        }
    }

    override fun inspectRunningImage(compiledVersion: String): KodexRunningImageIdentity {
        if (!verifyRealLinuxProcfs()) {
            return KodexRunningImageIdentity(
                compiledVersion = compiledVersion,
                evidence = KodexRunningImageEvidence.Unavailable(
                    reason = "Verified procfs (/proc) is unavailable; cannot establish Linux running-image identity.",
                ),
            )
        }
        val fd = openRetryEintr("/proc/self/exe", O_RDONLY or O_CLOEXEC)
        if (fd < 0) {
            return KodexRunningImageIdentity(
                compiledVersion = compiledVersion,
                evidence = KodexRunningImageEvidence.Unavailable(
                    reason = "Unable to open /proc/self/exe directly (${formatPosixErrno(errno)}).",
                ),
            )
        }
        return try {
            val before = statFd(fd)
                ?: return KodexRunningImageIdentity(
                    compiledVersion = compiledVersion,
                    evidence = KodexRunningImageEvidence.Unavailable(
                        reason = "fstat failed on /proc/self/exe (${formatPosixErrno(errno)}).",
                    ),
                )
            if (!before.isRegularFile || before.size !in 1L..MaxKodexInstallationBinaryBytes) {
                return KodexRunningImageIdentity(
                    compiledVersion = compiledVersion,
                    evidence = KodexRunningImageEvidence.Unavailable(
                        reason = "/proc/self/exe is not a valid regular executable file (size=${before.size}).",
                    ),
                )
            }
            val digest = SHA256()
            val buffer = ByteArray(LinuxProcExeReadBufferBytes)
            var totalBytes = 0L
            while (true) {
                val remaining = MaxKodexInstallationBinaryBytes - totalBytes
                val toRead = minOf(buffer.size.toLong(), remaining + 1L).toInt()
                val got = readChunkRetryEintr(fd, buffer, 0, toRead)
                if (got < 0L) {
                    return KodexRunningImageIdentity(
                        compiledVersion = compiledVersion,
                        evidence = KodexRunningImageEvidence.Unavailable(
                            reason = "Read failed on /proc/self/exe (${formatPosixErrno(errno)}).",
                        ),
                    )
                }
                if (got == 0L) break
                totalBytes += got
                if (totalBytes > MaxKodexInstallationBinaryBytes) {
                    return KodexRunningImageIdentity(
                        compiledVersion = compiledVersion,
                        evidence = KodexRunningImageEvidence.Unavailable(
                            reason = "/proc/self/exe exceeded maximum allowed binary size.",
                        ),
                    )
                }
                digest.update(buffer, 0, got.toInt())
            }
            val after = statFd(fd)
                ?: return KodexRunningImageIdentity(
                    compiledVersion = compiledVersion,
                    evidence = KodexRunningImageEvidence.Unavailable(
                        reason = "Post-read fstat failed on /proc/self/exe (${formatPosixErrno(errno)}).",
                    ),
                )
            if (!after.isRegularFile || after.dev != before.dev || after.ino != before.ino ||
                after.size != before.size || totalBytes != after.size
            ) {
                return KodexRunningImageIdentity(
                    compiledVersion = compiledVersion,
                    evidence = KodexRunningImageEvidence.Unavailable(
                        reason = "/proc/self/exe metadata changed while hashing.",
                    ),
                )
            }
            KodexRunningImageIdentity(
                compiledVersion = compiledVersion,
                evidence = KodexRunningImageEvidence.LinuxProcSelfExe(
                    fileIdentity = KodexFileIdentity(
                        volumeId = formatPosixVolumeId(before.dev),
                        fileId = formatPosixNodeId(before.ino),
                        hardLinkCount = before.nlink,
                    ),
                    sha256 = digest.digest().toHexString(),
                    size = totalBytes,
                ),
            )
        } finally {
            closeRetryEintr(fd)
        }
    }

    override fun createImageEvidenceCollector(): PosixImageEvidenceCollector? = null

    override fun readImageEvidenceFromFd(fd: Int, fileSize: Long): KodexFileImageEvidence? = null
}

private fun stat.toPosixSnapshot(): PosixStatSnapshot = PosixStatSnapshot(
    dev = st_dev,
    ino = st_ino,
    mode = st_mode.toInt(),
    nlink = st_nlink.toLong(),
    uid = st_uid,
    gid = st_gid,
    size = st_size,
    mtimeEpochMs = st_mtim.tv_sec * 1_000L + st_mtim.tv_nsec / 1_000_000L,
    hasImmutableOrAppendFlag = false,
)

private fun verifyRealLinuxProcfs(): Boolean {
    val procFd = openRetryEintr("/proc", O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
    if (procFd < 0) return false
    val procValid = try {
        isProcfsFd(procFd)
    } finally {
        closeRetryEintr(procFd)
    }
    if (!procValid) return false

    val selfFd = openRetryEintr("/proc/self", O_RDONLY or O_DIRECTORY or O_CLOEXEC)
    if (selfFd < 0) return false
    return try {
        isProcfsFd(selfFd)
    } finally {
        closeRetryEintr(selfFd)
    }
}

private fun isProcfsFd(fd: Int): Boolean = memScoped {
    val fs = alloc<statfs>()
    while (true) {
        if (fstatfs(fd, fs.ptr) == 0) break
        if (errno != EINTR) return@memScoped false
    }
    fs.f_type == LinuxProcSuperMagic
}

private fun hasNonZeroOrUnverifiableEffectiveCapabilities(): Boolean {
    if (!verifyRealLinuxProcfs()) return true
    val fd = openRetryEintr("/proc/self/status", O_RDONLY or O_NOFOLLOW or O_CLOEXEC)
    if (fd < 0) return true
    val raw = try {
        readExactBoundedFromFd(fd, LinuxProcStatusMaxBytes)
    } finally {
        closeRetryEintr(fd)
    } ?: return true
    val text = try {
        raw.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        return true
    }
    val capEff = extractLinuxCapabilityHex(text, "CapEff:") ?: return true
    val capPrm = extractLinuxCapabilityHex(text, "CapPrm:") ?: return true
    return !capEff.all { it == '0' } || !capPrm.all { it == '0' }
}

private fun extractLinuxCapabilityHex(statusText: String, prefix: String): String? {
    val line = statusText.lineSequence().firstOrNull { it.startsWith(prefix) } ?: return null
    val hex = line.substringAfter(':').trim()
    return hex.takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' } }
}

private fun checkLinuxPosixAclXattr(
    fd: Int,
    xattrName: String,
    currentUid: UInt,
    requirePrivate: Boolean,
): PosixAclCheckResult {
    val size = fgetxattr(fd, xattrName, null, 0UL)
    if (size < 0L) {
        val code = errno
        return if (code == ENODATA || code == ENOTSUP || code == EOPNOTSUPP) {
            PosixAclCheckResult.Ok
        } else {
            PosixAclCheckResult.Violation("Unable to inspect $xattrName (${formatPosixErrno(code)}).")
        }
    }
    if (size == 0L) return PosixAclCheckResult.Ok
    if (size > LinuxMaxAclXattrBytes.toLong()) {
        return PosixAclCheckResult.Violation("$xattrName exceeds $LinuxMaxAclXattrBytes bytes.")
    }
    val bytes = ByteArray(size.toInt())
    val got = bytes.usePinned { pinned ->
        fgetxattr(fd, xattrName, pinned.addressOf(0), bytes.size.toULong())
    }
    if (got < 0L) {
        val code = errno
        return if (code == ENODATA || code == ENOTSUP || code == EOPNOTSUPP) {
            PosixAclCheckResult.Ok
        } else {
            PosixAclCheckResult.Violation("Failed reading $xattrName (${formatPosixErrno(code)}).")
        }
    }
    return validateLinuxPosixAclPayload(
        bytes = bytes,
        length = got.toInt(),
        xattrName = xattrName,
        currentUid = currentUid,
        requirePrivate = requirePrivate,
    )
}

private fun validateLinuxPosixAclPayload(
    bytes: ByteArray,
    length: Int,
    xattrName: String,
    currentUid: UInt,
    requirePrivate: Boolean,
): PosixAclCheckResult {
    if (length < 4 || (length - 4) % 8 != 0) {
        return PosixAclCheckResult.Violation("Malformed POSIX ACL payload in $xattrName.")
    }
    val version = readLinuxInt32Le(bytes, 0)
    if (version != LinuxAclVersion2) {
        return PosixAclCheckResult.Violation("Unsupported POSIX ACL version $version in $xattrName.")
    }
    val entryCount = (length - 4) / 8
    var maskPerm = LinuxAclPermRead or LinuxAclPermWrite or LinuxAclPermExec
    for (index in 0 until entryCount) {
        val base = 4 + index * 8
        val tag = readLinuxUInt16Le(bytes, base)
        val perm = readLinuxUInt16Le(bytes, base + 2)
        if (tag == LinuxAclTagMask) {
            maskPerm = perm
        }
    }
    val forbiddenMask = if (requirePrivate) {
        LinuxAclPermRead or LinuxAclPermWrite or LinuxAclPermExec
    } else {
        LinuxAclPermWrite
    }
    for (index in 0 until entryCount) {
        val base = 4 + index * 8
        val tag = readLinuxUInt16Le(bytes, base)
        val perm = readLinuxUInt16Le(bytes, base + 2)
        val id = readLinuxUInt32Le(bytes, base + 4)
        when (tag) {
            LinuxAclTagUserObj, LinuxAclTagMask -> Unit
            LinuxAclTagUser -> {
                if (id != currentUid && (perm and maskPerm and forbiddenMask) != 0) {
                    return PosixAclCheckResult.Violation("$xattrName grants non-owner user uid=$id forbidden permissions.")
                }
            }
            LinuxAclTagGroupObj, LinuxAclTagGroup -> {
                if ((perm and maskPerm and forbiddenMask) != 0) {
                    return PosixAclCheckResult.Violation("$xattrName grants group forbidden permissions.")
                }
            }
            LinuxAclTagOther -> {
                if ((perm and forbiddenMask) != 0) {
                    return PosixAclCheckResult.Violation("$xattrName grants others forbidden permissions.")
                }
            }
            else -> return PosixAclCheckResult.Violation("Unknown POSIX ACL entry tag 0x${tag.toString(16)} in $xattrName.")
        }
    }
    return PosixAclCheckResult.Ok
}

private fun readLinuxUInt16Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun readLinuxInt32Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

private fun readLinuxUInt32Le(bytes: ByteArray, offset: Int): UInt =
    readLinuxInt32Le(bytes, offset).toUInt()
