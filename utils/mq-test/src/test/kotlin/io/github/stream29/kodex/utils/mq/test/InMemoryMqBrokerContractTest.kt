package io.github.stream29.kodex.utils.mq.test

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker

val inMemoryMqBrokerContractTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    mqBrokerContractTests {
        MqBrokerTestFixture(broker = InMemoryMqBroker())
    }
}
