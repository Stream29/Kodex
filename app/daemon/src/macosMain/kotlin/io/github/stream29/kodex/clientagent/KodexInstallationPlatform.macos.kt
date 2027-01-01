@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.osx.MNT_LOCAL
import platform.osx.MNT_NOEXEC
import platform.osx.MNT_QUARANTINE
import platform.osx.MNT_RDONLY
import platform.osx.fstatfs
import platform.osx.statfs
import platform.posix.ACL_ADD_FILE
import platform.posix.ACL_ADD_SUBDIRECTORY
import platform.posix.ACL_APPEND_DATA
import platform.posix.ACL_CHANGE_OWNER
import platform.posix.ACL_DELETE
import platform.posix.ACL_DELETE_CHILD
import platform.posix.ACL_EXTENDED_ALLOW
import platform.posix.ACL_EXTENDED_DENY
import platform.posix.ACL_FIRST_ENTRY
import platform.posix.ACL_NEXT_ENTRY
import platform.posix.ACL_READ_ATTRIBUTES
import platform.posix.ACL_READ_DATA
import platform.posix.ACL_READ_EXTATTRIBUTES
import platform.posix.ACL_TYPE_EXTENDED
import platform.posix.ACL_WRITE_ATTRIBUTES
import platform.posix.ACL_WRITE_DATA
import platform.posix.ACL_WRITE_EXTATTRIBUTES
import platform.posix.ACL_WRITE_SECURITY
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.EIO
import platform.posix.ENOENT
import platform.posix.ENOTSUP
import platform.posix.EOPNOTSUPP
import platform.posix.EWOULDBLOCK
import platform.posix.F_FULLFSYNC
import platform.posix.F_GETPATH
import platform.posix.LOCK_EX
import platform.posix.LOCK_NB
import platform.posix.LOCK_UN
import platform.posix.O_CLOEXEC
import platform.posix.O_NOFOLLOW
import platform.posix.PATH_MAX
import platform.posix.SF_APPEND
import platform.posix.SF_IMMUTABLE
import platform.posix.UF_APPEND
import platform.posix.UF_IMMUTABLE
import platform.posix.acl_entry_tVar
import platform.posix.acl_free
import platform.posix.acl_get_entry
import platform.posix.acl_get_fd_np
import platform.posix.acl_get_perm_np
import platform.posix.acl_get_permset
import platform.posix.acl_get_tag_type
import platform.posix.acl_permset_tVar
import platform.posix.acl_tag_tVar
import platform.posix.dl_info
import platform.posix.dladdr
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.flock
import platform.posix.fstat
import platform.posix.fsync
import platform.posix.getegid
import platform.posix.geteuid
import platform.posix.getgid
import platform.posix.getuid
import platform.posix.issetugid
import platform.posix.linkat
import platform.posix.lstat
import platform.posix.mkdir
import platform.posix.renameat
import platform.posix.set_posix_errno
import platform.posix.stat
import platform.posix.unlinkat

private const val MacosMntUnionFlag: UInt = 0x00000020u
private const val MacosMntIgnoreOwnershipFlag: UInt = 0x00200000u
private const val MacosMntAutomountedFlag: UInt = 0x00400000u
private const val MacosMntSnapshotFlag: UInt = 0x40000000u

private val MacosSupportedLocalFsTypes: Set<String> = setOf("apfs", "hfs", "ufs")

private val MacosMutatingAclPermissions: List<UInt> = listOf(
    ACL_WRITE_DATA,
    ACL_ADD_FILE,
    ACL_APPEND_DATA,
    ACL_ADD_SUBDIRECTORY,
    ACL_DELETE,
    ACL_DELETE_CHILD,
    ACL_WRITE_ATTRIBUTES,
    ACL_WRITE_EXTATTRIBUTES,
    ACL_WRITE_SECURITY,
    ACL_CHANGE_OWNER,
)

private val MacosPrivateReadAclPermissions: List<UInt> = listOf(
    ACL_READ_DATA,
    ACL_READ_ATTRIBUTES,
    ACL_READ_EXTATTRIBUTES,
)

private const val MachO64Magic: UInt = 0xFEEDFACFu
private const val MachOCpuTypeArm64: UInt = 0x0100000Cu
private const val MachOFileTypeExecute: UInt = 0x00000002u
private const val MachOLcUuid: UInt = 0x0000001Bu
private const val MachOHeader64Bytes: Int = 32
private const val MachOUuidCommandBytes: UInt = 24u
private const val MachOMaxCommandsCount: UInt = 16_384u
private const val MachOMaxLoadCommandsBytes: Int = 256 * 1024

