package io.github.stream29.kodex.launcher

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.io.files.Path
import kotlin.test.assertEquals

val launcherOptionsTest by testSuite {
    test("invalid first words never read configuration or refresh") {
        for (args in listOf(listOf("--token=x"), listOf("--backend-url", "url"), listOf("--help", "x"), listOf("-"))) {
            assertEquals(2, runLauncher(args, env = { error("env") }, home = { error("home") }, stderr = {}))
        }
    }
    test("uncached root help never downloads even with a configured backend") {
        for (args in listOf(emptyList(), listOf("-h"), listOf("--help"))) {
            var help = ""
            assertEquals(0, runLauncher(args, env = { if (it == "KODEX_BACKEND_URL") "https://example.org" else null },
                home = { Path("missing-test-home") }, stdout = { help = it }, refresh = { _, _, _, _, _ -> error("download") }))
            assertEquals(FirstRunHelp, help)
        }
    }
}
