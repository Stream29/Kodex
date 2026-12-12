package io.github.stream29.kodex.cli.rpc

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.*

val sessionRepositoryViewModelTest by testSuite {
    test("catalog snapshots archive flags dates and active state without creating tabs") {
        frontend {
            val index = services.global.spawnFixtureSession(home.toString())
            val before = services.global.getSessionCatalog(false).single()
            assertEquals("Session $index", before.name)
            assertNotNull(before.createdAt)
            assertNotNull(before.updatedAt)
            services.agent.completeAgent(index, io.github.stream29.kodex.rpc.contract.http.BusinessRequests.CompleteAgent())
            assertTrue(services.global.getSessionCatalog(false).isEmpty())
            assertTrue(services.global.getSessionCatalog(true).single().archived)
            assertFalse(before.archived)
            services.agent.reopenAgent(index)
            assertFalse(services.global.getSessionCatalog(false).single().archived)
            val otherIndex = services.global.spawnFixtureSession(home.toString())
            assertEquals(2, services.global.getSessionCatalog(false).size)
            assertTrue(services.global.deleteSession(otherIndex))
            assertEquals(listOf(index), services.global.getSessionCatalog(true).map { it.rootAgentId })
        }
    }
}
