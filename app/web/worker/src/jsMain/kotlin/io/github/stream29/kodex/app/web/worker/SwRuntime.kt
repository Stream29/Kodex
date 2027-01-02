package io.github.stream29.kodex.app.web.worker

import io.github.stream29.kodex.frontend.webshell.BoundedPortReply
import io.github.stream29.kodex.frontend.webshell.CLIENT_QUERY_TIMEOUT_MS
import io.github.stream29.kodex.frontend.webshell.PushQuestionTarget
import io.github.stream29.kodex.frontend.webshell.PushWindowReply
import io.github.stream29.kodex.frontend.webshell.SHELL_SCHEMA_VERSION
import io.github.stream29.kodex.frontend.webshell.ValidatedWebManifest
import io.github.stream29.kodex.frontend.webshell.WebAssetRecord
import io.github.stream29.kodex.frontend.webshell.canCommitStagedRelease
import io.github.stream29.kodex.frontend.webshell.canRevokeStalePointer
import io.github.stream29.kodex.frontend.webshell.canonicalAssetUrl
import io.github.stream29.kodex.frontend.webshell.computeGcProtectedReleases
import io.github.stream29.kodex.frontend.webshell.computePointerSafe
import io.github.stream29.kodex.frontend.webshell.formatPushQuestionToken
import io.github.stream29.kodex.frontend.webshell.isHex64
import io.github.stream29.kodex.frontend.webshell.isStartupSwAsset
import io.github.stream29.kodex.frontend.webshell.isSwCacheableAsset
import io.github.stream29.kodex.frontend.webshell.isUrlInScope
import io.github.stream29.kodex.frontend.webshell.isValidMermaidEngineAsset
import io.github.stream29.kodex.frontend.webshell.parsePushQuestionTarget
import io.github.stream29.kodex.frontend.webshell.parsePushWindowReply
import io.github.stream29.kodex.frontend.webshell.resolveBoundedPortReply
import io.github.stream29.kodex.frontend.webshell.resolvePushNotificationDisplay
import io.github.stream29.kodex.frontend.webshell.selectPushWindowIndex
import io.github.stream29.kodex.frontend.webshell.shouldInterceptNavigationPath
import kotlin.js.JSON
import kotlin.js.Json
import kotlin.js.Promise
import kotlin.js.json
import kotlin.js.unsafeCast

private class StageEntry(val release: String? = null) {
    var pendingFontBuffers: MutableMap<String, MutableList<SwArrayBuffer>> = mutableMapOf()
    var acceptingFonts: Boolean = true
    lateinit var stagePromise: Promise<StageOutcome>
    var gcPromise: Promise<Unit>? = null
}

private class StageOutcome(
    val ok: Boolean,
    val release: String? = null,
    val committed: Boolean? = null,
    val staged: Boolean? = null,
    val alreadyCommitted: Boolean = false,
    val reason: String? = null,
    val serverRelease: String? = null,
) {
    fun toJson(): Json = json("ok" to ok).apply {
        if (release != null) this["release"] = release
        if (committed != null) this["committed"] = committed
        if (staged != null) this["staged"] = staged
        if (alreadyCommitted) this["alreadyCommitted"] = true
        if (reason != null) this["reason"] = reason
        if (serverRelease != null) this["serverRelease"] = serverRelease
    }
}

private class RevalidateOutcome(
    val revoked: Boolean,
    val pointerSafe: Boolean,
    val currentRelease: String? = null,
    val includeCurrentRelease: Boolean = true,
    val previousRelease: String? = null,
    val serverRelease: String? = null,
    val reason: String? = null,
) {
    fun toJson(): Json = json("revoked" to revoked, "pointerSafe" to pointerSafe).apply {
        if (previousRelease != null) this["previousRelease"] = previousRelease
        if (serverRelease != null) this["serverRelease"] = serverRelease
        if (includeCurrentRelease) this["currentRelease"] = currentRelease
        if (reason != null) this["reason"] = reason
    }
}

private class GcClientSnapshot(
    val knownIdsBeforeMatch: Set<String>,
    val versionBeforeMatch: Long,
    val liveIds: Set<String>,
    val discoveredReleases: Map<String, String>,
    val retainAllConservatively: Boolean,
)

private class SelectedQuestionWindow(val client: SwClient, val action: PushWindowReply)
private class DeliveryStart(val completion: Promise<Any?>) // Prevents Promise assimilation in questionDelivery.
private class ScopedUrlResult(val url: String? = null, val errorReason: String? = null)

internal class SwRuntime(private val store: SwShellStore) {
    private var pointerChain: Promise<Unit> = Promise.resolve(Unit)
    private var pointerEpoch: Long = 0L
    private var protectionVersion: Long = 0L
    private val activeStagingReleases: MutableMap<String, Int> = mutableMapOf()
    private val inFlightStages: MutableMap<String, StageEntry> = mutableMapOf()
    private val inFlightFetches: MutableMap<String, Promise<Boolean>> = mutableMapOf()
    private val activeAssetWriteUrls: MutableMap<String, Int> = mutableMapOf()
    private val clientReleaseMap: MutableMap<String, String> = mutableMapOf()
    private val clientReleaseVersion: MutableMap<String, Long> = mutableMapOf()
    private val repairedKeyBudget: MutableSet<String> = mutableSetOf()
    private val forceReloadUrls: MutableSet<String> = mutableSetOf()
    private var questionDelivery: Promise<Unit> = Promise.resolve(Unit)

    private fun recordClientRelease(clientId: String, release: String) {
        clientReleaseMap[clientId] = release
        clientReleaseVersion[clientId] = ++protectionVersion
    }

    private fun retainStagingRelease(release: String) {
        activeStagingReleases.retainKey(release)
        protectionVersion++
    }

    private fun retainAssetWriteUrl(canonicalUrl: String) {
        activeAssetWriteUrls.retainKey(canonicalUrl)
        protectionVersion++
    }

    private fun liveCandidateReleases(): Set<String> = buildSet {
        addAll(activeStagingReleases.keys)
        for (entry in inFlightStages.values) {
            entry.release?.takeIf(::isHex64)?.let(::add)
        }
    }

    private fun <T> serializePointerWrite(task: suspend () -> T): Promise<T> {
        val previous = pointerChain
        val next = swPromise {
            runIgnoring { previous.await() }
            task()
        }
        pointerChain = next.ignoreErrors()
        return next
    }

