@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.clientagent.regular.agent_linux_clear_nonblock
import io.github.stream29.kodex.clientagent.regular.agent_linux_dev_major_minor
import io.github.stream29.kodex.clientagent.regular.agent_linux_environ
import io.github.stream29.kodex.clientagent.regular.agent_linux_fexecve
import io.github.stream29.kodex.clientagent.regular.agent_linux_flock_nb
import io.github.stream29.kodex.clientagent.regular.agent_linux_fstatat_nofollow
import io.github.stream29.kodex.clientagent.regular.agent_linux_fsync
import io.github.stream29.kodex.clientagent.regular.agent_linux_funlock
import io.github.stream29.kodex.clientagent.regular.agent_linux_get_fs_uuid
import io.github.stream29.kodex.clientagent.regular.agent_linux_linkat_nofollow
import io.github.stream29.kodex.clientagent.regular.agent_linux_mkdirat
import io.github.stream29.kodex.clientagent.regular.agent_linux_openat_nofollow
import io.github.stream29.kodex.clientagent.regular.agent_linux_renameat
import io.github.stream29.kodex.clientagent.regular.agent_linux_unlinkat
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.ProcessHandoffException
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import org.kotlincrypto.hash.sha2.SHA256
import platform.linux.AT_SECURE
import platform.linux.ST_RDONLY
import platform.linux.fgetxattr
import platform.linux.fstatfs
import platform.linux.fstatvfs
import platform.linux.getauxval
import platform.linux.statfs
import platform.linux.statvfs
import platform.posix.EINTR
import platform.posix.ENODATA
import platform.posix.ENOENT
import platform.posix.ENOTSUP
import platform.posix.EOPNOTSUPP
import platform.posix.O_CLOEXEC
import platform.posix.O_DIRECTORY
import platform.posix.O_NOFOLLOW
import platform.posix.O_NONBLOCK
import platform.posix.O_RDONLY
import platform.posix.S_IRUSR
import platform.posix.S_ISGID
import platform.posix.S_ISUID
import platform.posix.S_IWGRP
import platform.posix.S_IWOTH
import platform.posix.S_IXUSR
import platform.posix.errno
import platform.posix.fstat
import platform.posix.getegid
import platform.posix.geteuid
import platform.posix.getgid
import platform.posix.getuid
import platform.posix.lstat
import platform.posix.readlink
import platform.posix.stat

private const val LinuxProcSuperMagic: Long = 0x9FA0L
private const val LinuxTmpfsMagic: Long = 0x01021994L
private const val LinuxRamfsMagic: Long = 0x858458F6L
private const val LinuxOverlayFsMagic: Long = 0x794C7630L
private const val LinuxExt4SuperMagic: Long = 0xEF53L

// Linux kernel UAPI ST_NOEXEC (0x8) from <bits/statvfs.h>, omitted by platform.linux without _GNU_SOURCE.
private const val LinuxStNoExecFlag: ULong = 0x8UL

