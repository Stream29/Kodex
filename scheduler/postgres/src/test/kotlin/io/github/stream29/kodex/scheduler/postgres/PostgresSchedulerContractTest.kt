package io.github.stream29.kodex.scheduler.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.scheduler.contract.Firing
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.testing.SchedulerContractFixture
import io.github.stream29.kodex.scheduler.testing.SchedulerContractTest
import io.github.stream29.kodex.scheduler.testing.SchedulerEngineContractTest
import io.github.stream29.kodex.scheduler.testing.SchedulerEngineFixture

private class PostgresSchedulerContractTest : SchedulerContractTest() {
    override suspend fun withScheduler(block: suspend SchedulerContractFixture.() -> Unit) =
        withSchedulerTestDatabase { block(this) }
}

private class PostgresSchedulerEngineContractTest : SchedulerEngineContractTest() {
    override suspend fun withSchedulerEngine(
        definitions: List<JobDefinition<String>>,
        prepare: suspend (Firing<String>) -> Unit,
        block: suspend SchedulerEngineFixture.() -> Unit,
    ) = withSchedulerTestDatabase {
        runEngine(configure = {
            definitions.forEach { definition ->
                bind(definition) { firing ->
                    prepare(firing)
                    PgEffect { }
                }
            }
        }) {
            block(this)
        }
    }
}

val postgresSchedulerContractTest by testSuite(compartment = { TestCompartment.RealTime }) {
    PostgresSchedulerContractTest().register(this)
    PostgresSchedulerEngineContractTest().register(this)
}
