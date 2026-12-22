@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.coroutines.DelicateCoroutinesApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    io.github.stream29.kodex.utils.processclient.NativeProcessAdapterApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package io.github.stream29.kodex.utils.processclient

import io.github.stream29.kodex.utils.processclient.cinterop.KODEX_POLL_ERROR
import io.github.stream29.kodex.utils.processclient.cinterop.KODEX_POLL_HANGUP
import io.github.stream29.kodex.utils.processclient.cinterop.KODEX_POLL_INVALID
import io.github.stream29.kodex.utils.processclient.cinterop.KODEX_POLL_READ
import io.github.stream29.kodex.utils.processclient.cinterop.KODEX_POLL_WRITE
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_check_sigchld_ownership
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_configure_stream
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_create_wake_pipe
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_darwin_only_zombie_root_in_group
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_drain_wake
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_kill_retry
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_next_exit_event
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_open_exit_queue
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_open_pidfd
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_peek_exit
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_poll
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_pty_eio_is_eof
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_reap
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_unwatch_kqueue
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_wake
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_watch_kqueue
import io.github.stream29.kodex.utils.processclient.cinterop.kodex_process_write
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import platform.posix.EAGAIN
import platform.posix.ECHILD
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.EIO
import platform.posix.ENOMEM
import platform.posix.EPERM
import platform.posix.ESRCH
import platform.posix.EWOULDBLOCK
import platform.posix.SIGKILL
import platform.posix.close
import platform.posix.errno
import platform.posix.getpgid
import platform.posix.read
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@NativeProcessAdapterApi
public actual fun adoptNativeProcessStream(handle: Long, terminal: Boolean): NativeProcessStream {
    require(handle in 0..Int.MAX_VALUE.toLong()) { "Expected a POSIX file descriptor." }
    val reactor = posixProcessReactor
    val fd = handle.toInt()
    return reactor.adopt(fd, terminal && kodex_process_pty_eio_is_eof() != 0)
}

@NativeProcessAdapterApi
public actual fun watchNativeProcessExit(process: Long, processTree: Long): NativeProcessExit {
    require(process in 1..Int.MAX_VALUE.toLong() && processTree in 0..Int.MAX_VALUE.toLong()) {
        "Expected a POSIX child PID and an optional process group ID."
    }
    if (processTree > 0L) {
        require(process > 1L && processTree == process) {
            "Expected a managed POSIX session leader PID (> 1) matching its process group ID."
        }
        val sigchldError = kodex_process_check_sigchld_ownership()
        if (sigchldError != 0) {
            throw ProcessException(
                "Host SIGCHLD disposition does not permit managed child ownership (errno $sigchldError).",
            )
        }
    }
    val reactor = posixProcessReactor
    return PosixExit(reactor, process.toInt(), processTree.toInt()).also { child ->
        reactor.submit { register(child) }
    }
}

private val posixProcessReactor by lazy { PosixProcessReactor.start() }
private const val ProcessChunkSize = 8_192L
private const val InitialIntervalMillis = 4
private const val MaxIntervalMillis = 64
private val PostExitGracePeriod = 120.seconds

private class PosixStream(
    private val reactor: PosixProcessReactor,
    val fd: Int,
    val terminalEioIsEof: Boolean,
) : NativeReadyProcessStream {
    private val closeRequested = AtomicBoolean(false)
    private val finishReadsRequested = AtomicBoolean(false)
    val released = CompletableDeferred<Unit>()
    private val readMutex = Mutex()
    private val writeMutex = Mutex()

    // The reactor thread alone reads/writes these slots. A snapshot holds their identities, not just fd.
    var reader: StreamRequest? = null
    var writer: StreamRequest? = null
    var eof = false

    val isClosing: Boolean get() = closeRequested.load()
    val isFinishingReads: Boolean get() = finishReadsRequested.load()

    fun markClosing(): Boolean = closeRequested.compareAndSet(false, true)

    override fun requestClose() {
        if (markClosing()) reactor.submit { retire(this@PosixStream) }
    }

    override suspend fun close() {
        requestClose()
        withContext(NonCancellable) { released.await() }
    }

    override fun finishReadsWithoutWaiting() {
        if (finishReadsRequested.compareAndSet(false, true)) {
            reactor.submit { retryRead(this@PosixStream) }
        }
    }

    override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long = readMutex.withLock {
        require(byteCount >= 0L) { "byteCount must not be negative." }
        if (byteCount == 0L) return@withLock 0L
        val bytes = ByteArray(minOf(byteCount, ProcessChunkSize).toInt())
        val count = transfer(bytes, isRead = true)
        if (count > 0) sink.write(bytes, startIndex = 0, endIndex = count)
        count.toLong()
    }

    override suspend fun write(source: Buffer, byteCount: Long): Unit = writeMutex.withLock {
        require(byteCount >= 0L && source.size >= byteCount) { "byteCount must be within the source buffer." }
        var remaining = byteCount
        while (remaining > 0L) {
            currentCoroutineContext().ensureActive()
            if (isClosing) throw closedStream()
            val bytes = source.readByteArray(minOf(remaining, ProcessChunkSize).toInt())
            var offset = 0
            while (offset < bytes.size) {
                offset += transfer(bytes, isRead = false, offset = offset)
            }
            remaining -= bytes.size
        }
    }

    override suspend fun flush() {
        if (isClosing) throw closedStream()
    }

    private suspend fun transfer(bytes: ByteArray, isRead: Boolean, offset: Int = 0): Int =
        suspendCancellableCoroutine { continuation ->
            val request = StreamRequest(this, bytes, offset, isRead, continuation)
            continuation.invokeOnCancellation { reactor.submit { detach(request) } }
            reactor.submit { start(request) }
        }
}