    private suspend fun writeCurrentPointerLocked(metaCache: SwCache, release: String) {
        metaCache.put(store.currentKey, store.freshJsonResponse(json("schema" to SHELL_SCHEMA_VERSION, "release" to release))).await()
        pointerEpoch++
        protectionVersion++
    }

    private suspend fun deleteCurrentPointerLocked(metaCache: SwCache): Boolean {
        val deleted = metaCache.delete(store.currentKey).await()
        pointerEpoch++
        return deleted
    }

    private suspend fun writeInLockWithQuotaRetry(release: String, write: suspend () -> Unit): String? = try {
        write()
        null
    } catch (error: Throwable) {
        if (!isQuotaError(error)) "storage-error"
        else {
            runIgnoring { runGcSweepLocked(null, listOf(release)) }
            try { write(); null } catch (_: Throwable) { "quota-exceeded" }
        }
    }

    private fun resolveInScopeUrl(rawUrl: Any?): ScopedUrlResult {
        if (rawUrl !is String) return ScopedUrlResult(errorReason = "invalid-url")
        val parsed = parseUrlOrNull(rawUrl, store.scopeHref) ?: return ScopedUrlResult(errorReason = "bad-url")
        return if (parsed.origin == store.scopeUrl.origin && parsed.href.startsWith(store.scopeHref)) {
            ScopedUrlResult(url = parsed.href)
        } else ScopedUrlResult(errorReason = "out-of-scope")
    }

    private suspend fun findAssetInSnapshots(canonicalUrl: String): FoundSnapshotAsset? {
        val metaCache = store.openShellCachesIfExist()?.metaCache ?: return null
        val ordered = LinkedHashSet<String>()
        store.readCurrentRelease(metaCache)?.let(ordered::add)
        ordered.addAll(activeStagingReleases.keys)
        ordered.addAll(store.listSnapshotReleases(metaCache))
        for (release in ordered) {
            val snapshot = store.readSnapshotMeta(metaCache, release) ?: continue
            val asset = snapshot.model.assets.firstOrNull { isSwCacheableAsset(it) && canonicalAssetUrl(it.url, store.scopeHref) == canonicalUrl }
            if (asset != null) return FoundSnapshotAsset(release, asset)
        }
        return null
    }

    private fun clientIsInScope(source: SwClient?): Boolean =
        source?.url?.let { isUrlInScope(it, store.scopeHref) } == true

    private fun isGcEntryWindow(client: SwClient): Boolean {
        if (!clientIsInScope(client)) return false
        val url = client.url?.let { parseUrlOrNull(it) } ?: return false
        return (url.pathname == store.scopePath || url.pathname == "${store.scopePath}index.html") && !url.searchParams.has("device")
    }

    private fun queryClientRelease(client: SwClient): Promise<BoundedPortReply<String>> = Promise { resolve, _ ->
        var settled = false
        var channel: SwMessageChannel? = null
        var timerId: Int? = null
        fun finish(timedOut: Boolean, release: String?) {
            if (settled) return
            settled = true
            timerId?.let { clearTimeout(it) }
            channel?.port1?.let { port ->
                port.onmessage = null
                port.onmessageerror = null
                runIgnoring { port.close() }
            }
            resolve(resolveBoundedPortReply(timedOut, release))
        }
        timerId = setTimeout({ finish(true, null) }, CLIENT_QUERY_TIMEOUT_MS)
        try {
            val created = SwMessageChannel().also { channel = it }
            created.port1.onmessage = { evt ->
                val rel = asJsObjectOrNull(evt.data)?.get("release") as? String
                finish(false, rel?.takeIf(::isHex64))
            }
            created.port1.onmessageerror = { finish(true, null) }
            client.postMessage(json("type" to "query-active-release"), arrayOf(created.port2))
        } catch (_: Throwable) {
            runIgnoring { channel?.port2?.close() }
            finish(true, null)
        }
    }

    private suspend fun collectGcClientSnapshot(): GcClientSnapshot {
        val versionBeforeMatch = protectionVersion
        val knownIdsBeforeMatch = clientReleaseMap.keys.toSet()
        val windows = SwSelf.clients.matchAll(json("type" to "window", "includeUncontrolled" to true)).await()
        val liveClients = windows.filter(::isGcEntryWindow)
        val liveIds = liveClients.mapNotNull { it.id }.toSet()
        val discovered = mutableMapOf<String, String>()
        var retainAll = false

        val unknown = liveClients.mapNotNull { c -> c.id?.takeIf { it !in clientReleaseMap }?.let { it to c } }
        val replies = if (unknown.isEmpty()) emptyArray() else Promise.all(
            unknown.map { (id, client) -> swPromise { id to queryClientRelease(client).await() } }.toTypedArray(),
        ).await()
        var controlledIds: Set<String>? = null
        for ((id, reply) in replies) {
            val rel = reply.value
            if (!reply.timedOut && rel != null && isHex64(rel)) {
                discovered[id] = rel
            } else if (id !in clientReleaseMap) {
                if (controlledIds == null) {
                    controlledIds = SwSelf.clients.matchAll(json("type" to "window")).await().mapNotNull { it.id }.toSet()
                }
                if (id in controlledIds) retainAll = true
            }
        }
        val staleKnownIds = knownIdsBeforeMatch.filterTo(mutableSetOf()) { id ->
            id !in liveIds && (clientReleaseVersion[id] ?: 0L) <= versionBeforeMatch
        }
        return GcClientSnapshot(staleKnownIds, versionBeforeMatch, liveIds, discovered, retainAll)
    }

