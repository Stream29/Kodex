package io.github.stream29.kodex.utils.testmodeldsl

import de.infix.testBalloon.framework.core.TestSuiteScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.random.Random

public actual fun <Model, Sut, Action, Observation> TestSuiteScope.stateMachineSuite(
    name: String,
    modelFactory: () -> Model,
    sutFactory: suspend () -> Sut,
    actions: (Random) -> List<Action>,
    applyModel: (Model, Action) -> Unit,
    applySut: suspend (Sut, Action) -> Unit,
    observeModel: (Model) -> Observation,
    observeSut: suspend (Sut) -> Observation,
    invariants: List<suspend (Model, Sut) -> Unit>,
    edgeCases: Map<String, List<Action>>,
    seeds: List<Long>,
    seedOverride: Long?,
    closeSut: suspend (Sut) -> Unit,
) {
    registerCases(name, edgeCases, seeds, seedOverride, actions) { reproduction, original ->
        checkTrace(reproduction, original) { trace ->
            replayTrace(trace, modelFactory, sutFactory, applyModel, applySut, observeModel, observeSut, invariants, closeSut)
        }?.fail()
    }
}

internal enum class DivergenceKind { Action, Observation, State, Invariant }

internal data class Divergence(
    val step: Int,
    val kind: DivergenceKind,
    val expected: Any?,
    val actual: Any? = null,
    val cause: Throwable? = null,
    val invariantIndex: Int? = null,
) {
    val check: String get() = when (kind) {
        DivergenceKind.Action -> "SUT action"
        DivergenceKind.Observation -> "SUT observation"
        DivergenceKind.State -> "observable state"
        DivergenceKind.Invariant -> "invariant ${requireNotNull(invariantIndex) + 1}"
    }

    val diff: String = when (kind) {
        DivergenceKind.Action, DivergenceKind.Observation -> "expected: $expected\nactual: threw $cause"
        DivergenceKind.State -> "expected: $expected\nactual:   $actual"
        DivergenceKind.Invariant -> "expected: $expected\nactual:   $actual\n$cause"
    }

    fun sameKind(other: Divergence): Boolean =
        kind == other.kind && invariantIndex == other.invariantIndex && cause?.let { it::class } == other.cause?.let { it::class }
}

internal suspend fun <Model, Sut, Action, Observation> replayTrace(
    trace: List<Action>,
    modelFactory: () -> Model,
    sutFactory: suspend () -> Sut,
    applyModel: (Model, Action) -> Unit,
    applySut: suspend (Sut, Action) -> Unit,
    observeModel: (Model) -> Observation,
    observeSut: suspend (Sut) -> Observation,
    invariants: List<suspend (Model, Sut) -> Unit>,
    closeSut: suspend (Sut) -> Unit,
): Divergence? {
    val model = modelFactory()
    val sut = sutFactory()
    var primary: Throwable? = null
    var divergence: Divergence? = null
    try {
        for ((step, action) in trace.withIndex()) {
            applyModel(model, action)
            val expected = observeModel(model)
            captureFailure { applySut(sut, action) }?.let {
                return Divergence(step, DivergenceKind.Action, expected, cause = it).also { divergence = it }
            }
            var actual: Observation? = null
            captureFailure { actual = observeSut(sut) }?.let {
                return Divergence(step, DivergenceKind.Observation, expected, cause = it).also { divergence = it }
            }
            if (expected != actual) {
                return Divergence(step, DivergenceKind.State, expected, actual).also { divergence = it }
            }
            for ((index, invariant) in invariants.withIndex()) {
                captureFailure { invariant(model, sut) }?.let {
                    return Divergence(step, DivergenceKind.Invariant, expected, actual, it, index)
                        .also { divergence = it }
                }
            }
        }
        return null
    } catch (error: Throwable) {
        primary = error
        throw error
    } finally {
        try {
            withContext(NonCancellable) { closeSut(sut) }
        } catch (error: Throwable) {
            if (primary != null) {
                primary.addSuppressed(error)
            } else {
                divergence?.let { error.addSuppressed(AssertionError("${it.check} at step ${it.step + 1}\n${it.diff}", it.cause)) }
                throw error // A failed cleanup makes subsequent replays unreliable.
            }
        }
    }
}

internal suspend fun <Action> checkTrace(
    reproduction: Reproduction,
    original: List<Action>,
    replay: suspend (List<Action>) -> Divergence?,
): TraceFailure<Action>? {
    val first = replay(original) ?: return null
    var minimal = original.take(first.step + 1)
    var failure = first
    var partitions = 2
    while (minimal.isNotEmpty()) {
        val chunkSize = 1 + (minimal.size - 1) / partitions
        var reduced = false
        for (start in minimal.indices step chunkSize) {
            val end = start + minOf(chunkSize, minimal.size - start)
            val candidate = minimal.take(start) + minimal.drop(end)
            val result = replay(candidate)
            if (result != null && result.sameKind(first)) {
                minimal = candidate.take(result.step + 1)
                failure = result
                partitions = maxOf(2, partitions - 1)
                reduced = true
                break
            }
        }
        if (!reduced) {
            if (chunkSize == 1) break
            partitions += minOf(partitions, minimal.size - partitions)
        }
    }
    return TraceFailure(reproduction, original, minimal, first, failure)
}

internal class TraceFailure<Action>(
    val reproduction: Reproduction,
    val original: List<Action>,
    val minimal: List<Action>,
    val first: Divergence,
    val failure: Divergence,
) {
    fun fail(): Nothing = throw AssertionError(
        buildString {
            appendLine("State machine failed ($reproduction)")
            appendLine("Original action trace: $original")
            appendLine("Minimal failing action trace: $minimal")
            appendLine("First divergent step in original trace: ${first.step + 1} (${original[first.step]}) [${first.check}]")
            appendLine(first.diff)
            appendLine("First divergent step in minimal trace: ${failure.step + 1} (${minimal[failure.step]}) [${failure.check}]")
            append(failure.diff)
        },
        first.cause,
    )
}
