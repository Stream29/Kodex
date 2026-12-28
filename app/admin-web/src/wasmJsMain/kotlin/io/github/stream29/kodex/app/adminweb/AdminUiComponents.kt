@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.adminweb

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.admin.contract.AdminIssuedInvitation
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import kotlin.time.Instant
import kotlinx.coroutines.launch

internal enum class AdminNavTab(val label: String, val shortLabel: String) {
    Overview("总览与集群运行态", "总览"),
    Tenants("租户治理", "租户"),
    Users("用户治理", "用户"),
    OpsAndAudit("环境/凭据与系统审计", "运维与审计"),
}

internal enum class BadgeTone { Neutral, Positive, Warning, Error, Info }

@Composable
internal fun StatusBadge(label: String, tone: BadgeTone) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val (bg, fg) = when (tone) {
        BadgeTone.Positive -> if (dark) Color(0xFF1F4E35) to Color(0xFF91D5AB) else Color(0xFF1F6E43).copy(alpha = 0.14f) to Color(0xFF1B5E39)
        BadgeTone.Warning -> if (dark) Color(0xFF4F3800) to Color(0xFFFFCF77) else Color(0xFF9A6700).copy(alpha = 0.16f) to Color(0xFF7D5300)
        BadgeTone.Error -> colors.errorContainer to colors.onErrorContainer
        BadgeTone.Info -> colors.primaryContainer to colors.onPrimaryContainer
        BadgeTone.Neutral -> colors.surfaceContainerHigh to colors.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
internal fun AdminCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.surfaceContainerLowest,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
internal fun KpiCard(
    label: String,
    value: String,
    subtitle: String? = null,
    tone: BadgeTone = BadgeTone.Neutral,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val valueColor = when (tone) {
        BadgeTone.Positive -> if (dark) Color(0xFF91D5AB) else Color(0xFF1F6E43)
        BadgeTone.Warning -> if (dark) Color(0xFFFFCF77) else Color(0xFF8C5A00)
        BadgeTone.Error -> colors.error
        BadgeTone.Info -> colors.primary
        BadgeTone.Neutral -> colors.onSurface
    }
    Surface(
        modifier = modifier.widthIn(min = 150.dp),
        shape = RoundedCornerShape(10.dp),
        color = colors.surfaceContainerLowest,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1)
            Text(
                text = value,
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                color = valueColor,
                maxLines = 1,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

@Composable
internal fun FeedbackBanner(
    message: String,
    isError: Boolean,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val bg = if (isError) colors.errorContainer else colors.primaryContainer
    val fg = if (isError) colors.onErrorContainer else colors.onPrimaryContainer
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
                Text(message, style = MaterialTheme.typography.bodyMedium, color = fg)
            }
            TextButton(onClick = onDismiss) {
                Text("关闭", color = fg)
            }
        }
    }
}

@Composable
internal fun SectionHeader(
    title: String,
    subtitle: String? = null,
    actions: @Composable () -> Unit = {},
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            actions()
        }
    }
}

@Composable
internal fun MonoText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    maxLines: Int = 1,
) {
    SelectionContainer(modifier = modifier) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = browserMonospaceFontFamily(),
                fontFeatureSettings = "tnum",
            ),
            color = color,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun KeyValueRow(label: String, value: String, monospace: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp),
        )
        if (monospace) {
            MonoText(text = value)
        } else {
            SelectionContainer {
                Text(text = value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

@Composable
internal fun PaginationBar(
    total: Long,
    limit: Int,
    offset: Int,
    busy: Boolean,
    onPageChange: (Int) -> Unit,
) {
    val start = if (total == 0L) 0L else offset + 1L
    val end = minOf(total, (offset + limit).toLong())
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "显示 $start–$end / 共 $total 条",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { onPageChange((offset - limit).coerceAtLeast(0)) },
                enabled = !busy && offset > 0,
            ) { Text("上一页") }
            OutlinedButton(
                onClick = { onPageChange(offset + limit) },
                enabled = !busy && (offset + limit).toLong() < total,
            ) { Text("下一页") }
        }
    }
}

@Composable
internal fun SegmentedChoiceRow(
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for ((key, label) in options) {
            val active = key == selectedKey
            Surface(
                onClick = { onSelect(key) },
                shape = RoundedCornerShape(8.dp),
                color = if (active) colors.primaryContainer else colors.surfaceContainerLow,
                border = BorderStroke(1.dp, if (active) colors.primary else colors.outlineVariant),
            ) {
                Text(
                    text = label,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
internal fun ConfirmActionDialog(
    title: String,
    description: String,
    confirmLabel: String,
    destructive: Boolean = false,
    busy: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = { Text(description, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !busy,
                colors = if (destructive) {
                    ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError)
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) { Text(if (busy) "处理中…" else confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") }
        },
    )
}

@Composable
internal fun OneTimeInvitationDialog(
    title: String,
    issued: AdminIssuedInvitation,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var copyState by remember(issued.invitation.inviteId) { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "此邀请链接仅在当前窗口展示一次，服务端仅保存哈希值。关闭后将无法再次查看，请立即复制 invitePath 并拼接到业务前端域名后交给受邀人。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                KeyValueRow("租户", issued.invitation.tenantId.value, monospace = true)
                KeyValueRow("角色", issued.invitation.role.name)
                KeyValueRow("到期时间", formatInstantShort(issued.invitation.expiresAt), monospace = true)
                Text("邀请路径（invitePath）", style = MaterialTheme.typography.labelMedium)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(6.dp))
                        .padding(10.dp),
                ) {
                    SelectionContainer {
                        Text(
                            text = issued.invitePath,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = browserMonospaceFontFamily()),
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = {
                        scope.launch {
                            copyState = if (copyTextToClipboard(issued.invitePath)) "已复制 invitePath" else "复制失败，请手动选取"
                        }
                    }) { Text("复制 invitePath") }
                    if (copyState != null) {
                        Text(copyState!!, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("我已保存，关闭") }
        },
    )
}

@Composable
internal fun EmptyStateText(message: String) {
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal fun formatInstantShort(instant: Instant?): String {
    if (instant == null) return "—"
    return instant.toString().replace('T', ' ').substringBefore('.').removeSuffix("Z").let {
        if (instant.toString().endsWith("Z")) "$it UTC" else it
    }
}

internal fun parseOptionalTenantIdInput(raw: String): Result<TenantId?> {
    val value = raw.trim()
    if (value.isEmpty()) return Result.success(null)
    return runCatching { TenantId(value) }
}

internal fun parseOptionalUserIdInput(raw: String): Result<UserId?> {
    val value = raw.trim()
    if (value.isEmpty()) return Result.success(null)
    return runCatching { UserId(value) }
}
