package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.openai.OpenAiModelId
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ResultRow
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Instant

private fun summaryResultRow(
    rootAgentId: Int,
    name: String?,
    sessionType: String,
    archivedAt: Instant? = null,
    createdAt: Instant? = null,
    updatedAt: Instant? = null,
): ResultRow = ResultRow.createAndFillValues(
    mapOf<Expression<*>, Any?>(
        SessionCatalogViewTable.rootAgentId to rootAgentId,
        SessionCatalogViewTable.name to name,
        SessionCatalogViewTable.sessionType to sessionType,
        SessionCatalogViewTable.archivedAt to archivedAt,
        SessionCatalogViewTable.createdAt to createdAt,
        SessionCatalogViewTable.updatedAt to updatedAt,
    ),
)

internal val postgresSessionSummaryRowTest by testSuite {
    test("sessionCatalogSummaryColumns contains only the 6 summary columns and excludes execution binding and frontier columns") {
        assertEquals(
            listOf(
                SessionCatalogViewTable.rootAgentId,
                SessionCatalogViewTable.name,
                SessionCatalogViewTable.sessionType,
                SessionCatalogViewTable.archivedAt,
                SessionCatalogViewTable.createdAt,
                SessionCatalogViewTable.updatedAt,
            ),
            sessionCatalogSummaryColumns,
        )
        assertFalse(SessionCatalogViewTable.cwdEnvironment in sessionCatalogSummaryColumns)
        assertFalse(SessionCatalogViewTable.cwdPath in sessionCatalogSummaryColumns)
        assertFalse(SessionCatalogViewTable.providerConfig in sessionCatalogSummaryColumns)
        assertFalse(SessionCatalogViewTable.frontierIsError in sessionCatalogSummaryColumns)
    }

    test("toPostgresSessionSummaryRow reads only the 6 summary columns and preserves name normalization and lifecycle validation") {
        val created = Instant.fromEpochSeconds(100)
        val updated = Instant.fromEpochSeconds(200)
        val archivedAt = Instant.fromEpochSeconds(300)

        val blankNameActive = summaryResultRow(
            rootAgentId = 11,
            name = "   \t  ",
            sessionType = PostgresSessionType.Active.wireName,
            createdAt = created,
            updatedAt = updated,
        )
        assertEquals(
            PostgresSessionSummaryRow(
                rootAgentId = AgentId(11),
                name = null,
                lifecycle = SessionLifecycle.Active,
                createdAt = created,
                updatedAt = updated,
            ),
            blankNameActive.toPostgresSessionSummaryRow(),
        )
        assertFailsWith<IllegalStateException> {
            blankNameActive.toPostgresSessionCatalogRow()
        }

        val emptyNameActive = summaryResultRow(
            rootAgentId = 12,
            name = "",
            sessionType = PostgresSessionType.Active.wireName,
        )
        assertEquals(
            PostgresSessionSummaryRow(
                rootAgentId = AgentId(12),
                name = null,
                lifecycle = SessionLifecycle.Active,
                createdAt = null,
                updatedAt = null,
            ),
            emptyNameActive.toPostgresSessionSummaryRow(),
        )

        val scheduled = summaryResultRow(
            rootAgentId = 13,
            name = "Nightly Digest",
            sessionType = PostgresSessionType.Scheduled.wireName,
            createdAt = created,
            updatedAt = updated,
        )
        assertEquals(
            PostgresSessionSummaryRow(
                rootAgentId = AgentId(13),
                name = "Nightly Digest",
                lifecycle = SessionLifecycle.Scheduled,
                createdAt = created,
                updatedAt = updated,
            ),
            scheduled.toPostgresSessionSummaryRow(),
        )

        val archived = summaryResultRow(
            rootAgentId = 14,
            name = "Archived Work",
            sessionType = PostgresSessionType.Archived.wireName,
            archivedAt = archivedAt,
            createdAt = created,
            updatedAt = updated,
        )
        assertEquals(
            PostgresSessionSummaryRow(
                rootAgentId = AgentId(14),
                name = "Archived Work",
                lifecycle = SessionLifecycle.Archived(archivedAt),
                createdAt = created,
                updatedAt = updated,
            ),
            archived.toPostgresSessionSummaryRow(),
        )

        assertFailsWith<IllegalStateException> {
            summaryResultRow(
                rootAgentId = 15,
                name = "Broken Archived",
                sessionType = PostgresSessionType.Archived.wireName,
                archivedAt = null,
            ).toPostgresSessionSummaryRow()
        }

        assertFailsWith<IllegalStateException> {
            summaryResultRow(
                rootAgentId = 16,
                name = "Child",
                sessionType = PostgresSessionType.Subagent.wireName,
            ).toPostgresSessionSummaryRow()
        }
    }

    test("toPostgresSessionCatalogRow reuses summary decoding alongside cwd and providerConfig") {
        val created = Instant.fromEpochSeconds(400)
        val updated = Instant.fromEpochSeconds(500)
        val archivedAt = Instant.fromEpochSeconds(600)
        val providerConfig = AgentProviderConfig.Responses("openai", OpenAiModelId("gpt-5"))
        val fullRow = ResultRow.createAndFillValues(
            mapOf<Expression<*>, Any?>(
                SessionCatalogViewTable.rootAgentId to 21,
                SessionCatalogViewTable.cwdEnvironment to "env-mac",
                SessionCatalogViewTable.cwdPath to "/workspace/kodex",
                SessionCatalogViewTable.providerConfig to """{"type":"responses","providerId":"openai","model":"gpt-5"}""",
                SessionCatalogViewTable.name to "  ",
                SessionCatalogViewTable.sessionType to PostgresSessionType.Archived.wireName,
                SessionCatalogViewTable.archivedAt to archivedAt,
                SessionCatalogViewTable.createdAt to created,
                SessionCatalogViewTable.updatedAt to updated,
            ),
        )
        val summary = fullRow.toPostgresSessionSummaryRow()
        assertEquals(
            PostgresSessionCatalogRow(
                rootAgentId = summary.rootAgentId,
                cwd = AgentCwd("env-mac", "/workspace/kodex"),
                providerConfig = providerConfig,
                name = summary.name,
                lifecycle = summary.lifecycle,
                createdAt = summary.createdAt,
                updatedAt = summary.updatedAt,
            ),
            fullRow.toPostgresSessionCatalogRow(),
        )
    }
}
