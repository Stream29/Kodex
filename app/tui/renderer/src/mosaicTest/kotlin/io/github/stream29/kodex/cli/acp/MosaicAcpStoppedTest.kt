package io.github.stream29.kodex.cli.acp

import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.app.acp.AcpHistoryIndexEntry
import io.github.stream29.kodex.app.acp.AcpHistoryIndexViewModel
import io.github.stream29.kodex.app.acp.AcpHistoryIndexWindow
import io.github.stream29.kodex.app.acp.AcpHistoryItem
import io.github.stream29.kodex.app.acp.AcpHistoryLoadState
import io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

val mosaicAcpStoppedTest by testSuite {
    val time = Instant.fromEpochMilliseconds(0)

    test("an explicit stop has a distinct transcript marker from turn cancellation") {
        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Column(Modifier.width(40)) {
                        MosaicAcpHistoryRow(AcpHistoryItem.TurnDivider(1, time, "cancelled", null))
                        MosaicAcpHistoryRow(AcpHistoryItem.Stopped(2, time, "user_stop"))
                        MosaicAcpHistoryRow(AcpHistoryItem.Stopped(3, time, "stopped"))
                    }
                }
            }
            assertEquals(
                listOf("Cancelled", "Stopped by user", "Stopped"),
                snapshot.lines().map(String::trim).filter(String::isNotEmpty),
            )
        }
    }

    test("the ACP jump list labels a stopped commit once") {
        val model = object : AcpHistoryIndexViewModel {
            override val window = MutableStateFlow(AcpHistoryIndexWindow(listOf(
                AcpHistoryIndexEntry(2, AcpCommitType.Stopped, "Stopped", "Stopped: user_stop", time),
            )))
            override val loadState = MutableStateFlow<AcpHistoryLoadState>(AcpHistoryLoadState.Ready)
            override fun onRowVisible(commitIndex: Int) = Unit
            override fun checkOut(commitIndex: Int) = error("No checkout expected")
        }
        runMosaicTest {
            val state = MosaicAcpHistoryIndexState()
            val snapshot = setContentAndSnapshot {
                WithMosaicComponentRenderers {
                    Box(Modifier.width(25)) { MosaicAcpHistoryIndex(model, state, rows = 4) }
                }
            }
            assertTrue(snapshot.lines().any { it.trim() == "● Stopped" }, snapshot)
        }
    }
}
