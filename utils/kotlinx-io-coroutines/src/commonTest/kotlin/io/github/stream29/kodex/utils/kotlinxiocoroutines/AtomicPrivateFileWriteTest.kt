package io.github.stream29.kodex.utils.kotlinxiocoroutines

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

val atomicPrivateFileWriteTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("publishes exact bytes and replaces existing content atomically") {
        val dir = Path(SystemTemporaryDirectory, "kodex-atomic-write-${Random.nextLong()}")
        val target = Path(dir, "secret.yml")
        try {
            SystemCoroutineFileSystem.createDirectories(dir)
            SystemCoroutineFileSystem.writePrivateStringAtomically(target, "first\n")
            assertEquals("first\n", SystemCoroutineFileSystem.readString(target))

            SystemCoroutineFileSystem.writePrivateStringAtomically(target, "second-without-newline")
            assertEquals("second-without-newline", SystemCoroutineFileSystem.readString(target))
            assertTrue(SystemCoroutineFileSystem.list(dir).none { it.name.endsWith(".tmp") })
        } finally {
            SystemCoroutineFileSystem.delete(target, mustExist = false)
            SystemCoroutineFileSystem.delete(dir, mustExist = false)
        }
    }

    test("preserves existing destination and deletes acquired temp file on atomicMove failure") {
        val dir = Path(SystemTemporaryDirectory, "kodex-atomic-move-fail-${Random.nextLong()}")
        val target = Path(dir, "config.yml")
        try {
            SystemCoroutineFileSystem.createDirectories(dir)
            SystemCoroutineFileSystem.writePrivateStringAtomically(target, "original\n")
            val moveError = IllegalStateException("simulated atomicMove failure")
            val failingFs = object : CoroutineFileSystem by SystemCoroutineFileSystem {
                override suspend fun atomicMove(source: Path, destination: Path) {
                    throw moveError
                }
            }
            val thrown = assertFailsWith<IllegalStateException> {
                failingFs.writePrivateStringAtomically(target, "replacement\n")
            }
            assertSame(moveError, thrown)
            assertEquals("original\n", SystemCoroutineFileSystem.readString(target))
            assertTrue(SystemCoroutineFileSystem.list(dir).none { it.name.endsWith(".tmp") })
        } finally {
            SystemCoroutineFileSystem.delete(target, mustExist = false)
            SystemCoroutineFileSystem.delete(dir, mustExist = false)
        }
    }

    test("does not delete pre-existing temp file on exclusive creation collision") {
        val dir = Path(SystemTemporaryDirectory, "kodex-atomic-collision-${Random.nextLong()}")
        val target = Path(dir, "config.yml")
        val collidingTemp = Path(dir, ".config.yml.colliding.tmp")
        try {
            SystemCoroutineFileSystem.createDirectories(dir)
            SystemCoroutineFileSystem.writePrivateString(collidingTemp, "keep-me", mustCreate = true)

            assertFailsWith<Throwable> {
                SystemCoroutineFileSystem.writePrivateStringAtomically(target, "new-value") { collidingTemp }
            }
            assertTrue(SystemCoroutineFileSystem.exists(collidingTemp))
            assertEquals("keep-me", SystemCoroutineFileSystem.readString(collidingTemp))
            assertFalse(SystemCoroutineFileSystem.exists(target))
        } finally {
            SystemCoroutineFileSystem.delete(collidingTemp, mustExist = false)
            SystemCoroutineFileSystem.delete(target, mustExist = false)
            SystemCoroutineFileSystem.delete(dir, mustExist = false)
        }
    }

    test("cleans up acquired temp file on cancellation before move") {
        val dir = Path(SystemTemporaryDirectory, "kodex-atomic-cancel-${Random.nextLong()}")
        val target = Path(dir, "config.yml")
        try {
            SystemCoroutineFileSystem.createDirectories(dir)
            val cancellingFs = object : CoroutineFileSystem by SystemCoroutineFileSystem {
                override suspend fun protectPrivateFile(path: Path) {
                    SystemCoroutineFileSystem.protectPrivateFile(path)
                    currentCoroutineContext()[Job]?.cancel("cancelled before move")
                }
            }
            val caught = CompletableDeferred<Throwable?>()
            coroutineScope {
                val job = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        cancellingFs.writePrivateStringAtomically(target, "should-not-publish")
                        caught.complete(null)
                    } catch (error: Throwable) {
                        caught.complete(error)
                        throw error
                    }
                }
                job.join()
            }
            assertTrue(caught.await() is CancellationException)
            assertFalse(SystemCoroutineFileSystem.exists(target))
            assertTrue(SystemCoroutineFileSystem.list(dir).none { it.name.endsWith(".tmp") })
        } finally {
            SystemCoroutineFileSystem.delete(target, mustExist = false)
            SystemCoroutineFileSystem.delete(dir, mustExist = false)
        }
    }

    test("preserves primary failure and attaches distinct cleanup failure as suppressed") {
        val dir = Path(SystemTemporaryDirectory, "kodex-atomic-suppressed-${Random.nextLong()}")
        val target = Path(dir, "config.yml")
        var tempSeen: Path? = null
        try {
            SystemCoroutineFileSystem.createDirectories(dir)
            val primary = IllegalStateException("primary move failure")
            val cleanup = IllegalStateException("cleanup delete failure")
            val doubleFailFs = object : CoroutineFileSystem by SystemCoroutineFileSystem {
                override suspend fun atomicMove(source: Path, destination: Path) {
                    tempSeen = source
                    throw primary
                }

                override suspend fun delete(path: Path, mustExist: Boolean) {
                    throw cleanup
                }
            }
            val caught = assertFailsWith<IllegalStateException> {
                doubleFailFs.writePrivateStringAtomically(target, "payload")
            }
            assertSame(primary, caught)
            assertTrue(caught.suppressedExceptions.any { it.message == cleanup.message })
        } finally {
            tempSeen?.let { SystemCoroutineFileSystem.delete(it, mustExist = false) }
            SystemCoroutineFileSystem.delete(target, mustExist = false)
            SystemCoroutineFileSystem.delete(dir, mustExist = false)
        }
    }
}