    private suspend fun runGcSweepLocked(snapshot: GcClientSnapshot?, extraPinned: Collection<String> = emptyList()): Json {
        val opened = store.openShellCachesIfExist() ?: return json("skipped" to true)
        var retainAll = false
        if (snapshot != null) {
            for ((id, rel) in snapshot.discoveredReleases) if (id !in clientReleaseMap) recordClientRelease(id, rel)
            for (id in snapshot.knownIdsBeforeMatch) {
                if (
                    id !in snapshot.liveIds &&
                    id !in snapshot.discoveredReleases &&
                    (clientReleaseVersion[id] ?: 0L) <= snapshot.versionBeforeMatch
                ) {
                    clientReleaseMap.remove(id)
                    clientReleaseVersion.remove(id)
                }
            }
            retainAll = snapshot.retainAllConservatively
        } else {
            for (client in SwSelf.clients.matchAll(json("type" to "window")).await()) {
                if (isGcEntryWindow(client) && (client.id == null || client.id !in clientReleaseMap)) {
                    retainAll = true
                    break
                }
            }
        }

        val current = store.readCurrentRelease(opened.metaCache)
        val allReleases = store.listSnapshotReleases(opened.metaCache)
        val pinned = mutableSetOf<String>()
        val pinnedUrls = mutableSetOf<String>()
        val scannedSnapReleases = mutableSetOf<String>()
        val savedSnapMetas = mutableMapOf<String, ValidatedWebManifest>()
        val deletedSnapBackups = mutableMapOf<String, Pair<String?, SwUint8Array?>>()
        val actuallyRemovedSnapshots = mutableSetOf<String>()
        val deletedObjectUrls = mutableSetOf<String>()
        var abortObjectSweep = false

        suspend fun restoreSnapshotBackup(release: String, restoreHtml: Boolean) {
            val backup = deletedSnapBackups.remove(release) ?: return
            backup.first?.let { metaText ->
                opened.metaCache.put(
                    store.snapshotMetaKey(release),
                    SwResponse(
                        metaText,
                        json("status" to 200, "headers" to json("Content-Type" to "application/json; charset=utf-8", "Cache-Control" to "no-store")),
                    ),
                ).await()
            }
            if (restoreHtml) {
                backup.second?.let { htmlBytes ->
                    opened.metaCache.put(store.snapshotHtmlKey(release), store.freshHtmlResponse(htmlBytes, release)).await()
                }
            }
            actuallyRemovedSnapshots.remove(release)
        }

        suspend fun mergeLiveProtection(includeUrls: Boolean): Long {
            while (true) {
                val startVersion = protectionVersion
                val latest = computeGcProtectedReleases(current, liveCandidateReleases(), clientReleaseMap.values, extraPinned)
                pinned.addAll(latest)
                if (retainAll) pinned.addAll(allReleases)
                pinnedUrls.addAll(inFlightFetches.keys)
                pinnedUrls.addAll(activeAssetWriteUrls.keys)
                if (includeUrls) {
                    val toScan = pinned.filter { it !in scannedSnapReleases }
                    for (r in toScan) {
                        val snap = store.readSnapshotMeta(opened.metaCache, r) ?: savedSnapMetas[r]
                        scannedSnapReleases.add(r)
                        if (snap != null) {
                            val releaseUrls = snap.model.assets.mapNotNull { a ->
                                if (isSwCacheableAsset(a)) canonicalAssetUrl(a.url, store.scopeHref) else null
                            }
                            pinnedUrls.addAll(releaseUrls)
                            if (r in deletedSnapBackups && releaseUrls.none { it in deletedObjectUrls }) {
                                restoreSnapshotBackup(r, restoreHtml = true)
                            }
                        } else {
                            abortObjectSweep = true
                        }
                    }
                }
                if (protectionVersion == startVersion) return startVersion
            }
        }

        var syncedVersion = mergeLiveProtection(includeUrls = false)
        for (r in allReleases) {
            if (protectionVersion != syncedVersion) syncedVersion = mergeLiveProtection(includeUrls = false)
            if (r in pinned) continue
            val savedMeta = store.readSnapshotMeta(opened.metaCache, r)
            if (savedMeta != null) savedSnapMetas[r] = savedMeta
            val metaText = opened.metaCache.match(store.snapshotMetaKey(r)).await()?.text()?.await()
            val htmlBytes = opened.metaCache.match(store.snapshotHtmlKey(r)).await()?.let { SwUint8Array(it.arrayBuffer().await()) }
            if (protectionVersion != syncedVersion) syncedVersion = mergeLiveProtection(includeUrls = false)
            if (r in pinned) continue
            deletedSnapBackups[r] = metaText to htmlBytes
            opened.metaCache.delete(store.snapshotMetaKey(r)).await()
            if (protectionVersion != syncedVersion) syncedVersion = mergeLiveProtection(includeUrls = false)
            if (r in pinned) {
                restoreSnapshotBackup(r, restoreHtml = false)
                continue
            }
            opened.metaCache.delete(store.snapshotHtmlKey(r)).await()
            if (protectionVersion != syncedVersion) syncedVersion = mergeLiveProtection(includeUrls = false)
            if (r in pinned) {
                restoreSnapshotBackup(r, restoreHtml = true)
                continue
            }
            actuallyRemovedSnapshots.add(r)
        }

        syncedVersion = mergeLiveProtection(includeUrls = true)
        var removedObjects = 0
        if (!abortObjectSweep) {
            val objKeys = opened.objCache.keys().await()
            for (req in objKeys) {
                if (protectionVersion != syncedVersion) syncedVersion = mergeLiveProtection(includeUrls = true)
                if (abortObjectSweep) break
                if (req.url in pinnedUrls) continue
                opened.objCache.delete(req).await()
                deletedObjectUrls.add(req.url)
                removedObjects++
            }
        }
        return json(
            "skipped" to false, "retainAllConservatively" to retainAll,
            "pinnedReleases" to pinned.toTypedArray(), "removedSnapshots" to actuallyRemovedSnapshots.size, "removedObjects" to removedObjects,
        )
    }

    private suspend fun runMarkAndSweepGc(extraPinned: Collection<String> = emptyList()): Json {
        val snapshot = collectGcClientSnapshot()
        return serializePointerWrite { runGcSweepLocked(snapshot, extraPinned) }.await()
    }

    private suspend fun putVerifiedObject(
        objCache: SwCache, canonicalUrl: String, asset: WebAssetRecord,
        bytesOrBuffer: Any, byteLength: Int, pinnedReleases: Collection<String>,
    ) {
        suspend fun putOnce() = objCache.put(canonicalUrl, store.verifiedObjectResponse(asset, bytesOrBuffer, byteLength)).await()
        try {
            putOnce()
        } catch (error: Throwable) {
            if (!isQuotaError(error)) throw error
            runMarkAndSweepGc(pinnedReleases)
            putOnce()
        }
    }

