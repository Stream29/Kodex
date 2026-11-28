package io.github.stream29.kodex.utils.stream.test

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.stream.InMemoryStreamService

val inMemoryStreamServiceContractTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    streamServiceContractTests {
        StreamServiceTestFixture(InMemoryStreamService())
    }
}
