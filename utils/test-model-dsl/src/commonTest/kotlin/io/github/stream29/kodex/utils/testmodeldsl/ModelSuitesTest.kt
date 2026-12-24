package io.github.stream29.kodex.utils.testmodeldsl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val modelSuitesTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    propertySuite(
        "override runs exactly the requested seed, replacing edges and default seeds",
        edgeCases = mapOf("not selected" to -1),
        seeds = listOf(77L, 99L),
        seedOverride = -723L,
        generate = { it.nextInt(0, Int.MAX_VALUE) },
        shrink = { emptySequence() },
    ) { assertEquals(Random(-723L).nextInt(0, Int.MAX_VALUE), it) }

    test("shrinking preserves the seed and failure type at the boundary") {
        val seed = 7182L
        val generated = Random(seed).nextInt(120, 150)
        val failure = checkProperty(Reproduction.Seed(seed), generated, 256, { sequenceOf(0, it / 2, it - 1) }) {
            require(it != 0)
            assertTrue(it < 7)
        }
        assertNotNull(failure)
        assertEquals(seed, assertIs<Reproduction.Seed>(failure.reproduction).value)
        assertEquals(generated, failure.original)
        assertEquals(7, failure.current)
        assertTrue(!failure.exhausted)
        assertIs<AssertionError>(failure.originalFailure)
        assertIs<AssertionError>(failure.failure)
    }

    test("a cyclic property shrinker reports that the search budget was exhausted") {
        val failure = checkProperty(Reproduction.Edge("cycle"), 1, 3, { sequenceOf(3 - it) }) { assertEquals(0, it) }
        assertNotNull(failure)
        assertTrue(failure.exhausted)
        assertEquals(2, failure.current)
    }

    test("property cancellation does not initiate replay") {
        assertFailsWith<CancellationException> {
            checkProperty(Reproduction.Edge("cancel"), 3, 20, { error("must not shrink cancellation") }) {
                throw CancellationException("cancelled")
            }
        }
    }

    test("a buggy state machine shrinks to Arm and Fire with the first divergence diff") {
        val seed = 903L
        val trace = List(Random(seed).nextInt(2, 6)) { Action.Noise } +
            listOf(Action.Arm, Action.Noise, Action.Fire, Action.Reset)
        suspend fun replay(candidate: List<Action>): Divergence? {
            var model: Oracle? = null
            var opened: Sut? = null
            var closed: Sut? = null
            val divergence = replayTrace(
                trace = candidate,
                modelFactory = { Oracle().also { model = it } },
                sutFactory = { Sut(buggy = true).also { opened = it } },
                applyModel = Oracle::apply,
                applySut = { sut, action -> sut.apply(action) },
                observeModel = { it.total },
                observeSut = { it.total },
                invariants = emptyList(),
                closeSut = {
                    yield()
                    assertTrue(closed == null)
                    closed = it
                },
            )
            assertNotNull(model)
            assertTrue(assertNotNull(opened) === closed)
            return divergence
        }

        val result = assertNotNull(checkTrace(Reproduction.Seed(seed), trace, ::replay))
        assertEquals(seed, assertIs<Reproduction.Seed>(result.reproduction).value)
        assertEquals(trace, result.original)
        assertEquals(trace.indexOf(Action.Fire), result.first.step)
        assertEquals(DivergenceKind.State, result.first.kind)
        assertEquals(listOf(Action.Arm, Action.Fire), result.minimal)
        assertEquals(1, result.failure.step)
        assertEquals(DivergenceKind.State, result.failure.kind)
        assertEquals(1, result.failure.expected)
        assertEquals(2, result.failure.actual)
        for (index in result.minimal.indices) {
            val shorter = result.minimal.filterIndexed { i, _ -> i != index }
            assertTrue(replay(shorter)?.sameKind(result.first) != true)
        }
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
            invariants = listOf({ _, sut -> assertTrue(sut.total >= 0) }, { _, sut -> assertEquals(0, sut.total) }),
            closeSut = {},
        )
        assertNotNull(divergence)
        assertEquals(1, divergence.step)
        assertEquals(DivergenceKind.Invariant, divergence.kind)
        assertEquals(1, divergence.invariantIndex)
        assertIs<AssertionError>(divergence.cause)
    }

    test("a cancelled state-machine replay closes its SUT without shrinking") {
        var closed = false
        assertFailsWith<CancellationException> {
            checkTrace(Reproduction.Edge("cancel"), listOf(Action.Fire)) { candidate ->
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
