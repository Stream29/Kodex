@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.clientagent.wininstall.kodex_win_atomic_replace_once
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_close_handle
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_create_backup_hardlink
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_create_exclusive_staging
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_delete_owned_file
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_dir_close
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_dir_next
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_dir_open
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_ensure_install_directory
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_inspect_installation
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_lock_open
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_lock_release_and_close
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_lock_try_acquire
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_mark_executable_and_sync
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_normalize_lock_key
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_open_private_read
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_open_regular_inspect
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_read_handle
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_read_running_release_id
import io.github.stream29.kodex.clientagent.wininstall.kodex_win_write_private_temp
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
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
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private const val WindowsHostTargetPlatform: String = "windows-x64"

private const val PathUtf8BufferBytes: Int = 16_384
private const val IdBufferBytes: Int = 128
private const val ReleaseIdBufferBytes: Int = 256
private const val DetailBufferBytes: Int = 1024
private const val DirEntryNameBufferBytes: Int = 4096
private const val HashReadChunkBytes: Int = 64 * 1024

private const val LockContentionDelayMs: Long = 25L
private const val LockBusyBudgetMs: Long = 2_000L
private const val ReplaceInitialBackoffMs: Long = 25L
private const val ReplaceMaxBackoffMs: Long = 250L
private const val PrivateTextReplaceBudgetMs: Long = 1_000L

private const val EligReady: Int = 0
private const val EligCreatable: Int = 1
private const val RejectUnsupportedPlatform: Int = 10
private const val RejectReadOnlyOrUnwritable: Int = 11
private const val RejectElevatedProcess: Int = 12
private const val RejectTempOrShared: Int = 13
private const val RejectRemoteOrUnsupported: Int = 14
private const val RejectSymlinkOrReparse: Int = 15
private const val RejectOwnerOrAcl: Int = 16
private const val RejectNonRegular: Int = 17
private const val RejectPathResolution: Int = 18

private const val ReplaceOk: Int = 0
private const val ReplaceBusy: Int = 1

private const val DeleteDeleted: Int = 0
private const val DeleteAlreadyAbsent: Int = 1
private const val DeleteBusy: Int = 2

internal actual fun kodexInstallationPlatform(): KodexInstallationPlatformPort =
    WindowsKodexInstallationPlatform

private object WindowsInstallationLockTable {
    private val guard: Mutex = Mutex()
    private val locks: MutableMap<String, Mutex> = mutableMapOf()

    suspend fun mutexFor(key: String): Mutex = guard.withLock {
        locks.getOrPut(key) { Mutex() }
    }
}

internal object WindowsKodexInstallationPlatform : KodexInstallationPlatformPort {

    override fun osPlatform(): OsPlatform = OsPlatform.Windows

    override fun resolveOfficialDefaultDir(env: (String) -> String?): Path? {
        val localAppData = env("LOCALAPPDATA")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if ('\u0000' in localAppData) return null
        val normalized = localAppData.replace('/', '\\')
        if (normalized.startsWith("\\\\")) return null
        if (normalized.length < 3 ||
            !(normalized[0] in 'A'..'Z' || normalized[0] in 'a'..'z') ||
            normalized[1] != ':' ||
            normalized[2] != '\\'
        ) {
            return null
        }
        val base = normalized.trimEnd('\\').let { trimmed ->
            if (trimmed.length == 2 && trimmed[1] == ':') "$trimmed\\" else trimmed
        }
        return Path(Path(base), "kodex", "bin")
    }

