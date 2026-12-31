@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi::class,
)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_ERR_BUFFER_TOO_SMALL
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_ERR_HANDLER_ALREADY_INSTALLED
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_ERR_NOT_FOUND
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_ERR_SPAWN_FAILED
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_ERR_WAIT_UNKNOWN
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_OK
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_PARENT_WATCH_PARENT_EXITED
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_PARENT_WATCH_SHUTDOWN_EVENT
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_PARENT_WATCH_TIMEOUT
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_WAIT_CHILD_EXITED
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_WAIT_OUTER_PARENT_EXITED
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_WAIT_OUTER_SHUTDOWN
import io.github.stream29.kodex.clientagent.winhandoff.KODEX_WIN_HANDOFF_WAIT_TIMEOUT
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_adopt_inherited_handle
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_clear_env_var
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_close_handle
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_create_shutdown_event
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_install_ctrl_handler
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_is_handle_signaled
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_signal_event
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_spawn_child
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_take_env_var
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_uninstall_ctrl_handler
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_wait_child_step
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_wait_parent_or_shutdown
import io.github.stream29.kodex.clientagent.winhandoff.kodex_win_handoff_was_ctrl_signaled
import io.github.stream29.kodex.utils.osenvironment.windowsCommandLine
import io.github.stream29.kodex.utils.osenvironment.windowsProcessPath
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value

internal const val WindowsInvalidRawHandle: Long = 0L

private const val InitialEnvTakeBufferBytes: Int = 2048
private const val MaxEnvTakeBufferBytes: Int = 256 * 1024

internal sealed interface WindowsChildSpawnResult {
    data class Started(
        val processHandle: Long,
        val processId: Int,
    ) : WindowsChildSpawnResult

    /** Confirmed launch failure before the child started; never replay automatically. */
    data class SpawnFailed(
        val win32Error: Int,
        val detail: String,
    ) : WindowsChildSpawnResult

    /** Process creation outcome is uncertain; never launch a second child. */
    data class OutcomeUnknown(
        val win32Error: Int,
        val detail: String,
    ) : WindowsChildSpawnResult
}

internal sealed interface WindowsChildWaitStepResult {
    data class Timeout(val shutdownObserved: Boolean) : WindowsChildWaitStepResult

    data class ChildExited(
        val exitCode: Int,
        val shutdownObserved: Boolean,
    ) : WindowsChildWaitStepResult

    data object OuterParentExited : WindowsChildWaitStepResult

    data object OuterShutdownSignaled : WindowsChildWaitStepResult

    data class WaitFailed(
        val win32Error: Int,
        val detail: String,
    ) : WindowsChildWaitStepResult
}

internal sealed interface WindowsParentWatchStepResult {
    data object Timeout : WindowsParentWatchStepResult
    data object ParentExited : WindowsParentWatchStepResult
    data object ShutdownEventSignaled : WindowsParentWatchStepResult
    data class Failed(
        val win32Error: Int,
        val detail: String,
    ) : WindowsParentWatchStepResult
}

internal class WindowsNativeCallFailure(
    val code: Int,
    val win32Error: Int,
    val detail: String,
) : IllegalStateException(detail)

/**
 * Narrow internal OS bridge for Windows foreground same-exe parent/child waiting and handoff.
 *
 * Isolates Win32 handle-list creation, console control handler registration, environment block
 * encoding, and one-shot environment cleanup without touching host Job objects or installation files.
 */
internal interface WindowsDaemonProcessBridge {
    fun createShutdownEvent(): Long
    fun signalEvent(eventHandle: Long)
    fun isHandleSignaled(handle: Long): Boolean
    fun closeHandle(handle: Long)
    fun installParentCtrlHandler(shutdownEventHandle: Long)
    fun uninstallParentCtrlHandler(): Boolean
    fun wasParentCtrlSignaled(): Boolean
    fun adoptInheritedHandle(rawHandle: Long): Boolean

    fun spawnForegroundChild(
        executablePath: String,
        arguments: List<String>,
        workingDirectory: String?,
        environmentOverrides: Map<String, String?>,
        parentShutdownEventHandle: Long,
        parentHandleEnvName: String,
        shutdownEventEnvName: String,
    ): WindowsChildSpawnResult

    fun waitChildStep(
        childProcessHandle: Long,
        localShutdownEventHandle: Long,
        outerParentSyncHandle: Long,
        watchOuterParent: Boolean,
        outerShutdownEventHandle: Long,
        watchOuterShutdown: Boolean,
        timeoutMs: Int,
    ): WindowsChildWaitStepResult

    fun waitParentOrShutdown(
        parentSyncHandle: Long,
        shutdownEventHandle: Long,
        timeoutMs: Int,
    ): WindowsParentWatchStepResult

