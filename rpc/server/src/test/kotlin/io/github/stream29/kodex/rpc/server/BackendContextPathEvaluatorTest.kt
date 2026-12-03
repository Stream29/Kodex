package io.github.stream29.kodex.rpc.server

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluationFailure
import io.github.stream29.kodex.rpc.models.ContextPathQuery
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

val backendContextPathEvaluatorTest by testSuite {
    test("compares configured paths lexically without requiring the client launch directory") {
        val evaluator = BackendContextPathEvaluator(
            Path("/absent"), Path("/absent/agents"), Path("/absent/kodex"), Path("/absent/codex"),
        )
        val result = assertIs<ContextPathEvaluation.Evaluated>(
            evaluator.evaluate(ContextPathQuery("~/agents", listOf("/absent/custom", "relative"), "")),
        )
        assertEquals("/absent/agents", result.candidate.lexicalKey)
        assertTrue(result.candidate.matchesBuiltIn)
        assertFalse(result.originalPaths.first().matchesBuiltIn)
        assertEquals(null, result.originalPaths.last().lexicalKey)
    }

    test("rejects observations that exceed the response budget") {
        val evaluator = BackendContextPathEvaluator(
            Path("/absent"), Path("/absent/agents"), Path("/absent/kodex"), Path("/absent/codex"), 640L,
        )
        assertEquals(
            ContextPathEvaluation.Failure(ContextPathEvaluationFailure.LimitExceeded),
            evaluator.evaluate(ContextPathQuery("~/agents", emptyList(), "")),
        )
    }
}
