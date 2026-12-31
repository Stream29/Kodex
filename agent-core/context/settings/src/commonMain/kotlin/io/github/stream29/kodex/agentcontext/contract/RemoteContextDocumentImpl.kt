package io.github.stream29.kodex.agentcontext.contract

import io.github.stream29.kodex.env.protocol.EnvironmentControlJson

public actual fun orderContextDocuments(
    documents: List<RemoteContextDocument>,
): List<RemoteContextDocument> {
    if (documents.size <= 1) return documents
    val indexed = documents.mapIndexedTo(ArrayList(documents.size)) { index, document ->
        IndexedContextDocument(document, document.mergeGroupOrder(), index)
    }
    indexed.sortWith(ContextDocumentComparator)
    return indexed.map { it.document }
}

public actual fun mergeContextDocuments(
    current: List<RemoteContextDocument>,
    incoming: List<RemoteContextDocument>,
): List<RemoteContextDocument> = mergeContextDocumentsWithStatus(current, incoming).documents

public actual fun mergeContextDocumentsWithStatus(
    current: List<RemoteContextDocument>,
    incoming: List<RemoteContextDocument>,
): MergedContextDocuments {
    if (current.isEmpty() && incoming.isEmpty()) {
        return MergedContextDocuments(documents = emptyList(), tailDropped = false)
    }
    val ordered = ArrayList<IndexedContextDocument>(current.size + incoming.size)
    var order = 0
    for (document in current) {
        ordered += IndexedContextDocument(document, document.mergeGroupOrder(), order++)
    }
    for (document in incoming) {
        ordered += IndexedContextDocument(document, document.mergeGroupOrder(), order++)
    }
    ordered.sortWith(ContextDocumentComparator)

    // Compact JSON array framing reserves '[' and ']', plus one ',' before each entry after the first.
    var remainingBytes = MaxEncodedContextDocumentsBytes - 2
    val result = mutableListOf<RemoteContextDocument>()
    for (entry in ordered) {
        if (result.size >= MaxContextDocuments) break
        val separatorBytes = if (result.isEmpty()) 0 else 1
        val availableForDocument = remainingBytes - separatorBytes
        if (availableForDocument <= 0) break
        val document = entry.document
        if (document.minEncodedByteCount() > availableForDocument.toLong()) break
        val encodedBytes = EnvironmentControlJson.encodeToString(
            RemoteContextDocument.serializer(),
            document,
        ).encodeToByteArray().size
        if (encodedBytes > availableForDocument) break
        remainingBytes -= encodedBytes + separatorBytes
        result += document
    }
    return MergedContextDocuments(
        documents = result,
        tailDropped = result.size < ordered.size,
    )
}

private data class IndexedContextDocument(
    val document: RemoteContextDocument,
    val group: Int,
    val order: Int,
)

private val ContextDocumentComparator: Comparator<IndexedContextDocument> =
    compareBy<IndexedContextDocument> { it.group }
        .thenBy {
            if (it.group == GroupCustomUserInstructions || it.group == GroupCustomUserSkills) {
                it.document.customRootIndex ?: -1
            } else {
                0
            }
        }
        .thenBy { if (it.group == GroupCustomUserSkills) it.document.path else "" }
        .thenBy { it.order }

private fun RemoteContextDocument.mergeGroupOrder(): Int = when (kind) {
    KindAgentsMd, KindAgentsOverrideMd -> when {
        scope != ScopeUser -> GroupProjectInstructions
        customRootIndex == null -> GroupBuiltInUserInstructions
        else -> GroupCustomUserInstructions
    }
    KindSkill -> when {
        scope != ScopeUser -> GroupProjectSkills
        customRootIndex == null -> GroupBuiltInUserSkills
        else -> GroupCustomUserSkills
    }
    else -> GroupOther
}

private fun RemoteContextDocument.minEncodedByteCount(): Long =
    path.length.toLong() +
        scope.length.toLong() +
        kind.length.toLong() +
        content.length.toLong() +
        (environmentId?.length?.toLong() ?: 0L) +
        (environmentName?.length?.toLong() ?: 0L)

private const val ScopeUser: String = "user"
private const val KindAgentsMd: String = "agents_md"
private const val KindAgentsOverrideMd: String = "agents_override_md"
private const val KindSkill: String = "skill"
private const val GroupBuiltInUserInstructions: Int = 0
private const val GroupCustomUserInstructions: Int = 1
private const val GroupProjectInstructions: Int = 2
private const val GroupBuiltInUserSkills: Int = 3
private const val GroupCustomUserSkills: Int = 4
private const val GroupProjectSkills: Int = 5
private const val GroupOther: Int = 6