    fun takeOneShotEnvVar(name: String): String?
    fun clearEnvVar(name: String)
}

internal object Win32DaemonProcessBridge : WindowsDaemonProcessBridge {
    override fun createShutdownEvent(): Long = memScoped {
        val handleOut = alloc<LongVar>()
        val errOut = alloc<IntVar>()
        val rc = kodex_win_handoff_create_shutdown_event(handleOut.ptr, errOut.ptr)
        if (rc != KODEX_WIN_HANDOFF_OK || handleOut.value == WindowsInvalidRawHandle) {
            throw WindowsNativeCallFailure(
                code = rc,
                win32Error = errOut.value,
                detail = "Failed to create Windows daemon shutdown event (rc=$rc, win32=${errOut.value}).",
            )
        }
        handleOut.value
    }

    override fun signalEvent(eventHandle: Long) {
        if (eventHandle == WindowsInvalidRawHandle) return
        memScoped {
            val errOut = alloc<IntVar>()
            val rc = kodex_win_handoff_signal_event(eventHandle, errOut.ptr)
            if (rc != KODEX_WIN_HANDOFF_OK) {
                throw WindowsNativeCallFailure(
                    code = rc,
                    win32Error = errOut.value,
                    detail = "Failed to signal Windows daemon shutdown event (rc=$rc, win32=${errOut.value}).",
                )
            }
        }
    }

    override fun isHandleSignaled(handle: Long): Boolean {
        if (handle == WindowsInvalidRawHandle) return false
        return memScoped {
            val signaledOut = alloc<IntVar>()
            val errOut = alloc<IntVar>()
            val rc = kodex_win_handoff_is_handle_signaled(handle, signaledOut.ptr, errOut.ptr)
            if (rc != KODEX_WIN_HANDOFF_OK) {
                throw WindowsNativeCallFailure(
                    code = rc,
                    win32Error = errOut.value,
                    detail = "Failed to poll Windows synchronization handle (rc=$rc, win32=${errOut.value}).",
                )
            }
            signaledOut.value != 0
        }
    }

    override fun closeHandle(handle: Long) {
        if (handle == WindowsInvalidRawHandle || handle == -1L) return
        memScoped {
            val errOut = alloc<IntVar>()
            kodex_win_handoff_close_handle(handle, errOut.ptr)
        }
    }

    override fun installParentCtrlHandler(shutdownEventHandle: Long) {
        memScoped {
            val errOut = alloc<IntVar>()
            val rc = kodex_win_handoff_install_ctrl_handler(shutdownEventHandle, errOut.ptr)
            if (rc != KODEX_WIN_HANDOFF_OK) {
                val reason = if (rc == KODEX_WIN_HANDOFF_ERR_HANDLER_ALREADY_INSTALLED) {
                    "Windows daemon parent console control handler is already installed in this process."
                } else {
                    "Failed to install Windows daemon parent console control handler (rc=$rc, win32=${errOut.value})."
                }
                throw WindowsNativeCallFailure(code = rc, win32Error = errOut.value, detail = reason)
            }
        }
    }

    override fun uninstallParentCtrlHandler(): Boolean = memScoped {
        val signaledOut = alloc<IntVar>()
        val errOut = alloc<IntVar>()
        val rc = kodex_win_handoff_uninstall_ctrl_handler(signaledOut.ptr, errOut.ptr)
        if (rc != KODEX_WIN_HANDOFF_OK) {
            throw WindowsNativeCallFailure(
                code = rc,
                win32Error = errOut.value,
                detail = "Failed to uninstall Windows daemon parent console control handler (rc=$rc, win32=${errOut.value}).",
            )
        }
        signaledOut.value != 0
    }

    override fun wasParentCtrlSignaled(): Boolean = kodex_win_handoff_was_ctrl_signaled() != 0

    override fun adoptInheritedHandle(rawHandle: Long): Boolean {
        if (rawHandle == WindowsInvalidRawHandle || rawHandle == -1L) return false
        return memScoped {
            val errOut = alloc<IntVar>()
            kodex_win_handoff_adopt_inherited_handle(rawHandle, errOut.ptr) == KODEX_WIN_HANDOFF_OK
        }
    }