    override suspend fun inspectInstallation(layout: KodexInstallationLayout): KodexInstallationInspection {
        if (layout.targetPlatform != WindowsHostTargetPlatform) {
            return KodexInstallationInspection(
                eligibility = KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.UnsupportedPlatform,
                    detail = "Windows host target $WindowsHostTargetPlatform cannot manage ${layout.targetPlatform}.",
                ),
                targetPlatform = WindowsHostTargetPlatform,
                osPlatform = OsPlatform.Windows,
            )
        }
        val installPathStr = layout.installDir.toString()
        if ('\u0000' in installPathStr) {
            return KodexInstallationInspection(
                eligibility = KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Installation directory path contains a NUL character.",
                ),
                targetPlatform = WindowsHostTargetPlatform,
                osPlatform = OsPlatform.Windows,
            )
        }
        val officialDirStr = resolveOfficialDefaultDir(::environmentVariable)?.toString()
        val eligibility = withContext(Dispatchers.IO) {
            invokeEligibilityCall(
                installPathStr = installPathStr,
                officialDirStr = officialDirStr,
                createIfMissing = false,
            )
        }
        return KodexInstallationInspection(
            eligibility = eligibility,
            targetPlatform = WindowsHostTargetPlatform,
            osPlatform = OsPlatform.Windows,
        )
    }

    override suspend fun inspectRunningImage(compiledVersion: String): KodexRunningImageIdentity =
        withContext(Dispatchers.IO) {
            memScoped {
                val releaseIdBuf = allocArray<ByteVar>(ReleaseIdBufferBytes)
                val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                val found = kodex_win_read_running_release_id(
                    releaseIdBuf,
                    ReleaseIdBufferBytes,
                    detailBuf,
                    DetailBufferBytes,
                )
                val evidence = if (found == 1) {
                    val id = releaseIdBuf.toKString()
                    if (id.isNotBlank()) {
                        KodexRunningImageEvidence.WindowsEmbeddedReleaseId(id)
                    } else {
                        KodexRunningImageEvidence.Unavailable(
                            "Embedded Windows unique release identifier is empty.",
                        )
                    }
                } else {
                    val detail = detailBuf.toKString().ifBlank {
                        "Running Windows image does not expose an explicit embedded unique release identifier."
                    }
                    KodexRunningImageEvidence.Unavailable(detail)
                }
                KodexRunningImageIdentity(
                    compiledVersion = compiledVersion,
                    evidence = evidence,
                )
            }
        }

    override suspend fun inspectRegularFile(
        path: Path,
        computeSha256: Boolean,
    ): KodexRegularFileInspection {
        val pathStr = path.toString()
        if ('\u0000' in pathStr) {
            return KodexRegularFileInspection.Invalid(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "File path contains a NUL character.",
            )
        }
        return withContext(Dispatchers.IO) {
            var openedHandle = 0L
            try {
                val openResult = memScoped {
                    val handleOut = alloc<LongVar>()
                    val sizeOut = alloc<LongVar>()
                    val linkCountOut = alloc<LongVar>()
                    val mtimeOut = alloc<LongVar>()
                    val hasMtimeOut = alloc<IntVar>()
                    val isExecOut = alloc<IntVar>()
                    val ownerVerifiedOut = alloc<IntVar>()
                    val volIdBuf = allocArray<ByteVar>(IdBufferBytes)
                    val fileIdBuf = allocArray<ByteVar>(IdBufferBytes)
                    val releaseIdBuf = allocArray<ByteVar>(ReleaseIdBufferBytes)
                    val hasReleaseIdOut = alloc<IntVar>()
                    val rejectReasonOut = alloc<IntVar>()
                    val detailBuf = allocArray<ByteVar>(DetailBufferBytes)

                    val rc = kodex_win_open_regular_inspect(
                        pathStr,
                        if (computeSha256) 1 else 0,
                        handleOut.ptr,
                        sizeOut.ptr,
                        linkCountOut.ptr,
                        mtimeOut.ptr,
                        hasMtimeOut.ptr,
                        isExecOut.ptr,
                        ownerVerifiedOut.ptr,
                        volIdBuf,
                        IdBufferBytes,
                        fileIdBuf,
                        IdBufferBytes,
                        releaseIdBuf,
                        ReleaseIdBufferBytes,
                        hasReleaseIdOut.ptr,
                        rejectReasonOut.ptr,
                        detailBuf,
                        DetailBufferBytes,
                    )
                    when (rc) {
                        0 -> RegularOpenOutcome.Absent
                        1 -> {
                            openedHandle = handleOut.value
                            val volId = volIdBuf.toKString()
                            val fileId = fileIdBuf.toKString()
                            if (volId.isBlank() || fileId.isBlank()) {
                                RegularOpenOutcome.Invalid(
                                    reason = KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem,
                                    detail = "FileIdInfo returned empty volume or file identifier.",
                                )
                            } else {
                                val releaseId = if (hasReleaseIdOut.value == 1) {
                                    releaseIdBuf.toKString().takeIf { it.isNotBlank() }
                                } else {
                                    null
                                }
                                RegularOpenOutcome.Opened(
                                    size = sizeOut.value,
                                    hardLinkCount = linkCountOut.value.takeIf { it >= 0L },
                                    lastModifiedEpochMs = if (hasMtimeOut.value == 1) mtimeOut.value else null,
                                    isExecutable = isExecOut.value == 1,
                                    ownerVerified = ownerVerifiedOut.value == 1,
                                    volumeId = volId,
                                    fileId = fileId,
                                    windowsReleaseId = releaseId,
                                )
                            }
                        }
                        else -> RegularOpenOutcome.Invalid(
                            reason = mapRejectReason(rejectReasonOut.value),
                            detail = detailBuf.toKString().ifBlank { "Regular file inspection failed." },
                        )
                    }
                }

                when (openResult) {
                    RegularOpenOutcome.Absent -> KodexRegularFileInspection.Absent
                    is RegularOpenOutcome.Invalid -> KodexRegularFileInspection.Invalid(
                        reason = openResult.reason,
                        detail = openResult.detail,
                    )
                    is RegularOpenOutcome.Opened -> {
                        val sha256 = if (computeSha256) {
                            computeSha256FromOpenHandle(openedHandle, openResult.size)
                                ?: return@withContext KodexRegularFileInspection.Invalid(
                                    reason = KodexEligibilityRejectionReason.NonRegularEntry,
                                    detail = "Failed reading file content or file size changed during SHA-256 verification.",
                                )
                        } else {
                            null
                        }
                        KodexRegularFileInspection.Regular(
                            size = openResult.size,
                            sha256 = sha256,
                            fileIdentity = KodexFileIdentity(
                                volumeId = openResult.volumeId,
                                fileId = openResult.fileId,
                                hardLinkCount = openResult.hardLinkCount,
                            ),
                            isExecutable = openResult.isExecutable,
                            ownerVerified = openResult.ownerVerified,
                            lastModifiedEpochMs = openResult.lastModifiedEpochMs,
                            imageEvidence = openResult.windowsReleaseId?.let {
                                KodexFileImageEvidence(windowsReleaseId = it)
                            },
                        )
                    }
                }
            } finally {
                if (openedHandle != 0L) {
                    kodex_win_close_handle(openedHandle)
                }
            }
        }
    }

    override suspend fun ensureInstallDirectory(layout: KodexInstallationLayout): KodexInstallationEligibility {
        if (layout.targetPlatform != WindowsHostTargetPlatform) {
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.UnsupportedPlatform,
                detail = "Windows host target $WindowsHostTargetPlatform cannot manage ${layout.targetPlatform}.",
            )
        }
        val installPathStr = layout.installDir.toString()
        if ('\u0000' in installPathStr) {
            return KodexInstallationEligibility.ReadOnlyOrUnsupported(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Installation directory path contains a NUL character.",
            )
        }
        val officialDirStr = resolveOfficialDefaultDir(::environmentVariable)?.toString()
        return withContext(Dispatchers.IO) {
            invokeEligibilityCall(
                installPathStr = installPathStr,
                officialDirStr = officialDirStr,
                createIfMissing = true,
            )
        }
    }

    override suspend fun <T> withInstallationLock(
        lockPath: Path,
        block: suspend () -> T,
    ): T {
        val lockPathStr = lockPath.toString()
        if ('\u0000' in lockPathStr) {
            throw IOException("Installation lock path contains a NUL character.")
        }
        val lockKey = withContext(Dispatchers.IO) {
            memScoped {
                val keyBuf = allocArray<ByteVar>(PathUtf8BufferBytes)
                if (kodex_win_normalize_lock_key(lockPathStr, keyBuf, PathUtf8BufferBytes) == 1) {
                    keyBuf.toKString()
                } else {
                    lockPathStr.replace('/', '\\').lowercase()
                }
            }
        }
        val inProcessMutex = WindowsInstallationLockTable.mutexFor(lockKey)
        val acquireClock = TimeSource.Monotonic.markNow()
        while (!inProcessMutex.tryLock()) {
            currentCoroutineContext().ensureActive()
            if (acquireClock.elapsedNow().inWholeMilliseconds >= LockBusyBudgetMs) {
                throw KodexInstallationLockBusyException(
                    "Installation lock $lockPath is busy within this process.",
                )
            }
            delay(LockContentionDelayMs)
        }
        return try {
            val handle = withContext(Dispatchers.IO) {
                memScoped {
                    val handleOut = alloc<LongVar>()
                    val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                    if (kodex_win_lock_open(lockPathStr, handleOut.ptr, detailBuf, DetailBufferBytes) != 0) {
                        val detail = detailBuf.toKString().ifBlank { "Unable to open installation lock $lockPath." }
                        throw IOException(detail)
                    }
                    handleOut.value
                }
            }
            var lockAcquired = false
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val status = withContext(Dispatchers.IO) {
                        memScoped {
                            val osErr = alloc<IntVar>()
                            val rc = kodex_win_lock_try_acquire(handle, osErr.ptr)
                            if (rc < 0) {
                                throw IOException(
                                    "Could not acquire exclusive installation lock $lockPath (Windows error ${osErr.value}).",
                                )
                            }
                            rc
                        }
                    }
                    if (status == 0) {
                        lockAcquired = true
                        break
                    }
                    if (acquireClock.elapsedNow().inWholeMilliseconds >= LockBusyBudgetMs) {
                        throw KodexInstallationLockBusyException(
                            "Installation lock $lockPath is currently held by another process.",
                        )
                    }
                    delay(LockContentionDelayMs)
                }
                block()
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (lockAcquired) {
                        memScoped {
                            val osErr = alloc<IntVar>()
                            kodex_win_lock_release_and_close(handle, osErr.ptr)
                        }
                    } else {
                        kodex_win_close_handle(handle)
                    }
                }
            }
        } finally {
            inProcessMutex.unlock()
        }
    }

    override suspend fun createExclusiveStagingFile(
        installDir: Path,
        fileName: String,
    ): Path {
        val dirStr = installDir.toString()
        if ('\u0000' in dirStr || '\u0000' in fileName) {
            throw IOException("Staging path or filename contains a NUL character.")
        }
        return withContext(Dispatchers.IO) {
            memScoped {
                val createdBuf = allocArray<ByteVar>(PathUtf8BufferBytes)
                val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                val rc = kodex_win_create_exclusive_staging(
                    dirStr,
                    fileName,
                    createdBuf,
                    PathUtf8BufferBytes,
                    detailBuf,
                    DetailBufferBytes,
                )
                if (rc != 0) {
                    val detail = detailBuf.toKString().ifBlank {
                        "Could not create exclusive staging file $fileName in $installDir."
                    }
                    throw IOException(detail)
                }
                Path(createdBuf.toKString())
            }
        }
    }

    override suspend fun markExecutableAndSync(path: Path) {
        val pathStr = path.toString()
        if ('\u0000' in pathStr) {
            throw IOException("Executable path contains a NUL character.")
        }
        withContext(Dispatchers.IO) {
            memScoped {
                val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                if (kodex_win_mark_executable_and_sync(pathStr, detailBuf, DetailBufferBytes) != 0) {
                    val detail = detailBuf.toKString().ifBlank {
                        "Failed applying executable ACL and syncing $path."
                    }
                    throw IOException(detail)
                }
            }
        }
    }

    override suspend fun readPrivateText(
        path: Path,
        maxBytes: Long,
    ): KodexPrivateTextRead {
        val pathStr = path.toString()
        if ('\u0000' in pathStr) {
            return KodexPrivateTextRead.Invalid(
                reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                detail = "Private file path contains a NUL character.",
            )
        }
        if (maxBytes < 0L) {
            return KodexPrivateTextRead.Failed("maxBytes must be non-negative: $maxBytes")
        }
        return withContext(Dispatchers.IO) {
            var handle = 0L
            try {
                val opened = memScoped {
                    val handleOut = alloc<LongVar>()
                    val sizeOut = alloc<LongVar>()
                    val rejectOut = alloc<IntVar>()
                    val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                    val rc = kodex_win_open_private_read(
                        pathStr,
                        maxBytes,
                        handleOut.ptr,
                        sizeOut.ptr,
                        rejectOut.ptr,
                        detailBuf,
                        DetailBufferBytes,
                    )
                    when (rc) {
                        0 -> PrivateOpenOutcome.Absent
                        1 -> {
                            handle = handleOut.value
                            PrivateOpenOutcome.Ready(sizeOut.value)
                        }
                        2 -> PrivateOpenOutcome.TooLarge
                        -1 -> PrivateOpenOutcome.Invalid(
                            reason = mapRejectReason(rejectOut.value),
                            detail = detailBuf.toKString().ifBlank { "Private file failed security check." },
                        )
                        else -> PrivateOpenOutcome.Failed(
                            detail = detailBuf.toKString().ifBlank { "Failed opening private file." },
                        )
                    }
                }
                when (opened) {
                    PrivateOpenOutcome.Absent -> KodexPrivateTextRead.Absent
                    PrivateOpenOutcome.TooLarge -> KodexPrivateTextRead.TooLarge(maxBytes)
                    is PrivateOpenOutcome.Invalid -> KodexPrivateTextRead.Invalid(opened.reason, opened.detail)
                    is PrivateOpenOutcome.Failed -> KodexPrivateTextRead.Failed(opened.detail)
                    is PrivateOpenOutcome.Ready -> readUtf8FromOpenHandle(handle, maxBytes)
                }
            } finally {
                if (handle != 0L) {
                    kodex_win_close_handle(handle)
                }
            }
        }
    }

    override suspend fun writePrivateTextAtomically(
        dir: Path,
        targetFileName: String,
        content: String,
    ) {
        val dirStr = dir.toString()
        if ('\u0000' in dirStr || '\u0000' in targetFileName) {
            throw IOException("Private text path or target filename contains a NUL character.")
        }
        if (targetFileName.isEmpty() ||
            targetFileName == "." ||
            targetFileName == ".." ||
            '\\' in targetFileName ||
            '/' in targetFileName ||
            ':' in targetFileName
        ) {
            throw IOException("Invalid target filename for private text write: $targetFileName")
        }
        val bytes = content.encodeToByteArray()
        val tempFileName = ".$targetFileName.tmp.${Uuid.random().toString().replace("-", "").lowercase().take(16)}"
        val tempPath = withContext(Dispatchers.IO) {
            memScoped {
                val tempPathBuf = allocArray<ByteVar>(PathUtf8BufferBytes)
                val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                val rc = if (bytes.isEmpty()) {
                    kodex_win_write_private_temp(
                        dirStr,
                        tempFileName,
                        null,
                        0,
                        tempPathBuf,
                        PathUtf8BufferBytes,
                        detailBuf,
                        DetailBufferBytes,
                    )
                } else {
                    bytes.usePinned { pinned ->
                        kodex_win_write_private_temp(
                            dirStr,
                            tempFileName,
                            pinned.addressOf(0),
                            bytes.size,
                            tempPathBuf,
                            PathUtf8BufferBytes,
                            detailBuf,
                            DetailBufferBytes,
                        )
                    }
                }
                if (rc != 0) {
                    val detail = detailBuf.toKString().ifBlank {
                        "Failed writing temporary private file $tempFileName."
                    }
                    throw IOException(detail)
                }
                Path(tempPathBuf.toKString())
            }
        }

        val targetPath = Path(dir, targetFileName)
        try {
            when (val replace = atomicReplaceFile(tempPath, targetPath, PrivateTextReplaceBudgetMs)) {
                KodexAtomicReplaceResult.Replaced -> Unit
                is KodexAtomicReplaceResult.Busy -> {
                    deleteOwnedFile(tempPath)
                    throw IOException("Atomic replacement of private file $targetFileName busy: ${replace.detail}")
                }
                is KodexAtomicReplaceResult.Failed -> {
                    deleteOwnedFile(tempPath)
                    throw IOException("Atomic replacement of private file $targetFileName failed: ${replace.detail}")
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                deleteOwnedFile(tempPath)
            }
            throw e
        }
    }

    override suspend fun createTransactionBackupHardlink(
        entryPath: Path,
        backupPath: Path,
    ): KodexBackupLinkResult {
        val entryStr = entryPath.toString()
        val backupStr = backupPath.toString()
        if ('\u0000' in entryStr || '\u0000' in backupStr) {
            return KodexBackupLinkResult.Failed("Hardlink path contains a NUL character.")
        }
        return withContext(Dispatchers.IO) {
            memScoped {
                val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                val rc = kodex_win_create_backup_hardlink(entryStr, backupStr, detailBuf, DetailBufferBytes)
                if (rc == 0) {
                    KodexBackupLinkResult.Created
                } else {
                    KodexBackupLinkResult.Failed(
                        detailBuf.toKString().ifBlank { "CreateHardLinkW failed." },
                    )
                }
            }
        }
    }

    override suspend fun atomicReplaceFile(
        sourcePath: Path,
        targetPath: Path,
        sharingRetryBudgetMs: Long,
    ): KodexAtomicReplaceResult {
        val srcStr = sourcePath.toString()
        val dstStr = targetPath.toString()
        if ('\u0000' in srcStr || '\u0000' in dstStr) {
            return KodexAtomicReplaceResult.Failed("Atomic replace path contains a NUL character.")
        }
        if (sharingRetryBudgetMs < 0L) {
            return KodexAtomicReplaceResult.Failed("sharingRetryBudgetMs must be non-negative: $sharingRetryBudgetMs")
        }

        val clock = TimeSource.Monotonic.markNow()
        var backoffMs = ReplaceInitialBackoffMs
        var lastBusyDetail = "Target file is transiently occupied."

        while (true) {
            currentCoroutineContext().ensureActive()
            val attempt = withContext(Dispatchers.IO) {
                memScoped {
                    val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                    val rc = kodex_win_atomic_replace_once(srcStr, dstStr, detailBuf, DetailBufferBytes)
                    val detail = detailBuf.toKString()
                    when (rc) {
                        ReplaceOk -> KodexAtomicReplaceResult.Replaced
                        ReplaceBusy -> KodexAtomicReplaceResult.Busy(
                            detail.ifBlank { "Sharing or occupation conflict during FileRenameInfoEx." },
                        )
                        else -> KodexAtomicReplaceResult.Failed(
                            detail.ifBlank { "FileRenameInfoEx atomic replace failed." },
                        )
                    }
                }
            }
            when (attempt) {
                KodexAtomicReplaceResult.Replaced -> return attempt
                is KodexAtomicReplaceResult.Failed -> return attempt
                is KodexAtomicReplaceResult.Busy -> {
                    lastBusyDetail = attempt.detail
                    val elapsedMs = clock.elapsedNow().inWholeMilliseconds
                    val remainingMs = sharingRetryBudgetMs - elapsedMs
                    if (remainingMs <= 0L) {
                        return KodexAtomicReplaceResult.Busy(
                            "$lastBusyDetail (exhausted ${sharingRetryBudgetMs}ms retry budget without moving entry or terminating processes)",
                        )
                    }
                    val sleepMs = minOf(backoffMs, remainingMs)
                    delay(sleepMs)
                    backoffMs = minOf(backoffMs * 2L, ReplaceMaxBackoffMs)
                }
            }
        }
    }

    override suspend fun deleteOwnedFile(path: Path): KodexDeleteResult {
        val pathStr = path.toString()
        if ('\u0000' in pathStr) {
            return KodexDeleteResult.Failed("File path contains a NUL character.")
        }
        return withContext(Dispatchers.IO) {
            memScoped {
                val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                val rc = kodex_win_delete_owned_file(pathStr, detailBuf, DetailBufferBytes)
                val detail = detailBuf.toKString()
                when (rc) {
                    DeleteDeleted -> KodexDeleteResult.Deleted
                    DeleteAlreadyAbsent -> KodexDeleteResult.AlreadyAbsent
                    DeleteBusy -> KodexDeleteResult.Busy(
                        detail.ifBlank { "Owned file is occupied and deferred for later cleanup." },
                    )
                    else -> KodexDeleteResult.Failed(
                        detail.ifBlank { "Failed to delete owned file." },
                    )
                }
            }
        }
    }

    override suspend fun listDirectoryNames(dir: Path): List<String> {
        val dirStr = dir.toString()
        if ('\u0000' in dirStr) {
            throw IOException("Directory path contains a NUL character.")
        }
        return withContext(Dispatchers.IO) {
            var iter = 0L
            try {
                iter = memScoped {
                    val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                    val h = kodex_win_dir_open(dirStr, detailBuf, DetailBufferBytes)
                    if (h == 0L) {
                        val detail = detailBuf.toKString().ifBlank { "Could not list directory $dir." }
                        throw IOException(detail)
                    }
                    h
                }
                val names = mutableListOf<String>()
                memScoped {
                    val nameBuf = allocArray<ByteVar>(DirEntryNameBufferBytes)
                    val detailBuf = allocArray<ByteVar>(DetailBufferBytes)
                    while (true) {
                        val rc = kodex_win_dir_next(
                            iter,
                            nameBuf,
                            DirEntryNameBufferBytes,
                            detailBuf,
                            DetailBufferBytes,
                        )
                        when {
                            rc == 1 -> names.add(nameBuf.toKString())
                            rc == 0 -> break
                            else -> {
                                val detail = detailBuf.toKString().ifBlank { "Failed reading directory entries in $dir." }
                                throw IOException(detail)
                            }
                        }
                    }
                }
                names
            } finally {
                if (iter != 0L) {
                    kodex_win_dir_close(iter)
                }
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
    ): Nothing = throw UnsupportedOperationException("Linux verified fd handoff is unavailable on Windows.")
}

private fun invokeEligibilityCall(
    installPathStr: String,
    officialDirStr: String?,
    createIfMissing: Boolean,
): KodexInstallationEligibility = memScoped {
    val canonicalBuf = allocArray<ByteVar>(PathUtf8BufferBytes)
    val volIdBuf = allocArray<ByteVar>(IdBufferBytes)
    val dirIdBuf = allocArray<ByteVar>(IdBufferBytes)
    val isOfficialOut = alloc<IntVar>()
    val detailBuf = allocArray<ByteVar>(DetailBufferBytes)

    val rc = if (createIfMissing) {
        kodex_win_ensure_install_directory(
            installPathStr,
            officialDirStr,
            canonicalBuf,
            PathUtf8BufferBytes,
            volIdBuf,
            IdBufferBytes,
            dirIdBuf,
            IdBufferBytes,
            isOfficialOut.ptr,
            detailBuf,
            DetailBufferBytes,
        )
    } else {
        kodex_win_inspect_installation(
            installPathStr,
            officialDirStr,
            canonicalBuf,
            PathUtf8BufferBytes,
            volIdBuf,
            IdBufferBytes,
            dirIdBuf,
            IdBufferBytes,
            isOfficialOut.ptr,
            detailBuf,
            DetailBufferBytes,
        )
    }

    when (rc) {
        EligReady -> {
            val canonical = canonicalBuf.toKString()
            val volId = volIdBuf.toKString()
            val dirId = dirIdBuf.toKString()
            if (canonical.isBlank() || volId.isBlank() || dirId.isBlank()) {
                KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Windows directory inspection returned incomplete canonical path or FileIdInfo.",
                )
            } else {
                KodexInstallationEligibility.Ready(
                    directoryIdentity = KodexDirectoryIdentity(
                        volumeId = volId,
                        directoryId = dirId,
                    ),
                    canonicalInstallDir = Path(canonical),
                    isOfficialDefaultDirectory = isOfficialOut.value == 1,
                )
            }
        }
        EligCreatable -> {
            val canonical = canonicalBuf.toKString()
            if (canonical.isBlank()) {
                KodexInstallationEligibility.ReadOnlyOrUnsupported(
                    reason = KodexEligibilityRejectionReason.PathResolutionFailed,
                    detail = "Windows creatable directory inspection returned an empty canonical path.",
                )
            } else {
                KodexInstallationEligibility.Creatable(
                    canonicalInstallDir = Path(canonical),
                    isOfficialDefaultDirectory = isOfficialOut.value == 1,
                )
            }
        }
        else -> KodexInstallationEligibility.ReadOnlyOrUnsupported(
            reason = mapRejectReason(rc),
            detail = detailBuf.toKString().ifBlank { "Windows installation path failed eligibility checks." },
        )
    }
}

private fun mapRejectReason(code: Int): KodexEligibilityRejectionReason = when (code) {
    RejectUnsupportedPlatform -> KodexEligibilityRejectionReason.UnsupportedPlatform
    RejectReadOnlyOrUnwritable -> KodexEligibilityRejectionReason.ReadOnlyOrUnwritable
    RejectElevatedProcess -> KodexEligibilityRejectionReason.ElevatedProcess
    RejectTempOrShared -> KodexEligibilityRejectionReason.TemporaryOrSharedLocation
    RejectRemoteOrUnsupported -> KodexEligibilityRejectionReason.RemoteOrUnsupportedFilesystem
    RejectSymlinkOrReparse -> KodexEligibilityRejectionReason.SymlinkOrReparsePoint
    RejectOwnerOrAcl -> KodexEligibilityRejectionReason.OwnerOrAclViolation
    RejectNonRegular -> KodexEligibilityRejectionReason.NonRegularEntry
    RejectPathResolution -> KodexEligibilityRejectionReason.PathResolutionFailed
    else -> KodexEligibilityRejectionReason.UnsupportedPlatform
}

private suspend fun computeSha256FromOpenHandle(
    handle: Long,
    expectedSize: Long,
): String? {
    val coroutineCtx = currentCoroutineContext()
    val digest = SHA256()
    val chunk = ByteArray(HashReadChunkBytes)
    var totalRead = 0L
    memScoped {
        val osErr = alloc<IntVar>()
        chunk.usePinned { pinned ->
            while (true) {
                coroutineCtx.ensureActive()
                val read = kodex_win_read_handle(handle, pinned.addressOf(0), chunk.size, osErr.ptr)
                if (read < 0) return null
                if (read == 0) break
                totalRead += read.toLong()
                if (totalRead > expectedSize) return null
                digest.update(chunk, 0, read)
            }
        }
    }
    if (totalRead != expectedSize) return null
    return digest.digest().toHexString()
}

private suspend fun readUtf8FromOpenHandle(
    handle: Long,
    maxBytes: Long,
): KodexPrivateTextRead {
    val coroutineCtx = currentCoroutineContext()
    val maxInt = minOf(maxBytes, Int.MAX_VALUE.toLong() - 1L).toInt()
    val out = ArrayList<ByteArray>()
    var total = 0L
    val buf = ByteArray(minOf(maxOf(maxInt + 1, 1), 16_384))
    memScoped {
        val osErr = alloc<IntVar>()
        buf.usePinned { pinned ->
            while (true) {
                coroutineCtx.ensureActive()
                val read = kodex_win_read_handle(handle, pinned.addressOf(0), buf.size, osErr.ptr)
                if (read < 0) {
                    return KodexPrivateTextRead.Failed("ReadFile failed on private file (Windows error ${osErr.value}).")
                }
                if (read == 0) break
                total += read.toLong()
                if (total > maxBytes || total > Int.MAX_VALUE.toLong()) {
                    return KodexPrivateTextRead.TooLarge(maxBytes)
                }
                out.add(buf.copyOf(read))
            }
        }
    }
    val combined = ByteArray(total.toInt())
    var offset = 0
    for (part in out) {
        part.copyInto(combined, destinationOffset = offset)
        offset += part.size
    }
    return try {
        KodexPrivateTextRead.Content(combined.decodeToString(throwOnInvalidSequence = true))
    } catch (_: CharacterCodingException) {
        KodexPrivateTextRead.Failed("Private file does not contain valid UTF-8 text.")
    }
}

private sealed interface RegularOpenOutcome {
    data object Absent : RegularOpenOutcome
    data class Opened(
        val size: Long,
        val hardLinkCount: Long?,
        val lastModifiedEpochMs: Long?,
        val isExecutable: Boolean,
        val ownerVerified: Boolean,
        val volumeId: String,
        val fileId: String,
        val windowsReleaseId: String?,
    ) : RegularOpenOutcome
    data class Invalid(
        val reason: KodexEligibilityRejectionReason,
        val detail: String,
    ) : RegularOpenOutcome
}

private sealed interface PrivateOpenOutcome {
    data object Absent : PrivateOpenOutcome
    data object TooLarge : PrivateOpenOutcome
    data class Ready(val size: Long) : PrivateOpenOutcome
    data class Invalid(
        val reason: KodexEligibilityRejectionReason,
        val detail: String,
    ) : PrivateOpenOutcome
    data class Failed(val detail: String) : PrivateOpenOutcome
}
