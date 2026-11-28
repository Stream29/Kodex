package io.github.stream29.kodex.utils.stream.test

import de.infix.testBalloon.framework.core.TestSuiteScope
import io.github.stream29.kodex.utils.stream.StreamService

/**
 * A fresh [StreamService] instance and its cleanup callback for one contract test.
 */
public data class StreamServiceTestFixture(
    public val service: StreamService,
    public val close: suspend () -> Unit = {},
)

/**
 * Registers the shared [StreamService] contract tests in the receiving TestBalloon suite.
 *
 * Each test invokes [createFixture] to obtain an isolated [StreamService] and invokes
 * [StreamServiceTestFixture.close] in a `finally` block after the test finishes.
 */
public expect fun TestSuiteScope.streamServiceContractTests(
    createFixture: suspend () -> StreamServiceTestFixture,
)