    private suspend fun storeVerifiedFontBuffer(
        objCache: SwCache, canonicalUrl: String, asset: WebAssetRecord,
        rawBuffer: SwArrayBuffer, pinnedReleases: Collection<String>,
    ): Boolean {
        if (!store.hasWebCrypto() || asset.mime != "font/ttf" || !asset.role.startsWith("startup-font-")) return false
        if (rawBuffer.byteLength.toLong() != asset.bytes || store.sha256Hex(rawBuffer) != asset.sha256) return false
        retainAssetWriteUrl(canonicalUrl)
        return try {
            putVerifiedObject(objCache, canonicalUrl, asset, rawBuffer, rawBuffer.byteLength, pinnedReleases)
            true
        } catch (_: Throwable) {
            false
        } finally {
            activeAssetWriteUrls.releaseKey(canonicalUrl)
        }
    }

    private fun extractFontBuffers(raw: Any?): Map<String, SwArrayBuffer>? {
        val obj = asJsObjectOrNull(raw) ?: return null
        val out = mutableMapOf<String, SwArrayBuffer>()
        for (url in SwObject.keys(obj)) {
            val buf = obj[url]
            if (buf is SwArrayBuffer) out[url] = buf
        }
        return out.ifEmpty { null }
    }

    private fun enqueueFontBuffers(entry: StageEntry, fontBuffers: Map<String, SwArrayBuffer>?) {
        if (!entry.acceptingFonts || fontBuffers == null) return
        for ((url, buf) in fontBuffers) entry.pendingFontBuffers.getOrPut(url) { mutableListOf() }.add(buf)
    }

    private fun closeStageEntry(stageKey: String?, entry: StageEntry) {
        entry.acceptingFonts = false
        entry.pendingFontBuffers.clear()
        if (stageKey != null && inFlightStages[stageKey] === entry) inFlightStages.remove(stageKey)
    }

    private suspend fun fillSingleStartupAsset(
        objCache: SwCache, canonicalUrl: String, asset: WebAssetRecord,
        firstVisitUncontrolled: Boolean = false, stageEntry: StageEntry? = null,
        cacheMode: String = "default", pinnedReleases: Collection<String> = emptyList(),
    ): Boolean {
        if (objCache.match(canonicalUrl).await() != null) {
            stageEntry?.pendingFontBuffers?.remove(canonicalUrl)
            return true
        }
        for (buf in stageEntry?.pendingFontBuffers?.remove(canonicalUrl).orEmpty()) {
            if (storeVerifiedFontBuffer(objCache, canonicalUrl, asset, buf, pinnedReleases)) return true
        }
        if (cacheMode != "reload") inFlightFetches[canonicalUrl]?.let { return it.await() }

        val runFetch = swPromise {
            retainAssetWriteUrl(canonicalUrl)
            try {
                val bytes = store.fetchVerifiedObject(canonicalUrl, asset, cacheMode, firstVisitUncontrolled)
                putVerifiedObject(objCache, canonicalUrl, asset, bytes, bytes.byteLength, pinnedReleases)
                true
            } catch (_: Throwable) {
                false
            } finally {
                activeAssetWriteUrls.releaseKey(canonicalUrl)
            }
        }
        if (cacheMode == "default" && !firstVisitUncontrolled) {
            inFlightFetches[canonicalUrl] = runFetch
            protectionVersion++
            val cleanup = { if (inFlightFetches[canonicalUrl] === runFetch) inFlightFetches.remove(canonicalUrl); Unit }
            runFetch.then({ cleanup() }, { cleanup() })
        }
        return runFetch.await()
    }

    private suspend fun tryCommitReleasePointer(metaCache: SwCache, objCache: SwCache, release: String): Boolean {
        if (store.checkNavAdmissible(metaCache, objCache, release) == null) return false
        val epochBefore = pointerEpoch
        val fresh = tryOrNull { store.fetchFreshManifest() } ?: return false
        if (fresh.release != release) return false

        return serializePointerWrite {
            val currentNow = if (pointerEpoch != epochBefore) store.readCurrentRelease(metaCache) else null
            if (!canCommitStagedRelease(epochBefore, pointerEpoch, currentNow, release)) return@serializePointerWrite false
            if (store.checkNavAdmissible(metaCache, objCache, release) == null) return@serializePointerWrite false
            if (pointerEpoch != epochBefore) return@serializePointerWrite true
            writeInLockWithQuotaRetry(release) { writeCurrentPointerLocked(metaCache, release) } == null
        }.await()
    }

