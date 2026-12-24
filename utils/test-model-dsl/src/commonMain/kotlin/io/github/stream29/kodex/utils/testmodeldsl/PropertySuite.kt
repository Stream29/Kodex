package io.github.stream29.kodex.utils.testmodeldsl

import de.infix.testBalloon.framework.core.TestSuiteScope
import kotlinx.coroutines.CancellationException
import kotlin.random.Random

public actual fun <Input> TestSuiteScope.propertySuite(
    name: String,
    edgeCases: Map<String, Input>,
    seeds: List<Long>,
    seedOverride: Long?,
    shrinkLimit: Int,
    generate: (Random) -> Input,
    shrink: (Input) -> Sequence<Input>,
    render: (Input) -> String,
    check: suspend (Input) -> Unit,
) {
    require(shrinkLimit > 0) { "shrinkLimit must be positive" }
    registerCases(name, edgeCases, seeds, seedOverride, generate) { reproduction, input ->
        checkProperty(reproduction, input, shrinkLimit, shrink, check)?.fail(render)
    }
}

internal sealed interface Reproduction {
    data class Seed(val value: Long) : Reproduction {
        override fun toString() = "KODEX_TEST_SEED=$value"
    }
    data class Edge(val label: String) : Reproduction {
        override fun toString() = "edge case: $label"
    }
}

internal fun <Input> TestSuiteScope.registerCases(
    name: String,
    edgeCases: Map<String, Input>,
    seeds: List<Long>,
    seedOverride: Long?,
    generate: (Random) -> Input,
    run: suspend (Reproduction, Input) -> Unit,
) {
    val selectedSeeds = seedOverride?.let { listOf(it) } ?: seeds.distinct()
    require(edgeCases.isNotEmpty() || selectedSeeds.isNotEmpty()) { "$name has no cases" }
    testSuite(name) {
        if (seedOverride == null) {
            for ((label, input) in edgeCases) {
                test("edge $label") { run(Reproduction.Edge(label), input) }
            }
        }
        for (seed in selectedSeeds) {
            test("seed $seed") { run(Reproduction.Seed(seed), generate(Random(seed))) }
        }
    }
}

internal suspend fun <Input> checkProperty(
    reproduction: Reproduction,
    original: Input,
    shrinkLimit: Int,
    shrink: (Input) -> Sequence<Input>,
    check: suspend (Input) -> Unit,
): PropertyFailure<Input>? {
    val originalFailure = captureFailure { check(original) } ?: return null
    var current = original
    var failure = originalFailure
    var remaining = shrinkLimit
    var exhausted = false
    search@ while (true) {
        for (candidate in shrink(current)) {
            if (remaining == 0) {
                exhausted = true
                break@search
            }
            remaining--
            if (candidate == current) continue
            val candidateFailure = captureFailure { check(candidate) }
            if (candidateFailure != null && candidateFailure::class == originalFailure::class) {
                current = candidate
                failure = candidateFailure
                continue@search
            }
        }
        break
    }
    return PropertyFailure(reproduction, original, current, exhausted, originalFailure, failure)
}

internal class PropertyFailure<Input>(
    val reproduction: Reproduction,
    val original: Input,
    val current: Input,
    val exhausted: Boolean,
    val originalFailure: Throwable,
    val failure: Throwable,
) {
    fun fail(render: (Input) -> String): Nothing = throw AssertionError(
        buildString {
            appendLine("Property failed ($reproduction)")
            appendLine("Original input: ${render(original)}")
            val label = if (exhausted) "Best shrunk counterexample (shrink limit reached)" else "Minimal shrunk counterexample"
            appendLine("$label: ${render(current)}")
            append("Failure: $failure")
        },
        originalFailure,
    )
}

internal suspend inline fun captureFailure(block: () -> Unit): Throwable? =
    try {
        block()
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: AssertionError) {
        error
    } catch (error: Exception) {
        error
    }
