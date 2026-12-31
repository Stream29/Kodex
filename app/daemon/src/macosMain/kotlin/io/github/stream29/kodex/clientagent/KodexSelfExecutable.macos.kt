@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import platform.osx.PROC_PIDPATHINFO_MAXSIZE
import platform.osx.proc_pidpath
import platform.posix.EINTR
import platform.posix.F_GETPATH
import platform.posix.O_CLOEXEC
import platform.posix.O_DIRECTORY
import platform.posix.O_NOFOLLOW
import platform.posix.O_NONBLOCK
import platform.posix.O_RDONLY
import platform.posix.PATH_MAX
import platform.posix.SF_APPEND
import platform.posix.SF_IMMUTABLE
import platform.posix.S_ISGID
import platform.posix.S_ISUID
import platform.posix.UF_APPEND
import platform.posix.UF_IMMUTABLE
import platform.posix.dl_info
import platform.posix.dladdr
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.fstat
import platform.posix.getpid
import platform.posix.stat

private const val MacosSelfMaxPathDepth: Int = 128
private const val MacosSelfMachO64Magic: UInt = 0xFEEDFACFu
private const val MacosSelfMachOCpuTypeArm64: UInt = 0x0100000Cu
private const val MacosSelfMachOFileTypeExecute: UInt = 0x00000002u
private const val MacosSelfMachOLcUuid: UInt = 0x0000001Bu
private const val MacosSelfMachOHeader64Bytes: Int = 32
private const val MacosSelfMachOUuidCommandBytes: UInt = 24u
private const val MacosSelfMachOMaxCommandsCount: UInt = 16_384u
private const val MacosSelfMachOMaxLoadCommandsBytes: Int = 256 * 1024

private val MacosKodexSelfExecutableOpener: KodexSelfExecutableOpener =
    PosixVerifiedSelfExecutableOpener(MacosKodexSelfExecutableHost)

internal actual fun kodexPosixSelfExecutableOpener(): KodexSelfExecutableOpener =
    MacosKodexSelfExecutableOpener

private fun macosSelfExecutableImageAnchor() = Unit

private data class MacosRunningMachOHeaderIdentity(
    val cpuSubtype: UInt,
    val ncmds: UInt,
    val sizeofcmds: UInt,
    val totalHeaderBytes: Int,
    val uuid: String,
)

private data class MacosSelfSplitPath(
    val parentPath: String,
    val fileName: String,
)

private data class MacosVerifiedParentDir(
    val fd: Int,
    val stat: PosixStatSnapshot,
    val canonicalPath: String,
)

private object MacosKodexSelfExecutableHost : PosixSelfExecutableHost {

    override fun openVerifiedHandle(): PosixOpenedSelfExecutable? {
        if (currentLauncherTarget() != "macos-arm64") return null

        // Establish authoritative in-memory running Mach-O image identity before touching disk.
        val runningIdentity = readInMemoryMacosMachOIdentity() ?: return null
        val kernelExePath = readMacosKernelExecutablePath() ?: return null
        val split = splitMacosAbsoluteFilePath(kernelExePath) ?: return null

        val parent = openMacosVerifiedParentNoFollow(split.parentPath) ?: return null
        var fd = -1
        var handedOff = false
        try {
            val expectedFilePath = joinMacosChild(parent.canonicalPath, split.fileName)
            fd = openRetryEintr(expectedFilePath, O_RDONLY or O_NOFOLLOW or O_CLOEXEC or O_NONBLOCK)
            if (fd < 0) return null

            val fdKernelPath = readMacosFdPath(fd)?.let(::normalizeAbsolutePosixSelfPath) ?: return null
            if (!fdKernelPath.equals(expectedFilePath, ignoreCase = true)) return null

            val parentNow = statFd(parent.fd) ?: return null
            val parentNowPath = readMacosFdPath(parent.fd)?.let(::normalizeAbsolutePosixSelfPath) ?: return null
            if (!parentNow.isDirectory ||
                parentNow.dev != parent.stat.dev ||
                parentNow.ino != parent.stat.ino ||
                !parentNowPath.equals(parent.canonicalPath, ignoreCase = true)
            ) {
                return null
            }

            val before = statFd(fd) ?: return null
            if (!before.isRegularFile || before.dev != parent.stat.dev) return null
            if (before.size !in runningIdentity.totalHeaderBytes.toLong()..MaxKodexInstallationBinaryBytes) return null
            if ((before.mode and (S_ISUID or S_ISGID)) != 0) return null

            val diskHeader = preadExactFromFd(fd, runningIdentity.totalHeaderBytes, 0L) ?: return null
            val diskIdentity = parseMacosMachOHeaderIdentity(diskHeader) ?: return null
            if (diskIdentity != runningIdentity) return null

            val after = statFd(fd) ?: return null
            if (!after.isRegularFile ||
                after.dev != before.dev ||
                after.ino != before.ino ||
                after.size != before.size ||
                after.mtimeEpochMs != before.mtimeEpochMs ||
                (after.mode and (S_ISUID or S_ISGID)) != 0
            ) {
                return null
            }

            handedOff = true
            return PosixOpenedSelfExecutable(
                fd = fd,
                initialStat = before,
                headerPrefixBytes = diskHeader,
                expectedRunningUuid = runningIdentity.uuid,
            )
        } finally {
            closeRetryEintr(parent.fd)
            if (!handedOff && fd >= 0) closeRetryEintr(fd)
        }
    }