private val MacosKodexInstallationPlatformPort: KodexInstallationPlatformPort =
    PosixKodexInstallationPlatformPort(MacosKodexInstallationHost)

internal actual fun kodexInstallationPlatform(): KodexInstallationPlatformPort =
    MacosKodexInstallationPlatformPort

private fun macosRunningImageAnchor() = Unit

private object MacosKodexInstallationHost : PosixInstallationHost {

    override val osPlatform: OsPlatform = OsPlatform.Macos
    override val caseInsensitivePathMatch: Boolean = true

    override fun isElevatedProcess(): Boolean {
        val uid = getuid()
        val euid = geteuid()
        val gid = getgid()
        val egid = getegid()
        if (uid == 0u || euid == 0u || uid != euid || gid != egid) return true
        return issetugid() != 0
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
    ): Int = openRetryEintr(
        joinPosixChild(parentCanonicalPath, name),
        flags or O_NOFOLLOW or O_CLOEXEC,
        mode,
    )

    override fun fstatAtNoFollow(
        dirFd: Int,
        parentCanonicalPath: String,
        name: String,
    ): PosixFstatAtResult = memScoped {
        val targetPath = joinPosixChild(parentCanonicalPath, name)
        val st = alloc<stat>()
        while (true) {
            if (lstat(targetPath, st.ptr) == 0) break
            val code = errno
            if (code == EINTR) continue
            return@memScoped if (code == ENOENT) {
                PosixFstatAtResult.Absent
            } else {
                PosixFstatAtResult.Failed(code)
            }
        }
        PosixFstatAtResult.Found(st.toPosixSnapshot())
    }

