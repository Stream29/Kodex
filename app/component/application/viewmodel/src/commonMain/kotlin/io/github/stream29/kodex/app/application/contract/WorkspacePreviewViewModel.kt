package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class WorkspacePreviewViewModelImpl(
    private val scope: CoroutineScope,
    private val port: WorkspaceFilesPort,
) : WorkspacePreviewViewModel {
    private val mutableState = MutableStateFlow<WorkspacePreviewState>(WorkspacePreviewState.Empty)
    override val state = mutableState.asStateFlow()
    private val mutableActivationRequests = MutableStateFlow(0L)
    override val activationRequests = mutableActivationRequests.asStateFlow()
    private val modes = mutableMapOf<Pair<String, String>, DocumentPreviewMode>()
    private var generation = 0L
    private var loadJob: Job? = null
    private var bundleJob: Job? = null
    private var localOpenJob: Job? = null

    override fun openFile(environmentId: String, environmentName: String?, rootDirectory: String, path: String) {
        if (!scope.isActive) return
        val target = WorkspaceFileTarget(environmentId, environmentName, rootDirectory, path)
        val current = currentFile()
        if (current == null || current.target != target || current.loadState is WorkspaceFileLoadState.Failed) readFile(target)
        mutableActivationRequests.value++
    }

    override fun retryFile() {
        if (scope.isActive) currentFile()?.let { readFile(it.target) }
    }

    override suspend fun saveText(original: WorkspaceFilePayload, text: String) {
        val file = currentFile()
        check(scope.isActive && file != null && file.payload() === original) { "The preview changed. Reopen the file." }
        val digest = checkNotNull(original.contentSha256)
        check(original.textContent != null)
        val request = generation
        val saved = port.writeText(file.target.environmentId, original.canonicalPath, digest, text)
        val current = currentFile(request) ?: return
        if (!scope.isActive || current.payload() !== original) return
        bundleJob?.cancel()
        val updated = current.copy(
            loadState = WorkspaceFileLoadState.Loaded(saved),
            htmlBundleState = WorkspaceHtmlBundleState.Idle,
        )
        mutableState.value = updated
        bundleIfNeeded(updated, saved, request)
    }

    override fun openReview(
        sourceAgentId: AgentId,
        sourceTitle: String,
        environmentName: String?,
        turnLabel: String,
        patches: List<WorkspaceReviewPatch>,
    ) {
        if (!scope.isActive || patches.isEmpty()) return
        replaceContent()
        mutableState.value = WorkspacePreviewState.Review(
            sourceAgentId, sourceTitle, environmentName, turnLabel,
            patches.map { it.copy(patches = it.patches.toList()) }, selectedIndex = 0,
        )
        mutableActivationRequests.value++
    }

    override fun selectReviewPatch(index: Int) {
        if (!scope.isActive) return
        val review = state.value as? WorkspacePreviewState.Review ?: return
        if (index in review.patches.indices) mutableState.value = review.copy(selectedIndex = index)
    }

    override fun setMode(mode: DocumentPreviewMode) {
        if (!scope.isActive) return
        val file = currentFile() ?: return
        val payload = file.payload() ?: return
        if (!payload.kind.isDocument() || file.documentMode == mode) return
        val key = file.target.environmentId to payload.canonicalPath
        if (mode == DocumentPreviewMode.Render) modes.remove(key) else modes[key] = mode
        val changed = file.copy(
            documentMode = mode,
            expandedInApp = file.expandedInApp && mode == DocumentPreviewMode.Render,
        )
        mutableState.value = changed
        bundleIfNeeded(changed, payload, generation)
    }

    override fun toggleExpanded() {
        if (!scope.isActive) return
        val file = currentFile() ?: return
        if (file.documentMode == DocumentPreviewMode.Render && file.htmlBundleState is WorkspaceHtmlBundleState.Loaded) {
            mutableState.value = file.copy(expandedInApp = !file.expandedInApp)
        }
    }

    override fun openHtmlLocally() {
        if (!scope.isActive) return
        val file = currentFile() ?: return
        if (file.payload()?.kind != WorkspaceFileKind.Html || file.openLocalState == WorkspaceOpenLocalState.Opening) return
        val target = file.target
        val request = generation
        mutableState.value = file.copy(openLocalState = WorkspaceOpenLocalState.Opening)
        localOpenJob = scope.launch(start = CoroutineStart.LAZY) {
            val opened = try {
                WorkspaceOpenLocalState.Finished(port.openLocally(target.environmentId, target.path))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                WorkspaceOpenLocalState.Failed(describeFrontendFailure(failure))
            }
            if (isActive) currentFile(request)?.let { mutableState.value = it.copy(openLocalState = opened) }
        }
        localOpenJob?.start()
    }

    private fun readFile(target: WorkspaceFileTarget) {
        val request = replaceContent()
        mutableState.value = WorkspacePreviewState.File(target)
        loadJob = scope.launch(start = CoroutineStart.LAZY) {
            val loaded = try {
                WorkspaceFileLoadState.Loaded(port.readFile(target.environmentId, target.path))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                WorkspaceFileLoadState.Failed(describeFrontendFailure(failure))
            }
            if (!isActive) return@launch
            val file = currentFile(request) ?: return@launch
            val payload = (loaded as? WorkspaceFileLoadState.Loaded)?.payload
            val mode = if (payload?.kind?.isDocument() == true) {
                modes[target.environmentId to payload.canonicalPath] ?: DocumentPreviewMode.Render
            } else DocumentPreviewMode.Render
            val updated = file.copy(loadState = loaded, documentMode = mode)
            mutableState.value = updated
            if (payload != null) bundleIfNeeded(updated, payload, request)
        }
        loadJob?.start()
    }

    private fun bundleIfNeeded(file: WorkspacePreviewState.File, payload: WorkspaceFilePayload, request: Long) {
        if (payload.kind != WorkspaceFileKind.Html || file.documentMode != DocumentPreviewMode.Render ||
            file.htmlBundleState != WorkspaceHtmlBundleState.Idle
        ) return
        val text = payload.textContent
        if (text == null) {
            mutableState.value = file.copy(htmlBundleState = WorkspaceHtmlBundleState.Failed("HTML source is unavailable."))
            return
        }
        val target = file.target
        mutableState.value = file.copy(htmlBundleState = WorkspaceHtmlBundleState.Loading)
        bundleJob = scope.launch(start = CoroutineStart.LAZY) {
            val bundled = try {
                WorkspaceHtmlBundleState.Loaded(
                    HtmlPreviewBundler.bundle(target.environmentId, target.rootDirectory, payload.canonicalPath, text, port),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                WorkspaceHtmlBundleState.Failed(describeFrontendFailure(failure))
            }
            if (isActive) currentFile(request)?.let { mutableState.value = it.copy(htmlBundleState = bundled) }
        }
        bundleJob?.start()
    }

    private fun replaceContent(): Long {
        generation++
        loadJob?.cancel()
        bundleJob?.cancel()
        localOpenJob?.cancel()
        loadJob = null
        bundleJob = null
        localOpenJob = null
        return generation
    }

    private fun currentFile() = state.value as? WorkspacePreviewState.File
    private fun currentFile(request: Long) = if (request == generation) currentFile() else null
    private fun WorkspacePreviewState.File.payload() = (loadState as? WorkspaceFileLoadState.Loaded)?.payload
    private fun WorkspaceFileKind.isDocument() = this == WorkspaceFileKind.Html || this == WorkspaceFileKind.Markdown
}
