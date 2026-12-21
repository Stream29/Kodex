package io.github.stream29.kodex.agentsession

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.SessionCatalogSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

private inline fun <reified T> unusedPort(): T = Proxy.newProxyInstance(
    T::class.java.classLoader, arrayOf(T::class.java),
) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as T

val sessionSummaryOperationsTest by testSuite {
    test("listSessionSummaries checks admission before querying repository.listSessionSummaries and never calls listEntries") {
        val events = mutableListOf<String>()
        val activeOnly = listOf(
            SessionCatalogSummary(
                rootAgentId = AgentId(1),
                name = "Active",
                lifecycle = SessionLifecycle.Active,
                hasError = false,
                running = true,
                createdAt = Instant.fromEpochSeconds(10),
                updatedAt = Instant.fromEpochSeconds(20),
            ),
        )
        val withArchived = activeOnly + SessionCatalogSummary(
            rootAgentId = AgentId(2),
            name = null,
            lifecycle = SessionLifecycle.Archived(Instant.fromEpochSeconds(30)),
            hasError = true,
            running = false,
            createdAt = null,
            updatedAt = null,
        )
        // Deliberately do not override listEntries(): unusedPort fails if full entries are queried.
        val repository = object : SessionApplicationService by unusedPort<SessionApplicationService>() {
            override suspend fun listSessionSummaries(includeArchived: Boolean): List<SessionCatalogSummary> {
                events += "summaries:$includeArchived"
                return if (includeArchived) withArchived else activeOnly
            }
        }
        val operations = SessionOperations(
            repository = repository,
            invocations = InvocationVerifierPort { _, _ -> error("listSessionSummaries does not verify invocations") },
            checkAdmission = { events += "admission" },
        )

        assertEquals(activeOnly, operations.listSessionSummaries(includeArchived = false))
        assertEquals(withArchived, operations.listSessionSummaries(includeArchived = true))
        assertEquals(
            listOf("admission", "summaries:false", "admission", "summaries:true"),
            events,
        )

        val blocked = SessionOperations(
            repository = unusedPort(),
            invocations = InvocationVerifierPort { _, _ -> error("blocked before repository") },
            checkAdmission = { throw IllegalStateException("admission rejected") },
        )
        val failure = assertFailsWith<IllegalStateException> {
            blocked.listSessionSummaries(includeArchived = false)
        }
        assertEquals("admission rejected", failure.message)
    }

    test("SessionCatalogSummary allows null or non-blank names and rejects blank strings") {
        val unnamed = SessionCatalogSummary(
            rootAgentId = AgentId(1),
            name = null,
            lifecycle = SessionLifecycle.Active,
            hasError = false,
            running = false,
            createdAt = null,
            updatedAt = null,
        )
        assertEquals(null, unnamed.name)

        val named = unnamed.copy(name = "Build Kodex")
        assertEquals("Build Kodex", named.name)

        for (blank in listOf("", " ", "   ", "\t\n")) {
            assertFailsWith<IllegalArgumentException> {
                unnamed.copy(name = blank)
            }
        }
    }
}
