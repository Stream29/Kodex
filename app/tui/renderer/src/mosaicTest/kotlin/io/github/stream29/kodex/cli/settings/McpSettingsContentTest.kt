package io.github.stream29.kodex.cli.settings

import com.jakewharton.mosaic.layout.height
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsStatus
import io.github.stream29.kodex.cli.components.TuiPopupHost
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val mcpSettingsContentTest by testSuite {
    test("rendersCompactServerButtonsWithoutFlattenedDetailsOrActions") {
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                val renderer = androidx.compose.runtime.remember { MosaicSettingsRenderer() }
                Column(Modifier.width(80)) {
                    McpSettingsContent(
                        servers = listOf(
                            McpServerSettingsState(
                                serverName = "healthy",
                                transport = McpTransportKind.StreamableHttp,
                                enabled = true,
                                authentication = McpAuthenticationState.NotConfigured,
                                status = McpServerSettingsStatus.Healthy(toolCount = 2),
                                headerNames = listOf("Authorization"),
                                streamableHttpUrl = "https://healthy.example.test/mcp",
                                description = "Search docs\nA longer second line",
                            ),
                            McpServerSettingsState(
                                serverName = "lost",
                                transport = McpTransportKind.Stdio,
                                enabled = true,
                                authentication = McpAuthenticationState.NotConfigured,
                                status = McpServerSettingsStatus.Failed(
                                    McpClientFailureReason.ConnectionLost,
                                ),
                                stdioEnvironmentId = "dev-workstation",
                            ),
                            McpServerSettingsState(
                                serverName = "disabled",
                                transport = McpTransportKind.Stdio,
                                enabled = false,
                                authentication = McpAuthenticationState.NotConfigured,
                                status = McpServerSettingsStatus.Disabled,
                            ),
                        ),
                        renderer = renderer,
                        onAdd = {},
                        onOpenDetails = {},
                    )
                }
            }
            }

            assertTrue("MCP servers [Add]" in snapshot, snapshot)
            assertTrue("[healthy]" in snapshot, snapshot)
            assertFalse("Healthy (2 tools)" in snapshot, snapshot)
            assertTrue("Search docs" in snapshot, snapshot)
            assertFalse("A longer second line" in snapshot, snapshot)
            assertTrue("[lost] Failed: Connection lost" in snapshot, snapshot)
            assertTrue("[disabled] Disabled" in snapshot, snapshot)
            assertFalse("https://healthy.example.test/mcp" in snapshot, snapshot)
            assertFalse("Headers:" in snapshot, snapshot)
            assertFalse("dev-workstation" in snapshot, snapshot)
            assertFalse("[Reconnect]" in snapshot, snapshot)
            assertFalse("[Edit]" in snapshot, snapshot)
            assertFalse("[Delete]" in snapshot, snapshot)
            assertFalse("secret" in snapshot, snapshot)
        }
    }

    test("rendersServerDetailsAndActionsInsideDialog") {
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box {
                    TuiPopupHost(modifier = Modifier.width(80).height(24)) {
                        McpServerDetailsDialog(
                            server = McpServerSettingsState(
                                serverName = "lost",
                                transport = McpTransportKind.StreamableHttp,
                                enabled = true,
                                authentication = McpAuthenticationState.LoginRequired,
                                status = McpServerSettingsStatus.Failed(
                                    McpClientFailureReason.ConnectionLost,
                                ),
                                headerNames = listOf("Authorization"),
                                streamableHttpUrl = "https://lost.example.test/mcp",
                            ),
                            onDismiss = {},
                            onEdit = {},
                            onDelete = {},
                            onSetEnabled = {},
                            onLogin = {},
                            onCancelLogin = {},
                            onLogout = {},
                            onReconnect = {},
                        )
                    }
                }
            }
            }

            assertTrue("Transport: Streamable HTTP" in snapshot, snapshot)
            assertTrue("Status: Failed: Connection lost" in snapshot, snapshot)
            assertTrue("Authentication: Login required" in snapshot, snapshot)
            assertTrue("URL: https://lost.example.test/mcp" in snapshot, snapshot)
            assertTrue("Headers: Authorization (values hidden)" in snapshot, snapshot)
            assertTrue("[Disable] [Edit] [Delete]" in snapshot, snapshot)
            assertTrue("[Close] [Log in] [Reconnect]" in snapshot, snapshot)
        }
    }

}