    override fun spawnForegroundChild(
        executablePath: String,
        arguments: List<String>,
        workingDirectory: String?,
        environmentOverrides: Map<String, String?>,
        parentShutdownEventHandle: Long,
        parentHandleEnvName: String,
        shutdownEventEnvName: String,
    ): WindowsChildSpawnResult {
        val normalizedExe = executablePath.windowsProcessPath()
        val commandLine = windowsCommandLine(normalizedExe, arguments)
        val normalizedWorkDir = workingDirectory?.takeIf(String::isNotBlank)?.windowsProcessPath()
        val packedOps = packWindowsEnvironmentOps(environmentOverrides)

        return memScoped {
            val childHandleOut = alloc<LongVar>()
            val childPidOut = alloc<IntVar>()
            val errOut = alloc<IntVar>()
            val rc = if (packedOps.isEmpty()) {
                kodex_win_handoff_spawn_child(
                    normalizedExe,
                    commandLine,
                    normalizedWorkDir,
                    null,
                    0,
                    parentShutdownEventHandle,
                    parentHandleEnvName,
                    shutdownEventEnvName,
                    childHandleOut.ptr,
                    childPidOut.ptr,
                    errOut.ptr,
                )
            } else {
                packedOps.usePinned { pinned ->
                    kodex_win_handoff_spawn_child(
                        normalizedExe.cstr,
                        commandLine.cstr,
                        normalizedWorkDir?.cstr,
                        pinned.addressOf(0),
                        packedOps.size,
                        parentShutdownEventHandle,
                        parentHandleEnvName.cstr,
                        shutdownEventEnvName.cstr,
                        childHandleOut.ptr,
                        childPidOut.ptr,
                        errOut.ptr,
                    )
                }
            }
            when (rc) {
                KODEX_WIN_HANDOFF_OK -> WindowsChildSpawnResult.Started(
                    processHandle = childHandleOut.value,
                    processId = childPidOut.value,
                )
                KODEX_WIN_HANDOFF_ERR_SPAWN_FAILED -> WindowsChildSpawnResult.SpawnFailed(
                    win32Error = errOut.value,
                    detail = "CreateProcessW failed for '$normalizedExe' (OS error ${errOut.value}).",
                )
                KODEX_WIN_HANDOFF_ERR_WAIT_UNKNOWN -> WindowsChildSpawnResult.OutcomeUnknown(
                    win32Error = errOut.value,
                    detail = "Child process launch returned uncertain status (rc=$rc, OS error ${errOut.value}).",
                )
                else -> {
                    if (childHandleOut.value != WindowsInvalidRawHandle) {
                        WindowsChildSpawnResult.OutcomeUnknown(
                            win32Error = errOut.value,
                            detail = "Child process launch returned uncertain status (rc=$rc, OS error ${errOut.value}).",
                        )
                    } else {
                        WindowsChildSpawnResult.SpawnFailed(
                            win32Error = errOut.value,
                            detail = "Unable to prepare Windows child process launch (rc=$rc, OS error ${errOut.value}).",
                        )
                    }
                }
            }
        }
    }

    override fun waitChildStep(
        childProcessHandle: Long,
        localShutdownEventHandle: Long,
        outerParentSyncHandle: Long,
        watchOuterParent: Boolean,
        outerShutdownEventHandle: Long,
        watchOuterShutdown: Boolean,
        timeoutMs: Int,
    ): WindowsChildWaitStepResult = memScoped {
        val exitCodeOut = alloc<IntVar>()
        val shutdownObservedOut = alloc<IntVar>()
        val errOut = alloc<IntVar>()
        val step = kodex_win_handoff_wait_child_step(
            childProcessHandle,
            localShutdownEventHandle,
            outerParentSyncHandle,
            if (watchOuterParent) 1 else 0,
            outerShutdownEventHandle,
            if (watchOuterShutdown) 1 else 0,
            timeoutMs,
            exitCodeOut.ptr,
            shutdownObservedOut.ptr,
            errOut.ptr,
        )
        when (step) {
            KODEX_WIN_HANDOFF_WAIT_TIMEOUT -> WindowsChildWaitStepResult.Timeout(
                shutdownObserved = shutdownObservedOut.value != 0,
            )
            KODEX_WIN_HANDOFF_WAIT_CHILD_EXITED -> WindowsChildWaitStepResult.ChildExited(
                exitCode = exitCodeOut.value,
                shutdownObserved = shutdownObservedOut.value != 0,
            )
            KODEX_WIN_HANDOFF_WAIT_OUTER_PARENT_EXITED -> WindowsChildWaitStepResult.OuterParentExited
            KODEX_WIN_HANDOFF_WAIT_OUTER_SHUTDOWN -> WindowsChildWaitStepResult.OuterShutdownSignaled
            else -> WindowsChildWaitStepResult.WaitFailed(
                win32Error = errOut.value,
                detail = "WaitForMultipleObjects/GetExitCodeProcess failed for child daemon (OS error ${errOut.value}).",
            )
        }
    }

