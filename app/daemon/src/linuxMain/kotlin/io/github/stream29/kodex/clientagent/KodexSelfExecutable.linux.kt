@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.linux.fstatfs
import platform.linux.statfs
import platform.posix.EINTR
import platform.posix.O_CLOEXEC
import platform.posix.O_DIRECTORY
import platform.posix.O_NOFOLLOW
import platform.posix.O_NONBLOCK
import platform.posix.O_RDONLY
import platform.posix.S_ISGID
import platform.posix.S_ISUID
import platform.posix.errno
import platform.posix.fstat
import platform.posix.stat

private const val LinuxSelfProcSuperMagic: Long = 0x9FA0L
private const val LinuxSelfElf64HeaderBytes: Int = 64
private const val LinuxSelfElfMachineX8664: Int = 0x003E
private const val LinuxSelfElfMachineAarch64: Int = 0x00B7
private const val LinuxSelfElfTypeExec: Int = 0x0002
private const val LinuxSelfElfTypeDyn: Int = 0x0003

private val LinuxKodexSelfExecutableOpener: KodexSelfExecutableOpener =
    PosixVerifiedSelfExecutableOpener(LinuxKodexSelfExecutableHost)

internal actual fun kodexPosixSelfExecutableOpener(): KodexSelfExecutableOpener =
    LinuxKodexSelfExecutableOpener

private object LinuxKodexSelfExecutableHost : PosixSelfExecutableHost {

    override fun openVerifiedHandle(): PosixOpenedSelfExecutable? {
        val expectedMachine = expectedLinuxElfMachineForCurrentTarget() ?: return null
        if (!verifyRealLinuxProcfsForSelf()) return null

        // Open /proc/self/exe directly so the kernel resolves mm->exe_file without any mutable path alias.
        val fd = openRetryEintr("/proc/self/exe", O_RDONLY or O_CLOEXEC or O_NONBLOCK)
        if (fd < 0) return null
        var handedOff = false
        try {
            val before = statFd(fd) ?: return null
            if (!before.isRegularFile) return null
            if (before.size !in LinuxSelfElf64HeaderBytes.toLong()..MaxKodexInstallationBinaryBytes) return null
            if ((before.mode and (S_ISUID or S_ISGID)) != 0) return null

            val header = preadExactFromFd(fd, LinuxSelfElf64HeaderBytes, 0L) ?: return null
            if (!isValidLinuxElf64LeHeader(header, expectedMachine)) return null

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
                headerPrefixBytes = header,
            )
        } finally {
            if (!handedOff) closeRetryEintr(fd)
        }
    }

    override fun statFd(fd: Int): PosixStatSnapshot? = memScoped {
        val st = alloc<stat>()
        while (true) {
            if (fstat(fd, st.ptr) == 0) break
            if (errno != EINTR) return@memScoped null
        }
        PosixStatSnapshot(
            dev = st.st_dev,
            ino = st.st_ino,
            mode = st.st_mode.toInt(),
            nlink = st.st_nlink.toLong(),
            uid = st.st_uid,
            gid = st.st_gid,
            size = st.st_size,
            mtimeEpochMs = st.st_mtim.tv_sec * 1_000L + st.st_mtim.tv_nsec / 1_000_000L,
            hasImmutableOrAppendFlag = false,
        )
    }

    override fun verifyHandleAtEof(
        fd: Int,
        initialStat: PosixStatSnapshot,
        streamedPrefix: ByteArray,
        expectedRunningUuid: String?,
    ): Boolean {
        val expectedMachine = expectedLinuxElfMachineForCurrentTarget() ?: return false
        if (!isValidLinuxElf64LeHeader(streamedPrefix, expectedMachine)) return false
        if (!verifyRealLinuxProcfsForSelf()) return false

        val exeFd = openRetryEintr("/proc/self/exe", O_RDONLY or O_CLOEXEC or O_NONBLOCK)
        if (exeFd < 0) return false
        return try {
            val exeStat = statFd(exeFd) ?: return false
            exeStat.isRegularFile &&
                exeStat.dev == initialStat.dev &&
                exeStat.ino == initialStat.ino &&
                exeStat.size == initialStat.size
        } finally {
            closeRetryEintr(exeFd)
        }
    }
}

private fun expectedLinuxElfMachineForCurrentTarget(): Int? = when (currentLauncherTarget()) {
    "linux-x64" -> LinuxSelfElfMachineX8664
    "linux-arm64" -> LinuxSelfElfMachineAarch64
    else -> null
}

private fun verifyRealLinuxProcfsForSelf(): Boolean {
    val procFd = openRetryEintr("/proc", O_RDONLY or O_DIRECTORY or O_NOFOLLOW or O_CLOEXEC)
    if (procFd < 0) return false
    val procOk = try {
        isLinuxProcfsSuperMagic(procFd)
    } finally {
        closeRetryEintr(procFd)
    }
    if (!procOk) return false

    val selfFd = openRetryEintr("/proc/self", O_RDONLY or O_DIRECTORY or O_CLOEXEC)
    if (selfFd < 0) return false
    return try {
        isLinuxProcfsSuperMagic(selfFd)
    } finally {
        closeRetryEintr(selfFd)
    }
}

private fun isLinuxProcfsSuperMagic(fd: Int): Boolean = memScoped {
    val fs = alloc<statfs>()
    while (true) {
        if (fstatfs(fd, fs.ptr) == 0) break
        if (errno != EINTR) return@memScoped false
    }
    fs.f_type == LinuxSelfProcSuperMagic
}

private fun isValidLinuxElf64LeHeader(header: ByteArray, expectedMachine: Int): Boolean {
    if (header.size < LinuxSelfElf64HeaderBytes) return false
    if (header[0] != 0x7F.toByte() ||
        header[1] != 0x45.toByte() ||
        header[2] != 0x4C.toByte() ||
        header[3] != 0x46.toByte()
    ) {
        return false
    }
    if (header[4] != 0x02.toByte() || header[5] != 0x01.toByte() || header[6] != 0x01.toByte()) {
        return false
    }
    val eType = readLinuxSelfUInt16Le(header, 16)
    if (eType != LinuxSelfElfTypeExec && eType != LinuxSelfElfTypeDyn) return false
    val eMachine = readLinuxSelfUInt16Le(header, 18)
    return eMachine == expectedMachine
}

private fun readLinuxSelfUInt16Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8)
