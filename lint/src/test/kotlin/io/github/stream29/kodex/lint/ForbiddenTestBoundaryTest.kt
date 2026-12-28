package io.github.stream29.kodex.lint

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.lint
import dev.detekt.test.utils.compileForTest
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir

class ForbiddenTestBoundaryTest {
    @TempDir
    lateinit var tempDir: Path

    private val configuredPrefixes = listOf(
        "app/cloud-backend/",
        "app/web/",
        "app/web/renderer/",
        "app/tui/renderer/",
        "frontend/rpc/",
        "rpc/rejections/",
        "app/daemon/",
        "backend/persistence/",
        "frontend/component/agent/view/",
        "agent-session/",
        "agent-session/postgres/",
        "tool/read-media/backend/",
        "utils/redis/",
    )

    @TestFactory
    fun `rejects test files under forbidden module prefixes across real file paths`() = listOf(
        "jvm test in app/cloud-backend" to "app/cloud-backend/src/test/kotlin/sample/CloudTest.kt",
        "worktree nested root in app/cloud-backend" to "wt/kdx3477/app/cloud-backend/src/test/kotlin/sample/CloudTest.kt",
        "wasmJsTest in app/web" to "app/web/src/wasmJsTest/kotlin/sample/WebTest.kt",
        "wasmJsTest in app/web/renderer" to "app/web/renderer/src/wasmJsTest/kotlin/sample/RendererTest.kt",
        "mosaicTest in app/tui/renderer" to "app/tui/renderer/src/mosaicTest/kotlin/sample/TuiTest.kt",
        "frontend rpc" to "frontend/rpc/src/commonTest/kotlin/sample/RpcTest.kt",
        "rejection adapter" to "rpc/rejections/src/test/kotlin/Test.kt",
        "daemon" to "app/daemon/src/nativeTest/kotlin/Test.kt",
        "persistence" to "backend/persistence/src/test/kotlin/Test.kt",
        "component" to "frontend/component/agent/view/src/commonTest/kotlin/Test.kt",
        "test in agent-session" to "agent-session/src/test/kotlin/sample/SessionTest.kt",
        "test in agent-session/postgres" to "agent-session/postgres/src/test/kotlin/sample/PgTest.kt",
        "media backend" to "tool/read-media/backend/src/test/kotlin/sample/ReadMediaTest.kt",
        "sqlx4kTest in utils/redis" to "utils/redis/src/sqlx4kTest/kotlin/sample/RedisTest.kt",
    ).map { (name, relativePath) ->
        dynamicTest(name) {
            val rule = ForbiddenTestBoundary(TestConfig("forbiddenTestModulePrefixes" to configuredPrefixes))
            val filePath = tempDir.resolve(relativePath)
            Files.createDirectories(filePath.parent)
            Files.writeString(
                filePath,
                """
                    package sample

                    class PureModelTest {
                        fun ok() = 1 + 1
                    }
                """.trimIndent(),
            )
            val findings = rule.lint(compileForTest(filePath))
            assertEquals(1, findings.size, "Expected 1 finding for $filePath: $findings")
        }
    }

    @Test
    fun `normalizes relative, absolute, and Windows paths while avoiding false positives`() {
        val prefixes = configuredPrefixes.mapNotNull(ForbiddenTestBoundary::normalizePrefix).sortedByDescending { it.length }
        assertEquals(
            "app/cloud-backend/",
            ForbiddenTestBoundary.findMatchingForbiddenPrefix(
                ForbiddenTestBoundary.normalizePath("app/cloud-backend/src/test/kotlin/sample/CloudTest.kt"),
                prefixes,
            ),
        )
        assertEquals(
            "tool/read-media/backend/",
            ForbiddenTestBoundary.findMatchingForbiddenPrefix(
                ForbiddenTestBoundary.normalizePath("./tool/read-media/backend/src/test/kotlin/sample/ReadMediaTest.kt"),
                prefixes,
            ),
        )
        assertEquals(
            "app/web/renderer/",
            ForbiddenTestBoundary.findMatchingForbiddenPrefix(
                ForbiddenTestBoundary.normalizePath("""C:\work\Kodex\app\web\renderer\src\wasmJsTest\kotlin\UiTest.kt"""),
                prefixes,
            ),
        )
        assertNull(
            ForbiddenTestBoundary.findMatchingForbiddenPrefix(
                ForbiddenTestBoundary.normalizePath("/repo/rpc/protocol/src/commonTest/kotlin/CliWireProtocolTest.kt"),
                prefixes,
            ),
        )
        assertNull(
            ForbiddenTestBoundary.findMatchingForbiddenPrefix(
                ForbiddenTestBoundary.normalizePath("/repo/agent-session/contract/src/commonTest/kotlin/ContractTest.kt"),
                prefixes,
            ),
        )
        assertNull(
            ForbiddenTestBoundary.findMatchingForbiddenPrefix(
                ForbiddenTestBoundary.normalizePath("/repo/tool/read-media/contract/src/commonTest/kotlin/ContractTest.kt"),
                prefixes,
            ),
        )
        assertNull(
            ForbiddenTestBoundary.findMatchingForbiddenPrefix(
                ForbiddenTestBoundary.normalizePath("/repo/app/cloud-backend/src/main/kotlin/Server.kt"),
                prefixes,
            ),
        )
    }

