package io.github.stream29.kodex.app.adminweb

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.admin.contract.AdminPage
import io.github.stream29.kodex.admin.contract.AdminPageProjection
import io.github.stream29.kodex.admin.contract.AdminPageRequest
import io.github.stream29.kodex.admin.contract.isValidAdminPageStrict
import io.github.stream29.kodex.admin.contract.projectAdminPage

internal sealed interface AdminPageValidation {
    data class Valid(val projection: AdminPageProjection) : AdminPageValidation
    data class Invalid(val message: String) : AdminPageValidation
}

/**
 * Validates [page] against [requested] using the shared `:admin-contract` weak projection and
 * Stage-3 strict snapshot checks (`limit`, `offset`, and exact `items.size`).
 */
internal fun validateAdminPageStrict(
    requested: AdminPageRequest,
    page: AdminPage<*>,
): AdminPageValidation {
    val projection = projectAdminPage(
        total = page.total,
        limit = page.limit,
        offset = page.offset,
        itemCount = page.items.size,
    ) ?: return AdminPageValidation.Invalid(
        "分页响应未通过弱校验：total=${page.total}，limit=${page.limit}，offset=${page.offset}，items.size=${page.items.size}。",
    )
    if (!isValidAdminPageStrict(requested, page)) {
        val detail = when {
            page.limit != requested.limit || page.offset != requested.offset ->
                "请求窗口(limit=${requested.limit}, offset=${requested.offset})与响应窗口(limit=${page.limit}, offset=${page.offset})不一致。"
            else -> {
                val expectedCount = minOf(
                    requested.limit.toLong(),
                    maxOf(page.total - requested.offset.toLong(), 0L),
                )
                "响应条数(${page.items.size})与严格快照预期($expectedCount)不一致" +
                    "（total=${page.total}，limit=${page.limit}，offset=${page.offset}）。"
            }
        }
        return AdminPageValidation.Invalid("分页响应未通过严格校验：$detail")
    }
    return AdminPageValidation.Valid(projection)
}

internal fun <T> requireValidAdminPageStrict(
    requested: AdminPageRequest,
    page: AdminPage<T>,
): AdminPage<T> = when (val validation = validateAdminPageStrict(requested, page)) {
    is AdminPageValidation.Valid -> page
    is AdminPageValidation.Invalid -> throw IllegalStateException(validation.message)
}

/**
 * State-aware pagination body container driven by the caller's read-slot facts without copying
 * `ReadState` or touching RPC.
 *
 * - Actions in [content] and all page-navigation buttons are enabled only when
 *   `isFresh && !loading && errorMessage == null && page != null` and [page] passes
 *   [validateAdminPageStrict] against [requestedPage].
 * - Cross-query or initial failures (`page == null && errorMessage != null`) render only the
 *   current error and retry action.
 * - Same-query refresh failures (`page != null && errorMessage != null`) keep the rows belonging
 *   to the current query visible, mark them stale, disable row actions and pagination, and offer retry.
 * - Validation failures turn into a retryable error state without auto-retrying or falling back.
 * - Out-of-range empty pages never auto-refetch; they show an explicit "返回末页" button.
 */
