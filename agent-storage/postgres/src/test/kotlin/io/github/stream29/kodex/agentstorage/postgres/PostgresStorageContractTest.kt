package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageContractFixture
import io.github.stream29.kodex.agentstorage.contract.registerAgentStorageContract
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.atomic.AtomicInteger

private class PostgresStorageContractFixture(
    private val database: PostgresDatabase,
    private val agentId: AgentId,
    override val primary: PostgresAgentStorage,
) : StorageContractFixture {
    override suspend fun openHandle(): MutableObservableKodexAgentStorage =
        PostgresAgentStorage.open(database, agentId, dispatcher = Dispatchers.IO)
}

val postgresStorageContractTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val pgDb = testFixture { openPostgresTestDatabase(maxPoolSize = 12) } closeWith { close() }
    val nextAgentId = AtomicInteger(0)
    val factory = testFixture<suspend () -> StorageContractFixture> {
        val db = pgDb().database
        {
            val id = nextAgentId.incrementAndGet()
            db.suspendTransaction(Dispatchers.IO) {
                insertTestAgent(id)
                insertTestSession(id)
            }
            val agentId = AgentId(id)
            val primary = PostgresAgentStorage.open(db, agentId, dispatcher = Dispatchers.IO)
            PostgresStorageContractFixture(db, agentId, primary)
        }
    }
    registerAgentStorageContract(
        fixtureFactory = factory,
        seedOverride = System.getenv("KODEX_TEST_SEED")?.toLong(),
    )
}