    @TestFactory
    fun `rejects forbidden E2E and host imports, qualified references, identifiers, and strings`() = listOf(
        RuleBCase(
            "ktor embeddedServer import",
            """
                import io.ktor.server.engine.embeddedServer
                class T
            """.trimIndent(),
            listOf("io.ktor.server.engine.embeddedServer" to 1),
        ),
        RuleBCase(
            "ktor testApplication import",
            """
                import io.ktor.server.testing.testApplication
                class T
            """.trimIndent(),
            listOf("io.ktor.server.testing.testApplication" to 1),
        ),
        RuleBCase(
            "jetty package import",
            """
                import org.eclipse.jetty.server.Server
                class T
            """.trimIndent(),
            listOf("org.eclipse.jetty.server.Server" to 1),
        ),
        RuleBCase(
            "jetty star import",
            """
                import org.eclipse.jetty.*
                class T
            """.trimIndent(),
            listOf("org.eclipse.jetty.*" to 1),
        ),
        RuleBCase(
            "java.net.ServerSocket import",
            """
                import java.net.ServerSocket
                class T
            """.trimIndent(),
            listOf("java.net.ServerSocket" to 1),
        ),
        RuleBCase(
            "star import plus ServerSocket and embeddedServer calls",
            """
                import java.net.*
                import io.ktor.server.engine.*
                fun run() {
                    val uri = URI("https://example.com")
                    val sock = ServerSocket(0)
                    embeddedServer(Unit)
                }
            """.trimIndent(),
            listOf("ServerSocket" to 5, "embeddedServer" to 6),
        ),
        RuleBCase(
            "qualified calls without duplicate findings",
            """
                fun run() {
                    io.ktor.server.engine.embeddedServer(Unit)
                    io.ktor.server.testing.testApplication {}
                    java.net.ServerSocket(0).use { it }
                    val w = kotlinx.browser.window.localStorage
                }
            """.trimIndent(),
            listOf(
                "io.ktor.server.engine.embeddedServer" to 2,
                "io.ktor.server.testing.testApplication" to 3,
                "java.net.ServerSocket" to 4,
                "kotlinx.browser.window.localStorage" to 5,
            ),
        ),
        RuleBCase(
            "qualified and unqualified type references",
            """
                fun check(
                    doc: org.w3c.dom.Document?,
                    db: PostgresDatabase,
                    container: PostgreSQLContainer<*>,
                ) = Unit
            """.trimIndent(),
            listOf(
                "org.w3c.dom.Document" to 2,
                "PostgresDatabase" to 3,
                "PostgreSQLContainer" to 4,
            ),
        ),
        RuleBCase(
            "PG and Redis env strings and identifiers",
            """
                fun env() {
                    val a = System.getenv("KODEX_TEST_PG_DATABASE")
                    val b = System.getenv("KODEX_TEST_REDIS")
                    val c = System.getenv("KODEX_TEST_REDIS_URL")
                    val d = KODEX_TEST_PG_DATABASE
                    val e = KODEX_TEST_REDIS
                }
            """.trimIndent(),
            listOf(
                "KODEX_TEST_PG_DATABASE" to 2,
                "KODEX_TEST_REDIS" to 3,
                "KODEX_TEST_REDIS" to 4,
                "KODEX_TEST_PG_DATABASE" to 5,
                "KODEX_TEST_REDIS" to 6,
            ),
        ),
        RuleBCase(
            "ComposeViewport, runComposeUiTest, browser, dom, and mosaic testing",
            """
                import kotlinx.browser.window
                import org.w3c.dom.HTMLElement
                import com.jakewharton.mosaic.testing.runMosaicTest
                fun ui() {
                    ComposeViewport {}
                    runComposeUiTest {}
                }
            """.trimIndent(),
            listOf(
                "kotlinx.browser.window" to 1,
                "org.w3c.dom.HTMLElement" to 2,
                "com.jakewharton.mosaic.testing.runMosaicTest" to 3,
                "ComposeViewport" to 5,
                "runComposeUiTest" to 6,
            ),
        ),
    ).map { case ->
        dynamicTest(case.name) {
            val rule = ForbiddenTestBoundary(Config.empty)
            val findings = rule.lint(case.code)
            val ordering = compareBy<Pair<String, Int>> { it.first }.thenBy { it.second }
            assertEquals(
                case.expected.sortedWith(ordering),
                findings.map { it.entity.signature to it.entity.location.source.line }.sortedWith(ordering),
                case.code,
            )
        }
    }