@Composable
internal fun <T> AdminPagedContent(
    requestedPage: AdminPageRequest,
    page: AdminPage<T>?,
    isFresh: Boolean,
    loading: Boolean,
    errorMessage: String?,
    loadingMessage: String,
    emptyMessage: String,
    onPageChange: (Int) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (items: List<T>, actionsEnabled: Boolean) -> Unit,
) {
    val currentPage = page
    val validation = remember(requestedPage, currentPage) {
        currentPage?.let { validateAdminPageStrict(requestedPage, it) }
    }
    val failureMessage = errorMessage
    val effectiveFresh =
        isFresh && !loading && failureMessage == null && currentPage != null && validation is AdminPageValidation.Valid

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (currentPage == null || validation == null) {
            when {
                loading -> EmptyStateText(loadingMessage)
                failureMessage != null -> InlineRetryBanner(
                    message = failureMessage.ifBlank { "读取失败，请重试。" },
                    isError = true,
                    onRetry = onRetry,
                )
                else -> {
                    EmptyStateText("尚未加载数据")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        OutlinedButton(onClick = onRetry) { Text("加载") }
                    }
                }
            }
        } else {
            when (validation) {
                is AdminPageValidation.Invalid -> {
                    if (loading) {
                        EmptyStateText(loadingMessage)
                    } else {
                        InlineRetryBanner(
                            message = validation.message,
                            isError = true,
                            onRetry = onRetry,
                        )
                    }
                }

                is AdminPageValidation.Valid -> {
                    val projection = validation.projection
                    when {
                        loading -> Text(
                            text = "正在刷新当前查询，翻页与操作暂不可用…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        failureMessage != null -> InlineRetryBanner(
                            message = "刷新失败，当前结果可能已过期：${failureMessage.ifBlank { "未知错误" }}",
                            isError = true,
                            onRetry = onRetry,
                        )
                        !effectiveFresh -> InlineRetryBanner(
                            message = "当前结果未就绪，翻页与操作暂不可用。",
                            isError = false,
                            onRetry = onRetry,
                        )
                    }

                    when (projection) {
                        is AdminPageProjection.Empty -> {
                            val message = when {
                                loading -> "上次结果为空"
                                failureMessage != null -> "$emptyMessage（上次结果为空）"
                                !effectiveFresh -> "$emptyMessage（当前结果未就绪）"
                                projection.canReturnFirst -> "$emptyMessage（共 0 条，当前偏移 ${projection.offset}）"
                                else -> emptyMessage
                            }
                            EmptyStateText(message)
                            if (projection.canReturnFirst) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center,
                                ) {
                                    OutlinedButton(
                                        onClick = { if (effectiveFresh) onPageChange(0) },
                                        enabled = effectiveFresh,
                                    ) { Text("返回首页") }
                                }
                            }
                        }

                        is AdminPageProjection.OutOfRange -> {
                            val lastOffset = projection.lastOffset.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
                            EmptyStateText("当前页已无记录（共 ${projection.total} 条）")
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                OutlinedButton(
                                    onClick = { if (effectiveFresh && lastOffset != null) onPageChange(lastOffset) },
                                    enabled = effectiveFresh && lastOffset != null,
                                ) { Text("返回末页") }
                            }
                        }

                        is AdminPageProjection.Items -> {
                            content(currentPage.items, effectiveFresh)
                            HorizontalDivider()
                            AdminPaginationBar(
                                projection = projection,
                                isFresh = effectiveFresh,
                                onPageChange = onPageChange,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AdminPaginationBar(
    projection: AdminPageProjection.Items,
    isFresh: Boolean,
    onPageChange: (Int) -> Unit,
) {
    val nextOffsetExceedsIntMax =
        projection.nextOffset == null && projection.offset.toLong() + projection.limit.toLong() < projection.total
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = buildString {
                append("显示 ${projection.rangeStart}–${projection.rangeEnd} / 共 ${projection.total} 条")
                if (nextOffsetExceedsIntMax) append("（已达偏移上限）")
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val prevOffset = projection.previousOffset
            val nextOffset = projection.nextOffset
            OutlinedButton(
                onClick = { if (isFresh && prevOffset != null) onPageChange(prevOffset) },
                enabled = isFresh && prevOffset != null,
            ) { Text("上一页") }
            OutlinedButton(
                onClick = { if (isFresh && nextOffset != null) onPageChange(nextOffset) },
                enabled = isFresh && nextOffset != null,
            ) { Text("下一页") }
        }
    }
}

@Composable
private fun InlineRetryBanner(
    message: String,
    isError: Boolean,
    onRetry: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val bg = if (isError) colors.errorContainer else colors.surfaceContainerHigh
    val fg = if (isError) colors.onErrorContainer else colors.onSurfaceVariant
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = bg,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(message, style = MaterialTheme.typography.bodySmall, color = fg)
            }
            TextButton(
                onClick = onRetry,
                colors = ButtonDefaults.textButtonColors(contentColor = fg),
            ) { Text("重试") }
        }
    }
}
