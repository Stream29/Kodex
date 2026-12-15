package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResponsesRequestDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TokenCountDiagnostics
import io.github.stream29.kodex.openai.ResponsesAttemptDiagnostics
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant

val responsesObservationSqlTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Responses example compares stored requests by provider, agent and start window without inferring old attempts") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            val stores = (12..14).associateWith { id ->
                db.transaction {
                    insertTestAgent(id)
                    insertTestSession(id)
                }
                PostgresAgentStorage.open(db, AgentId(id))
            }
            // Save after the example's window: attribution uses request start, not commit time.
            suspend fun write(agent: Int, commit: AgentCommit): Int {
                val store = stores.getValue(agent)
                val (revert, turn) = store.currentMainTrackFrontier()
                return store.commitIfAt(revert, turn, null, listOf(commit), Instant.parse("2026-12-15T18:06:00Z"))
            }

            val legacy = LlmRequestMeta.Response(
                totalTokens = 40, elapsedNanoseconds = 80, outputTokens = 8, ttftNanoseconds = 60,
                diagnostics = TokenCountDiagnostics(requestId = "upstream-only"),
            )
            val legacyIndex = write(12, legacy)
            val success = ResponsesRequestDiagnostics(
                "recovered", "test-provider", "2026-12-15T18:00:00Z", 150, "Success",
                listOf(
                    ResponsesAttemptDiagnostics(
                        0, "ws_v2", "Fallback", "ResponseHeaders", "http_426", httpStatus = 426,
                        handshakeNs = 18, durationNs = 20,
                    ),
                    ResponsesAttemptDiagnostics(
                        25, "http_sse", "Success", "Termination", requestMode = "full",
                        requestRawBytes = 512, requestEncodedBytes = 160, providerInFlight = 3,
                        submitNs = 10, firstInboundNs = 30, firstProgressNs = 70, responseEndNs = 110,
                        durationNs = 115, consumeCount = 4, consumeMaxNs = 6, consumeTotalNs = 9,
                    ),
                ),
            )
            val failure = ResponsesRequestDiagnostics(
                "peer", "test-provider", "2026-12-15T18:00:00Z", 90, "Failure",
                listOf(
                    ResponsesAttemptDiagnostics(
                        0, "ws_v2", "TransportError", "FirstValidEvent", "Timeout",
                        connectionGeneration = 7, connectionReused = true, requestMode = "incremental",
                        requestRawBytes = 64, requestFullRawBytes = 512, providerInFlight = 2,
                        submitNs = 5, enqueueNs = 7, durationNs = 88,
                    ),
                ),
            )
            fun observation(request: ResponsesRequestDiagnostics) =
                StableResponsesObservation(TokenCountDiagnostics(responses = request))

            write(13, observation(failure))
            write(12, legacy.copy(diagnostics = TokenCountDiagnostics(requestId = "upstream", responses = success)))
            write(12, observation(failure.copy(logicalRequestId = "other-provider", providerId = "other")))
            write(14, observation(failure.copy(logicalRequestId = "other-agent")))
            write(12, observation(failure.copy(logicalRequestId = "before", startedAt = "2026-12-15T17:59:59Z")))
            write(13, observation(failure.copy(logicalRequestId = "end", startedAt = "2026-12-15T18:05:00Z")))

            val engine = PostgresAgentSql(db)
            val example = engine.schema().examples.single { it.title.startsWith("Responses attempts") }
            val result = engine.query(example.sql)
            assertNull(result.error)
            assertEquals(false, result.truncated)
            val columns = assertNotNull(result.columns)
            val rows = assertNotNull(result.rows).map { columns.zip(it).toMap() }
            fun assertColumn(name: String, vararg expected: String?) {
                val actual = rows.map { row ->
                    val cell = row.getValue(name)
                    // SQL integers use a typed envelope; JSON path text and null are primitives.
                    if (cell is JsonObject) cell.getValue("value").jsonPrimitive.content else cell.jsonPrimitive.contentOrNull
                }
                assertEquals(expected.toList(), actual, name)
            }
            assertColumn("agent_id", "12", "12", "13")
            assertColumn("request_id", "recovered", "recovered", "peer")
            assertColumn("attempt", "1", "2", "1")
            assertColumn("request_outcome", "Success", "Success", "Failure")
            assertColumn("request_ns", "150", "150", "90")
            assertColumn("transport", "ws_v2", "http_sse", "ws_v2")
            assertColumn("outcome", "Fallback", "Success", "TransportError")
            assertColumn("reason", "http_426", null, "Timeout")
            assertColumn("handshake_ns", "18", null, null)
            assertColumn("reused", null, null, "true")
            assertColumn("mode", null, "full", "incremental")
            assertColumn("raw_bytes", null, "512", "64")
            assertColumn("encoded_bytes", null, "160", null)
            assertColumn("in_flight", null, "3", "2")
            assertColumn("enqueue_ns", null, null, "7")
            assertColumn("wait_ns", null, "60", null)
            assertColumn("consume_max_ns", null, "6", null)

            val old = engine.query(
                """
                SELECT payload_json::json#>>'{diagnostics,request_id}', payload_json::json#>>'{diagnostics,responses}'
                FROM agent_commits
                WHERE agent_id = 12 AND commit_index = $legacyIndex AND type = 'llm_request_meta_response'
                """.trimIndent(),
            )
            assertNull(old.error)
            assertEquals(listOf(listOf(JsonPrimitive("upstream-only"), JsonNull)), old.rows)
        }
    }
}