// Verified local POSIX filesystems supporting ownership, hardlinks, fsync, and atomic rename.
private val LinuxSupportedLocalFsMagics: Set<Long> = setOf(
    LinuxExt4SuperMagic, // ext2 / ext3 / ext4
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
private const val LinuxProcFdInfoMaxBytes: Int = 64 * 1024
private const val LinuxProcMountInfoMaxBytes: Int = 4 * 1024 * 1024
private const val LinuxProcExeReadBufferBytes: Int = 64 * 1024
private const val LinuxReadlinkBufferBytes: Int = 4096
private const val LinuxElf64HeaderBytes: Int = 64
private const val LinuxElfClass64: Byte = 2
private const val LinuxElfData2Lsb: Byte = 1
private const val LinuxElfVersionCurrent: Byte = 1
private const val LinuxElfTypeExec: Int = 2
private const val LinuxElfTypeDyn: Int = 3
private const val LinuxElfMachineX86_64: Int = 62
private const val LinuxElfMachineAarch64: Int = 183

private val LinuxKodexInstallationPlatformPort: KodexInstallationPlatformPort =
    PosixKodexInstallationPlatformPort(LinuxKodexInstallationHost)

internal actual fun kodexInstallationPlatform(): KodexInstallationPlatformPort =
    LinuxKodexInstallationPlatformPort

private object LinuxKodexInstallationHost : PosixInstallationHost {

    override val osPlatform: OsPlatform = OsPlatform.Linux
    override val caseInsensitivePathMatch: Boolean = false
    override val supportsStagingSlotLock: Boolean = true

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

    override fun openAtNoFollow(
        dirFd: Int,
        parentCanonicalPath: String,
        name: String,
        flags: Int,
        mode: Int?,
    ): Int = agent_linux_openat_nofollow(dirFd, name, flags, mode ?: 0)

    override fun fstatAtNoFollow(
        dirFd: Int,
        parentCanonicalPath: String,
        name: String,
    ): PosixFstatAtResult = memScoped {
        val devOut = alloc<ULongVar>()
        val inoOut = alloc<ULongVar>()
        val modeOut = alloc<IntVar>()
        val nlinkOut = alloc<LongVar>()
        val uidOut = alloc<UIntVar>()
        val gidOut = alloc<UIntVar>()
        val sizeOut = alloc<LongVar>()
        val mtimeMsOut = alloc<LongVar>()
        val rc = agent_linux_fstatat_nofollow(
            dirFd,
            name,
            devOut.ptr,
            inoOut.ptr,
            modeOut.ptr,
            nlinkOut.ptr,
            uidOut.ptr,
            gidOut.ptr,
            sizeOut.ptr,
            mtimeMsOut.ptr,
        )
        if (rc != 0) {
            val code = errno
            return@memScoped if (code == ENOENT) {
                PosixFstatAtResult.Absent
            } else {
                PosixFstatAtResult.Failed(code)
            }
        }
        PosixFstatAtResult.Found(
            PosixStatSnapshot(
                dev = devOut.value,
                ino = inoOut.value,
                mode = modeOut.value,
                nlink = nlinkOut.value,
                uid = uidOut.value,
                gid = gidOut.value,
                size = sizeOut.value,
                mtimeEpochMs = mtimeMsOut.value,
                hasImmutableOrAppendFlag = false,
            ),
        )
    }

    override fun mkdirAt(
        dirFd: Int,
        parentCanonicalPath: String,
        name: String,
        mode: Int,
    ): Int = agent_linux_mkdirat(dirFd, name, mode)

    override fun checkFilesystemFd(fd: Int): PosixFsCheckResult = memScoped {
        val fs = alloc<statfs>()
        while (true) {
            if (fstatfs(fd, fs.ptr) == 0) break
            if (errno != EINTR) {
                val code = errno
                return@memScoped PosixFsCheckResult.Rejected(
                    reason = if (isTransientPosixErrno(code)) {
                        KodexEligibilityRejectionReason.TransientIoFailure
                    } else {
                        KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem
                    },
                    detail = "fstatfs failed on installation directory (${formatPosixErrno(code)}).",
                )
            }
        }
        val vfs = alloc<statvfs>()
        while (true) {
            if (fstatvfs(fd, vfs.ptr) == 0) break
            if (errno != EINTR) {
                val code = errno
                return@memScoped PosixFsCheckResult.Rejected(
                    reason = if (isTransientPosixErrno(code)) {
                        KodexEligibilityRejectionReason.TransientIoFailure
                    } else {
                        KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem
                    },
                    detail = "fstatvfs failed on installation directory (${formatPosixErrno(code)}).",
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
        if (fs.f_type == LinuxOverlayFsMagic) {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                detail = "Overlay filesystem (overlayfs) cannot host managed self-updating installations; install on a supported local persistent mount.",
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

    override fun flockNonBlocking(fd: Int): Int = agent_linux_flock_nb(fd)

    override fun funlockFd(fd: Int): Int = agent_linux_funlock(fd)

    override fun syncFd(fd: Int): Int = agent_linux_fsync(fd)

    override fun linkNoFollow(
        parentDirFd: Int,
        entryPath: String,
        entryName: String,
        backupPath: String,
        backupName: String,
    ): Int = agent_linux_linkat_nofollow(parentDirFd, entryName, backupName)

    override fun renameInDir(
        parentDirFd: Int,
        sourcePath: String,
        sourceName: String,
        targetPath: String,
        targetName: String,
    ): Int = agent_linux_renameat(parentDirFd, sourceName, targetName)

    override fun unlinkInDir(
        parentDirFd: Int,
        path: String,
        name: String,
    ): Int = agent_linux_unlinkat(parentDirFd, name)

    override fun mountIdOfFd(fd: Int): Long? =
        (readLinuxFdInfoMountId(fd, expectedIno = null) as? LinuxFdMountIdResult.Found)?.mountId

    override fun inspectLinuxVolumeEvidence(
        dirFd: Int,
        dirStat: PosixStatSnapshot,
        canonicalInstallDir: String,
    ): PosixLinuxDirVolumeInfo = resolveLinuxDirVolumeEvidence(dirFd, dirStat, canonicalInstallDir)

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
            val liveMountId = (readLinuxFdInfoMountId(fd, expectedIno = before.ino) as? LinuxFdMountIdResult.Found)?.mountId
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
                    liveMountId = liveMountId,
                ),
            )
        } finally {
            closeRetryEintr(fd)
        }
    }

    override fun createImageEvidenceCollector(): PosixImageEvidenceCollector? = null

    override fun readImageEvidenceFromFd(fd: Int, fileSize: Long): KodexFileImageEvidence? = null

    override fun executeVerifiedLinuxFdHandoff(
        dirFd: Int,
        dirCanonicalPath: String,
        dirStat: PosixStatSnapshot,
        dirMountId: Long?,
        entryFileName: String,
        expectedTuple: KodexLinuxHandoffDirTuple,
        expectedSha256: String,
        arguments: List<String>,
        environment: Map<String, String?>,
    ): Nothing {
        val hostTarget = currentLauncherTarget()
            ?: throw IllegalStateException("Unsupported Linux CPU architecture for fd handoff.")
        if (dirMountId == null || dirMountId != expectedTuple.mountId ||
            formatPosixVolumeId(dirStat.dev) != expectedTuple.deviceId ||
            formatPosixNodeId(dirStat.ino) != expectedTuple.directoryId
        ) {
            throw IllegalStateException("Installation directory tuple mismatch before Linux fexecve handoff.")
        }

        // Pre-check entry with dirfd-relative fstatat(AT_SYMLINK_NOFOLLOW) before opening to avoid FIFO blocking.
        val preStat = when (val preRes = fstatAtNoFollow(dirFd, dirCanonicalPath, entryFileName)) {
            is PosixFstatAtResult.Found -> preRes.stat
            PosixFstatAtResult.Absent -> throw ProcessHandoffException(ENOENT)
            is PosixFstatAtResult.Failed -> throw ProcessHandoffException(preRes.errnoCode)
        }
        if (!preStat.isRegularFile || preStat.dev != dirStat.dev) {
            throw IllegalStateException("Handoff target is not a same-device regular file inside the verified installation directory.")
        }

        val entryFd = agent_linux_openat_nofollow(dirFd, entryFileName, O_RDONLY or O_NONBLOCK, 0)
        if (entryFd < 0) {
            throw ProcessHandoffException(errno)
        }
        try {
            val before = statFd(entryFd)
                ?: throw IllegalStateException("fstat failed on Linux handoff executable fd (${formatPosixErrno(errno)}).")
            val currentUid = getuid()
            val entryMountId = mountIdOfFd(entryFd)
            if (!before.isRegularFile ||
                before.dev != dirStat.dev ||
                before.ino != preStat.ino ||
                entryMountId == null ||
                entryMountId != expectedTuple.mountId
            ) {
                throw IllegalStateException("Handoff executable failed regular-file, device, or mount verification.")
            }
            if (before.size !in LinuxElf64HeaderBytes.toLong()..MaxKodexInstallationBinaryBytes) {
                throw IllegalStateException("Handoff executable size (${before.size}) is outside allowed ELF bounds.")
            }
            if (isElevatedProcess() ||
                before.uid != currentUid ||
                (before.mode and (S_ISUID or S_ISGID or S_IWGRP or S_IWOTH)) != 0 ||
                (before.mode and (S_IRUSR or S_IXUSR)) != (S_IRUSR or S_IXUSR) ||
                !isExecutableMount(entryFd) ||
                checkAclFd(entryFd, currentUid, requirePrivate = false, isDirectory = false) !is PosixAclCheckResult.Ok
            ) {
                throw IllegalStateException("Handoff executable failed ownership, mode, ACL, or executable-mount checks.")
            }
            if (agent_linux_clear_nonblock(entryFd) != 0) {
                throw IllegalStateException("Failed clearing O_NONBLOCK on verified handoff executable fd (${formatPosixErrno(errno)}).")
            }

            val digest = SHA256()
            val header = ByteArray(LinuxElf64HeaderBytes)
            var headerFilled = 0
            val buffer = ByteArray(LinuxProcExeReadBufferBytes)
            var totalBytes = 0L
            while (true) {
                val remaining = MaxKodexInstallationBinaryBytes - totalBytes
                val toRead = minOf(buffer.size.toLong(), remaining + 1L).toInt()
                val got = readChunkRetryEintr(entryFd, buffer, 0, toRead)
                if (got < 0L) {
                    throw IllegalStateException("Read failed while verifying Linux handoff executable (${formatPosixErrno(errno)}).")
                }
                if (got == 0L) break
                val count = got.toInt()
                totalBytes += got
                if (totalBytes > MaxKodexInstallationBinaryBytes) {
                    throw IllegalStateException("Handoff executable exceeded maximum allowed binary size.")
                }
                if (headerFilled < LinuxElf64HeaderBytes) {
                    val take = minOf(LinuxElf64HeaderBytes - headerFilled, count)
                    buffer.copyInto(header, destinationOffset = headerFilled, startIndex = 0, endIndex = take)
                    headerFilled += take
                }
                digest.update(buffer, 0, count)
            }
            if (headerFilled < LinuxElf64HeaderBytes || !verifyLinuxElf64ExecutableHeader(header, hostTarget)) {
                throw IllegalStateException("Handoff executable failed ELF64 header verification for $hostTarget.")
            }
            val actualSha256 = digest.digest().toHexString()
            if (totalBytes != before.size || actualSha256 != expectedSha256) {
                throw IllegalStateException("Handoff executable SHA-256 or byte length mismatch.")
            }

            val after = statFd(entryFd)
                ?: throw IllegalStateException("Post-hash fstat failed on handoff executable fd.")
            val dirAfter = statFd(dirFd)
                ?: throw IllegalStateException("Post-hash fstat failed on installation directory fd.")
            val liveAtEntry = (fstatAtNoFollow(dirFd, dirCanonicalPath, entryFileName) as? PosixFstatAtResult.Found)?.stat
            val resolvedDirPath = (canonicalPathOfFd(dirFd) as? PosixFdPathResult.Resolved)
                ?.path
                ?.let(::normalizeAbsolutePosixPath)
            if (!after.isRegularFile || after.dev != before.dev || after.ino != before.ino || after.size != before.size ||
                mountIdOfFd(entryFd) != expectedTuple.mountId ||
                !dirAfter.isDirectory || dirAfter.dev != dirStat.dev || dirAfter.ino != dirStat.ino ||
                mountIdOfFd(dirFd) != expectedTuple.mountId ||
                resolvedDirPath != dirCanonicalPath ||
                liveAtEntry == null || !liveAtEntry.isRegularFile || liveAtEntry.dev != before.dev || liveAtEntry.ino != before.ino
            ) {
                throw IllegalStateException("Verified installation directory or executable changed prior to fexecve.")
            }

            val argv0 = joinPosixChild(dirCanonicalPath, entryFileName)
            val mergedEnv = buildFilteredLinuxEnvironment(environment)
            val execErr = memScoped {
                val words = listOf(argv0) + arguments
                val argv = allocArray<CPointerVar<ByteVar>>(words.size + 1)
                words.forEachIndexed { index, word -> argv[index] = word.cstr.getPointer(this) }
                argv[words.size] = null

                val envp = allocArray<CPointerVar<ByteVar>>(mergedEnv.size + 1)
                mergedEnv.forEachIndexed { index, entry -> envp[index] = entry.cstr.getPointer(this) }
                envp[mergedEnv.size] = null

                agent_linux_fexecve(entryFd, argv, envp)
            }
            // Fail closed: never retry by path after fexecve failure.
            throw ProcessHandoffException(execErr)
        } finally {
            closeRetryEintr(entryFd)
        }
    }
}

private sealed interface LinuxProcReadResult {
    data class Content(val text: String) : LinuxProcReadResult
    data class Transient(val detail: String) : LinuxProcReadResult
    data class Invalid(val detail: String) : LinuxProcReadResult
}

private sealed interface LinuxFdMountIdResult {
    data class Found(val mountId: Long) : LinuxFdMountIdResult
    data class Transient(val detail: String) : LinuxFdMountIdResult
    data class Invalid(val detail: String) : LinuxFdMountIdResult
}

private data class LinuxMountInfoEntry(
    val mountId: Long,
    val parentId: Long,
    val devMajor: UInt,
    val devMinor: UInt,
    val root: String,
    val mountPoint: String,
    val fsType: String,
    val hasExactPostSepFields: Boolean,
)

private fun openVerifiedProcSelfDirFd(): Pair<Int, String?> {
    val procFd = openRetryEintr("/proc", O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
    if (procFd < 0) {
        val code = errno
        val status = if (isTransientPosixErrno(code)) -1 else -2
        return status to "Unable to open /proc (${formatPosixErrno(code)})."
    }
    val procValid = try {
        isProcfsFd(procFd)
    } finally {
        closeRetryEintr(procFd)
    }
    if (!procValid) {
        return -2 to "/proc is not mounted as real procfs (PROC_SUPER_MAGIC mismatch)."
    }
    val selfFd = openRetryEintr("/proc/self", O_RDONLY or O_DIRECTORY or O_CLOEXEC)
    if (selfFd < 0) {
        val code = errno
        val status = if (isTransientPosixErrno(code)) -1 else -2
        return status to "Unable to open /proc/self (${formatPosixErrno(code)})."
    }
    if (!isProcfsFd(selfFd)) {
        closeRetryEintr(selfFd)
        return -2 to "/proc/self is not backed by real procfs."
    }
    return selfFd to null
}

private fun readBoundedProcfsFileFromFd(fd: Int, maxBytes: Int, label: String): LinuxProcReadResult {
    if (!isProcfsFd(fd)) {
        return LinuxProcReadResult.Invalid("$label is not backed by real procfs.")
    }
    val chunks = ArrayList<ByteArray>()
    val buf = ByteArray(minOf(16 * 1024, maxBytes + 1))
    var total = 0
    while (true) {
        val toRead = minOf(buf.size, (maxBytes + 1) - total)
        val got = readChunkRetryEintr(fd, buf, 0, toRead)
        if (got < 0L) {
            val code = errno
            return if (isTransientPosixErrno(code)) {
                LinuxProcReadResult.Transient("Read failed on $label (${formatPosixErrno(code)}).")
            } else {
                LinuxProcReadResult.Invalid("Read failed on $label (${formatPosixErrno(code)}).")
            }
        }
        if (got == 0L) break
        val count = got.toInt()
        total += count
        if (total > maxBytes) {
            return LinuxProcReadResult.Invalid("$label exceeded maximum supported size ($maxBytes bytes).")
        }
        chunks.add(buf.copyOf(count))
    }
    val combined = ByteArray(total)
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(combined, destinationOffset = offset)
        offset += chunk.size
    }
    return try {
        LinuxProcReadResult.Content(combined.decodeToString(throwOnInvalidSequence = true))
    } catch (_: CharacterCodingException) {
        LinuxProcReadResult.Invalid("$label contains invalid UTF-8 bytes.")
    }
}

private fun readLinuxFdInfoMountId(targetFd: Int, expectedIno: ULong?): LinuxFdMountIdResult {
    if (targetFd < 0) return LinuxFdMountIdResult.Invalid("Invalid file descriptor for fdinfo lookup.")
    val (selfFd, openErr) = openVerifiedProcSelfDirFd()
    if (selfFd < 0) {
        return if (selfFd == -2) {
            LinuxFdMountIdResult.Invalid(openErr ?: "Real procfs verification failed.")
        } else {
            LinuxFdMountIdResult.Transient(openErr ?: "Temporarily unable to access /proc/self.")
        }
    }
    return try {
        val fdinfoDirFd = agent_linux_openat_nofollow(selfFd, "fdinfo", O_RDONLY or O_DIRECTORY, 0)
        if (fdinfoDirFd < 0) {
            val code = errno
            return if (isTransientPosixErrno(code)) {
                LinuxFdMountIdResult.Transient("Temporarily unable to open /proc/self/fdinfo (${formatPosixErrno(code)}).")
            } else {
                LinuxFdMountIdResult.Invalid("Unable to open /proc/self/fdinfo (${formatPosixErrno(code)}).")
            }
        }
        try {
            if (!isProcfsFd(fdinfoDirFd)) {
                return LinuxFdMountIdResult.Invalid("/proc/self/fdinfo is not backed by real procfs.")
            }
            val infoFd = agent_linux_openat_nofollow(fdinfoDirFd, targetFd.toString(), O_RDONLY, 0)
            if (infoFd < 0) {
                val code = errno
                return if (isTransientPosixErrno(code)) {
                    LinuxFdMountIdResult.Transient("Temporarily unable to open /proc/self/fdinfo/$targetFd (${formatPosixErrno(code)}).")
                } else {
                    LinuxFdMountIdResult.Invalid("Unable to open /proc/self/fdinfo/$targetFd (${formatPosixErrno(code)}).")
                }
            }
            val content = try {
                readBoundedProcfsFileFromFd(infoFd, LinuxProcFdInfoMaxBytes, "/proc/self/fdinfo/$targetFd")
            } finally {
                closeRetryEintr(infoFd)
            }
            when (content) {
                is LinuxProcReadResult.Transient -> LinuxFdMountIdResult.Transient(content.detail)
                is LinuxProcReadResult.Invalid -> LinuxFdMountIdResult.Invalid(content.detail)
                is LinuxProcReadResult.Content -> parseFdInfoMountId(content.text, expectedIno)
            }
        } finally {
            closeRetryEintr(fdinfoDirFd)
        }
    } finally {
        closeRetryEintr(selfFd)
    }
}

private fun parseFdInfoMountId(text: String, expectedIno: ULong?): LinuxFdMountIdResult {
    var mountId: Long? = null
    var mountIdLines = 0
    var inoValue: ULong? = null
    for (rawLine in text.lineSequence()) {
        val line = rawLine.trimEnd('\r')
        if (line.isEmpty()) continue
        val colon = line.indexOf(':')
        if (colon <= 0) continue
        val key = line.substring(0, colon)
        val value = line.substring(colon + 1).trim()
        when (key) {
            "mnt_id" -> {
                mountIdLines++
                val parsed = parseStrictNonNegativeLong(value)
                    ?: return LinuxFdMountIdResult.Invalid("Malformed mnt_id value in /proc/self/fdinfo.")
                mountId = parsed
            }
            "ino" -> {
                val parsed = parseStrictUnsignedLong(value)
                    ?: return LinuxFdMountIdResult.Invalid("Malformed ino value in /proc/self/fdinfo.")
                inoValue = parsed
            }
        }
    }
    if (mountIdLines != 1 || mountId == null) {
        return LinuxFdMountIdResult.Invalid("procfs fdinfo did not contain a unique mnt_id entry.")
    }
    if (expectedIno != null && inoValue != null && inoValue != expectedIno) {
        return LinuxFdMountIdResult.Invalid("procfs fdinfo inode disagrees with open file descriptor fstat.")
    }
    return LinuxFdMountIdResult.Found(mountId)
}

private fun readLinuxMountInfo(): LinuxProcReadResult {
    val (selfFd, openErr) = openVerifiedProcSelfDirFd()
    if (selfFd < 0) {
        return if (selfFd == -2) {
            LinuxProcReadResult.Invalid(openErr ?: "Real procfs verification failed.")
        } else {
            LinuxProcReadResult.Transient(openErr ?: "Temporarily unable to access /proc/self.")
        }
    }
    return try {
        val mountInfoFd = agent_linux_openat_nofollow(selfFd, "mountinfo", O_RDONLY, 0)
        if (mountInfoFd < 0) {
            val code = errno
            return if (isTransientPosixErrno(code)) {
                LinuxProcReadResult.Transient("Temporarily unable to open /proc/self/mountinfo (${formatPosixErrno(code)}).")
            } else {
                LinuxProcReadResult.Invalid("Unable to open /proc/self/mountinfo (${formatPosixErrno(code)}).")
            }
        }
        try {
            readBoundedProcfsFileFromFd(mountInfoFd, LinuxProcMountInfoMaxBytes, "/proc/self/mountinfo")
        } finally {
            closeRetryEintr(mountInfoFd)
        }
    } finally {
        closeRetryEintr(selfFd)
    }
}

private enum class LinuxMountinfoEscapePolicy {
    PathOnly,
    FsType,
    DisplayRoot,
}

private fun parseLinuxMountInfo(
    text: String,
    targetMountId: Long,
): List<LinuxMountInfoEntry>? {
    if (text.isEmpty() || text[text.length - 1] != '\n') return null
    if ('\u0000' in text) return null
    val entries = ArrayList<LinuxMountInfoEntry>()
    var lineStart = 0
    while (lineStart < text.length) {
        val lineEnd = text.indexOf('\n', lineStart)
        if (lineEnd <= lineStart) return null
        val rawLine = text.substring(lineStart, lineEnd)
        lineStart = lineEnd + 1

        val tokens = rawLine.split(' ')
        if (tokens.size < 10) return null
        val mountId = parseStrictNonNegativeLong(tokens[0]) ?: return null
        val parentId = parseStrictNonNegativeLong(tokens[1]) ?: return null
        val devParts = tokens[2].split(':')
        if (devParts.size != 2) return null
        val devMajor = parseStrictNonNegativeUInt(devParts[0]) ?: return null
        val devMinor = parseStrictNonNegativeUInt(devParts[1]) ?: return null
        val rawRoot = tokens[3]
        if (rawRoot.isEmpty()) return null
        val rawMountPoint = tokens[4]
        if (rawMountPoint.isEmpty()) return null
        if (!isValidLinuxMountOptions(tokens[5])) return null

        var sepIndex = -1
        for (idx in 6 until tokens.size) {
            val token = tokens[idx]
            if (token == "-") {
                sepIndex = idx
                break
            }
            if (token.isEmpty()) return null
        }
        if (sepIndex < 6 || tokens.size < sepIndex + 4) return null
        if (tokens[sepIndex + 3].isEmpty()) return null

        val fsType = unescapeLinuxMountinfoToken(
            raw = tokens[sepIndex + 1],
            policy = LinuxMountinfoEscapePolicy.FsType,
        )?.takeIf(String::isNotEmpty) ?: return null
        val mountPoint = unescapeLinuxMountinfoToken(
            raw = rawMountPoint,
            policy = LinuxMountinfoEscapePolicy.PathOnly,
        )?.let(::normalizeAbsolutePosixPath) ?: return null

        val root = when {
            mountId == targetMountId -> {
                val decoded = unescapeLinuxMountinfoToken(
                    raw = rawRoot,
                    policy = LinuxMountinfoEscapePolicy.PathOnly,
                ) ?: return null
                val normalized = normalizeAbsolutePosixPath(decoded) ?: return null
                if (normalized != decoded) return null
                normalized
            }
            fsType == "ext4" || fsType == "rootfs" -> {
                unescapeLinuxMountinfoToken(
                    raw = rawRoot,
                    policy = LinuxMountinfoEscapePolicy.PathOnly,
                )?.let(::normalizeAbsolutePosixPath) ?: return null
            }
            fsType == "nsfs" -> {
                if (rawRoot.startsWith('/')) {
                    unescapeLinuxMountinfoToken(
                        raw = rawRoot,
                        policy = LinuxMountinfoEscapePolicy.PathOnly,
                    )?.let(::normalizeAbsolutePosixPath) ?: return null
                } else {
                    if (!isValidNsfsDisplayRoot(rawRoot)) return null
                    rawRoot
                }
            }
            else -> {
                unescapeLinuxMountinfoToken(
                    raw = rawRoot,
                    policy = LinuxMountinfoEscapePolicy.DisplayRoot,
                ) ?: return null
            }
        }

        entries.add(
            LinuxMountInfoEntry(
                mountId = mountId,
                parentId = parentId,
                devMajor = devMajor,
                devMinor = devMinor,
                root = root,
                mountPoint = mountPoint,
                fsType = fsType,
                hasExactPostSepFields = tokens.size == sepIndex + 4,
            ),
        )
    }
    return entries.takeIf { it.isNotEmpty() }
}

private fun isValidLinuxMountOptions(raw: String): Boolean {
    if (raw.isEmpty() || '\t' in raw) return false
    val firstComma = raw.indexOf(',')
    val firstOption = if (firstComma < 0) raw else raw.substring(0, firstComma)
    if (firstOption != "ro" && firstOption != "rw") return false
    if (firstComma >= 0) {
        var partStart = firstComma + 1
        while (true) {
            val nextComma = raw.indexOf(',', partStart)
            val partEnd = if (nextComma < 0) raw.length else nextComma
            if (partEnd == partStart) return false
            if (nextComma < 0) break
            partStart = nextComma + 1
        }
    }
    return true
}

private fun isValidNsfsDisplayRoot(raw: String): Boolean {
    val colon = raw.indexOf(':')
    if (colon <= 0) return false
    if (raw.length < colon + 4) return false
    if (raw[colon + 1] != '[' || raw[raw.length - 1] != ']') return false
    val first = raw[0]
    if (first !in 'a'..'z' && first !in 'A'..'Z' && first != '_') return false
    for (idx in 1 until colon) {
        val ch = raw[idx]
        val valid = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '_' || ch == '-'
        if (!valid) return false
    }
    val inumRaw = raw.substring(colon + 2, raw.length - 1)
    if (inumRaw.isEmpty() || inumRaw[0] == '0') return false
    return parseStrictNonNegativeUInt(inumRaw) != null
}

private fun isStandardMountinfoEscapeByte(byteVal: Int): Boolean =
    byteVal == 0x20 || byteVal == 0x09 || byteVal == 0x0A || byteVal == 0x5C

private fun unescapeLinuxMountinfoToken(
    raw: String,
    policy: LinuxMountinfoEscapePolicy,
): String? {
    if (raw.isEmpty() || '\u0000' in raw || '\t' in raw || ' ' in raw || '\n' in raw) return null
    if ('\\' !in raw) return raw
    val out = ArrayList<Byte>(raw.length)
    var spanStart = 0
    var i = 0
    while (i < raw.length) {
        if (raw[i] == '\\') {
            if (i > spanStart) {
                for (b in raw.substring(spanStart, i).encodeToByteArray()) out.add(b)
            }
            if (i + 3 >= raw.length) return null
            val d1 = raw[i + 1]
            val d2 = raw[i + 2]
            val d3 = raw[i + 3]
            if (d1 !in '0'..'7' || d2 !in '0'..'7' || d3 !in '0'..'7') return null
            val byteVal = ((d1 - '0') shl 6) or ((d2 - '0') shl 3) or (d3 - '0')
            if (byteVal !in 1..255) return null
            val allowed = when (policy) {
                LinuxMountinfoEscapePolicy.PathOnly -> isStandardMountinfoEscapeByte(byteVal)
                LinuxMountinfoEscapePolicy.FsType -> isStandardMountinfoEscapeByte(byteVal) || byteVal == 0x23
                LinuxMountinfoEscapePolicy.DisplayRoot -> byteVal != 0x2F
            }
            if (!allowed) return null
            out.add(byteVal.toByte())
            i += 4
            spanStart = i
        } else {
            i++
        }
    }
    if (spanStart < raw.length) {
        for (b in raw.substring(spanStart).encodeToByteArray()) out.add(b)
    }
    val bytes = ByteArray(out.size) { idx -> out[idx] }
    return try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        null
    }
}

private fun resolveLinuxDirVolumeEvidence(
    dirFd: Int,
    dirStat: PosixStatSnapshot,
    canonicalInstallDir: String,
): PosixLinuxDirVolumeInfo {
    val mountId = when (val res = readLinuxFdInfoMountId(dirFd, expectedIno = dirStat.ino)) {
        is LinuxFdMountIdResult.Found -> res.mountId
        is LinuxFdMountIdResult.Transient -> return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.TransientUnavailable(res.detail),
        )
        is LinuxFdMountIdResult.Invalid -> return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(res.detail),
        )
    }

    val mountInfoText = when (val res = readLinuxMountInfo()) {
        is LinuxProcReadResult.Content -> res.text
        is LinuxProcReadResult.Transient -> return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.TransientUnavailable(res.detail),
        )
        is LinuxProcReadResult.Invalid -> return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(res.detail),
        )
    }

    val entries = parseLinuxMountInfo(mountInfoText, mountId)
        ?: return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid("Malformed or empty /proc/self/mountinfo."),
        )

    val byId = HashMap<Long, LinuxMountInfoEntry>(entries.size * 2)
    var targetMount: LinuxMountInfoEntry? = null
    for (entry in entries) {
        if (byId.put(entry.mountId, entry) != null) {
            return PosixLinuxDirVolumeInfo(
                mountId = null,
                evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid("Duplicate mount ID ${entry.mountId} found in /proc/self/mountinfo."),
            )
        }
        if (entry.mountId == mountId) {
            targetMount = entry
        }
    }
    val mount = targetMount
        ?: return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid("Mount ID $mountId was not found in /proc/self/mountinfo."),
        )
    if (!mount.hasExactPostSepFields) {
        return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid("Malformed target mountinfo entry for mount ID $mountId."),
        )
    }
    if (normalizeAbsolutePosixPath(mount.root) != mount.root) {
        return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid("Malformed target mount root for mount ID $mountId."),
        )
    }

    val (dirMajor, dirMinor) = linuxDevMajorMinor(dirStat.dev)
    if (mount.devMajor != dirMajor || mount.devMinor != dirMinor) {
        return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(
                "mountinfo device ${mount.devMajor}:${mount.devMinor} disagrees with open installation directory st_dev $dirMajor:$dirMinor.",
            ),
        )
    }
    if (!isLinuxPathSameOrUnder(canonicalInstallDir, mount.mountPoint)) {
        return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(
                "Installation directory canonical path is outside its mountinfo mount point.",
            ),
        )
    }

    // Build ancestor chain of target mount to detect overmounts and path-chain shadowing without
    // falsely rejecting unrelated mounts outside the path chain (e.g. other mounts sharing st_dev).
    val ancestorIds = HashSet<Long>()
    var walkId: Long? = mount.mountId
    while (walkId != null && ancestorIds.add(walkId)) {
        walkId = byId[walkId]?.parentId
    }
    for (other in entries) {
        if (other.mountId == mount.mountId) continue
        if (other.mountPoint == mount.mountPoint) {
            val isUnderlyingRootfs = mount.mountPoint == "/" &&
                other.mountId in ancestorIds &&
                other.fsType == "rootfs" &&
                normalizeAbsolutePosixPath(other.root) != null
            if (!isUnderlyingRootfs) {
                return PosixLinuxDirVolumeInfo(
                    mountId = null,
                    evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(
                        "Multiple stacked mounts share installation mount point '${mount.mountPoint}'.",
                    ),
                )
            }
            continue
        }
        val otherIsStrictlyBelowTarget = isLinuxPathSameOrUnder(other.mountPoint, mount.mountPoint)
        val otherCoversInstallDir = isLinuxPathSameOrUnder(canonicalInstallDir, other.mountPoint)
        if (otherIsStrictlyBelowTarget && otherCoversInstallDir) {
            return PosixLinuxDirVolumeInfo(
                mountId = null,
                evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(
                    "Installation directory path chain is shadowed by a nested mount at '${other.mountPoint}'.",
                ),
            )
        }
        if (otherCoversInstallDir && other.mountId !in ancestorIds) {
            return PosixLinuxDirVolumeInfo(
                mountId = null,
                evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(
                    "Installation directory ancestor path is shadowed by an overmount at '${other.mountPoint}'.",
                ),
            )
        }
    }

    if (mount.fsType == "overlay" || mount.fsType == "overlayfs") {
        return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(
                "mountinfo reported overlayfs after local filesystem verification.",
            ),
        )
    }
    if (mount.fsType != "ext4") {
        return PosixLinuxDirVolumeInfo(
            mountId = mount.mountId,
            evidence = KodexLinuxVolumeEvidence.UnsupportedFilesystemOrLayout(
                "Filesystem '${mount.fsType}' does not use Linux ext4 UUID volume binding (v1 strict mode applies).",
            ),
        )
    }
    if (!isExt4SuperMagicFd(dirFd)) {
        return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(
                "mountinfo reported ext4 but fstatfs superblock magic did not match EXT4_SUPER_MAGIC.",
            ),
        )
    }
    if (mount.root != "/") {
        return PosixLinuxDirVolumeInfo(
            mountId = mount.mountId,
            evidence = KodexLinuxVolumeEvidence.UnsupportedFilesystemOrLayout(
                "Installation directory is on an ext4 subdirectory bind mount rather than full filesystem root '/' (v1 strict mode applies).",
            ),
        )
    }

    val uuidBytes = ByteArray(16)
    var ioctlErr = 0
    val ioctlStatus = memScoped {
        val errOut = alloc<IntVar>()
        val rc = uuidBytes.usePinned { pinned ->
            agent_linux_get_fs_uuid(dirFd, pinned.addressOf(0), errOut.ptr)
        }
        ioctlErr = errOut.value
        rc
    }
    when (ioctlStatus) {
        0 -> {
            val afterStat = LinuxKodexInstallationHost.statFd(dirFd)
            val afterMount = (readLinuxFdInfoMountId(dirFd, expectedIno = dirStat.ino) as? LinuxFdMountIdResult.Found)?.mountId
            val afterPath = (LinuxKodexInstallationHost.canonicalPathOfFd(dirFd) as? PosixFdPathResult.Resolved)
                ?.path
                ?.let(::normalizeAbsolutePosixPath)
            if (afterStat == null || afterStat.dev != dirStat.dev || afterStat.ino != dirStat.ino ||
                afterMount != mount.mountId || afterPath != canonicalInstallDir || !isExt4SuperMagicFd(dirFd)
            ) {
                return PosixLinuxDirVolumeInfo(
                    mountId = null,
                    evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(
                        "Installation directory or mount changed while reading ext4 filesystem UUID.",
                    ),
                )
            }
            val volumeId = LinuxExt4VolumeIdPrefix + formatLowercaseHex16(uuidBytes)
            if (!isValidLinuxExt4VolumeId(volumeId)) {
                return PosixLinuxDirVolumeInfo(
                    mountId = null,
                    evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(
                        "Kernel returned an invalid or all-zero ext4 filesystem UUID.",
                    ),
                )
            }
            return PosixLinuxDirVolumeInfo(
                mountId = mount.mountId,
                evidence = KodexLinuxVolumeEvidence.Ext4Uuid(
                    volumeId = volumeId,
                    mountId = mount.mountId,
                    liveDeviceId = formatPosixVolumeId(dirStat.dev),
                ),
            )
        }
        1 -> return PosixLinuxDirVolumeInfo(
            mountId = mount.mountId,
            evidence = KodexLinuxVolumeEvidence.UnsupportedFilesystemOrLayout(
                "Linux kernel does not support FS_IOC_GETFSUUID or EXT4_IOC_GETFSUUID on ext4 (v1 strict mode applies).",
            ),
        )
        -2 -> return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = KodexLinuxVolumeEvidence.ConflictOrInvalid(
                "Kernel returned an invalid length, flags, or all-zero ext4 filesystem UUID.",
            ),
        )
        else -> return PosixLinuxDirVolumeInfo(
            mountId = null,
            evidence = if (isTransientPosixErrno(ioctlErr)) {
                KodexLinuxVolumeEvidence.TransientUnavailable(
                    "Transient error reading ext4 filesystem UUID (${formatPosixErrno(ioctlErr)}).",
                )
            } else {
                KodexLinuxVolumeEvidence.ConflictOrInvalid(
                    "Failed reading ext4 filesystem UUID (${formatPosixErrno(ioctlErr)}).",
                )
            },
        )
    }
}