    override fun waitParentOrShutdown(
        parentSyncHandle: Long,
        shutdownEventHandle: Long,
        timeoutMs: Int,
    ): WindowsParentWatchStepResult = memScoped {
        val errOut = alloc<IntVar>()
        val step = kodex_win_handoff_wait_parent_or_shutdown(
            parentSyncHandle,
            shutdownEventHandle,
            timeoutMs,
            errOut.ptr,
        )
        when (step) {
            KODEX_WIN_HANDOFF_PARENT_WATCH_TIMEOUT -> WindowsParentWatchStepResult.Timeout
            KODEX_WIN_HANDOFF_PARENT_WATCH_PARENT_EXITED -> WindowsParentWatchStepResult.ParentExited
            KODEX_WIN_HANDOFF_PARENT_WATCH_SHUTDOWN_EVENT -> WindowsParentWatchStepResult.ShutdownEventSignaled
            else -> WindowsParentWatchStepResult.Failed(
                win32Error = errOut.value,
                detail = "Failed while waiting on parent synchronization handles (OS error ${errOut.value}).",
            )
        }
    }

    override fun takeOneShotEnvVar(name: String): String? {
        require(name.isNotEmpty() && '\u0000' !in name && '=' !in name) {
            "Invalid Windows environment variable name: '$name'."
        }
        var capacity = InitialEnvTakeBufferBytes
        while (capacity <= MaxEnvTakeBufferBytes) {
            val buf = ByteArray(capacity)
            val result = memScoped {
                val lenOut = alloc<IntVar>()
                val errOut = alloc<IntVar>()
                val rc = buf.usePinned { pinned ->
                    kodex_win_handoff_take_env_var(
                        name,
                        pinned.addressOf(0),
                        capacity,
                        lenOut.ptr,
                        errOut.ptr,
                    )
                }
                Triple(rc, lenOut.value, errOut.value)
            }
            val (rc, len, werr) = result
            when (rc) {
                KODEX_WIN_HANDOFF_OK -> {
                    return if (len <= 0) "" else buf.decodeToString(0, len, throwOnInvalidSequence = true)
                }
                KODEX_WIN_HANDOFF_ERR_NOT_FOUND -> return null
                KODEX_WIN_HANDOFF_ERR_BUFFER_TOO_SMALL -> {
                    if (len <= capacity || len > MaxEnvTakeBufferBytes) {
                        clearEnvVar(name)
                        throw WindowsNativeCallFailure(
                            code = rc,
                            win32Error = werr,
                            detail = "One-shot environment variable '$name' exceeded safe size limit ($len bytes).",
                        )
                    }
                    capacity = len
                }
                else -> {
                    clearEnvVar(name)
                    throw WindowsNativeCallFailure(
                        code = rc,
                        win32Error = werr,
                        detail = "Failed to read and clear one-shot environment variable '$name' (rc=$rc, OS error $werr).",
                    )
                }
            }
        }
        clearEnvVar(name)
        throw WindowsNativeCallFailure(
            code = KODEX_WIN_HANDOFF_ERR_BUFFER_TOO_SMALL,
            win32Error = 0,
            detail = "One-shot environment variable '$name' exceeded maximum buffer size.",
        )
    }

    override fun clearEnvVar(name: String) {
        if (name.isEmpty() || '\u0000' in name || '=' in name) return
        memScoped {
            val errOut = alloc<IntVar>()
            kodex_win_handoff_clear_env_var(name, errOut.ptr)
        }
    }
}

internal fun packWindowsEnvironmentOps(overrides: Map<String, String?>): ByteArray {
    if (overrides.isEmpty()) return ByteArray(0)
    val encodedRecords = ArrayList<ByteArray>(overrides.size)
    var totalBytes = 0
    for ((name, value) in overrides) {
        require(name.isNotEmpty() && '\u0000' !in name && '=' !in name) {
            "Invalid Windows environment override key: '$name'."
        }
        val nameBytes = name.encodeToByteArray(throwOnInvalidSequence = true)
        if (value == null) {
            val record = ByteArray(1 + nameBytes.size + 1)
            record[0] = 'D'.code.toByte()
            nameBytes.copyInto(record, destinationOffset = 1)
            record[record.lastIndex] = 0
            encodedRecords.add(record)
            totalBytes += record.size
        } else {
            require('\u0000' !in value) {
                "Windows environment override value for '$name' must not contain NUL."
            }
            val valueBytes = value.encodeToByteArray(throwOnInvalidSequence = true)
            val record = ByteArray(1 + nameBytes.size + 1 + valueBytes.size + 1)
            record[0] = 'S'.code.toByte()
            nameBytes.copyInto(record, destinationOffset = 1)
            record[1 + nameBytes.size] = 0
            valueBytes.copyInto(record, destinationOffset = 1 + nameBytes.size + 1)
            record[record.lastIndex] = 0
            encodedRecords.add(record)
            totalBytes += record.size
        }
    }
    val out = ByteArray(totalBytes)
    var offset = 0
    for (record in encodedRecords) {
        record.copyInto(out, destinationOffset = offset)
        offset += record.size
    }
    return out
}