    private suspend fun performStageAndMaybeCommitRelease(
        expectedRelease: String?, expectedProtocol: String?, firstVisitUncontrolled: Boolean,
        stageKey: String?, stageEntry: StageEntry,
    ): StageOutcome {
        if (expectedRelease != null && expectedProtocol != null) {
            val opened = store.openShellCachesIfExist()
            if (opened != null && store.readCurrentRelease(opened.metaCache) == expectedRelease) {
                val admissible = store.checkNavAdmissible(opened.metaCache, opened.objCache, expectedRelease)
                if (admissible != null && admissible.snapshot.model.protocol == expectedProtocol) {
                    closeStageEntry(stageKey, stageEntry)
                    return StageOutcome(ok = true, release = expectedRelease, committed = true, staged = false, alreadyCommitted = true)
                }
            }
        }

        val fresh = tryOrNull { store.fetchFreshManifest() } ?: return StageOutcome(ok = false, reason = "manifest-unavailable")
        if (expectedRelease != null && fresh.release != expectedRelease) {
            return StageOutcome(ok = false, reason = "release-changed", serverRelease = fresh.release)
        }
        if (expectedProtocol != null && fresh.model.protocol != expectedProtocol) {
            return StageOutcome(ok = false, reason = "protocol-changed", serverRelease = fresh.release)
        }
        val expectedIndexSha = fresh.indexSha256 ?: return StageOutcome(ok = false, reason = "index-verify-failed")
        val release = fresh.release
        retainStagingRelease(release)
        return try {
            val htmlBytes = tryOrNull { store.fetchVerifiedIndexHtml(release, expectedIndexSha) }
                ?: return StageOutcome(ok = false, reason = "index-verify-failed")
            val opened = store.openShellCachesForWrite()
            val existingKeys = opened.objCache.keys().await().mapTo(mutableSetOf()) { it.url }
            val missingBytes = fresh.startupAssets.sumOf { asset ->
                val u = canonicalAssetUrl(asset.url, store.scopeHref)
                if (u != null && u in existingKeys) 0L else asset.bytes
            }
            val needed = missingBytes + htmlBytes.byteLength.toLong()
            if (!store.hasStorageHeadroom(needed)) {
                runMarkAndSweepGc(listOf(release))
                if (!store.hasStorageHeadroom(needed)) return StageOutcome(ok = false, reason = "quota-tight")
            }

            val snapErr = serializePointerWrite {
                writeInLockWithQuotaRetry(release) {
                    opened.metaCache.put(
                        store.snapshotMetaKey(release),
                        store.freshJsonResponse(json("schema" to SHELL_SCHEMA_VERSION, "release" to release, "indexSha256" to expectedIndexSha, "model" to store.modelToJson(fresh.model))),
                    ).await()
                    opened.metaCache.put(store.snapshotHtmlKey(release), store.freshHtmlResponse(htmlBytes, release)).await()
                }
            }.await()
            if (snapErr != null) return StageOutcome(ok = false, reason = snapErr)

            val ordered = fresh.startupAssets.sortedBy { if (isValidMermaidEngineAsset(it)) 1 else 0 }
            val fillResults = runWithConcurrency(ordered, STAGE_ASSET_CONCURRENCY) { asset, _ ->
                val u = canonicalAssetUrl(asset.url, store.scopeHref) ?: return@runWithConcurrency false
                fillSingleStartupAsset(opened.objCache, u, asset, firstVisitUncontrolled, stageEntry, "default", listOf(release))
            }
            var committed = fillResults.all { it } && tryCommitReleasePointer(opened.metaCache, opened.objCache, release)

            if (!committed && stageEntry.pendingFontBuffers.isNotEmpty()) {
                val fontsByUrl = fresh.startupAssets
                    .filter { it.mime == "font/ttf" && it.role.startsWith("startup-font-") }
                    .mapNotNull { a -> canonicalAssetUrl(a.url, store.scopeHref)?.let { it to a } }.toMap()
                while (!committed && stageEntry.pendingFontBuffers.isNotEmpty()) {
                    val batch = stageEntry.pendingFontBuffers
                    stageEntry.pendingFontBuffers = mutableMapOf()
                    var wroteAny = false
                    for ((url, candidates) in batch) {
                        val asset = fontsByUrl[url] ?: continue
                        if (opened.objCache.match(url).await() != null) continue
                        if (candidates.any { storeVerifiedFontBuffer(opened.objCache, url, asset, it, listOf(release)) }) wroteAny = true
                    }
                    if (wroteAny || store.allStartupAssetsPresent(opened.objCache, fresh.startupAssets)) {
                        committed = tryCommitReleasePointer(opened.metaCache, opened.objCache, release)
                    }
                }
            }
            closeStageEntry(stageKey, stageEntry)
            StageOutcome(ok = true, release = release, committed = committed, staged = !committed)
        } finally {
            activeStagingReleases.releaseKey(release)
        }
    }

    private suspend fun awaitStageFinish(entry: StageEntry, deferGc: Boolean): StageOutcome {
        val result = entry.stagePromise.await()
        val release = result.release
        if (!deferGc && result.ok && release != null && !result.alreadyCommitted) {
            val gc = entry.gcPromise ?: swPromise { runIgnoring { runMarkAndSweepGc(listOf(release)) } }.also { entry.gcPromise = it }
            gc.await()
        }
        return result
    }

    private suspend fun stageAndMaybeCommitRelease(
        expectedRelease: String?, expectedProtocol: String?, firstVisitUncontrolled: Boolean,
        fontBuffers: Map<String, SwArrayBuffer>?, deferGc: Boolean = false,
    ): StageOutcome {
        if (!store.hasWebCrypto()) return StageOutcome(ok = false, reason = "no-webcrypto")
        val stageKey = if (expectedRelease != null && expectedProtocol != null) {
            JSON.stringify(arrayOf(expectedRelease, expectedProtocol, if (firstVisitUncontrolled) "u" else "f"))
        } else null
        if (stageKey != null) {
            val existing = inFlightStages[stageKey]
            if (existing != null && existing.acceptingFonts) {
                enqueueFontBuffers(existing, fontBuffers)
                return awaitStageFinish(existing, deferGc)
            }
        }
        // Occupy single-flight slot synchronously before any async CacheStorage checks.
        val entry = StageEntry(expectedRelease?.takeIf(::isHex64))
        enqueueFontBuffers(entry, fontBuffers)
        if (stageKey != null) {
            inFlightStages[stageKey] = entry
            protectionVersion++
        }
        entry.stagePromise = swPromise {
            try {
                performStageAndMaybeCommitRelease(expectedRelease, expectedProtocol, firstVisitUncontrolled, stageKey, entry)
            } finally {
                closeStageEntry(stageKey, entry)
            }
        }
        return awaitStageFinish(entry, deferGc)
    }

    private suspend fun handleRevalidateRelease(currentDocRelease: String?): RevalidateOutcome {
        val docRel = currentDocRelease?.takeIf(::isHex64)
        if (!store.hasWebCrypto()) return RevalidateOutcome(false, false, includeCurrentRelease = false, reason = "no-webcrypto")
        val metaCache = store.openShellCachesIfExist()?.metaCache ?: return RevalidateOutcome(
            false, computePointerSafe(null, docRel, noCacheOrCurrent = true), currentRelease = null, reason = "no-cache",
        )
        store.readCurrentRelease(metaCache) ?: return RevalidateOutcome(
            false, computePointerSafe(null, docRel, noCacheOrCurrent = true), currentRelease = null, reason = "no-current",
        )
        val epochBefore = pointerEpoch
        val fresh = try {
            store.fetchFreshManifest()
        } catch (_: Throwable) {
            val now = store.readCurrentRelease(metaCache)
            return RevalidateOutcome(false, computePointerSafe(now, docRel), currentRelease = now, reason = "fetch-failed")
        } ?: run {
            val now = store.readCurrentRelease(metaCache)
            return RevalidateOutcome(false, computePointerSafe(now, docRel), currentRelease = now, reason = "manifest-invalid")
        }
        return serializePointerWrite {
            val now = store.readCurrentRelease(metaCache) ?: return@serializePointerWrite RevalidateOutcome(
                false, computePointerSafe(null, docRel, noCacheOrCurrent = true), currentRelease = null,
                serverRelease = fresh.release, reason = "no-current",
            )
            if (canRevokeStalePointer(epochBefore, pointerEpoch, fresh.release, now)) {
                deleteCurrentPointerLocked(metaCache)
                RevalidateOutcome(true, computePointerSafe(null, docRel, revoked = true), currentRelease = null, previousRelease = now, serverRelease = fresh.release)
            } else {
                RevalidateOutcome(false, computePointerSafe(now, docRel), currentRelease = now, serverRelease = fresh.release)
            }
        }.await()
    }

