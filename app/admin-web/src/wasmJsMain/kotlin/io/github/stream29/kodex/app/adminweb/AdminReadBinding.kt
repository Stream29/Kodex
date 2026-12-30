package io.github.stream29.kodex.app.adminweb

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.admin.contract.AdminErrorCode

internal fun AdminApiException.isBusinessNotFound(): Boolean =
    status == 404 && code == AdminErrorCode.NotFound

internal fun classifyAdminReadFailure(
    failure: Exception,
    treatNotFoundAsMissing: Boolean,
): ReadFailure? = when (failure) {
    is AdminApiException -> {
        // 401 Unauthenticated 由 AdminApiClient 统一通知宿主切换会话；此处不发布错误或触发 notFound 联动。
        if (failure.isUnauthenticated) {
            null
        } else {
            ReadFailure(
                message = failure.message.ifBlank { "请求失败（HTTP ${failure.status}）" },
                notFound = treatNotFoundAsMissing && failure.isBusinessNotFound(),
            )
        }
    }

    else -> ReadFailure(
        message = failure.message?.takeIf(String::isNotBlank) ?: "读取失败，请重试。",
        notFound = false,
    )
}

@Composable
internal fun <Q, R> rememberAdminReadSlot(
    initialQuery: Q,
    key: Any? = Unit,
    initialPhase: ReadPhase = ReadPhase.Loading,
    treatNotFoundAsMissing: Boolean = false,
    load: suspend (Q) -> R,
    onNotFound: (query: Q, message: String) -> Unit = { _, _ -> },
    onError: (query: Q, message: String) -> Unit = { _, _ -> },
): ReadSlot<Q, R> = rememberReadSlot(
    initialQuery = initialQuery,
    key = key,
    initialPhase = initialPhase,
    load = load,
    classifyFailure = { failure ->
        classifyAdminReadFailure(failure, treatNotFoundAsMissing = treatNotFoundAsMissing)
    },
    onNotFound = onNotFound,
    onError = onError,
)
