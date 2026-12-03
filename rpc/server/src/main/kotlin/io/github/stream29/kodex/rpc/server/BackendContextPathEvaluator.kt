package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentcontext.contract.ContextPathComparison
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluationFailure
import io.github.stream29.kodex.rpc.models.ContextPathQuery
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.files.Path

/** Lexical comparison of backend configuration paths, never a daemon filesystem query. */
internal class BackendContextPathEvaluator(
    private val userHome: Path?,
    private val agentsHome: Path,
    private val kodexHome: Path,
    private val codexHome: Path,
    private val observationBudgetBytes: Long = 8L * 1024 * 1024,
) {
    suspend fun evaluate(query: ContextPathQuery): ContextPathEvaluation {
        val context = currentCoroutineContext()
        var remaining = observationBudgetBytes - 512
        fun charge(value: String) {
            remaining -= 6L * value.length + 2
            if (remaining < 0L) throw ContextPathLimitExceeded()
        }
        return try {
            context.ensureActive()
            val home = userHome?.takeIf { it.isAbsolute }
                ?: return ContextPathEvaluation.Failure(ContextPathEvaluationFailure.EnvironmentUnavailable)
            val roots = listOf(agentsHome, kodexHome, codexHome)
            if (roots.any { !it.isAbsolute }) {
                return ContextPathEvaluation.Failure(ContextPathEvaluationFailure.EnvironmentUnavailable)
            }
            val builtIns = roots.map { it.toString() }.toSet()
            fun compare(spelling: String): ContextPathComparison {
                context.ensureActive()
                remaining -= 128
                charge(spelling)
                val key = spelling.lexicalKey(home)
                if (key != null) charge(key)
                return ContextPathComparison(key, key != null && key in builtIns)
            }
            ContextPathEvaluation.Evaluated(compare(query.candidate), query.originalPaths.map(::compare))
        } catch (_: ContextPathLimitExceeded) {
            ContextPathEvaluation.Failure(ContextPathEvaluationFailure.LimitExceeded)
        }
    }
}

private fun String.lexicalKey(home: Path): String? {
    if (isBlank() || '$' in this || '\u0000' in this) return null
    return try {
        when {
            this == "~" -> home
            startsWith("~/") -> Path(home, substring(2))
            else -> Path(this).takeIf { it.isAbsolute }
        }?.toString()
    } catch (_: IllegalArgumentException) {
        null
    }
}

private class ContextPathLimitExceeded : Exception()