private fun linuxDevMajorMinor(rawDev: ULong): Pair<UInt, UInt> = memScoped {
    val majOut = alloc<UIntVar>()
    val minOut = alloc<UIntVar>()
    agent_linux_dev_major_minor(rawDev, majOut.ptr, minOut.ptr)
    majOut.value to minOut.value
}

private fun isExt4SuperMagicFd(fd: Int): Boolean = memScoped {
    val fs = alloc<statfs>()
    while (true) {
        if (fstatfs(fd, fs.ptr) == 0) break
        if (errno != EINTR) return@memScoped false
    }
    fs.f_type == LinuxExt4SuperMagic
}

private fun isLinuxPathSameOrUnder(candidate: String, prefix: String): Boolean {
    if (prefix == "/") return candidate.startsWith("/")
    return candidate == prefix || candidate.startsWith("$prefix/")
}

private fun parseStrictNonNegativeLong(raw: String): Long? {
    if (raw.isEmpty() || !raw.all { it in '0'..'9' }) return null
    return raw.toLongOrNull()?.takeIf { it >= 0L }
}

private fun parseStrictUnsignedLong(raw: String): ULong? {
    if (raw.isEmpty() || !raw.all { it in '0'..'9' }) return null
    return raw.toULongOrNull()
}

private fun parseStrictNonNegativeUInt(raw: String): UInt? {
    if (raw.isEmpty() || !raw.all { it in '0'..'9' }) return null
    return raw.toUIntOrNull()
}

