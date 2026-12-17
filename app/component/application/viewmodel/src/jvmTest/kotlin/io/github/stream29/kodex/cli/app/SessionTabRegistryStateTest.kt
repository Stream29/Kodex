package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import kotlin.test.*

val sessionTabRegistryStateTest by testSuite {
    test("empty navigation selects New Session and rejects invalid indexes") {
        val empty = ApplicationNavigationState(emptyList(), ApplicationTabSelection.NewSession)
        assertNull(empty.selectedSession)
        for (index in listOf(-1, 0, 1)) {
            assertFailsWith<IllegalArgumentException> {
                ApplicationNavigationState(emptyList(), ApplicationTabSelection.SelectedTab(index))
            }
        }
    }
}
