package io.github.stream29.kodex.frontend.component.history.view.patch

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.app.history.contract.item.PatchHistoryItemTarget
import io.github.stream29.kodex.frontend.component.history.viewmodel.toPatchHistoryTarget
import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.DeleteFileHunk
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.UpdateFileChunk
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk

public actual fun Patch.toPendingPatchPresentation(): PatchPresentation =
    toPatchPresentation(
        action = PatchPresentationAction.Editing,
        target = toPatchPresentationTarget(),
        status = PatchPresentationStatus.Running,
    )

public actual fun StablePatch.toStablePatchPresentation(): PatchPresentation =
    when (val result = result) {
        is StablePatchToolExecutionResult.Success ->
            diff.toPatchPresentation(
                action = PatchPresentationAction.Edit,
                target = diff.toPatchPresentationTarget(),
                status = PatchPresentationStatus.Completed,
            )

        is StablePatchToolExecutionResult.Failure ->
            diff.toPatchPresentation(
                action = PatchPresentationAction.FailedToEdit,
                target = diff.toPatchPresentationTarget(),
                status = PatchPresentationStatus.Failed,
                failure = result.reason,
            )
    }

private fun Patch.toPatchPresentation(
    action: PatchPresentationAction,
    target: PatchPresentationTarget,
    status: PatchPresentationStatus,
    failure: String? = null,
): PatchPresentation =
    PatchPresentation(
        action = action,
        target = target,
        status = status,
        rawToolName = "apply_patch",
        lines = buildList {
            workdir?.takeIf(String::isNotBlank)?.let { workdir ->
                add(PatchPresentationLine("Working directory: $workdir", PatchPresentationLineKind.Metadata))
            }
            environmentId?.takeIf(String::isNotBlank)?.let { environmentId ->
                add(PatchPresentationLine("Environment: $environmentId", PatchPresentationLineKind.Metadata))
            }
            failure?.takeIf(String::isNotBlank)?.let { failure ->
                add(PatchPresentationLine("Error: $failure", PatchPresentationLineKind.Failure))
            }
            if (hunks.isEmpty()) {
                add(PatchPresentationLine("No patch hunks", PatchPresentationLineKind.Metadata))
            } else {
                appendPatchBody(this@toPatchPresentation)
            }
        },
    )

private fun Patch.toPatchPresentationTarget(): PatchPresentationTarget =
    when (val target = toPatchHistoryTarget()) {
        is PatchHistoryItemTarget.SingleFile -> PatchPresentationTarget.SingleFile(target.filename)
        is PatchHistoryItemTarget.FileCount -> PatchPresentationTarget.FileCount(target.count)
    }

private fun MutableList<PatchPresentationLine>.appendPatchBody(patch: Patch) {
    patch.hunks.forEach { hunk ->
        when (hunk) {
            is AddFileHunk -> {
                add(PatchPresentationLine("A ${hunk.path}", PatchPresentationLineKind.File))
                val lines = hunk.contents.splitToSequence('\n').iterator()
                while (lines.hasNext()) {
                    val line = lines.next()
                    if (line.isNotEmpty() || lines.hasNext()) {
                        add(PatchPresentationLine("+ $line", PatchPresentationLineKind.Addition))
                    }
                }
            }

            is DeleteFileHunk ->
                add(PatchPresentationLine("D ${hunk.path}", PatchPresentationLineKind.File))

            is UpdateFileHunk -> {
                val fileHeader = hunk.movePath?.let { destination ->
                    "R ${hunk.path} -> $destination"
                } ?: "M ${hunk.path}"
                add(PatchPresentationLine(fileHeader, PatchPresentationLineKind.File))
                hunk.chunks.forEach { chunk ->
                    appendPatchChunk(chunk)
                }
            }
        }
    }
}

private fun MutableList<PatchPresentationLine>.appendPatchChunk(chunk: UpdateFileChunk) {
    val chunkHeader = buildString {
        append("@@")
        chunk.changeContext?.takeIf(String::isNotBlank)?.let { context ->
            append(" $context")
        }
        if (chunk.isEndOfFile) {
            append(" (end of file)")
        }
    }
    add(PatchPresentationLine(chunkHeader, PatchPresentationLineKind.Context))
    appendPatchLineDiff(oldLines = chunk.oldLines, newLines = chunk.newLines)
}