    override fun mkdirAt(
        dirFd: Int,
        parentCanonicalPath: String,
        name: String,
        mode: Int,
    ): Int = mkdir(joinPosixChild(parentCanonicalPath, name), mode.convert())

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
        val flags = fs.f_flags
        if ((flags and (MNT_RDONLY.toUInt() or MacosMntSnapshotFlag)) != 0u) {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.ReadOnlyOrUnwritable,
                detail = "Installation volume is mounted read-only or as a snapshot.",
            )
        }
        if ((flags and MNT_LOCAL.toUInt()) == 0u) {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                detail = "Installation volume is not a local macOS filesystem.",
            )
        }
        if ((flags and (MNT_NOEXEC.toUInt() or MNT_QUARANTINE.toUInt() or MacosMntUnionFlag or MacosMntAutomountedFlag)) != 0u) {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                detail = "Installation volume mount flags prohibit managed execution (flags=0x${flags.toString(16)}).",
            )
        }
        if ((flags and MacosMntIgnoreOwnershipFlag) != 0u) {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.OwnerOrAclViolation,
                detail = "Installation volume ignores POSIX file ownership (MNT_IGNORE_OWNERSHIP).",
            )
        }
        val fsType = fs.f_fstypename.toKString().lowercase()
        if (fsType == "tmpfs" || fsType == "ramfs") {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.TemporaryOrSharedLocation,
                detail = "Memory-backed temporary filesystem '$fsType' cannot host managed installations.",
            )
        }
        if (fsType !in MacosSupportedLocalFsTypes) {
            return@memScoped PosixFsCheckResult.Rejected(
                reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                detail = "macOS filesystem '$fsType' is not in the supported local POSIX allowlist.",
            )
        }
        PosixFsCheckResult.LocalSupported
    }

    override fun isExecutableMount(fd: Int): Boolean = memScoped {
        val fs = alloc<statfs>()
        while (true) {
            if (fstatfs(fd, fs.ptr) == 0) break
            if (errno != EINTR) return@memScoped false
        }
        (fs.f_flags and MNT_NOEXEC.toUInt()) == 0u
    }

    override fun checkAclFd(
        fd: Int,
        currentUid: UInt,
        requirePrivate: Boolean,
        isDirectory: Boolean,
    ): PosixAclCheckResult = memScoped {
        set_posix_errno(0)
        val acl = acl_get_fd_np(fd, ACL_TYPE_EXTENDED)
        if (acl == null) {
            val code = errno
            return@memScoped if (code == 0 || code == ENOENT || code == ENOTSUP || code == EOPNOTSUPP) {
                PosixAclCheckResult.Ok
            } else {
                PosixAclCheckResult.Violation("Unable to inspect macOS extended ACL (${formatPosixErrno(code)}).")
            }
        }
        try {
            val entryVar = alloc<acl_entry_tVar>()
            val tagVar = alloc<acl_tag_tVar>()
            val permsetVar = alloc<acl_permset_tVar>()
            var entryId = ACL_FIRST_ENTRY
            while (true) {
                set_posix_errno(0)
                val rc = acl_get_entry(acl, entryId, entryVar.ptr)
                if (rc != 0) {
                    val code = errno
                    if (code == EINVAL) break
                    return@memScoped PosixAclCheckResult.Violation("Failed iterating macOS ACL entries (${formatPosixErrno(code)}).")
                }
                entryId = ACL_NEXT_ENTRY
                val entry = entryVar.value
                    ?: return@memScoped PosixAclCheckResult.Violation("macOS ACL returned null entry descriptor.")
                if (acl_get_tag_type(entry, tagVar.ptr) != 0) {
                    return@memScoped PosixAclCheckResult.Violation("Failed reading macOS ACL entry tag (${formatPosixErrno(errno)}).")
                }
                when (tagVar.value) {
                    ACL_EXTENDED_DENY -> {
                        // macOS home directories carry default `group:everyone deny delete`; deny rules never grant write access.
                    }
                    ACL_EXTENDED_ALLOW -> {
                        if (acl_get_permset(entry, permsetVar.ptr) != 0) {
                            return@memScoped PosixAclCheckResult.Violation("Failed reading macOS ACL permset (${formatPosixErrno(errno)}).")
                        }
                        val permset = permsetVar.value
                            ?: return@memScoped PosixAclCheckResult.Violation("macOS ACL entry returned null permset.")
                        for (perm in MacosMutatingAclPermissions) {
                            val hasPerm = acl_get_perm_np(permset, perm)
                            if (hasPerm < 0) {
                                return@memScoped PosixAclCheckResult.Violation("Failed checking macOS ACL permission 0x${perm.toString(16)}.")
                            }
                            if (hasPerm == 1) {
                                return@memScoped PosixAclCheckResult.Violation(
                                    "macOS extended ALLOW ACL grants mutating permission 0x${perm.toString(16)}.",
                                )
                            }
                        }
                        if (requirePrivate) {
                            for (perm in MacosPrivateReadAclPermissions) {
                                val hasPerm = acl_get_perm_np(permset, perm)
                                if (hasPerm < 0) {
                                    return@memScoped PosixAclCheckResult.Violation("Failed checking private macOS ACL permission 0x${perm.toString(16)}.")
                                }
                                if (hasPerm == 1) {
                                    return@memScoped PosixAclCheckResult.Violation(
                                        "Private file macOS extended ALLOW ACL grants read permission 0x${perm.toString(16)}.",
                                    )
                                }
                            }
                        }
                    }
                    else -> {
                        return@memScoped PosixAclCheckResult.Violation(
                            "Unsupported macOS ACL tag type 0x${tagVar.value.toString(16)}.",
                        )
                    }
                }
            }
            PosixAclCheckResult.Ok
        } finally {
            acl_free(acl)
        }
    }

    override fun flockNonBlocking(fd: Int): Int {
        while (true) {
            val rc = flock(fd, LOCK_EX or LOCK_NB)
            if (rc == 0) return 0
            val code = errno
            if (code == EINTR) continue
            if (code == EWOULDBLOCK || code == EAGAIN) return -1
            return if (code != 0) code else EIO
        }
    }

    override fun funlockFd(fd: Int): Int {
        while (true) {
            val rc = flock(fd, LOCK_UN)
            if (rc == 0) return 0
            val code = errno
            if (code == EINTR) continue
            return if (code != 0) code else EIO
        }
    }

    override fun syncFd(fd: Int): Int {
        while (true) {
            if (fcntl(fd, F_FULLFSYNC) == 0) return 0
            val code = errno
            if (code == EINTR) continue
            if (code != ENOTSUP && code != EOPNOTSUPP && code != EINVAL) return -1
            break
        }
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
    ): Int = linkat(parentDirFd, entryName, parentDirFd, backupName, 0)

    override fun renameInDir(
        parentDirFd: Int,
        sourcePath: String,
        sourceName: String,
        targetPath: String,
        targetName: String,
    ): Int = renameat(parentDirFd, sourceName, parentDirFd, targetName)

    override fun unlinkInDir(
        parentDirFd: Int,
        path: String,
        name: String,
    ): Int = unlinkat(parentDirFd, name, 0)

    override fun canonicalPathOfFd(fd: Int): PosixFdPathResult = memScoped {
        val capacity = maxOf(PATH_MAX, 1024)
        val buffer = allocArray<ByteVar>(capacity)
        buffer[0] = 0
        buffer[capacity - 1] = 0
        if (fcntl(fd, F_GETPATH, buffer) == -1) return@memScoped PosixFdPathResult.DeletedOrInvalid
        val path = buffer.toKString()
        if (path.isEmpty()) PosixFdPathResult.DeletedOrInvalid else PosixFdPathResult.Resolved(path)
    }

    override fun inspectRunningImage(compiledVersion: String): KodexRunningImageIdentity = memScoped {
        val info = alloc<dl_info>()
        val anchor = staticCFunction(::macosRunningImageAnchor)
        if (dladdr(anchor, info.ptr) == 0) {
            return@memScoped KodexRunningImageIdentity(
                compiledVersion = compiledVersion,
                evidence = KodexRunningImageEvidence.Unavailable(
                    reason = "dladdr failed to locate loaded macOS executable image header.",
                ),
            )
        }
        val base = info.dli_fbase
            ?: return@memScoped KodexRunningImageIdentity(
                compiledVersion = compiledVersion,
                evidence = KodexRunningImageEvidence.Unavailable(
                    reason = "dladdr returned null dli_fbase for loaded macOS image.",
                ),
            )
        val baseBytes = base.reinterpret<ByteVar>()
        val header = ByteArray(MachOHeader64Bytes) { index -> baseBytes[index] }
        val totalHeaderBytes = validateMachO64Arm64HeaderTotalBytes(header)
            ?: return@memScoped KodexRunningImageIdentity(
                compiledVersion = compiledVersion,
                evidence = KodexRunningImageEvidence.Unavailable(
                    reason = "Loaded macOS image is not a valid arm64 MH_EXECUTE Mach-O binary.",
                ),
            )
        val fullCommands = ByteArray(totalHeaderBytes) { index -> baseBytes[index] }
        val uuid = parseMachO64Arm64Uuid(fullCommands, fullCommands.size)
            ?: return@memScoped KodexRunningImageIdentity(
                compiledVersion = compiledVersion,
                evidence = KodexRunningImageEvidence.Unavailable(
                    reason = "Loaded macOS Mach-O executable image lacks a valid LC_UUID load command.",
                ),
            )
        KodexRunningImageIdentity(
            compiledVersion = compiledVersion,
            evidence = KodexRunningImageEvidence.MacosImageUuid(machOUuid = uuid),
        )
    }

    override fun createImageEvidenceCollector(): PosixImageEvidenceCollector = MachO64UuidCollector()

    override fun readImageEvidenceFromFd(fd: Int, fileSize: Long): KodexFileImageEvidence? {
        if (fileSize < MachOHeader64Bytes.toLong()) return null
        val header = readExactBoundedFromFd(fd, MachOHeader64Bytes) ?: return null
        if (header.size < MachOHeader64Bytes) return null
        val totalBytes = validateMachO64Arm64HeaderTotalBytes(header) ?: return null
        if (totalBytes.toLong() > fileSize) return null
        val remaining = totalBytes - MachOHeader64Bytes
        val full = ByteArray(totalBytes)
        header.copyInto(full, destinationOffset = 0, startIndex = 0, endIndex = MachOHeader64Bytes)
        if (remaining > 0) {
            val rest = readExactBoundedFromFd(fd, remaining) ?: return null
            if (rest.size < remaining) return null
            rest.copyInto(full, destinationOffset = MachOHeader64Bytes, startIndex = 0, endIndex = remaining)
        }
        val uuid = parseMachO64Arm64Uuid(full, full.size) ?: return null
        return KodexFileImageEvidence(machOUuid = uuid)
    }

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
    ): Nothing = throw UnsupportedOperationException("Linux verified fd handoff is unavailable on macOS.")
}