    override fun statFd(fd: Int): PosixStatSnapshot? = memScoped {
        val st = alloc<stat>()
        while (true) {
            if (fstat(fd, st.ptr) == 0) break
            if (errno != EINTR) return@memScoped null
        }
        val immutableMask = (UF_IMMUTABLE or SF_IMMUTABLE or UF_APPEND or SF_APPEND).toUInt()
        PosixStatSnapshot(
            dev = st.st_dev.toUInt().toULong(),
            ino = st.st_ino,
            mode = st.st_mode.toInt(),
            nlink = st.st_nlink.toLong(),
            uid = st.st_uid,
            gid = st.st_gid,
            size = st.st_size,
            mtimeEpochMs = st.st_mtimespec.tv_sec * 1_000L + st.st_mtimespec.tv_nsec / 1_000_000L,
            hasImmutableOrAppendFlag = (st.st_flags and immutableMask) != 0u,
        )
    }

    override fun verifyHandleAtEof(
        fd: Int,
        initialStat: PosixStatSnapshot,
        streamedPrefix: ByteArray,
        expectedRunningUuid: String?,
    ): Boolean {
        if (expectedRunningUuid == null) return false
        val liveRunning = readInMemoryMacosMachOIdentity() ?: return false
        if (!liveRunning.uuid.equals(expectedRunningUuid, ignoreCase = true)) return false
        val streamedIdentity = parseMacosMachOHeaderIdentity(streamedPrefix) ?: return false
        return streamedIdentity == liveRunning
    }

