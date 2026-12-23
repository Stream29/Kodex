package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessFailureKey
import io.github.stream29.kodex.backend.http.formatBusinessCallFailureMessage
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound

internal fun Throwable.findBusinessCall(): BusinessCallException? {
    val seen = mutableListOf<Throwable>()
    fun find(error: Throwable): BusinessCallException? {
        if (seen.any { it === error }) return null
        if (error is BusinessCallException) return error
        seen += error
        return error.cause?.let(::find) ?: error.suppressedExceptions.firstNotNullOfOrNull(::find)
    }
    return find(this)
}

/** Preserve local cause chains without repeating the diagnostics already formatted by RPC. */
internal fun Throwable.frontendDiagnostic(): String = renderDiagnostic(null)

internal class OperationDiagnostic(val detail: String, val rpcKey: Any?)

private data class RpcOperation(
    val failure: BusinessFailureKey,
    val outerType: kotlin.reflect.KClass<out Throwable>,
    val archiveAndClose: Boolean,
)

internal fun Throwable.operationDiagnostic(archiveAndClose: Boolean): OperationDiagnostic {
    if (this !is BusinessCallException && cause == null && suppressedExceptions.isEmpty()) {
        return OperationDiagnostic(message?.takeIf(String::isNotBlank) ?: toString(), null)
    }
    var key: Any? = null
    val detail = renderDiagnostic { rpc ->
        val known = this === rpc || (cause === rpc &&
            (this is AgentNotFound || this is CacheNonceMismatch || this is SessionNotFound))
        val value = rpc.comparisonKey
        key = if (known && key == null && value != null &&
            suppressedExceptions.isEmpty() && rpc.suppressedExceptions.isEmpty()
        ) RpcOperation(value, this::class, archiveAndClose) else Any()
    }
    return OperationDiagnostic(detail, key)
}

private fun Throwable.renderDiagnostic(onRpc: ((BusinessCallException) -> Unit)?): String = buildString {
    val seen = mutableListOf<Throwable>()
    fun appendFailure(error: Throwable, relation: String) {
        if (seen.any { it === error }) return
        seen += error
        append(relation)
        append(error.toString())
        if (error is BusinessCallException) onRpc?.invoke(error)
        if (error is BusinessCallException && error.failure !is BusinessCallFailure.Reported) {
            error.reportedError?.let {
                append("; backend response: ").append(formatBusinessCallFailureMessage(BusinessCallFailure.Reported(it)))
            }
        }
        error.suppressedExceptions.forEach {
            appendFailure(it, "; suppressed: ")
        }
        if (error !is BusinessCallException) error.cause?.let { appendFailure(it, "; caused by ") }
    }
    appendFailure(this@renderDiagnostic, "")
}
