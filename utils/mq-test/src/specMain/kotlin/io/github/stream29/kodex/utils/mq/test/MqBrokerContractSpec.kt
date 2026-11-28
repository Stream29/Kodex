package io.github.stream29.kodex.utils.mq.test

import de.infix.testBalloon.framework.core.TestSuiteScope
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A provisioned [MqBroker] instance together with its isolation prefix and cleanup hook for one contract test. */
public data class MqBrokerTestFixture(
    public val broker: MqBroker,
    public val namePrefix: String = "",
    public val close: suspend () -> Unit = {},
)

/**
 * Registers the shared [MqBroker] contract test suite against a broker provisioned by [createFixture].
 *
 * Each test calls [createFixture] once and always invokes [MqBrokerTestFixture.close] in a `finally`
 * block. Implementations backed by a real network broker should isolate resources per test (for
 * example via a unique [MqBrokerTestFixture.namePrefix] or vhost).
 */
public expect fun TestSuiteScope.mqBrokerContractTests(
    awaitTimeout: Duration = 10.seconds,
    createFixture: suspend () -> MqBrokerTestFixture,
)