    private suspend fun handlePrepareUpdate(release: String?, protocol: String?, currentRelease: String?): Json {
        if (!store.hasWebCrypto()) {
            return json("ok" to false, "mode" to "failed", "committed" to false, "pointerSafe" to false, "reason" to "no-webcrypto")
        }
        val targetRel = release?.takeIf(::isHex64)
        val targetProto = protocol?.takeIf { it.trim().isNotEmpty() }
        val docRel = currentRelease?.takeIf(::isHex64)
        if (targetRel == null || docRel == null || targetRel == docRel || targetProto == null) {
            return json("ok" to false, "mode" to "rejected", "committed" to false, "pointerSafe" to false, "reason" to "same-or-invalid-release")
        }
        val staged = stageAndMaybeCommitRelease(targetRel, targetProto, firstVisitUncontrolled = false, fontBuffers = null, deferGc = true)
        if (staged.ok && staged.committed == true && staged.release == targetRel) {
            return json("ok" to true, "mode" to "committed", "committed" to true, "pointerSafe" to true, "serverRelease" to targetRel, "protocol" to targetProto)
        }
        val reval = handleRevalidateRelease(docRel)
        return json(
            "ok" to false, "mode" to if (reval.pointerSafe) "revoked" else "failed",
            "committed" to false, "pointerSafe" to reval.pointerSafe, "revoked" to reval.revoked,
            "currentRelease" to reval.currentRelease, "serverRelease" to (reval.serverRelease ?: staged.serverRelease),
            "reason" to (staged.reason ?: reval.reason ?: "stage-not-committed"),
        )
    }

    private suspend fun handleInvalidateAsset(rawUrl: Any?): Json {
        val resolved = resolveInScopeUrl(rawUrl)
        val canonicalUrl = resolved.url ?: return json("ok" to false, "reason" to resolved.errorReason)
        findAssetInSnapshots(canonicalUrl) ?: return json("ok" to false, "reason" to "unknown-asset")
        return serializePointerWrite {
            val opened = store.openShellCachesIfExist() ?: return@serializePointerWrite json("ok" to true, "deleted" to false)
            val deleted = opened.objCache.delete(canonicalUrl).await()
            forceReloadUrls.add(canonicalUrl)
            val current = store.readCurrentRelease(opened.metaCache)
            if (current != null) {
                val snap = store.readSnapshotMeta(opened.metaCache, current)
                if (snap?.startupAssets?.any { canonicalAssetUrl(it.url, store.scopeHref) == canonicalUrl } == true) {
                    deleteCurrentPointerLocked(opened.metaCache)
                }
            }
            json("ok" to true, "deleted" to deleted, "url" to canonicalUrl)
        }.await()
    }

    private suspend fun handleBoundedRepairAsset(rawUrl: Any?, requestedRelease: String?): Json {
        if (!store.hasWebCrypto()) return json("ok" to false, "repaired" to false, "reason" to "no-webcrypto")
        val resolved = resolveInScopeUrl(rawUrl)
        val canonicalUrl = resolved.url ?: return json("ok" to false, "repaired" to false, "reason" to resolved.errorReason)
        val found = findAssetInSnapshots(canonicalUrl) ?: return json("ok" to false, "repaired" to false, "reason" to "unknown-asset")

        var targetRelease = found.release
        var targetAsset = found.asset
        if (requestedRelease != null && targetRelease != requestedRelease) {
            val reqSnap = store.openShellCachesIfExist()?.let { store.readSnapshotMeta(it.metaCache, requestedRelease) }
            val reqAsset = reqSnap?.model?.assets?.firstOrNull { isSwCacheableAsset(it) && canonicalAssetUrl(it.url, store.scopeHref) == canonicalUrl }
                ?: return json("ok" to false, "repaired" to false, "reason" to "release-mismatch")
            targetRelease = requestedRelease
            targetAsset = reqAsset
        }
        val budgetKey = "$targetRelease:$canonicalUrl"
        if (!repairedKeyBudget.add(budgetKey)) return json("ok" to false, "repaired" to false, "reason" to "repair-budget-exhausted")

        val opened = store.openShellCachesForWrite()
        opened.objCache.delete(canonicalUrl).await()
        val ok = fillSingleStartupAsset(opened.objCache, canonicalUrl, targetAsset, cacheMode = "reload", pinnedReleases = listOf(targetRelease))
        if (!ok) {
            serializePointerWrite {
                if (store.readCurrentRelease(opened.metaCache) == targetRelease && isStartupSwAsset(targetAsset)) {
                    deleteCurrentPointerLocked(opened.metaCache)
                }
            }.await()
            return json("ok" to false, "repaired" to false, "reason" to "reload-verify-failed")
        }
        return json("ok" to true, "repaired" to true, "url" to canonicalUrl)
    }

    private fun isBypassPath(relPath: String): Boolean =
        relPath == "api" || relPath.startsWith("api/") ||
            relPath == "auth" || relPath.startsWith("auth/") ||
            relPath.startsWith("rpc/") || relPath.startsWith("agent/") ||
            relPath.startsWith("downloads/") || relPath.startsWith("connect.") ||
            relPath == "sw.js" || relPath == "asset-manifest.json" || relPath == "version.txt" ||
            relPath == "readyz" || relPath == "healthz" ||
            relPath.startsWith("sqlite/") || relPath == "kodex-sqlite-client.js" ||
            relPath == "kodex-sqlite.worker.js" || relPath == "kodex-sqlite-runtime.js" || relPath == "sqlite3.wasm" ||
            relPath.startsWith("third-party/") || relPath.endsWith(".map") || relPath.endsWith(".LICENSE.txt")

