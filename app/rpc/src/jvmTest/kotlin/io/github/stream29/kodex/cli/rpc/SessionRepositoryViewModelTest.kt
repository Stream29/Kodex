package io.github.stream29.kodex.cli.rpc

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import kotlin.test.*

val sessionRepositoryViewModelTest by testSuite {
    test("catalog snapshots lifecycle, dates and active state without creating tabs") {
        frontend {
            val index = services.global.spawnFixtureSession(home.toString())
            val before = services.global.getSessionCatalog(false).single()
            assertEquals("Session $index", before.name)
            assertNotNull(before.createdAt)
            assertNotNull(before.updatedAt)
            assertEquals(SessionLifecycle.Active, before.lifecycle)
            services.global.archiveSession(index)
            assertTrue(services.global.getSessionCatalog(false).isEmpty())
            assertTrue(services.global.getSessionCatalog(true).single().lifecycle.isArchived)
            assertFalse(before.lifecycle.isArchived)
            services.global.unarchiveSession(index)
            assertEquals(SessionLifecycle.Active, services.global.getSessionCatalog(false).single().lifecycle)
            val otherIndex = services.global.spawnFixtureSession(home.toString())
            assertEquals(2, services.global.getSessionCatalog(false).size)
            assertTrue(services.global.deleteSession(otherIndex))
            assertEquals(listOf(index), services.global.getSessionCatalog(true).map { it.rootAgentId })
        }
    }
}
