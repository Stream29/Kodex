package io.github.stream29.kodex.lint

import dev.detekt.api.Config
import dev.detekt.test.TestConfig
import dev.detekt.test.lint
import dev.detekt.test.utils.compileForTest
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ForbiddenInfraImportTest {
    @Test
    fun `cloud may use server but not persistence imports or qualified references`() {
        val rule = ForbiddenInfraImport(TestConfig("directInfra" to listOf("KTOR_SERVER")))
        val findings = rule.lint("""
            import java.sql.Connection as Db
            import io.lettuce.*
            import org.jetbrains.exposed.sql.Table
            import io.ktor.server.engine.embeddedServer
            import io.ktor.client.HttpClient
            fun read(x: List<java.sql.Statement>) = java.sql.DriverManager.getConnection("jdbc")
            val text = "java.sql.Connection"
        """.trimIndent())
        assertEquals(listOf(1, 2, 3, 6, 6), findings.map { it.entity.location.source.line })
    }

    @Test
    fun `business adapter has no implicit infrastructure`() {
        val code = "import io.ktor.server.*\nimport java.sql.*\nimport io.lettuce.core.RedisClient"
        assertEquals(3, ForbiddenInfraImport(Config.empty).lint(code).size)
        val persistence = ForbiddenInfraImport(TestConfig("directInfra" to listOf("JDBC", "REDIS")))
        assertEquals(1, persistence.lint(code).size)
    }

    @Test
    fun `only exact diagnostic file can inspect SQL exceptions`(@TempDir root: Path) {
        val path = ForbiddenInfraImport.DIAGNOSTIC
        val code = "import java.sql.SQLException\nfun inspect(e: Throwable) { if (e is SQLException) println(e.nextException?.sqlState) }"
        fun count(file: String, source: String): Int {
            val target = Files.createTempDirectory(root, "case").resolve(file)
            Files.createDirectories(target.parent)
            Files.writeString(target, source)
            return ForbiddenInfraImport(Config.empty).lint(compileForTest(target)).size
        }
        assertEquals(0, count(path, code))
        assertEquals(1, count(path.replace("jvmMain", "specMain"), code))
        assertEquals(1, count(path.replace("Credential", "Other"), code))
        assertEquals(1, count(path, "import java.sql.*"))
        assertEquals(1, count(path, "import java.sql.Connection"))
        assertEquals(1, count(path, "import java.sql.SQLException as DbError"))
        assertEquals(1, count(path, "import java.sql.SQLException\nval e = SQLException()"))
        assertEquals(1, count(path, "fun mutate(e: Throwable) { e.nextException = null }"))
        assertEquals(1, count(path, "fun mutate(e: Throwable) { e.setNextException(null) }"))
    }
}
