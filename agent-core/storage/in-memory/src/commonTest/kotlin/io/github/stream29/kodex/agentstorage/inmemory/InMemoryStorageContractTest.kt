package io.github.stream29.kodex.agentstorage.inmemory

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageContractFixture
import io.github.stream29.kodex.agentstorage.contract.registerAgentStorageContract

private class InMemoryStorageContractFixture : StorageContractFixture {
    override val primary: InMemoryKodexAgentStorage = InMemoryKodexAgentStorage.empty()

    override suspend fun openHandle(): MutableObservableKodexAgentStorage =
        primary.withAccess(requireAccess = {})
}

val inMemoryStorageContractTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    val factory = testFixture<suspend () -> StorageContractFixture> {
        { InMemoryStorageContractFixture() }
    }
    registerAgentStorageContract(factory)
}