private fun stat.toPosixSnapshot(): PosixStatSnapshot {
    val immutableMask = (UF_IMMUTABLE or SF_IMMUTABLE or UF_APPEND or SF_APPEND).toUInt()
    return PosixStatSnapshot(
        dev = st_dev.toUInt().toULong(),
        ino = st_ino,
        mode = st_mode.toInt(),
        nlink = st_nlink.toLong(),
        uid = st_uid,
        gid = st_gid,
        size = st_size,
        mtimeEpochMs = st_mtimespec.tv_sec * 1_000L + st_mtimespec.tv_nsec / 1_000_000L,
        hasImmutableOrAppendFlag = (st_flags and immutableMask) != 0u,
    )
}

private class MachO64UuidCollector : PosixImageEvidenceCollector {
    private val headerBytes = ByteArray(MachOHeader64Bytes)
    private var headerFilled = 0
    private var fullBuffer: ByteArray? = null
    private var fullFilled = 0
    private var rejected = false

    override fun onChunk(buffer: ByteArray, length: Int) {
        if (rejected || length <= 0) return
        var srcOffset = 0
        if (fullBuffer == null) {
            val needHeader = MachOHeader64Bytes - headerFilled
            val takeHeader = minOf(needHeader, length)
            buffer.copyInto(headerBytes, destinationOffset = headerFilled, startIndex = 0, endIndex = takeHeader)
            headerFilled += takeHeader
            srcOffset += takeHeader
            if (headerFilled < MachOHeader64Bytes) return
            val totalNeeded = validateMachO64Arm64HeaderTotalBytes(headerBytes)
            if (totalNeeded == null) {
                rejected = true
                return
            }
            val allocated = ByteArray(totalNeeded)
            headerBytes.copyInto(allocated, destinationOffset = 0, startIndex = 0, endIndex = MachOHeader64Bytes)
            fullBuffer = allocated
            fullFilled = MachOHeader64Bytes
        }
        val target = fullBuffer ?: return
        if (fullFilled >= target.size || srcOffset >= length) return
        val takeMore = minOf(target.size - fullFilled, length - srcOffset)
        buffer.copyInto(target, destinationOffset = fullFilled, startIndex = srcOffset, endIndex = srcOffset + takeMore)
        fullFilled += takeMore
    }

