package io.github.stream29.kodex.app.web

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertTrue

internal val hostCapabilitiesTest by testSuite {
    test("Authenticated Web workspaces expose their settings actions") {
        assertTrue(webWorkspaceCapabilities.directoryBrowsing)
        assertTrue(webWorkspaceCapabilities.contextPathEditing)
        assertTrue(webWorkspaceCapabilities.providerLogin)
        assertTrue(webWorkspaceCapabilities.frontendErrorHooks)
    }
}
