package io.github.stream29.kodex.utils.testmodeldsl

import de.infix.testBalloon.framework.core.TestSuiteScope
import kotlin.random.Random

internal val defaultTestSeeds: List<Long> = listOf(0L, 1L, -1L, 42L, 101L, 31337L, 20261211L, 0x5eedL)

/**
 * Registers [edgeCases] and one input from [generate] per seed as separate TestBalloon tests.
 * When [seedOverride] is set, only that seed runs. A host with environment access can pass
 * `System.getenv("KODEX_TEST_SEED")?.toLong()` on JVM; browser tests can pass the reported seed directly.
 *
 * [shrink] should yield valid, strictly simpler candidates in preferred order. The runner searches
 * until no candidate still triggers the failure type, or [shrinkLimit] candidate attempts are spent.
 * Inputs, renderers, generators and checks must support repeatable replay; do not mutate input values.
 */
public expect fun <Input> TestSuiteScope.propertySuite(
    name: String,
    edgeCases: Map<String, Input> = emptyMap(),
    seeds: List<Long> = defaultTestSeeds,
    seedOverride: Long? = null,
    shrinkLimit: Int = 256,
    generate: (Random) -> Input,
    shrink: (Input) -> Sequence<Input>,
    render: (Input) -> String = { it.toString() },
    check: suspend (Input) -> Unit,
)

/**
 * Replays action traces on fresh model and SUT instances, checking [invariants] and state
 * equivalence after each action. A failing trace is reduced to a subsequence where removing any one
 * more action no longer reproduces the same kind of divergence (not a global shortest-trace search).
 *
 * Actions must be immutable and defined even in reduced traces; model invalid commands explicitly.
 * [closeSut] runs for each successfully created SUT, even on cancellation. With expensive shared
 * fixtures, share only infrastructure and give each replay its own state or isolated namespace.
 * Use TestBalloon Concurrent only for independent, thread-safe cases without a virtual clock.
 */
public expect fun <Model, Sut, Action, Observation> TestSuiteScope.stateMachineSuite(
    name: String,
    modelFactory: () -> Model,
    sutFactory: suspend () -> Sut,
    actions: (Random) -> List<Action>,
    applyModel: (Model, Action) -> Unit,
    applySut: suspend (Sut, Action) -> Unit,
    observeModel: (Model) -> Observation,
    observeSut: suspend (Sut) -> Observation,
    invariants: List<suspend (Model, Sut) -> Unit> = emptyList(),
    edgeCases: Map<String, List<Action>> = emptyMap(),
    seeds: List<Long> = defaultTestSeeds,
    seedOverride: Long? = null,
    closeSut: suspend (Sut) -> Unit = {},
)
