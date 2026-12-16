package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventErrorCode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventException
import io.github.stream29.kodex.app.cloudbackend.cli.core.*
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.waitRequest
import io.github.stream29.kodex.backend.http.CliStreamFrame
import kotlinx.coroutines.flow.toList
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs

val awaitEventLintRegressionTest by testSuite {
    test("legacy event selectors give a migration example before dispatch") {
        val engine = CliEngine(CliHandlers())
        for (options in listOf(listOf("--json", "{}"), listOf("--stdin"))) {
            val result = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("event", "await") + options, "{}")))
            assertEquals(2, result.exitCode)
            assertContains(result.body, "--event")
            assertContains(result.body, "expected_cache_nonce")
            assertContains(result.body, "--timeout")
        }
    }
    test("every registration and cursor rejection returns a precise stderr line and exit 1 atomically") {
        for (code in DynamicEventErrorCode.entries) {
            val result = assertIs<CliResult.Stream>(waitRequest { throw DynamicEventException(code, "private diagnostic") })
            assertEquals(CliStreamFrame.TerminalResult("", "${code.wireCode}\n", 1), result.frames.toList().single())
        }
    }
}