private fun formatLowercaseHex16(bytes: ByteArray): String {
    val hexChars = "0123456789abcdef"
    val out = CharArray(32)
    for (i in 0 until 16) {
        val v = bytes[i].toInt() and 0xFF
        out[i * 2] = hexChars[v ushr 4]
        out[i * 2 + 1] = hexChars[v and 0x0F]
    }
    return out.concatToString()
}

private fun verifyLinuxElf64ExecutableHeader(header: ByteArray, hostTarget: String): Boolean {
    if (header.size < LinuxElf64HeaderBytes) return false
    if (header[0] != 0x7F.toByte() ||
        header[1] != 'E'.code.toByte() ||
        header[2] != 'L'.code.toByte() ||
        header[3] != 'F'.code.toByte()
    ) {
        return false
    }
    if (header[4] != LinuxElfClass64 || header[5] != LinuxElfData2Lsb || header[6] != LinuxElfVersionCurrent) {
        return false
    }
    val elfType = readLinuxUInt16Le(header, 16)
    if (elfType != LinuxElfTypeExec && elfType != LinuxElfTypeDyn) return false
    val expectedMachine = when (hostTarget) {
        "linux-x64" -> LinuxElfMachineX86_64
        "linux-arm64" -> LinuxElfMachineAarch64
        else -> return false
    }
    val elfMachine = readLinuxUInt16Le(header, 18)
    if (elfMachine != expectedMachine) return false
    val elfVersion = readLinuxUInt32Le(header, 20)
    if (elfVersion != 1u) return false
    val ehSize = readLinuxUInt16Le(header, 52)
    val phNum = readLinuxUInt16Le(header, 56)
    return ehSize >= LinuxElf64HeaderBytes && phNum > 0
}

private fun buildFilteredLinuxEnvironment(overrides: Map<String, String?>): List<String> {
    val merged = LinkedHashMap<String, String>()
    val envPtr = agent_linux_environ()
    if (envPtr != null) {
        var idx = 0
        while (true) {
            val rawEntry = envPtr[idx]?.toKString() ?: break
            val eq = rawEntry.indexOf('=')
            if (eq > 0) {
                val key = rawEntry.substring(0, eq)
                val value = rawEntry.substring(eq + 1)
                merged[key] = value
            }
            idx++
        }
    }
    for ((key, value) in overrides) {
        if (value == null) {
            merged.remove(key)
        } else {
            merged[key] = value
        }
    }
    return merged.entries.map { (k, v) -> "$k=$v" }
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
