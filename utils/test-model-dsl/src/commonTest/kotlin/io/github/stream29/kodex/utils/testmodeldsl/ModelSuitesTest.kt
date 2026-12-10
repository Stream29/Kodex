package io.github.stream29.kodex.utils.testmodeldsl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestFixture
import de.infix.testBalloon.framework.core.TestSuiteScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

val modelSuitesTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    propertySuite(
        "registers edges and generated cases",
        edgeCases = mapOf("zero" to 0, "largest" to Int.MAX_VALUE),
        seeds = listOf(0L, 42L, -1L),
        generate = { it.nextInt(1, 128) },
        shrink = { sequenceOf(0) },
    ) { assertTrue(it >= 0) }

    propertySuite(
        "override runs exactly the requested seed, replacing edges and default seeds",
        edgeCases = mapOf("not selected" to -1),
        seeds = listOf(77L, 99L),
        seedOverride = -723L,
        generate = { it.nextInt(0, Int.MAX_VALUE) },
        shrink = { emptySequence() },
    ) { assertEquals(Random(-723L).nextInt(0, Int.MAX_VALUE), it) }

    test("a buggy property shrinks to the boundary and prints the reproduction seed") {
        val seed = 7182L
        val generated = Random(seed).nextInt(120, 150)
        val failure = assertFailsWith<AssertionError> {
            checkProperty("KODEX_TEST_SEED=$seed", generated, 256, { sequenceOf(0, it / 2, it - 1) }, Int::toString) {
                // A buggy threshold wrongly rejects every input from 7 upward.
                assertTrue(it < 7, "unexpected rejection")
            }
        }
        val report = failure.message.orEmpty()
        assertTrue("KODEX_TEST_SEED=$seed" in report, report)
        assertTrue("Original input: $generated" in report, report)
        assertTrue("Minimal shrunk counterexample: 7\n" in report, report)
        assertIs<AssertionError>(failure.cause)
    }

    test("a cyclic property shrinker reports that the search budget was exhausted") {
        val error = assertFailsWith<AssertionError> {
            checkProperty("edge case: cycle", 1, 3, { sequenceOf(3 - it) }, Int::toString) { assertEquals(0, it) }
        }
        assertTrue("shrink limit reached" in error.message.orEmpty())
    }

    test("property cancellation does not initiate replay") {
        assertFailsWith<CancellationException> {
            checkProperty("edge case: cancel", 3, 20, { error("must not shrink cancellation") }, Int::toString) {
                throw CancellationException("cancelled")
            }
        }
    }

    test("a buggy state machine shrinks to Arm and Fire with the first divergence diff") {
        val seed = 903L
        val trace = List(Random(seed).nextInt(2, 6)) { Action.Noise } +
            listOf(Action.Arm, Action.Noise, Action.Fire, Action.Reset)
        var opens = 0
        var closes = 0
        val failure = assertFailsWith<AssertionError> {
            checkTrace("KODEX_TEST_SEED=$seed", trace) { candidate ->
                replayTrace(
                    trace = candidate,
                    modelFactory = ::Oracle,
                    sutFactory = { Sut(buggy = true).also { opens++ } },
                    applyModel = Oracle::apply,
                    applySut = { sut, action -> sut.apply(action) },
                    observeModel = { it.total },
                    observeSut = { it.total },
                    invariants = emptyList(),
                    closeSut = {
                        yield()
                        closes++
                    },
                )
            }
        }
        val report = failure.message.orEmpty()
        assertTrue("KODEX_TEST_SEED=$seed" in report, report)
        assertTrue("Original action trace: $trace\n" in report, report)
        assertTrue("Minimal failing action trace: [Arm, Fire]\n" in report, report)
        assertTrue("First divergent step in original trace: ${trace.indexOf(Action.Fire) + 1} (Fire)" in report, report)
        assertTrue("First divergent step in minimal trace: 2 (Fire) [observable state]\nexpected: 1\nactual:   2" in report, report)
        assertTrue(opens > 1)
        assertEquals(opens, closes)
    }

    test("a failed invariant is detected even when model and SUT observations agree") {
        val divergence = replayTrace(
            trace = listOf(Action.Arm, Action.Fire),
            modelFactory = ::Oracle,
            sutFactory = { Sut() },
            applyModel = Oracle::apply,
            applySut = { sut, action -> sut.apply(action) },
            observeModel = { it.total },
            observeSut = { it.total },
            invariants = listOf({ _, sut -> assertEquals(0, sut.total, "expected zero") }),
            closeSut = {},
        )
        assertEquals(1, divergence?.step)
        assertEquals("invariant 1", divergence?.check)
        assertTrue("expected zero" in divergence!!.diff)
    }

    test("a cancelled state-machine replay closes its SUT without shrinking") {
        var closed = false
        assertFailsWith<CancellationException> {
            checkTrace("edge case: cancel", listOf(Action.Fire)) { candidate ->
                replayTrace(
                    trace = candidate,
                    modelFactory = ::Oracle,
                    sutFactory = { Sut() },
                    applyModel = Oracle::apply,
                    applySut = { _, _ -> throw CancellationException("cancelled") },
                    observeModel = { it.total },
                    observeSut = { it.total },
                    invariants = emptyList(),
                    closeSut = {
                        yield()
                        closed = true
                    },
                )
            }
        }
        assertTrue(closed)
    }

    registerCounterContract(testFixture { { Sut() } })
}

private fun TestSuiteScope.registerCounterContract(sutFixture: TestFixture<() -> Sut>) {
    stateMachineSuite(
        name = "shared counter contract",
        modelFactory = ::Oracle,
        sutFactory = { sutFixture().invoke() },
        actions = { random -> List(24) { Action.entries.random(random) } },
        applyModel = Oracle::apply,
        applySut = { sut, action -> sut.apply(action) },
        observeModel = { it.total },
        observeSut = { it.total },
        invariants = listOf({ _, sut -> assertTrue(sut.total >= 0) }),
        edgeCases = mapOf("empty trace" to emptyList(), "arm fire reset" to listOf(Action.Arm, Action.Fire, Action.Reset)),
        seeds = listOf(13L, 31L),
    )
}

private enum class Action { Noise, Arm, Fire, Reset }

private class Oracle {
    private val history = mutableListOf<Action>()
    val total: Int
        get() {
            val sinceReset = history.drop(history.indexOfLast { it == Action.Reset } + 1)
            val armedAt = sinceReset.indexOf(Action.Arm)
            return if (armedAt < 0) 0 else sinceReset.drop(armedAt + 1).count { it == Action.Fire }
        }

    fun apply(action: Action) {
        history += action
    }
}

private class Sut(private val buggy: Boolean = false) {
    private var armed = false
    var total: Int = 0
        private set

    fun apply(action: Action) {
        when (action) {
            Action.Noise -> Unit
            Action.Arm -> armed = true
            Action.Fire -> if (armed) total += if (buggy) 2 else 1
            Action.Reset -> {
                total = 0
                armed = false
            }
        }
    }
}
