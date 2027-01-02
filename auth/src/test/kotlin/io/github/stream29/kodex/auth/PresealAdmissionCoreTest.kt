package io.github.stream29.kodex.auth

import de.infix.testBalloon.framework.core.testSuite
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val presealAdmissionCoreTest by testSuite {
    test("P1-1: deleted bootstrap anchor with failed parent dir fsync stays pending across NoSuchFileException until fsync succeeds") {
        val tempDir = Files.createTempDirectory("kodex-preseal-anchor-p1-1-").toRealPath()
        try {
            val failFsync = AtomicBoolean(true)
            val fsyncCalls = AtomicInteger(0)
            val recordedErrors = AtomicInteger(0)
            val syncedDirs = mutableListOf<Path>()
            val tracker = PresealBootstrapAnchorTracker(
                syncDirectory = { dir ->
                    fsyncCalls.incrementAndGet()
                    syncedDirs.add(dir)
                    if (failFsync.get()) {
                        throw IOException("simulated parent directory fsync failure")
                    }
                },
                onError = { recordedErrors.incrementAndGet() },
            )

            // 1. On cold start, first absence check for a configured anchor MUST fsync its parent
            //    directory once; subsequent checks on the same parent require zero extra fsyncs.
            failFsync.set(false)
            val neverExisted = tempDir.resolve("never-existed.json")
            assertTrue(tracker.ensureNoAnchorPresent(neverExisted))
            assertTrue(tracker.ensureConsumed(neverExisted))
            assertNull(tracker.pendingFsyncDirectory)
            assertEquals(1, fsyncCalls.get())

            // 2. Existing anchor: delete succeeds on disk, but parent directory fsync throws.
            failFsync.set(true)
            val anchor = tempDir.resolve("bootstrap-anchor.json")
            Files.writeString(anchor, """{"generation":0}""")
            assertFalse(tracker.ensureNoAnchorPresent(anchor))
            assertFalse(tracker.ensureConsumed(anchor))
            assertFalse(Files.exists(anchor), "Anchor file must have been unlinked before dir fsync failed.")
            assertEquals(tempDir, tracker.pendingFsyncDirectory)
            assertEquals(2, fsyncCalls.get())
            assertEquals(1, recordedErrors.get())

            // 3. Subsequent evaluation facing NoSuchFileException MUST NOT clear fault or report consumed.
            assertFalse(tracker.ensureNoAnchorPresent(anchor))
            assertTrue(tracker.isAnchorPresentOrPendingFsync(anchor))
            assertFalse(tracker.ensureConsumed(anchor))
            assertEquals(tempDir, tracker.pendingFsyncDirectory)
            assertEquals(3, fsyncCalls.get())
            assertEquals(2, recordedErrors.get())

            // 4. Only after retrying parent directory fsync succeeds does the obligation close cleanly.
            failFsync.set(false)
            assertTrue(tracker.ensureConsumed(anchor))
            assertNull(tracker.pendingFsyncDirectory)
            assertTrue(tracker.ensureNoAnchorPresent(anchor))
            assertFalse(tracker.isAnchorPresentOrPendingFsync(anchor))
            assertEquals(4, fsyncCalls.get())
            assertEquals(listOf(tempDir, tempDir, tempDir, tempDir), syncedDirs)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    test("P1-1: cold-start tracker facing already-missing anchor forces parent dir fsync and stays fail-closed if fsync fails") {
        val tempDir = Files.createTempDirectory("kodex-preseal-coldstart-p1-1-").toRealPath()
        try {
            val anchor = tempDir.resolve("bootstrap-anchor.json")
            // Simulate previous process crashed after Files.delete(anchor) before parent dir fsync.
            assertFalse(Files.exists(anchor))

            val failFsync = AtomicBoolean(true)
            val fsyncCalls = AtomicInteger(0)
            val recordedErrors = AtomicInteger(0)
            val coldStartTracker = PresealBootstrapAnchorTracker(
                syncDirectory = {
                    fsyncCalls.incrementAndGet()
                    if (failFsync.get()) throw IOException("cold-start parent fsync failed")
                },
                onError = { recordedErrors.incrementAndGet() },
            )

            // First cold-start checks MUST attempt parent dir fsync and refuse to certify absence on failure.
            assertFalse(coldStartTracker.ensureNoAnchorPresent(anchor))
            assertTrue(coldStartTracker.isAnchorPresentOrPendingFsync(anchor))
            assertFalse(coldStartTracker.ensureConsumed(anchor))
            assertEquals(3, fsyncCalls.get())
            assertEquals(3, recordedErrors.get())

            // Once parent dir fsync succeeds, cold-start absence durability is proven and cached.
            failFsync.set(false)
            assertTrue(coldStartTracker.ensureConsumed(anchor))
            assertEquals(4, fsyncCalls.get())
            assertTrue(coldStartTracker.ensureNoAnchorPresent(anchor))
            assertFalse(coldStartTracker.isAnchorPresentOrPendingFsync(anchor))
            assertEquals(4, fsyncCalls.get(), "Steady-state checks after cold-start proof should not re-fsync.")
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    test("P1-1: anchor reappearing while parent dir fsync is pending is deleted and synced before clearing obligation") {
        val tempDir = Files.createTempDirectory("kodex-preseal-anchor-reappear-").toRealPath()
        try {
            val failFsync = AtomicBoolean(true)
            val tracker = PresealBootstrapAnchorTracker(
                syncDirectory = {
                    if (failFsync.get()) throw IOException("transient fsync error")
                },
            )
            val anchor = tempDir.resolve("bootstrap-anchor.json")
            Files.writeString(anchor, """{"generation":1}""")
            assertFalse(tracker.consumeAtomically(anchor))
            assertFalse(Files.exists(anchor))
            assertEquals(tempDir, tracker.pendingFsyncDirectory)

            // Re-create the anchor before fsync recovery succeeds.
            Files.writeString(anchor, """{"generation":1}""")
            failFsync.set(false)
            assertTrue(tracker.ensureConsumed(anchor))
            assertFalse(Files.exists(anchor))
            assertNull(tracker.pendingFsyncDirectory)
            assertTrue(tracker.ensureNoAnchorPresent(anchor))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    test("P1-5 D: presealPending withdraws all ordinary admission checks uniformly while active commit window finishes") {
        val lock = Any()
        val coordinator = PresealCommitWindowCoordinator(
            lock = lock,
            initialSealed = false,
            commitWindowDrainTimeoutMillis = 2_000L,
        )
        assertFalse(coordinator.isAdmissionClosed)
        assertTrue(coordinator.canEnterInFlightFast())
        assertTrue(coordinator.tryEnterCommitWindow())

        val pendingEntered = CountDownLatch(1)
        val drainResult = AtomicReference<Boolean?>(null)
        val drainer = Thread {
            drainResult.set(
                coordinator.drainActiveCommitWindowsBeforeSealing {
                    pendingEntered.countDown()
                },
            )
        }
        drainer.start()
        assertTrue(pendingEntered.await(2L, TimeUnit.SECONDS))

        // During presealPending, all ordinary admission surfaces reject uniformly at the same instant.
        assertTrue(coordinator.isPresealPending)
        assertFalse(coordinator.isSealedFlag)
        assertTrue(coordinator.isAdmissionClosed)
        assertFalse(coordinator.canEnterInFlightFast())
        assertFalse(synchronized(lock) { coordinator.canEnterInFlightLocked() })
        assertTrue(coordinator.withAdmissionGate { sealed -> sealed })
        assertFalse(coordinator.tryEnterCommitWindow())

        // Only the active commit-window holder's dedicated lock still observes finalized sealedFlag == false.
        assertFalse(coordinator.withSealedStateLock { sealed -> sealed })

        // Releasing the commit window lets pre-seal finalize immediately.
        coordinator.exitCommitWindow()
        drainer.join(2_000L)
        assertFalse(drainer.isAlive)
        assertEquals(true, drainResult.get())

        synchronized(lock) { coordinator.setSealedLocked(true) }
        assertTrue(coordinator.isSealedFlag)
        assertFalse(coordinator.isPresealPending)
        assertTrue(coordinator.isAdmissionClosed)
        assertTrue(coordinator.withSealedStateLock { sealed -> sealed })
    }

    test("P1-5 D: commit-window drain timeout finalizes sealed state without requiring a second drain wait") {
        val lock = Any()
        val coordinator = PresealCommitWindowCoordinator(
            lock = lock,
            initialSealed = false,
            commitWindowDrainTimeoutMillis = 60L,
        )
        assertTrue(coordinator.tryEnterCommitWindow())
        val startNanos = System.nanoTime()
        assertFalse(coordinator.drainActiveCommitWindowsBeforeSealing())
        synchronized(lock) { coordinator.setSealedLocked(true) }
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        coordinator.exitCommitWindow()

        assertTrue(coordinator.isSealedFlag)
        assertFalse(coordinator.isPresealPending)
        assertTrue(coordinator.isAdmissionClosed)
        assertTrue(elapsedMillis < 1_000L, "Expected single bounded drain wait, elapsed=${elapsedMillis}ms")
    }

    test("P1-5 D1: lock-free isAdmissionClosed never flashes false during concurrent Open -> PresealPending -> Sealed transitions") {
        // Each iteration publishes a fresh monotonic coordinator ONLY once it reaches PresealPending,
        // so readers never race a subsequent Sealed -> Open reset while hammering Pending -> Sealed.
        val activeCoordinator = AtomicReference<PresealCommitWindowCoordinator?>(null)
        val stopReaders = AtomicBoolean(false)
        val falseOpenObservations = AtomicInteger(0)

        val readers = List(4) {
            Thread {
                while (!stopReaders.get()) {
                    val c = activeCoordinator.get() ?: continue
                    if (!c.isAdmissionClosed || c.canEnterInFlightFast()) {
                        falseOpenObservations.incrementAndGet()
                    }
                }
            }.also { it.start() }
        }

        try {
            repeat(500) {
                val lock = Any()
                val iterCoordinator = PresealCommitWindowCoordinator(
                    lock = lock,
                    initialSealed = false,
                    commitWindowDrainTimeoutMillis = 2_000L,
                )
                assertEquals(PresealAdmissionPhase.Open, iterCoordinator.currentPhase)

                assertTrue(iterCoordinator.drainActiveCommitWindowsBeforeSealing {
                    // Phase is now atomically PresealPending; lock-free readers must NEVER see false from here onward.
                    activeCoordinator.set(iterCoordinator)
                })
                assertEquals(PresealAdmissionPhase.PresealPending, iterCoordinator.currentPhase)
                synchronized(lock) { iterCoordinator.setSealedLocked(true) }
                assertEquals(PresealAdmissionPhase.Sealed, iterCoordinator.currentPhase)
                Thread.yield()
            }
        } finally {
            stopReaders.set(true)
            readers.forEach { it.join(2_000L) }
        }

        assertEquals(0, falseOpenObservations.get(), "Lock-free readers must never observe open state across Pending -> Sealed.")
    }

    test("P1-5 D2: FailClosedPendingFence closes all admission while refusing finalized Sealed until every fence confirms and commit windows drain to zero") {
        val lock = Any()
        val coordinator = PresealCommitWindowCoordinator(
            lock = lock,
            initialSealed = false,
            commitWindowDrainTimeoutMillis = 60L,
        )
        assertTrue(coordinator.tryEnterCommitWindow())
        assertFalse(coordinator.drainActiveCommitWindowsBeforeSealing())
        assertEquals(PresealAdmissionPhase.PresealPending, coordinator.currentPhase)

        // Commit-window drain timed out AND abortHandshakeLock was NOT confirmed -> MUST enter
        // FailClosedPendingFence, NOT finalized Sealed!
        synchronized(lock) { coordinator.setFailClosedPendingFenceLocked() }
        assertEquals(PresealAdmissionPhase.FailClosedPendingFence, coordinator.currentPhase)
        assertTrue(coordinator.isFailClosedPendingFence)
        assertTrue(coordinator.isAdmissionClosed, "FailClosedPendingFence must close 100% of ordinary business admission")
        assertFalse(coordinator.canEnterInFlightFast())
        assertFalse(synchronized(lock) { coordinator.canEnterInFlightLocked() })
        assertTrue(coordinator.withAdmissionGate { closed -> closed })
        assertFalse(coordinator.tryEnterCommitWindow(), "FailClosedPendingFence must reject all new commit windows")
        assertFalse(coordinator.isSealedFlag, "Unconfirmed fence MUST NOT claim finalized Sealed")
        assertFalse(coordinator.withSealedStateLock { sealed -> sealed })

        // Re-check with unconfirmed fence OR active commit window > 0 MUST stay FailClosedPendingFence.
        assertFalse(synchronized(lock) { coordinator.tryFinalizeSealedAfterFenceLocked(allFencesConfirmed = false) })
        assertEquals(PresealAdmissionPhase.FailClosedPendingFence, coordinator.currentPhase)
        assertFalse(coordinator.isSealedFlag)

        assertFalse(synchronized(lock) { coordinator.tryFinalizeSealedAfterFenceLocked(allFencesConfirmed = true) })
        assertEquals(PresealAdmissionPhase.FailClosedPendingFence, coordinator.currentPhase)
        assertFalse(coordinator.isSealedFlag, "Active commit window > 0 must block finalizing Sealed")

        // Even once commit window exits, unconfirmed fence STILL blocks finalizing Sealed.
        coordinator.exitCommitWindow()
        assertFalse(synchronized(lock) { coordinator.tryFinalizeSealedAfterFenceLocked(allFencesConfirmed = false) })
        assertEquals(PresealAdmissionPhase.FailClosedPendingFence, coordinator.currentPhase)
        assertFalse(coordinator.isSealedFlag)

        // ONLY once BOTH allFencesConfirmed == true AND activeCommitWindows == 0 may Sealed finalize.
        assertTrue(synchronized(lock) { coordinator.tryFinalizeSealedAfterFenceLocked(allFencesConfirmed = true) })
        assertEquals(PresealAdmissionPhase.Sealed, coordinator.currentPhase)
        assertTrue(coordinator.isSealedFlag)
        assertFalse(coordinator.isFailClosedPendingFence)
        assertTrue(coordinator.isAdmissionClosed)

        // Lock-free readers across PresealPending -> FailClosedPendingFence -> Sealed must never observe Open.
        val activeCoordinator = AtomicReference<PresealCommitWindowCoordinator?>(null)
        val stopReaders = AtomicBoolean(false)
        val falseOpenObservations = AtomicInteger(0)
        val readers = List(4) {
            Thread {
                while (!stopReaders.get()) {
                    val c = activeCoordinator.get() ?: continue
                    if (!c.isAdmissionClosed || c.canEnterInFlightFast()) {
                        falseOpenObservations.incrementAndGet()
                    }
                }
            }.also { it.start() }
        }
        try {
            repeat(200) {
                val iterLock = Any()
                val iter = PresealCommitWindowCoordinator(iterLock, initialSealed = false, commitWindowDrainTimeoutMillis = 50L)
                assertTrue(iter.drainActiveCommitWindowsBeforeSealing { activeCoordinator.set(iter) })
                synchronized(iterLock) { iter.setFailClosedPendingFenceLocked() }
                assertFalse(iter.isSealedFlag)
                assertTrue(iter.isAdmissionClosed)
                assertTrue(synchronized(iterLock) { iter.tryFinalizeSealedAfterFenceLocked(allFencesConfirmed = true) })
                assertTrue(iter.isSealedFlag)
                Thread.yield()
            }
        } finally {
            stopReaders.set(true)
            readers.forEach { it.join(2_000L) }
        }
        assertEquals(0, falseOpenObservations.get())
    }

    test("P1-5 D2: normal commit-window drain with activeCommitWindows == 0 still checks unconfirmed fence ledger, forces FailClosedPendingFence, and rejects Revoke until confirmed") {
        val lock = Any()
        val coordinator = PresealCommitWindowCoordinator(
            lock = lock,
            initialSealed = false,
            commitWindowDrainTimeoutMillis = 500L,
        )
        val unconfirmedFences = AtomicBoolean(true)
        val reconcileCanConfirm = AtomicBoolean(false)
        val reconcileCalls = AtomicInteger(0)

        // Pre-condition: a prior handshake already handed off to background so activeCommitWindows == 0,
        // yet unconfirmedFenceTokens is STILL non-empty (`unconfirmedFences == true`).
        assertEquals(0, synchronized(lock) { coordinator.activeCommitWindowsLocked })
        assertEquals(PresealAdmissionPhase.Open, coordinator.currentPhase)

        // 1. Normal seal arrives: drainActiveCommitWindowsBeforeSealing succeeds IMMEDIATELY (0 active windows),
        //    yet sealWithFenceVerification MUST consult unconfirmedFences + reconcileFences, MUST NOT enter
        //    Sealed, and MUST enter FailClosedPendingFence (`isSealedFlag == false`, `isAdmissionClosed == true`)!
        val firstOutcome = coordinator.sealWithFenceVerification(
            hasUnconfirmedFences = { unconfirmedFences.get() },
            reconcileFences = {
                reconcileCalls.incrementAndGet()
                if (reconcileCanConfirm.get()) {
                    unconfirmedFences.set(false)
                    true
                } else {
                    false
                }
            },
        )
        assertEquals(SealTransitionOutcome.FailClosedPendingFence, firstOutcome)
        assertEquals(1, reconcileCalls.get(), "Must invoke fence reconciler even when activeCommitWindows == 0")
        assertEquals(PresealAdmissionPhase.FailClosedPendingFence, coordinator.currentPhase)
        assertTrue(coordinator.isFailClosedPendingFence)
        assertTrue(coordinator.isAdmissionClosed)
        assertFalse(coordinator.isSealedFlag, "Must NEVER finalize Sealed while unconfirmed fence ledger is non-empty")
        assertFalse(coordinator.canAuthorizeRevokeReopen(hasUnconfirmedFences = true))
        assertFalse(
            coordinator.canAuthorizeRevokeReopen(hasUnconfirmedFences = false),
            "FailClosedPendingFence must reject Revoke even before ledger re-check clears phase",
        )

        // 2. Even if an external Revoke gate checked directly against a Sealed coordinator while a fresh
        //    unconfirmed fence token is present, canAuthorizeRevokeReopen(true) MUST still reject Revoke!
        val sealedCoord = PresealCommitWindowCoordinator(lock = Any(), initialSealed = true)
        assertFalse(sealedCoord.canAuthorizeRevokeReopen(hasUnconfirmedFences = true))
        assertTrue(sealedCoord.canAuthorizeRevokeReopen(hasUnconfirmedFences = false))

        // 3. Re-checking sealWithFenceVerification while reconcile succeeds ONLY after ledger empties
        //    finalizes Sealed cleanly!
        reconcileCanConfirm.set(true)
        val finalOutcome = coordinator.sealWithFenceVerification(
            hasUnconfirmedFences = { unconfirmedFences.get() },
            reconcileFences = {
                reconcileCalls.incrementAndGet()
                if (reconcileCanConfirm.get()) {
                    unconfirmedFences.set(false)
                    true
                } else {
                    false
                }
            },
        )
        assertEquals(SealTransitionOutcome.Sealed, finalOutcome)
        assertEquals(2, reconcileCalls.get())
        assertEquals(PresealAdmissionPhase.Sealed, coordinator.currentPhase)
        assertTrue(coordinator.isSealedFlag)
        assertFalse(coordinator.isFailClosedPendingFence)
        assertTrue(coordinator.canAuthorizeRevokeReopen(hasUnconfirmedFences = false))
    }
}
