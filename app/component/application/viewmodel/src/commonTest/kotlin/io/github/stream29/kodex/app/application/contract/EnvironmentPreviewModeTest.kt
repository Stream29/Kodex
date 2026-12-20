package io.github.stream29.kodex.app.application.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

val environmentPreviewModeTest by testSuite {
    test("setMode updates device-level global default DocumentPreviewMode across documents") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val port = fakeDocumentPort()
            val vm = EnvironmentPreviewViewModelImpl(scope, port)
            assertEquals(DocumentPreviewMode.Render, vm.defaultDocumentMode.value)
            assertNull(vm.localDocumentModePersistence.value)

            vm.openFile("env-1", "Local", "/repo", "/repo/a.md")
            val loadedA = vm.state.first {
                it is EnvironmentPreviewState.File && it.loadState is EnvironmentFileLoadState.Loaded
            } as EnvironmentPreviewState.File
            assertEquals(DocumentPreviewMode.Render, loadedA.documentMode)

            vm.setMode(DocumentPreviewMode.Raw)
            assertEquals(DocumentPreviewMode.Raw, vm.defaultDocumentMode.value)
            assertEquals(DocumentPreviewMode.Raw, vm.localDocumentModePersistence.value)
            assertEquals(DocumentPreviewMode.Raw, assertIs<EnvironmentPreviewState.File>(vm.state.value).documentMode)

            // Opening a completely different Markdown document inherits the global default Raw mode.
            vm.openFile("env-2", "Remote", "/other", "/other/b.md")
            val loadedB = vm.state.first {
                it is EnvironmentPreviewState.File &&
                    it.target.path == "/other/b.md" &&
                    it.loadState is EnvironmentFileLoadState.Loaded
            } as EnvironmentPreviewState.File
            assertEquals(DocumentPreviewMode.Raw, loadedB.documentMode)

            // Non-document text files still report Render without changing the stored global default.
            vm.openFile("env-2", "Remote", "/other", "/other/code.kt")
            val loadedCode = vm.state.first {
                it is EnvironmentPreviewState.File &&
                    it.target.path == "/other/code.kt" &&
                    it.loadState is EnvironmentFileLoadState.Loaded
            } as EnvironmentPreviewState.File
            assertEquals(DocumentPreviewMode.Render, loadedCode.documentMode)
            assertEquals(DocumentPreviewMode.Raw, vm.defaultDocumentMode.value)
        } finally {
            scope.cancel()
        }
    }

    test("restoreDefaultDocumentMode applies to idle documents without emitting persistence and respects user edits") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val port = fakeDocumentPort()
            val vm = EnvironmentPreviewViewModelImpl(scope, port)
            vm.openFile("env-1", "Local", "/repo", "/repo/doc.md")
            vm.state.first {
                it is EnvironmentPreviewState.File && it.loadState is EnvironmentFileLoadState.Loaded
            }

            // Async local restore updates both the global default and the loaded document without writing back.
            vm.restoreDefaultDocumentMode(DocumentPreviewMode.Raw, onlyIfUntouched = true)
            assertEquals(DocumentPreviewMode.Raw, vm.defaultDocumentMode.value)
            assertEquals(DocumentPreviewMode.Raw, assertIs<EnvironmentPreviewState.File>(vm.state.value).documentMode)
            assertNull(vm.localDocumentModePersistence.value)

            // Once user explicitly changes mode, a late onlyIfUntouched restore must not clobber it.
            vm.setMode(DocumentPreviewMode.Render)
            assertEquals(DocumentPreviewMode.Render, vm.localDocumentModePersistence.value)
            vm.restoreDefaultDocumentMode(DocumentPreviewMode.Raw, onlyIfUntouched = true)
            assertEquals(DocumentPreviewMode.Render, vm.defaultDocumentMode.value)
            assertEquals(DocumentPreviewMode.Render, assertIs<EnvironmentPreviewState.File>(vm.state.value).documentMode)
        } finally {
            scope.cancel()
        }
    }
}

private fun fakeDocumentPort(): EnvironmentFilesPort = object : EnvironmentFilesPort {
    override suspend fun listEntries(
        environmentId: String,
        directory: String,
        workingDirectory: String?,
        maxEntries: Int,
    ): EnvironmentDirectoryPage = error("Unused in preview mode test")

    override suspend fun readFile(
        environmentId: String,
        path: String,
        workingDirectory: String?,
        maxBytes: Long?,
    ): EnvironmentFilePayload {
        val kind = if (path.endsWith(".md")) EnvironmentFileKind.Markdown else EnvironmentFileKind.Text
        return EnvironmentFilePayload(
            canonicalPath = path,
            mimeType = if (kind == EnvironmentFileKind.Markdown) "text/markdown" else "text/plain",
            kind = kind,
            sizeBytes = 12L,
            textContent = "# Sample\nbody",
            contentSha256 = "0".repeat(64),
        )
    }

    override suspend fun writeText(
        environmentId: String,
        canonicalPath: String,
        expectedSha256: String,
        bytes: ByteArray,
        submittedSha256: String,
    ): EnvironmentFileWriteResult = error("Unused in preview mode test")

    override suspend fun openLocally(
        environmentId: String,
        path: String,
        workingDirectory: String?,
    ): EnvironmentFileOpenLocalResult = error("Unused in preview mode test")
}
