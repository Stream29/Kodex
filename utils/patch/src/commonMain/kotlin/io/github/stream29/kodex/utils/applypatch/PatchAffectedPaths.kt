package io.github.stream29.kodex.utils.applypatch

public actual fun Patch.toAffectedPaths(): PatchAffectedPaths {
    val added = mutableListOf<String>()
    val modified = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    for (hunk in hunks) {
        when (hunk) {
            is AddFileHunk -> added += hunk.path
            is DeleteFileHunk -> deleted += hunk.path
            is UpdateFileHunk -> modified += (hunk.movePath ?: hunk.path)
        }
    }
    return PatchAffectedPaths(
        added = added,
        modified = modified,
        deleted = deleted,
    )
}
