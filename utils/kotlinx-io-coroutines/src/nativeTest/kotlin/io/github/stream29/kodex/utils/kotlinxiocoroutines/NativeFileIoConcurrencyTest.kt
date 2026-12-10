package io.github.stream29.kodex.utils.kotlinxiocoroutines

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertEquals

val nativeFileIoConcurrencyTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("a file operation and its close can finish while four FileIO workers are blocked") {
        val path = Path(SystemTemporaryDirectory, "kodex-file-io-${Random.nextLong()}")
        try {
            coroutineScope {
                val release = CompletableDeferred<Unit>()
                val entered = List(4) { CompletableDeferred<Unit>() }
                entered.forEach { signal ->
                    launch(IoDispatcher) {
                        runBlocking {
                            signal.complete(Unit)
                            release.await()
                        }
                    }
                }
                try {
                    withTimeout(10_000) {
                        entered.awaitAll()
                        SystemCoroutineFileSystem.writeString(path, "unblocked")
                        assertEquals("unblocked", SystemCoroutineFileSystem.readString(path))
                    }
                } finally {
                    release.complete(Unit)
                }
            }
        } finally {
            SystemCoroutineFileSystem.delete(path, mustExist = false)
        }
    }
}