private class StreamRequest(
    val stream: PosixStream,
    val bytes: ByteArray,
    val offset: Int,
    val isRead: Boolean,
    val continuation: CancellableContinuation<Int>,
)

private class PosixExit(
    private val reactor: PosixProcessReactor,
    val pid: Int,
    val pgid: Int,
) : NativeManagedProcessExit {
    val status = CompletableDeferred<Int>()
    override val released: CompletableDeferred<Unit> = CompletableDeferred()
    override val abnormalDecision: CompletableDeferred<NativeProcessTeardownDecision> = CompletableDeferred()
    val decisionRef = AtomicReference<NativeProcessTeardownDecision?>(null)
    val observedExitDeadlineRef = AtomicReference<ComparableTimeMark?>(null)
    val ownershipLost = AtomicBoolean(false)

    // Reactor-thread state.
    var token = 0L
    var pidfd = -1
    var kqueueRegistered = false
    var rootObserved = false
    var observedCode: Int? = null
    var needsFinalReap = false
    var exitDeadline: ComparableTimeMark? = null
    var groupKilled = false
    var rootKilled = false
    var groupSignalErrno = 0
    var groupSignalError: ProcessException? = null
    var rootSignalError: ProcessException? = null
    var observationError: ProcessException? = null
    var darwinZombieNote: String? = null
    var terminationFailure: ProcessException? = null

    override suspend fun await(): Int = status.await()

    override fun checkDeliverable(): NativeProcessTeardownDecision? {
        decisionRef.load()?.let { current ->
            return if (current.kind == NativeProcessTeardownKind.Natural) null else current
        }
        val deadline = observedExitDeadlineRef.load()
        if (deadline != null && deadline.hasPassedNow()) {
            decisionRef.load()?.let { return it.takeUnless { d -> d.kind == NativeProcessTeardownKind.Natural } }
            reactor.submit { checkDeadlines() }
            return NativeProcessTeardownDecision(
                NativeProcessTeardownKind.TimedOut,
                exitTimeoutException(pid),
            )
        }
        return null
    }

    override fun isExitDeadlineExpired(): Boolean =
        observedExitDeadlineRef.load()?.hasPassedNow() == true && decisionRef.load() == null

    override fun requestDeadlineCheck() {
        reactor.submit { checkDeadlines() }
    }

    override fun requestTerminate(reason: Throwable?): NativeProcessTeardownDecision {
        val candidate = NativeProcessTeardownDecision(NativeProcessTeardownKind.Terminate, reason)
        while (true) {
            val current = decisionRef.load()
            if (current != null) return current
            if (decisionRef.compareAndSet(null, candidate)) {
                publish { abnormalDecision.complete(candidate) }
                reactor.submit { driveDecision(this@PosixExit) }
                return candidate
            }
        }
    }

    override fun requestNaturalRelease(canSeal: () -> Boolean) {
        reactor.submit { sealNaturalOrTerminate(this@PosixExit, canSeal) }
    }

    override fun terminate() {
        requestTerminate(null)
    }

    override suspend fun awaitRelease(): Result<Unit> = withContext(NonCancellable) {
        runCatching { released.await() }
    }

    override suspend fun close() {
        withContext(NonCancellable) { released.await() }
    }
}

