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
import kotlin.test.assertTrue

val environmentPreviewModeTest by testSuite {
    test("setMode updates device-level global default DocumentPreviewMode across documents") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            val port = fakeDocumentPort()
            val vm = EnvironmentPreviewViewModelImpl(scope, port)
            assertEquals(DocumentPreviewMode.Render, vm.defaultDocumentMode.value)
            assertNull(vm.localDocumentModePersistence.value)

            vm.openFile(EnvironmentFileLocation("env-1", "/repo/a.md"), htmlBundleRoot = "/repo")
            val loadedA = vm.state.first {
                it is EnvironmentPreviewState.File && it.loadState is EnvironmentFileLoadState.Loaded
            } as EnvironmentPreviewState.File
            assertEquals(DocumentPreviewMode.Render, loadedA.documentMode)

            vm.setMode(DocumentPreviewMode.Raw)
            assertEquals(DocumentPreviewMode.Raw, vm.defaultDocumentMode.value)
            assertEquals(DocumentPreviewMode.Raw, vm.localDocumentModePersistence.value)
            assertEquals(DocumentPreviewMode.Raw, assertIs<EnvironmentPreviewState.File>(vm.state.value).documentMode)

            // Opening a completely different Markdown document inherits the global default Raw mode.
            vm.openFile(EnvironmentFileLocation("env-2", "/other/b.md"), htmlBundleRoot = "/other")
            val loadedB = vm.state.first {
                it is EnvironmentPreviewState.File &&
                    it.location.path == "/other/b.md" &&
                    it.loadState is EnvironmentFileLoadState.Loaded
            } as EnvironmentPreviewState.File
            assertEquals(DocumentPreviewMode.Raw, loadedB.documentMode)

            // Non-document text files still report Render without changing the stored global default.
            vm.openFile(EnvironmentFileLocation("env-2", "/other/code.kt"), htmlBundleRoot = "/other")
            val loadedCode = vm.state.first {
                it is EnvironmentPreviewState.File &&
                    it.location.path == "/other/code.kt" &&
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
            vm.openFile(EnvironmentFileLocation("env-1", "/repo/doc.md"), htmlBundleRoot = "/repo")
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

    test("duplicate open deduplicates by location or canonicalPath, except when an HTML target changes htmlBundleRoot") {
        val job = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + job)
        try {
            var readCount = 0
            val port = object : EnvironmentFilesPort {
                override suspend fun listEntries(
                    environmentId: String,
                    directory: String,
                    workingDirectory: String?,
                    maxEntries: Int,
                ): EnvironmentDirectoryPage = error("Unused")

                override suspend fun read(
                    location: EnvironmentFileLocation,
                    maxBytes: Long?,
                    condition: FileReadCondition,
                ): EnvironmentFileRead {
                    readCount++
                    return when (location.path) {
                        "~/doc.md", "/home/me/doc.md" -> EnvironmentFileRead.Content(
                            EnvironmentFilePayload(
                                canonicalPath = "/home/me/doc.md",
                                mimeType = "text/markdown",
                                kind = EnvironmentFileKind.Markdown,
                                sizeBytes = 4L,
                                textContent = "# hi",
                                contentSha256 = "0".repeat(64),
                            ),
                        )
                        "/repo/index.html" -> EnvironmentFileRead.Content(
                            EnvironmentFilePayload(
                                canonicalPath = "/repo/index.html",
                                mimeType = "text/html",
                                kind = EnvironmentFileKind.Html,
                                sizeBytes = 32L,
                                textContent = """<link rel="stylesheet" href="a.css">""",
                            ),
                        )
                        "/repo/a.css" -> EnvironmentFileRead.Content(
                            EnvironmentFilePayload(
                                canonicalPath = "/repo/a.css",
                                mimeType = "text/css",
                                kind = EnvironmentFileKind.Text,
                                sizeBytes = 10L,
                                textContent = "body{margin:0}",
                            ),
                        )
                        else -> error("Unexpected path: ${location.path}")
                    }
                }

                override suspend fun writeText(
                    environmentId: String,
                    canonicalPath: String,
                    expectedSha256: String,
                    bytes: ByteArray,
                    submittedSha256: String,
                ): EnvironmentFileWriteResult = error("Unused")

                override suspend fun openLocally(
                    environmentId: String,
                    path: String,
                    workingDirectory: String?,
                ): EnvironmentFileOpenLocalResult = error("Unused")
            }
            val vm = EnvironmentPreviewViewModelImpl(scope, port)

            // Markdown opened via ~/doc.md deduplicates against canonical /home/me/doc.md even if htmlBundleRoot differs.
            vm.openFile(EnvironmentFileLocation("env-1", "~/doc.md"), htmlBundleRoot = null)
            vm.state.first { it is EnvironmentPreviewState.File && it.loadState is EnvironmentFileLoadState.Loaded }
            assertEquals(1, readCount)
            val beforeActivations = vm.activationRequests.value
            vm.openFile(EnvironmentFileLocation("env-1", "/home/me/doc.md"), htmlBundleRoot = "/home/me")
            assertEquals(beforeActivations + 1, vm.activationRequests.value)
            assertEquals(1, readCount)

            // HTML opened with null htmlBundleRoot warns on relative assets, then reopening with "/repo" is NOT swallowed.
            vm.openFile(EnvironmentFileLocation("env-1", "/repo/index.html"), htmlBundleRoot = null)
            val unrooted = vm.state.first {
                it is EnvironmentPreviewState.File &&
                    it.location.path == "/repo/index.html" &&
                    it.htmlBundleState is EnvironmentHtmlBundleState.Loaded
            } as EnvironmentPreviewState.File
            assertTrue((unrooted.htmlBundleState as EnvironmentHtmlBundleState.Loaded).bundle.warnings.isNotEmpty())

            vm.openFile(EnvironmentFileLocation("env-1", "/repo/index.html"), htmlBundleRoot = "/repo")
            val rooted = vm.state.first {
                it is EnvironmentPreviewState.File &&
                    it.location.path == "/repo/index.html" &&
                    it.htmlBundleRoot == "/repo" &&
                    it.htmlBundleState is EnvironmentHtmlBundleState.Loaded
            } as EnvironmentPreviewState.File
            val bundle = (rooted.htmlBundleState as EnvironmentHtmlBundleState.Loaded).bundle
            assertTrue(bundle.warnings.isEmpty())
            assertTrue(bundle.srcdoc.contains("body{margin:0}"))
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

    override suspend fun read(
        location: EnvironmentFileLocation,
        maxBytes: Long?,
        condition: FileReadCondition,
    ): EnvironmentFileRead {
        val kind = if (location.path.endsWith(".md")) EnvironmentFileKind.Markdown else EnvironmentFileKind.Text
        return EnvironmentFileRead.Content(
            EnvironmentFilePayload(
                canonicalPath = location.path,
                mimeType = if (kind == EnvironmentFileKind.Markdown) "text/markdown" else "text/plain",
                kind = kind,
                sizeBytes = 12L,
                textContent = "# Sample\nbody",
                contentSha256 = "0".repeat(64),
            ),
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