    private fun isCandidateImmutableSwUrl(url: SwUrl, relPath: String): Boolean {
        if (url.search.isEmpty()) {
            return '/' !in relPath && relPath.endsWith(".wasm") && isHex64(relPath.removeSuffix(".wasm"))
        }
        if (!url.search.startsWith("?h=") || !isHex64(url.search.removePrefix("?h="))) return false
        return relPath == "browser-auth.js" || relPath == "browser-auth.css" || relPath == "kodex-web.js" ||
            relPath == "kodex-mermaid.js" || (relPath.startsWith("composeResources/") && relPath.endsWith(".ttf"))
    }

    private suspend fun handleNavigationFetch(request: SwRequest): SwResponse {
        tryOrNull {
            val opened = store.openShellCachesIfExist() ?: return@tryOrNull null
            val current = store.readCurrentRelease(opened.metaCache) ?: return@tryOrNull null
            store.checkNavAdmissible(opened.metaCache, opened.objCache, current)?.let { store.freshHtmlResponse(it.htmlBytes, current) }
        }?.let { return it }
        return try { fetch(request).await() } catch (_: Throwable) { store.offlineRetryPageResponse() }
    }

    private suspend fun handleImmutableAssetFetch(
        request: SwRequest, canonicalUrl: String, onWriteBackStarted: (Promise<Unit>) -> Unit,
    ): SwResponse {
        val bypassCache = request.cache == "reload" || canonicalUrl in forceReloadUrls
        val fromRecoveryDoc = request.referrer?.contains("kodex-recover=1") == true
        if (!bypassCache) {
            tryOrNull { store.openShellCachesIfExist()?.objCache?.match(canonicalUrl)?.await() }?.let { return it }
        }
        val found = tryOrNull { findAssetInSnapshots(canonicalUrl) }
        if (found == null) {
            if (bypassCache || fromRecoveryDoc) {
                return fetch(canonicalUrl, json("method" to "GET", "mode" to "same-origin", "credentials" to "omit", "redirect" to "error", "cache" to "reload")).await()
            }
            return fetch(request).await()
        }
        val bytes = try {
            store.fetchVerifiedObject(canonicalUrl, found.asset, if (bypassCache) "reload" else "default")
        } catch (_: Throwable) {
            return SwResponse(
                "Static asset integrity verification failed.",
                json("status" to 502, "headers" to json("Content-Type" to "text/plain; charset=utf-8", "Cache-Control" to "no-store")),
            )
        }
        forceReloadUrls.remove(canonicalUrl)
        val forPage = store.verifiedObjectResponse(found.asset, bytes, bytes.byteLength)
        onWriteBackStarted(
            swPromise {
                retainAssetWriteUrl(canonicalUrl)
                try {
                    val opened = store.openShellCachesForWrite()
                    putVerifiedObject(opened.objCache, canonicalUrl, found.asset, bytes, bytes.byteLength, listOf(found.release))
                    if (isStartupSwAsset(found.asset) && store.readCurrentRelease(opened.metaCache) != found.release) {
                        tryCommitReleasePointer(opened.metaCache, opened.objCache, found.release)
                    }
                } catch (_: Throwable) {
                    // Write failure must never discard a valid response already handed to the page.
                } finally {
                    activeAssetWriteUrls.releaseKey(canonicalUrl)
                }
            },
        )
        return forPage
    }

    private fun parseRawQuestionTarget(raw: Any?): PushQuestionTarget? {
        val obj = asJsObjectOrNull(raw) ?: return null
        return parsePushQuestionTarget(parseSafeNonNegativeInt(obj["root"]), obj["binding"] as? String, obj["version"] as? String)
    }

    private suspend fun selectQuestionWindow(windows: Array<SwClient>): SelectedQuestionWindow? {
        val clients = windows.filter { c -> c.url?.let { isGcEntryWindow(c) && parseUrlOrNull(it)?.search.isNullOrEmpty() } == true }
        if (clients.isEmpty()) return null
        val ports = mutableListOf<SwMessagePort>()
        var timerId: Int? = null
        return try {
            val deadline = Promise<PushWindowReply> { resolve, _ ->
                timerId = setTimeout({ resolve(PushWindowReply.DELIVER) }, CLIENT_QUERY_TIMEOUT_MS)
            }
            val replies = clients.map { client ->
                Promise<PushWindowReply> { resolve, _ ->
                    var channel: SwMessageChannel? = null
                    try {
                        val created = SwMessageChannel().also { channel = it; ports.add(it.port1) }
                        created.port1.onmessage = { msg -> resolve(parsePushWindowReply(msg.data as? String)) }
                        created.port1.onmessageerror = { resolve(PushWindowReply.DELIVER) }
                        client.postMessage(json("type" to "query-question-window", "scope" to store.scopeHref), arrayOf(created.port2))
                    } catch (_: Throwable) {
                        runIgnoring { channel?.port2?.close() }
                        resolve(PushWindowReply.DELIVER)
                    }
                }
            }
            val resolved = ArrayList<PushWindowReply>(replies.size)
            for (reply in replies) {
                resolved.add(Promise.race(arrayOf(reply, deadline)).await())
                selectPushWindowIndex(resolved)?.let { return SelectedQuestionWindow(clients[it.first], it.second) }
            }
            null
        } finally {
            timerId?.let { clearTimeout(it) }
            for (port in ports) {
                port.onmessage = null
                port.onmessageerror = null
                runIgnoring { port.close() }
            }
        }
    }

    fun onActivate(event: SwEvent) {
        event.waitUntil(
            swPromise {
                val caches = SwGlobalThis.caches ?: return@swPromise
                if (!hasJsFunction(caches, "keys")) return@swPromise
                val suffix = ":${store.encodedScopeKey}"
                val deletions = caches.keys().await()
                    .filter { it.startsWith("kodex-shell-v") && it.endsWith(suffix) && it != store.objectsCacheName && it != store.metaCacheName }
                    .map { caches.delete(it) }.toTypedArray()
                if (deletions.isNotEmpty()) Promise.all(deletions).await()
            },
        )
    }