    @Test
    fun `only direct positive assertions on known generated wording are classified once`() {
        val findings = ForbiddenTestBoundary(Config.empty).lint(
            """
                import kotlin.test.assertTrue
                import kotlin.test.assertEquals
                import kotlin.test.assertContains
                import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
                import io.github.stream29.kodex.agentstorage.cleanmodels.stable.render
                import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
                import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
                import io.github.stream29.kodex.app.sessioncatalog.contract.statusTokens
                import io.github.stream29.kodex.backend.http.BusinessCallException
                fun check(h: CompactionPoint.Handoff, e: StableScriptRunExitedEvent, s: AgentSummary, b: BusinessCallException, other: Wire) {
                    assertTrue("--agent 2/3" in h.render(id, 0))
                    assertTrue(e.notice.contains("was killed"))
                    assertContains(s.statusTokens(), "Running")
                    assertEquals("Request not sent", b.message)
                    assertTrue("was killed" !in e.notice)
                    assertFalse(e.notice.contains("was killed"))
                    assertContains(e.notice, "command-sentinel")
                    assertContains(s.statusTokens("Running"), "Running")
                    assertEquals("Request not sent", other.message)
                    assertContains(other.render(id, 0), "--agent 2/3")
                    assertTrue("Running" in other.statusTokens())
                    assertEquals("was killed", parse(other.prompt).notice)
                    assertEquals(other.description, e.notice)
                }
            """.trimIndent(),
        )
        assertEquals(
            listOf("h.render(id, 0)" to 11, "e.notice" to 12, "s.statusTokens()" to 13, "b.message" to 14),
            findings.map { it.entity.signature to it.entity.location.source.line }.sortedBy { it.second },
        )
    }

    @Test
    fun `allows clean mathematical model test without findings`() {
        val rule = ForbiddenTestBoundary(TestConfig("forbiddenTestModulePrefixes" to configuredPrefixes))
        val filePath = tempDir.resolve("utils/images/src/commonTest/kotlin/PromptImageDimensionsTest.kt")
        Files.createDirectories(filePath.parent)
        Files.writeString(
            filePath,
            """
                package io.github.stream29.kodex.utils.images

                import io.ktor.http.HttpStatusCode
                import java.net.URI
                import kotlin.test.Test
                import kotlin.test.assertEquals

                class PromptImageDimensionsTest {
                    @Test
                    fun scalesWithinBoxPreservingAspectRatio() {
                        val uri = URI("https://example.com/a.png")
                        assertEquals(200, HttpStatusCode.OK.value)
                        assertEquals("example.com", uri.host)
                    }
                }
            """.trimIndent(),
        )
        assertEquals(emptyList<Any>(), rule.lint(compileForTest(filePath)))
    }

    private data class RuleBCase(
        val name: String,
        val code: String,
        val expected: List<Pair<String, Int>>,
    )
}
