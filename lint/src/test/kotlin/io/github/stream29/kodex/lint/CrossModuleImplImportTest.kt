package io.github.stream29.kodex.lint

import dev.detekt.api.Config
import dev.detekt.test.lint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CrossModuleImplImportTest {
    @Test
    fun `reports imported symbols and exact source lines including aliases and stars`() {
        val rule = CrossModuleImplImport(Config.empty)
        val findings = rule.lint(
            """
                package sample.feature.impl

                import library.service.impl.Worker as ExternalWorker
                import sample.feature.impl.Unowned
                import library.service.impl.*
                import library.service.contract.Worker
                import library.service.impldetail.Adapter
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                "library.service.impl.Worker" to 3,
                "sample.feature.impl.Unowned" to 4,
                "library.service.impl.*" to 5,
            ),
            findings.map { it.entity.signature to it.entity.location.source.line },
        )
    }
}