    fun onFetch(event: SwEvent) {
        val request = event.request ?: return
        if (request.method != "GET" || request.headers.has("Authorization") || request.headers.has("Range")) return
        val url = parseUrlOrNull(request.url) ?: return
        if (url.origin != store.scopeUrl.origin || !url.href.startsWith(store.scopeHref)) return
        val relPath = url.pathname.removePrefix(store.scopePath)
        if (isBypassPath(relPath)) return

        if (request.mode == "navigate") {
            if (shouldInterceptNavigationPath(url.href, store.scopeHref)) {
                event.respondWith(swPromise { handleNavigationFetch(request) })
            }
            return
        }
        if (isCandidateImmutableSwUrl(url, relPath)) {
            var resolveWriteBack: (() -> Unit)? = null
            val writeBackDone = Promise<Unit> { resolve, _ -> resolveWriteBack = { resolve(Unit) } }
            val finishWriteBack = { resolveWriteBack?.invoke(); resolveWriteBack = null }
            val responsePromise = swPromise {
                var writeBackStarted = false
                try {
                    handleImmutableAssetFetch(request, url.href) { writeWork ->
                        writeBackStarted = true
                        writeWork.then({ finishWriteBack() }, { finishWriteBack() })
                    }
                } finally {
                    if (!writeBackStarted) finishWriteBack()
                }
            }
            event.respondWith(responsePromise)
            if (hasJsFunction(event, "waitUntil")) event.waitUntil(writeBackDone)
        }
    }

    fun onPush(event: SwEvent) {
        val rawData = event.data
        if (rawData == null || !hasJsFunction(rawData, "json")) return
        val payload = tryOrNull { asJsObjectOrNull(rawData.unsafeCast<SwPushMessageData>().json()) } ?: return
        val target = parseRawQuestionTarget(payload) ?: return
        if (payload["scope"] != store.scopeHref) return
        val display = resolvePushNotificationDisplay(payload["title"] as? String, payload["body"] as? String)
        val registration = SwSelf.registration ?: return
        event.waitUntil(
            registration.showNotification(
                display.title,
                json("body" to display.body, "data" to json("root" to target.root, "binding" to target.binding, "version" to target.version)),
            ),
        )
    }

    fun onNotificationClick(event: SwEvent) {
        val notification = event.notification ?: return
        notification.close()
        val target = parseRawQuestionTarget(notification.data) ?: return
        val selection = swPromise {
            selectQuestionWindow(SwSelf.clients.matchAll(json("type" to "window", "includeUncontrolled" to true)).await())
        }
        // Attach rejection handler synchronously so a fast matchAll failure never emits unhandledrejection before prevDelivery settles.
        selection.ignoreErrors()
        val prevDelivery = questionDelivery
        val started = swPromise {
            runIgnoring { prevDelivery.await() }
            val selected = selection.await()
            val token = formatPushQuestionToken(target)
            if (selected != null) {
                if (selected.action == PushWindowReply.DELIVER) {
                    selected.client.postMessage(json("type" to "kodex-question", "scope" to store.scopeHref, "token" to token))
                }
                DeliveryStart(selected.client.focus())
            } else {
                val entry = SwUrl("./", store.scopeHref).apply { hash = "kodex-question=$token" }
                DeliveryStart(SwSelf.clients.openWindow(entry.href))
            }
        }
        questionDelivery = started.ignoreErrors()
        event.waitUntil(swPromise { started.await().completion.await() })
    }

    fun onMessage(event: SwEvent) {
        val data = asJsObjectOrNull(event.data) ?: return
        val source = event.source
        if (!clientIsInScope(source)) return

        fun reply(payload: Json) {
            val port = event.ports?.takeIf { it.isNotEmpty() }?.get(0)
            if (port != null && hasJsFunction(port, "postMessage")) port.postMessage(payload)
            else if (source != null && hasJsFunction(source, "postMessage")) source.postMessage(payload)
        }

        fun replyAsync(resultType: String, block: suspend () -> Json) {
            event.waitUntil(swPromise { reply(mergeType(resultType, block())) })
        }

        when (data["type"] as? String) {
            "kodex-push-ready" -> reply(json("type" to "kodex-push-ready", "scope" to store.scopeHref))
            "ping-shell-schema" -> reply(json("type" to "shell-schema", "schema" to SHELL_SCHEMA_VERSION, "prepareUpdate" to true))
            "register-client-release" -> {
                val rel = data["release"] as? String
                val sourceId = source?.id
                if (rel != null && isHex64(rel) && !sourceId.isNullOrEmpty()) recordClientRelease(sourceId, rel)
                reply(json("type" to "register-client-release-result", "ok" to true))
            }
            "revalidate-release" -> replyAsync("revalidate-release-result") {
                handleRevalidateRelease(data["currentRelease"] as? String).toJson()
            }
            "prepare-update" -> {
                val targetRel = data["release"] as? String
                val targetProto = data["protocol"] as? String
                val docRel = data["currentRelease"] as? String
                event.waitUntil(
                    swPromise {
                        val result = handlePrepareUpdate(targetRel, targetProto, docRel)
                        reply(mergeType("prepare-update-result", result))
                        if (result["committed"] == true && targetRel != null && isHex64(targetRel)) {
                            runIgnoring { runMarkAndSweepGc(listOf(targetRel)) }
                        }
                    },
                )
            }
            "warm-release" -> {
                val expectedRel = (data["release"] as? String)?.takeIf(::isHex64)
                val expectedProto = (data["protocol"] as? String)?.takeIf { it.trim().isNotEmpty() }
                if (expectedRel == null || expectedProto == null) {
                    reply(json("type" to "warm-release-result", "ok" to false, "reason" to "invalid-params"))
                    return
                }
                source?.id?.takeIf { it.isNotEmpty() }?.let { recordClientRelease(it, expectedRel) }
                val firstVisit = data["firstVisitUncontrolled"] == true
                val fonts = extractFontBuffers(data["fontBuffers"])
                replyAsync("warm-release-result") {
                    stageAndMaybeCommitRelease(expectedRel, expectedProto, firstVisit, fonts, deferGc = false).toJson()
                }
            }
            "invalidate-asset" -> replyAsync("invalidate-asset-result") { handleInvalidateAsset(data["url"]) }
            "repair-asset" -> {
                val reqRel = (data["release"] as? String)?.takeIf(::isHex64)
                replyAsync("repair-asset-result") { handleBoundedRepairAsset(data["url"], reqRel) }
            }
            "run-gc" -> replyAsync("run-gc-result") { runMarkAndSweepGc() }
        }
    }
}