    private fun openMacosVerifiedParentNoFollow(parentPath: String): MacosVerifiedParentDir? {
        val normalized = normalizeAbsolutePosixSelfPath(parentPath) ?: return null
        val segments = if (normalized == "/") emptyList() else normalized.substring(1).split('/')
        if (segments.size > MacosSelfMaxPathDepth) return null

        val rootFd = openRetryEintr("/", O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
        if (rootFd < 0) return null
        var currentFd = rootFd
        var currentStat: PosixStatSnapshot
        var currentPath = "/"
        var handedOff = false
        try {
            val rootStat = statFd(rootFd) ?: return null
            if (!rootStat.isDirectory) return null
            currentStat = rootStat

            var builtPath = ""
            for (segment in segments) {
                builtPath = "$builtPath/$segment"
                val nextFd = openRetryEintr(builtPath, O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
                if (nextFd < 0) return null
                val nextStat = statFd(nextFd)
                if (nextStat == null || !nextStat.isDirectory) {
                    closeRetryEintr(nextFd)
                    return null
                }
                closeRetryEintr(currentFd)
                currentFd = nextFd
                currentStat = nextStat
                currentPath = builtPath
            }

            val kernelPath = readMacosFdPath(currentFd)?.let(::normalizeAbsolutePosixSelfPath) ?: return null
            if (!kernelPath.equals(currentPath, ignoreCase = true)) return null

            handedOff = true
            return MacosVerifiedParentDir(
                fd = currentFd,
                stat = currentStat,
                canonicalPath = kernelPath,
            )
        } finally {
            if (!handedOff) closeRetryEintr(currentFd)
        }
    }
}

private fun readMacosKernelExecutablePath(): String? = memScoped {
    val capacity = PROC_PIDPATHINFO_MAXSIZE
    if (capacity <= 1) return@memScoped null
    val buffer = allocArray<ByteVar>(capacity)
    buffer[0] = 0
    buffer[capacity - 1] = 0
    val length = proc_pidpath(getpid(), buffer, capacity.toUInt())
    if (length <= 0 || length >= capacity) return@memScoped null
    buffer[length] = 0
    normalizeAbsolutePosixSelfPath(buffer.toKString())
}

private fun readMacosFdPath(fd: Int): String? = memScoped {
    val capacity = maxOf(PATH_MAX, 1024)
    val buffer = allocArray<ByteVar>(capacity)
    buffer[0] = 0
    buffer[capacity - 1] = 0
    if (fcntl(fd, F_GETPATH, buffer) == -1) return@memScoped null
    buffer.toKString().takeIf(String::isNotEmpty)
}

private fun readInMemoryMacosMachOIdentity(): MacosRunningMachOHeaderIdentity? = memScoped {
    val info = alloc<dl_info>()
    val anchor = staticCFunction(::macosSelfExecutableImageAnchor)
    if (dladdr(anchor, info.ptr) == 0) return@memScoped null
    val base = info.dli_fbase ?: return@memScoped null
    val baseBytes = base.reinterpret<ByteVar>()
    val header32 = ByteArray(MacosSelfMachOHeader64Bytes) { index -> baseBytes[index] }
    val totalHeaderBytes = validateMacosSelfMachOHeaderTotalBytes(header32) ?: return@memScoped null
    val fullHeader = ByteArray(totalHeaderBytes) { index -> baseBytes[index] }
    parseMacosMachOHeaderIdentity(fullHeader)
}

private fun validateMacosSelfMachOHeaderTotalBytes(header: ByteArray): Int? {
    if (header.size < MacosSelfMachOHeader64Bytes) return null
    if (readMacosSelfUInt32Le(header, 0) != MacosSelfMachO64Magic) return null
    if (readMacosSelfUInt32Le(header, 4) != MacosSelfMachOCpuTypeArm64) return null
    if (readMacosSelfUInt32Le(header, 12) != MacosSelfMachOFileTypeExecute) return null
    val ncmds = readMacosSelfUInt32Le(header, 16)
    val sizeofcmds = readMacosSelfUInt32Le(header, 20)
    if (ncmds == 0u || ncmds > MacosSelfMachOMaxCommandsCount) return null
    if (sizeofcmds < 8u || sizeofcmds > MacosSelfMachOMaxLoadCommandsBytes.toUInt()) return null
    return MacosSelfMachOHeader64Bytes + sizeofcmds.toInt()
}

private fun parseMacosMachOHeaderIdentity(bytes: ByteArray): MacosRunningMachOHeaderIdentity? {
    val totalExpected = validateMacosSelfMachOHeaderTotalBytes(bytes) ?: return null
    if (bytes.size < totalExpected) return null
    val cpuSubtype = readMacosSelfUInt32Le(bytes, 8)
    val ncmds = readMacosSelfUInt32Le(bytes, 16)
    val sizeofcmds = readMacosSelfUInt32Le(bytes, 20)
    var offset = MacosSelfMachOHeader64Bytes
    var index = 0u
    while (index < ncmds && offset + 8 <= totalExpected) {
        val cmd = readMacosSelfUInt32Le(bytes, offset)
        val cmdsize = readMacosSelfUInt32Le(bytes, offset + 4)
        if (cmdsize < 8u || (cmdsize and 3u) != 0u) return null
        val nextOffsetLong = offset.toLong() + cmdsize.toLong()
        if (nextOffsetLong > totalExpected.toLong()) return null
        if (cmd == MacosSelfMachOLcUuid) {
            if (cmdsize != MacosSelfMachOUuidCommandBytes) return null
            val uuidStart = offset + 8
            var allZero = true
            for (i in 0 until 16) {
                if (bytes[uuidStart + i] != 0.toByte()) {
                    allZero = false
                    break
                }
            }
            if (allZero) return null
            return MacosRunningMachOHeaderIdentity(
                cpuSubtype = cpuSubtype,
                ncmds = ncmds,
                sizeofcmds = sizeofcmds,
                totalHeaderBytes = totalExpected,
                uuid = formatMacosSelfMachOUuid(bytes, uuidStart),
            )
        }
        offset = nextOffsetLong.toInt()
        index++
    }
    return null
}

private fun formatMacosSelfMachOUuid(bytes: ByteArray, offset: Int): String {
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

private fun readMacosSelfUInt32Le(bytes: ByteArray, offset: Int): UInt =
    ((bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)).toUInt()

private fun splitMacosAbsoluteFilePath(normalizedPath: String): MacosSelfSplitPath? {
    if (normalizedPath == "/" || !normalizedPath.startsWith('/')) return null
    val lastSlash = normalizedPath.lastIndexOf('/')
    if (lastSlash < 0) return null
    val fileName = normalizedPath.substring(lastSlash + 1)
    if (fileName.isEmpty() || fileName == "." || fileName == "..") return null
    val parentPath = if (lastSlash == 0) "/" else normalizedPath.substring(0, lastSlash)
    return MacosSelfSplitPath(parentPath = parentPath, fileName = fileName)
}

private fun joinMacosChild(parentCanonical: String, childName: String): String =
    if (parentCanonical == "/") "/$childName" else "$parentCanonical/$childName"