private class PosixProcessReactor(
    wakeRead: Int,
    private val wakeWrite: Int,
) {
    private val commands = Channel<PosixProcessReactor.() -> Unit>(Channel.UNLIMITED)
    private val wakeTarget = PollTarget(wakeRead, KODEX_POLL_READ)
    private val wakeUsable = AtomicBoolean(true)
    private val reservedDescriptors = AtomicReference<Set<Int>>(emptySet())
    private val streams = mutableMapOf<Int, PosixStream>()
    private val activeStreams = mutableSetOf<PosixStream>()
    private val children = mutableMapOf<Int, PosixExit>()
    private val kqueueChildren = mutableMapOf<Long, PosixExit>()
    private val fallback = mutableSetOf<PosixExit>()
    private val exitQueue by lazy { kodex_process_open_exit_queue() }
    private var exitQueueUsable = true
    private var nextToken = 1L
    private var fallbackIntervalMillis = InitialIntervalMillis
    private var fallbackDeadline: ComparableTimeMark? = null
    private var retryMillis = 0
    private var lastPollError = 0
    private var lastPollSize = 0
    private var lastInvalidation: String? = null

    fun submit(command: PosixProcessReactor.() -> Unit) {
        commands.trySend(command)
        // Disabling this private pipe cannot revoke a write already admitted here.
        if (wakeUsable.load()) kodex_process_wake(wakeWrite)
    }

    fun adopt(fd: Int, terminalEioIsEof: Boolean): PosixStream {
        val stream = PosixStream(this, fd, terminalEioIsEof)
        while (true) {
            val current = reservedDescriptors.load()
            if (fd in current) throw IOException("Process descriptor $fd already has an owner.")
            if (reservedDescriptors.compareAndSet(current, current + fd)) break
        }
        // No ownership transfer until configuration succeeds. The caller still owns fd here.
        if (kodex_process_configure_stream(fd, adopting = true) != 0) {
            val error = errno
            releaseReservation(fd)
            throw IOException("Failed to configure process descriptor $fd: errno $error.")
        }
        submit { streams[fd] = stream }
        return stream
    }

    private fun releaseReservation(fd: Int) {
        while (true) {
            val current = reservedDescriptors.load()
            if (reservedDescriptors.compareAndSet(current, current - fd)) return
        }
    }

    fun retire(stream: PosixStream, invalid: Boolean = false) {
        if (streams[stream.fd] !== stream) return
        if (invalid) stream.markClosing()
        // Remove the registration before close can make this fd number reusable.
        streams.remove(stream.fd)
        val reader = stream.reader
        val writer = stream.writer
        reader?.let(::detach)
        writer?.let(::detach)
        releaseReservation(stream.fd)
        // POLLNVAL leaves no owned handle to close. Never retry a real close, even on EINTR.
        val error = if (invalid || close(stream.fd) == 0) 0 else errno
        fun finish(request: StreamRequest) {
            if (!request.continuation.isActive) return
            val result = if (invalid) ioFailure(request, "POLLNVAL") else Result.failure(closedStream())
            publish { request.continuation.resumeWith(result) }
        }
        reader?.let(::finish)
        writer?.let(::finish)
        publish {
            if (error == 0) stream.released.complete(Unit)
            else stream.released.completeExceptionally(IOException("Failed to close process descriptor ${stream.fd}: errno $error."))
        }
    }

    fun start(request: StreamRequest) {
        if (!request.continuation.isActive) return
        val stream = request.stream
        if (stream.isClosing || streams[stream.fd] !== stream) {
            publish { request.continuation.resumeWith(Result.failure(closedStream())) }
            return
        }
        if (request.isRead) stream.reader = request else stream.writer = request
        activeStreams.add(stream)
        transfer(request)
    }

    fun detach(request: StreamRequest) {
        val stream = request.stream
        if (stream.reader === request) stream.reader = null
        if (stream.writer === request) stream.writer = null
        if (stream.reader == null && stream.writer == null) activeStreams.remove(stream)
    }

    fun retryRead(stream: PosixStream) {
        if (streams[stream.fd] === stream) stream.reader?.let(::transfer)
    }

    private fun transfer(request: StreamRequest) {
        val stream = request.stream
        if (!request.continuation.isActive) {
            detach(request)
            return
        }
        val outcome = when {
            stream.isClosing -> Result.failure(closedStream())
            request.isRead && stream.eof -> Result.success(-1)
            else -> tryTransfer(request) ?: return
        }
        if (request.isRead && outcome.getOrNull() == -1) stream.eof = true
        detach(request)
        publish { request.continuation.resumeWith(outcome) }
    }

    private fun tryTransfer(request: StreamRequest): Result<Int>? {
        val stream = request.stream
        while (true) {
            var error = 0
            val count = request.bytes.usePinned { bytes ->
                val address = bytes.addressOf(request.offset)
                val remaining = (request.bytes.size - request.offset).toULong()
                val result = if (request.isRead) read(stream.fd, address, remaining)
                else kodex_process_write(stream.fd, address, remaining)
                if (result < 0L) error = errno
                result
            }
            if (count > 0L) return Result.success(count.toInt())
            if (count == 0L && request.isRead) return Result.success(-1)
            if (count < 0L) {
                when {
                    error == EINTR -> {
                        if (stream.isClosing || !request.continuation.isActive) return Result.failure(closedStream())
                        continue
                    }
                    error == EAGAIN || error == EWOULDBLOCK ->
                        return if (request.isRead && stream.isFinishingReads) Result.success(-1) else null
                    error == EIO && request.isRead && stream.terminalEioIsEof -> return Result.success(-1)
                }
            }
            return ioFailure(request, "errno $error")
        }
    }

    private fun ioFailure(request: StreamRequest, reason: String): Result<Int> {
        val operation = if (request.isRead) "read" else "write"
        val message = "Failed to $operation process descriptor ${request.stream.fd}: $reason."
        return Result.failure(IOException(message + recoveryContext()))
    }

    private fun recoveryContext(child: PosixExit? = null): String = buildString {
        if (retryMillis != 0) append(" Recovering from poll failure: errno $lastPollError, targets=$lastPollSize.")
        if (!wakeUsable.load() || child != null && child in fallback) {
            lastInvalidation?.let { append(" Last poll invalidation: $it.") }
        }
    }

    fun register(child: PosixExit) {
        if (children.containsKey(child.pid)) {
            val failure = ProcessException("PID ${child.pid} already has an exit watcher.")
            val decision = NativeProcessTeardownDecision(NativeProcessTeardownKind.Terminate, failure)
            child.ownershipLost.store(true)
            child.decisionRef.compareAndSet(null, decision)
            publish {
                child.abnormalDecision.complete(decision)
                child.status.completeExceptionally(failure)
                child.released.completeExceptionally(failure)
            }
            return
        }
        children[child.pid] = child
        child.token = nextToken++
        // Observe without reaping before arming notifications so the PID/PGID stays pinned.
        if (observeExit(child)) return
        child.pidfd = kodex_process_open_pidfd(child.pid)
        if (child.pidfd < 0 && exitQueueUsable && exitQueue >= 0) {
            child.kqueueRegistered = kodex_process_watch_kqueue(exitQueue, child.pid, child.token) == 0
            if (child.kqueueRegistered) kqueueChildren[child.token] = child
            else kodex_process_unwatch_kqueue(exitQueue, child.pid)
        }
        // Covers the exit race between the first waitid and NOTE_EXIT/pidfd registration.
        if (observeExit(child)) return
        if (child.pidfd < 0 && !child.kqueueRegistered) useFallback(child)
        if (child.decisionRef.load() != null) driveDecision(child)
    }

    private fun sealReactorDecision(child: PosixExit, kind: NativeProcessTeardownKind, reason: Throwable?) {
        if (child.decisionRef.load() != null) return
        val decision = NativeProcessTeardownDecision(kind, reason)
        if (child.decisionRef.compareAndSet(null, decision) && kind != NativeProcessTeardownKind.Natural) {
            publish { child.abnormalDecision.complete(decision) }
        }
    }

    fun sealNaturalOrTerminate(child: PosixExit, canSeal: () -> Boolean) {
        if (children[child.pid] !== child) return
        if (child.decisionRef.load() != null) {
            driveDecision(child)
            return
        }
        if (!child.rootObserved) return
        if (child.exitDeadline?.hasPassedNow() == true) {
            sealReactorDecision(child, NativeProcessTeardownKind.TimedOut, exitTimeoutException(child.pid))
            driveDecision(child)
            return
        }
        val allowed = try {
            canSeal()
        } catch (failure: Throwable) {
            sealReactorDecision(child, NativeProcessTeardownKind.Terminate, failure)
            driveDecision(child)
            return
        }
        if (!allowed) {
            sealReactorDecision(child, NativeProcessTeardownKind.Terminate, null)
            driveDecision(child)
            return
        }
        sealReactorDecision(child, NativeProcessTeardownKind.Natural, null)
        driveDecision(child)
    }

    fun checkDeadlines() {
        for (child in children.values.toList()) {
            if (children[child.pid] !== child) continue
            if (child.needsFinalReap) continue
            val deadline = child.exitDeadline ?: continue
            if (!deadline.hasPassedNow()) continue
            if (child.decisionRef.load() == null) {
                sealReactorDecision(child, NativeProcessTeardownKind.TimedOut, exitTimeoutException(child.pid))
            }
            driveDecision(child)
        }
    }

    fun driveDecision(child: PosixExit, pendingRootExitCode: Int? = null) {
        if (children[child.pid] !== child) {
            if (pendingRootExitCode != null) publish { child.status.complete(pendingRootExitCode) }
            return
        }
        val decided = child.decisionRef.load() ?: run {
            if (pendingRootExitCode != null) publish { child.status.complete(pendingRootExitCode) }
            return
        }
        if (decided.kind == NativeProcessTeardownKind.Natural) {
            if (child.rootObserved) reapFinal(child, pendingRootExitCode = pendingRootExitCode)
            else if (pendingRootExitCode != null) publish { child.status.complete(pendingRootExitCode) }
            return
        }
        if (child.needsFinalReap) {
            if (pendingRootExitCode != null) publish { child.status.complete(pendingRootExitCode) }
            return
        }
        if (child.ownershipLost.load()) {
            val failure = collectTerminationFailure(child) ?: ProcessException("Lost ownership of process ${child.pid}.")
            revokeAndPublishReleased(
                child = child,
                releaseFailure = failure,
                completedStatus = pendingRootExitCode,
                unconfirmedStatus = if (pendingRootExitCode == null) failure else null,
            )
            return
        }
        if (child.pgid == 0) {
            // Root-only observation (D5): never send process-group signals.
            if (!child.rootObserved && !child.rootKilled) killRoot(child)
            if (child.rootObserved) reapFinal(child, pendingRootExitCode = pendingRootExitCode)
            else {
                if (pendingRootExitCode != null) publish { child.status.complete(pendingRootExitCode) }
                if (child in fallback) expediteFallback()
            }
            return
        }
        // The unreaped child and registration token establish ownership. getpgid only
        // chooses signal order: a clean handshake alone is not proof of setsid().
        if (child.rootObserved || (!child.rootKilled && getpgid(child.pid) == child.pgid)) {
            if (!child.groupKilled) killGroup(child)
            if (!child.rootObserved && !child.rootKilled) killRoot(child)
            if (child.rootObserved) reapFinal(child, pendingRootExitCode = pendingRootExitCode)
            else {
                if (pendingRootExitCode != null) publish { child.status.complete(pendingRootExitCode) }
                if (child in fallback) expediteFallback()
            }
            return
        }
        // Group creation is still pending: kill direct root first, then wait until root exit
        // is observed before signalling the possibly-created group so we do not outrun setsid().
        if (!child.rootKilled) killRoot(child)
        if (child in fallback) expediteFallback()
    }

    private fun killGroup(child: PosixExit) {
        if (child.groupKilled || child.ownershipLost.load() || child.pgid <= 1 || child.pgid != child.pid) return
        child.groupKilled = true
        if (kodex_process_kill_retry(-child.pgid, SIGKILL) != 0) {
            val error = errno
            if (error != ESRCH) {
                child.groupSignalErrno = error
                child.groupSignalError = ProcessException("Failed to terminate process group ${child.pgid}: errno $error.")
            }
        }
    }

    private fun killRoot(child: PosixExit) {
        if (child.rootKilled || child.ownershipLost.load() || child.pid <= 0) return
        child.rootKilled = true
        if (kodex_process_kill_retry(child.pid, SIGKILL) != 0) {
            val error = errno
            if (error != ESRCH) {
                child.rootSignalError = ProcessException("Failed to terminate process ${child.pid}: errno $error.")
            }
        }
    }

    private fun observeExit(child: PosixExit): Boolean = memScoped {
        if (children[child.pid] !== child) return@memScoped false
        if (child.rootObserved) return@memScoped true
        val code = alloc<IntVar>()
        val result = kodex_process_peek_exit(child.pid, code.ptr)
        val error = if (result < 0) errno else 0
        if (result == 0) return@memScoped false

        fallback.remove(child)
        if (fallback.isEmpty()) fallbackDeadline = null
        removeExitWatch(child)

        if (result > 0) {
            child.rootObserved = true
            val exitCode = code.value
            child.observedCode = exitCode
            if (child.pgid > 0) {
                val deadline = TimeSource.Monotonic.markNow() + PostExitGracePeriod
                child.exitDeadline = deadline
                child.observedExitDeadlineRef.store(deadline)
                if (child.decisionRef.load() != null) {
                    driveDecision(child, pendingRootExitCode = exitCode)
                } else {
                    publish { child.status.complete(exitCode) }
                }
            } else {
                // Root-only observation (D5): seal naturally if undecided and reap immediately.
                if (child.decisionRef.load() == null) {
                    sealReactorDecision(child, NativeProcessTeardownKind.Natural, null)
                }
                reapFinal(child, pendingRootExitCode = exitCode)
            }
            return@memScoped true
        }

        val observationError = ProcessException(
            "Failed to observe exit for process ${child.pid}: errno $error.${recoveryContext(child)}",
        )
        child.observationError = observationError
        sealReactorDecision(child, NativeProcessTeardownKind.Terminate, observationError)
        if (error == ECHILD) {
            child.ownershipLost.store(true)
            val failure = collectTerminationFailure(child) ?: observationError
            revokeAndPublishReleased(child, failure, unconfirmedStatus = observationError)
            return@memScoped true
        }

        // Still holds exclusive ownership: attempt root and possible group termination
        // before downgrading to waitpid; keep unconfirmed if setsid() race cannot be excluded.
        if (!child.ownershipLost.load()) {
            val pendingGroup = child.pgid > 0 && getpgid(child.pid) != child.pgid
            if (!child.rootKilled) killRoot(child)
            if (child.pgid > 0 && !child.groupKilled) killGroup(child)
            if (pendingGroup) {
                child.terminationFailure = ProcessException(
                    "Cannot exclude setsid() race after observation error for process ${child.pid}.",
                )
            }
        }
        reapFinal(child)
        true
    }

    private fun resolveDarwinZombieGroupAmbiguity(child: PosixExit) {
        if (!child.rootObserved || child.groupSignalErrno != EPERM || child.ownershipLost.load()) return
        if (child.pgid <= 1 || child.pgid != child.pid) return
        memScoped {
            val probeErrno = alloc<IntVar>()
            if (kodex_process_darwin_only_zombie_root_in_group(child.pgid, child.pid, probeErrno.ptr) == 1) {
                child.darwinZombieNote = "group kill(-${child.pgid}) errno=EPERM resolved as zombie-only root ${child.pid}"
                child.groupSignalError = null
            } else if (probeErrno.value != 0) {
                child.groupSignalError = ProcessException(
                    "Failed to terminate process group ${child.pgid}: errno EPERM (Darwin zombie probe errno ${probeErrno.value}).",
                )
            }
        }
    }

    private fun collectTerminationFailure(child: PosixExit, reapError: ProcessException? = null): ProcessException? {
        val cleanup = ProcessCleanup()
        child.observationError?.let(cleanup::record)
        child.groupSignalError?.let(cleanup::record)
        child.rootSignalError?.let(cleanup::record)
        child.terminationFailure?.let(cleanup::record)
        reapError?.let(cleanup::record)
        return cleanup.failure?.let { first ->
            first as? ProcessException ?: ProcessException(first.message ?: "Process termination failed.", first)
        }
    }

    private fun reapFinal(child: PosixExit, pendingRootExitCode: Int? = null): Boolean = memScoped {
        if (children[child.pid] !== child) return@memScoped false
        if (!child.needsFinalReap) resolveDarwinZombieGroupAmbiguity(child)
        child.needsFinalReap = true
        val code = alloc<IntVar>()
        val result = kodex_process_reap(child.pid, code.ptr)
        val error = if (result < 0) errno else 0
        if (result == 0) {
            if (pendingRootExitCode != null) {
                publish { child.status.complete(pendingRootExitCode) }
            }
            if (child !in fallback) useFallback(child)
            return@memScoped false
        }
        val reapError = if (result < 0) {
            if (error == ECHILD) child.ownershipLost.store(true)
            ProcessException("Failed to reap process ${child.pid}: errno $error.${recoveryContext(child)}")
        } else {
            null
        }
        val statusCode = when {
            pendingRootExitCode != null -> pendingRootExitCode
            !child.rootObserved && result > 0 -> code.value
            else -> null
        }
        val statusFailure = if (!child.rootObserved && reapError != null) reapError else null
        val releaseFailure = collectTerminationFailure(child, reapError)
        revokeAndPublishReleased(
            child = child,
            releaseFailure = releaseFailure,
            completedStatus = statusCode,
            unconfirmedStatus = statusFailure,
        )
        true
    }

    private fun revokeAndPublishReleased(
        child: PosixExit,
        releaseFailure: ProcessException?,
        completedStatus: Int? = null,
        unconfirmedStatus: ProcessException? = null,
    ) {
        children.remove(child.pid)
        fallback.remove(child)
        if (fallback.isEmpty()) fallbackDeadline = null
        removeExitWatch(child)
        child.exitDeadline = null
        child.observedExitDeadlineRef.store(null)
        child.token = 0L
        val status = completedStatus ?: child.observedCode
        val decision = child.decisionRef.load()
        publish {
            // Completions run on Default, not necessarily in dispatch order.
            if (decision != null && decision.kind != NativeProcessTeardownKind.Natural) {
                child.abnormalDecision.complete(decision)
            }
            if (status != null) child.status.complete(status)
            else if (unconfirmedStatus != null) child.status.completeExceptionally(unconfirmedStatus)
            if (releaseFailure == null) child.released.complete(Unit)
            else child.released.completeExceptionally(releaseFailure)
        }
    }

    private fun removeExitWatch(child: PosixExit) {
        if (child.pidfd >= 0) {
            val fd = child.pidfd
            child.pidfd = -1
            close(fd)
        }
        if (child.kqueueRegistered) {
            child.kqueueRegistered = false
            kqueueChildren.remove(child.token)
            if (exitQueueUsable) kodex_process_unwatch_kqueue(exitQueue, child.pid)
        }
    }

    private fun disableExitQueue(invalid: Boolean) {
        exitQueueUsable = false
        for (child in kqueueChildren.values.toList()) useFallback(child)
        if (!invalid) close(exitQueue)
    }

    private fun useFallback(child: PosixExit) {
        removeExitWatch(child)
        if (fallback.add(child) && fallbackDeadline == null) {
            fallbackIntervalMillis = InitialIntervalMillis
            fallbackDeadline = TimeSource.Monotonic.markNow() + fallbackIntervalMillis.milliseconds
        }
    }

    private fun expediteFallback() {
        fallbackIntervalMillis = InitialIntervalMillis
        fallbackDeadline = TimeSource.Monotonic.markNow()
    }

    private fun moveExitWatchesToFallback(): Boolean {
        val previousSize = fallback.size
        // useFallback disarms notifications but never reaps or removes a child.
        for (child in children.values) {
            if (!child.rootObserved && !child.needsFinalReap && (child.pidfd >= 0 || child.kqueueRegistered)) {
                useFallback(child)
            }
        }
        if (fallback.size == previousSize) return false
        expediteFallback()
        return true
    }

    private fun runFallbackIfDue() {
        if (fallbackDeadline?.hasPassedNow() == true) {
            for (child in fallback.toList()) {
                if (children[child.pid] !== child) {
                    fallback.remove(child)
                    continue
                }
                if (child.needsFinalReap) reapFinal(child) else observeExit(child)
            }
            fallbackIntervalMillis = minOf(fallbackIntervalMillis * 2, MaxIntervalMillis)
            fallbackDeadline = if (fallback.isEmpty()) null
            else TimeSource.Monotonic.markNow() + fallbackIntervalMillis.milliseconds
        }
    }

    private fun snapshot(): List<PollTarget> = buildList {
        if (wakeUsable.load()) add(wakeTarget)
        if (kqueueChildren.isNotEmpty()) add(PollTarget(exitQueue, KODEX_POLL_READ))
        for (child in children.values) {
            if (child.pidfd >= 0) add(PollTarget(child.pidfd, KODEX_POLL_READ, child = child))
        }
        for (stream in activeStreams) {
            val reader = stream.reader
            val writer = stream.writer
            val events = (if (reader != null) KODEX_POLL_READ else 0) or
                (if (writer != null) KODEX_POLL_WRITE else 0)
            add(PollTarget(stream.fd, events, reader = reader, writer = writer))
        }
    }

    private fun invalidate(target: PollTarget, events: Int) {
        val child = target.child
        val stream = target.stream
        fun record(kind: String) {
            lastInvalidation = "$kind fd=${target.fd} events=$events"
        }
        when {
            target === wakeTarget -> {
                record("wake")
                wakeUsable.store(false)
            }
            child != null -> {
                if (children[child.pid] !== child || child.pidfd != target.fd) return
                record("pidfd pid=${child.pid} token=${child.token}")
                child.pidfd = -1
                useFallback(child)
                expediteFallback()
            }
            stream != null -> {
                if (streams[target.fd] !== stream || stream.reader !== target.reader || stream.writer !== target.writer) return
                record("stream requests=${if (target.reader != null && target.writer != null) 2 else 1}")
                retire(stream, invalid = true)
            }
            exitQueueUsable && exitQueue == target.fd -> {
                record("kqueue children=${kqueueChildren.size}")
                disableExitQueue(invalid = true)
                expediteFallback()
            }
        }
    }

    private fun dispatch(target: PollTarget, events: Int) {
        val exceptional = events and (KODEX_POLL_ERROR or KODEX_POLL_HANGUP) != 0
        when {
            target === wakeTarget -> if (wakeUsable.load()) kodex_process_drain_wake(target.fd)
            target.child != null -> {
                val child = target.child
                if (children[child.pid] === child && child.pidfd == target.fd && !observeExit(child)) useFallback(child)
            }
            target.stream != null -> {
                // A pipe may close before its root exits. Only accelerate the fallback
                // sweep here; waitid(WNOWAIT) remains the sole source of exit status.
                if (events and KODEX_POLL_HANGUP != 0 && fallback.isNotEmpty()) {
                    fallbackDeadline = TimeSource.Monotonic.markNow()
                }
                target.reader?.let {
                    if ((exceptional || events and KODEX_POLL_READ != 0) &&
                        streams[target.fd] === it.stream && it.stream.reader === it
                    ) transfer(it)
                }
                target.writer?.let {
                    if ((exceptional || events and KODEX_POLL_WRITE != 0) &&
                        streams[target.fd] === it.stream && it.stream.writer === it
                    ) transfer(it)
                }
            }
            exitQueueUsable && exitQueue == target.fd -> {
                // This is the shared kqueue fd. A one-shot event carries its registration token.
                if (exceptional) {
                    disableExitQueue(invalid = false)
                    return
                }
                repeat(128) {
                    val token = kodex_process_next_exit_event(target.fd)
                    if (token < 0L) {
                        disableExitQueue(invalid = false)
                        return
                    }
                    if (token == 0L) return
                    val child = kqueueChildren[token]
                    if (child != null && !observeExit(child)) useFallback(child)
                }
            }
        }
    }

    private fun drainCommands(): Boolean {
        repeat(128) {
            val command = commands.tryReceive().getOrNull() ?: return false
            command()
        }
        return true
    }

    private fun poll(targets: List<PollTarget>, timeout: Int): Int = memScoped {
        val rows = allocArray<IntVar>(targets.size * 3)
        targets.forEachIndexed { index, target ->
            rows[index * 3] = target.fd
            rows[index * 3 + 1] = target.events
        }
        val ready = kodex_process_poll(rows, targets.size, timeout)
        if (ready < 0) return@memScoped errno
        retryMillis = 0
        if (ready == 0) return@memScoped 0

        // Queued retire/retryRead commands must not touch a known-invalid descriptor.
        targets.forEachIndexed { index, target ->
            val events = rows[index * 3 + 2]
            if (events and KODEX_POLL_INVALID != 0 ||
                target === wakeTarget && events and (KODEX_POLL_ERROR or KODEX_POLL_HANGUP) != 0
            ) {
                invalidate(target, events)
                rows[index * 3 + 2] = 0
            }
        }
        drainCommands()
        checkDeadlines()
        targets.forEachIndexed { index, target ->
            val events = rows[index * 3 + 2]
            if (events != 0) dispatch(target, events)
        }
        0
    }

    private fun earliestDeadline(): ComparableTimeMark? {
        var earliest = fallbackDeadline
        for (child in children.values) {
            if (child.needsFinalReap) continue
            val candidate = child.exitDeadline ?: continue
            if (earliest == null || candidate < earliest) earliest = candidate
        }
        return earliest
    }

    private fun timeoutMillis(limit: Int): Int {
        val deadline = earliestDeadline() ?: return limit
        val remaining = -deadline.elapsedNow()
        if (!remaining.isPositive()) return 0
        val millis = remaining.inWholeMilliseconds.toInt().coerceAtLeast(1)
        return if (limit < 0) millis else minOf(millis, limit)
    }

    private suspend fun awaitCommand(retrying: Boolean) {
        val timeout = timeoutMillis(if (retrying) retryMillis else -1)
        if (timeout == 0) return
        select<Unit> {
            commands.onReceive { command -> command(this@PosixProcessReactor) }
            if (timeout > 0) onTimeout(timeout.toLong()) {
                if (retrying) retryMillis = minOf(retryMillis * 2, MaxIntervalMillis)
            }
        }
    }

    private suspend fun run() {
        while (true) {
            val commandsRemain = drainCommands()
            checkDeadlines()
            runFallbackIfDue()
            val targets = snapshot()
            if (targets.isEmpty()) {
                if (!commandsRemain) awaitCommand(retrying = false)
                continue
            }
            val timeout = if (commandsRemain) 0 else timeoutMillis(if (wakeUsable.load()) -1 else MaxIntervalMillis)
            val error = poll(targets, timeout)
            if (error == 0 || error == EINTR) {
                checkDeadlines()
                continue
            }

            lastPollError = error
            lastPollSize = targets.size
            // Count the first failure even if a full command batch prevents waiting.
            val first = retryMillis == 0
            if (first) retryMillis = InitialIntervalMillis
            val allocationFailure = error == ENOMEM || error == EAGAIN
            if (!first || !allocationFailure) {
                val shrunk = moveExitWatchesToFallback()
                if (first && error == EINVAL && shrunk) continue

                // Only actual nonblocking transfers determine progress. Probe the original
                // requests even if more registrations arrived while poll was failing.
                val batchFull = drainCommands()
                for (target in targets) {
                    if (target.stream != null) dispatch(target, target.events)
                }
                if (batchFull) continue
            }
            if (!commandsRemain) awaitCommand(retrying = true)
        }
    }

    private class PollTarget(
        val fd: Int,
        val events: Int,
        val child: PosixExit? = null,
        val reader: StreamRequest? = null,
        val writer: StreamRequest? = null,
    ) {
        val stream: PosixStream? get() = (reader ?: writer)?.stream
    }

    companion object {
        fun start(): PosixProcessReactor = memScoped {
            val descriptors = allocArray<IntVar>(2)
            if (kodex_process_create_wake_pipe(descriptors) != 0) {
                throw ProcessException("Failed to create process reactor wake pipe: errno $errno.")
            }
            val reactor = PosixProcessReactor(descriptors[0], descriptors[1])
            try {
                val dispatcher = newSingleThreadContext("Kodex.PosixProcessReactor")
                CoroutineScope(dispatcher).launch { reactor.run() }
            } catch (failure: Throwable) {
                close(descriptors[0])
                close(descriptors[1])
                throw failure
            }
            reactor
        }
    }
}

private fun exitTimeoutException(pid: Int): ProcessException =
    ProcessException("Timed out waiting ${PostExitGracePeriod.inWholeSeconds}s after process $pid exited before release was decided.")

private fun closedStream(): IOException = IOException("Process stream is closed.")

// Completion can resume an unconfined caller; never run caller code on the poll thread.
private fun publish(block: () -> Unit) {
    Dispatchers.Default.dispatch(EmptyCoroutineContext, Runnable { block() })
}