    override fun finish(): KodexFileImageEvidence? {
        if (rejected) return null
        val bytes = fullBuffer ?: return null
        if (fullFilled < bytes.size) return null
        val uuid = parseMachO64Arm64Uuid(bytes, fullFilled) ?: return null
        return KodexFileImageEvidence(machOUuid = uuid)
    }
}

private fun validateMachO64Arm64HeaderTotalBytes(header: ByteArray): Int? {
    if (header.size < MachOHeader64Bytes) return null
    if (readMacosUInt32Le(header, 0) != MachO64Magic) return null
    if (readMacosUInt32Le(header, 4) != MachOCpuTypeArm64) return null
    if (readMacosUInt32Le(header, 12) != MachOFileTypeExecute) return null
    val ncmds = readMacosUInt32Le(header, 16)
    val sizeofcmds = readMacosUInt32Le(header, 20)
    if (ncmds == 0u || ncmds > MachOMaxCommandsCount) return null
    if (sizeofcmds < 8u || sizeofcmds > MachOMaxLoadCommandsBytes.toUInt()) return null
    return MachOHeader64Bytes + sizeofcmds.toInt()
}

private fun parseMachO64Arm64Uuid(bytes: ByteArray, length: Int): String? {
    if (length < MachOHeader64Bytes) return null
    val totalExpected = validateMachO64Arm64HeaderTotalBytes(bytes) ?: return null
    if (length < totalExpected) return null
    val ncmds = readMacosUInt32Le(bytes, 16)
    var offset = MachOHeader64Bytes
    var index = 0u
    while (index < ncmds && offset + 8 <= totalExpected) {
        val cmd = readMacosUInt32Le(bytes, offset)
        val cmdsize = readMacosUInt32Le(bytes, offset + 4)
        if (cmdsize < 8u || (cmdsize and 3u) != 0u) return null
        val nextOffsetLong = offset.toLong() + cmdsize.toLong()
        if (nextOffsetLong > totalExpected.toLong()) return null
        if (cmd == MachOLcUuid) {
            if (cmdsize != MachOUuidCommandBytes) return null
            val uuidStart = offset + 8
            var allZero = true
            for (i in 0 until 16) {
                if (bytes[uuidStart + i] != 0.toByte()) {
                    allZero = false
                    break
                }
            }
            if (allZero) return null
            return formatMachOUuid(bytes, uuidStart)
        }
        offset = nextOffsetLong.toInt()
        index++
    }
    return null
}

private fun formatMachOUuid(bytes: ByteArray, offset: Int): String {
    val hexChars = "0123456789abcdef"
    val out = CharArray(36)
    var pos = 0
    for (i in 0 until 16) {
        if (i == 4 || i == 6 || i == 8 || i == 10) {
            out[pos++] = '-'
        }
        val b = bytes[offset + i].toInt() and 0xFF
        out[pos++] = hexChars[b ushr 4]
        out[pos++] = hexChars[b and 0x0F]
    }
    return out.concatToString()
}

private fun readMacosUInt32Le(bytes: ByteArray, offset: Int): UInt =
    ((bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)).toUInt()
