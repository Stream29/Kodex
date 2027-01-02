package io.github.stream29.kodex.app.web.gate

import io.github.stream29.kodex.frontend.webshell.*
import kotlin.js.*
import kotlin.math.floor
import kotlin.random.Random

internal const val MERMAID_PATH: String = "kodex-mermaid.js"
internal const val DEFAULT_UPDATE_BANNER_MESSAGE: String = "A Kodex update is available. Save your work, then reload when ready."
internal const val QUIESCED_UPDATE_BANNER_MESSAGE: String = "This Kodex version is no longer accepted by the server. Stop writing, copy any unsaved content elsewhere, then click Reload when ready."
internal val ALLOWED_RENDERER_FAILURE_REASONS: Set<String> = setOf("context-timeout", "attach-failed", "frame-timeout", "context-unavailable")
internal val STARTUP_FONT_ROLES: List<String> = listOf("startup-font-sc", "startup-font-mono-regular", "startup-font-mono-bold")
internal val PAGE_FONT_ROLES: Set<String> = STARTUP_FONT_ROLES.toSet() + setOf("math-font", "symbols-font", "symbols-2-font", "emoji-font")
private val inviteTokenRegex: Regex = Regex("^#token=([A-Za-z0-9_-]{1,512})$")
private val deviceCodeRegex: Regex = Regex("^[A-Z0-9]{4}-[A-Z0-9]{4}$")

internal open class DisplayError(
    message: String, val httpStatus: Int? = null, val protocolMismatch: Boolean = false,
    val errorCode: String? = null, val effect: String? = null, val invalidResponse: Boolean = false,
    val transportFailure: Boolean = false, val notSent: Boolean = false,
) : Exception(message)
internal class TemporarySessionError(message: String, httpStatus: Int? = null, errorCode: String? = null, effect: String? = null) :
    DisplayError(message, httpStatus = httpStatus, errorCode = errorCode, effect = effect)
internal class SessionIdentity(val backendInstanceId: String, val userId: String, val username: String, val email: String?, val displayName: String, val tenantId: String, val tenantName: String, val role: String)
internal fun sameSubject(a: SessionIdentity?, b: SessionIdentity?): Boolean = a != null && b != null && a.backendInstanceId == b.backendInstanceId && a.userId == b.userId && a.tenantId == b.tenantId
internal fun sameIdentity(a: SessionIdentity?, b: SessionIdentity?): Boolean = sameSubject(a, b) && a?.role == b?.role
internal fun sameIdentityOrBothNull(a: SessionIdentity?, b: SessionIdentity?): Boolean = (a == null && b == null) || sameIdentity(a, b)
internal fun formatAccountLabel(id: SessionIdentity): String = "${id.displayName} (${id.username})"
internal class WorkspaceExitInfo(val backendInstanceId: String, val userId: String, val tenantId: String, val role: String, val kind: String)
internal fun sameExitSubject(e: WorkspaceExitInfo?, id: SessionIdentity?): Boolean = e != null && id != null && e.backendInstanceId == id.backendInstanceId && e.userId == id.userId && e.tenantId == id.tenantId

internal class StartupWasmEntry(val bytes: Int, var loaded: Int = 0, var download: Promise<JsArrayBuffer>? = null)
internal class SpeculativeFontsSlot(val generation: Int, var canceled: Boolean = false, var ready: Boolean = false, var buffers: Json? = null, var promise: Promise<Json?>? = null)
internal class PendingQuestion(val target: PushQuestionTarget, var identity: SessionIdentity? = null) {
    val wireTarget: Json = JsObject.freeze(json("root" to target.root, "binding" to target.binding, "version" to target.version))
}
internal class PushListenerEntry(val open: (Json, () -> Boolean, () -> Boolean) -> Unit, val refresh: () -> Unit)
internal class ExpiryCover(var waitingForUi: Boolean = false)
internal class SaveNotice(val targetKey: String?, val owner: Int, var confirmed: Boolean = false)
internal class SignInWaiter(val resolve: (Unit) -> Unit, val promise: Promise<Unit>, var workspaceExit: WorkspaceExitInfo?)
internal class CurrentSaveEntry(val isCurrent: () -> Boolean, var promise: Promise<WorkspaceFlushOutcome>? = null)
internal class HandoffSlot(val documentId: String, val generation: Int, val release: String?, val protocol: String, val tokenLabel: String?, val identity: SessionIdentity, val httpStatus: Int)
internal class WorkspaceFlushOutcome(val confirmed: Boolean, val reason: String, val matchesConfirmedSnapshot: (() -> Boolean)? = null, val timedOut: Boolean = false, val isCurrent: () -> Boolean = { false })
internal class CandidateProbeResult(val state: String, val protocol: String, val release: String?, val reason: String? = null, val diagnostic: String? = null)
internal class ProvenTarget(val protocol: String, val release: String?, val owner: Int, val documentId: String, val autoEligible: Boolean, val diagnostic: String?)
internal class WorkspaceBinding(val onSessionRevoked: ((String, String) -> Unit)?, val onWorkspaceUpgrade: (() -> Unit)?, val queryReloadSafety: (() -> dynamic)?, val flushPersistence: ((String, () -> Boolean) -> Promise<dynamic>)?)
internal class PendingFrameEntry(
    val host: (((Boolean) -> Unit)?) -> Unit, var waiting: Boolean = false, var wakeQueued: Boolean = false,
    var expectedWorkspace: Boolean? = null, var layoutListener: (() -> Unit)? = null, var unsubscribeLayout: (() -> Unit)? = null,
    var resize: JsResizeObserver? = null, var raf: Int? = null, var installed: Boolean = false,
)
internal class SurfaceState(
    val canvas: JsCanvasElement, val gl: dynamic, var attachGeneration: Int, var capturable: Boolean = false,
    var awaitingReattach: Boolean = false, var opacity: String? = null, var shot: JsCanvasElement? = null,
    var pending: PendingFrameEntry? = null, var invalidate: (JsEvent) -> Unit = {},
)
internal class UpdateTask(
    var conflict: Boolean, var paused: Boolean = false, var expired: Boolean = false, var expiredAt: Double? = null,
    var deadline: Double = 0.0, var delay: Int = 1_000, var lock: Int? = null, var phase: String = "probing",
    var recheckOnSettle: Boolean = false, var recheckOnContextChange: Boolean = false, var keepIntent: Boolean = false,
    var frozeInput: Boolean = false, var activation: Int = 0, var owner: Int = 0, var identity: SessionIdentity? = null,
    var controller: JsAbortController? = null, var timer: Int? = null, var timeout: Int? = null,
)
internal class GateView(
    val card: dynamic, val message: dynamic, var busy: Boolean = false, var reloadOnly: Boolean = false,
    var showingRoleNotice: Boolean = false, var acceptInFlight: Boolean = false, var conditional: JsAbortController? = null,
    var sendController: JsAbortController? = null, var cancelSessionRetry: (() -> Unit)? = null, var syncControls: (() -> Unit)? = null,
    var cleanup: (() -> Unit)? = null, var clearTransientInputs: (() -> Unit)? = null, var onSessionChanged: ((String) -> Unit)? = null,
)

internal fun parseShellModelFromJson(raw: Any?): WebShellModel? {
    if (raw == null || !isPlainObject(raw)) return null
    val rawAssets = JsReflect.get(raw, "assets")
    if (!JsArrayStatics.isArray(rawAssets)) return null
    val assets = rawAssets.unsafeCast<Array<dynamic>>().map { item ->
        if (!isPlainObject(item)) return null
        WebAssetRecord(optStr(item, "role") ?: return null, optStr(item, "path") ?: return null, optStr(item, "url") ?: return null, optStr(item, "sha256") ?: return null, optSafeLong(item, "bytes") ?: return null, optStr(item, "mime") ?: return null, optStr(item, "policy") ?: return null)
    }
    return WebShellModel(optInt(raw, "schema") ?: return null, optStr(raw, "rendererVersion") ?: return null, optStr(raw, "protocol") ?: return null, assets, optStr(raw, "templateHash") ?: return null, optStr(raw, "workerHash") ?: return null)
}

internal class GateState {
    val base: JsUrl = JsUrl("./", gateModuleUrl())
    val scopeHref: String = base.href
    val baseUrl: String = scopeHref.removeSuffix("/")
    val encodedScopeKey: String = encodeUriComponentUtf8(base.pathname)
    val swScriptUrl: String = JsUrl("sw.js", scopeHref).href
    val cacheNames: ShellCacheNames = shellCacheNames(base.pathname)
    val autoReloadKey: String = "kodex:web:auto-reload:${base.pathname}"
    var invitationToken: String? = null
    var invitationRecoveryEntry: Boolean = false
    var pendingQuestion: PendingQuestion? = null
    var manifestCorrupted: Boolean = false
    var docRelease: String? = null
    var docProtocol: String? = null
    var manifestModel: WebShellModel? = null
    val assetsByPath: MutableMap<String, WebAssetRecord> = LinkedHashMap()
    val assetsByRole: MutableMap<String, MutableList<WebAssetRecord>> = LinkedHashMap()
    val assetsByUrl: MutableMap<String, WebAssetRecord> = LinkedHashMap()
    val isProductionManifest: Boolean get() = docRelease != null

    init {
        if (location.pathname.unsafeCast<String>() == JsUrl("invite", scopeHref).pathname) {
            invitationRecoveryEntry = JsUrlSearchParams(location.search.unsafeCast<String>()).get("kodex-recover") == "1"
            invitationToken = inviteTokenRegex.matchEntire(location.hash.unsafeCast<String>())?.groupValues?.get(1) ?: ""
            history.replaceState(history.state, "", base.pathname)
        }
        val curHash = location.hash.unsafeCast<String>()
        if (curHash.startsWith("#kodex-question=")) {
            history.replaceState(history.state, "", "${location.pathname}${location.search}")
            if (location.href == scopeHref) pendingQuestion = parsePushQuestionFragmentToken(curHash.substring(16))?.let(::PendingQuestion)
        }
        val raw = (getById("kodex-shell-manifest")?.textContent as? String)?.trim().orEmpty()
        if (raw.isNotEmpty() && raw != "{}") {
            val v = tryOrNull {
                val p: dynamic = JSON.parse(raw)
                if (!isPlainObject(p)) null else validateManifestStructure(optStr(p, "release"), null, parseShellModelFromJson(JsReflect.get(p, "model")), scopeHref, false, false)
            }
            if (v == null) manifestCorrupted = true else {
                docRelease = v.release
                docProtocol = v.model.protocol
                manifestModel = v.model
                for (a in v.model.assets) {
                    assetsByPath[a.path] = a
                    assetsByRole.getOrPut(a.role) { mutableListOf() }.add(a)
                    canonicalAssetUrl(a.url, scopeHref)?.let { assetsByUrl[it] = a }
                }
            }
        }
    }

    val shell: dynamic = document.querySelector("#kodex-gate")
    val template: dynamic = document.querySelector("#kodex-gate-template")
    val app: dynamic = document.querySelector("#kodex-app")
    val recoveryCard: dynamic = getById("kodex-renderer-recovery")
    val veil: dynamic = getById("kodex-bfcache-veil")
    val updateBanner: dynamic = getById("kodex-update-banner")
    val pageUrl: JsUrl = JsUrl(location.href.unsafeCast<String>())
    val hasAnyQuery: Boolean = pageUrl.search.isNotEmpty()
    val hasDeviceParam: Boolean = pageUrl.searchParams.has("device")
    val isRecoveringEntry: Boolean = pageUrl.searchParams.get("kodex-recover") == "1"
    val deviceCode: String? = pageUrl.searchParams.getAll("device").let { c -> if (c.size == 1 && deviceCodeRegex.matches(c[0])) c[0] else null }
    val documentId: String = run {
        val c: Any? = JsReflect.get(jsGlobal, "crypto")
        if (hasFn(c, "randomUUID")) callMethod(c!!, "randomUUID").unsafeCast<String>()
        else "doc-${floor(Date.now()).toLong()}-${Random.nextInt(1_000_000_000).toString(36)}"
    }
    val initiallyControlled: Boolean = optStr(readRawSwController(), "scriptURL") == swScriptUrl
    val assetMode: String? = optStr(document.documentElement?.dataset, "assetMode")

    var appLoad: Promise<Unit>? = null
    var appAwaitingReady: Boolean = false
    var registeredMount: (() -> Unit)? = null
    var appMounted: Boolean = false
    var moduleFailure: Any? = null
    var staticOrigin: String? = null
    var embeddedModelDigest: Promise<String>? = null
    var swRegistrationPromise: Promise<dynamic>? = null
    var swWarmPromise: Promise<dynamic>? = null
    var fontDonationEpoch: Int = 0
    var swWarmForceUpdatePending: Boolean = false
    var swWarmGeneralPending: Boolean = false
    var mermaidLoad: Promise<JsArrayBuffer>? = null
    var swRegisteredController: dynamic = null
    var recoveredFromRecoveryUrl: Boolean = false
    val submittedFontBuffers: MutableMap<String, JsArrayBuffer> = LinkedHashMap()
    val repairedAssetUrls: MutableSet<String> = LinkedHashSet()
    val startupWasms: MutableMap<String, StartupWasmEntry> = LinkedHashMap()
    var invitationResultUnconfirmed: Boolean = false
    var pushListener: PushListenerEntry? = null
    var kotlinQuestionWindowAction: (() -> String)? = null
    var kotlinResumeHook: (() -> Unit)? = null
    var authGeneration: Int = 0
    var lastIssuedGeneration: Int = 0
    var pendingHandoff: HandoffSlot? = null
    var activeIdentity: SessionIdentity? = null
    var browserAuthenticated: Boolean = false
    var passkeyRegistrationAllowed: Boolean = false
    var authAdmitted: Boolean = false
    var handedOffToKotlin: Boolean = false
    var continueGatePending: Boolean = false
    var signingOut: Boolean = false
    var signInWaiter: SignInWaiter? = null
    var view: GateView? = null
    var registering: JsAbortController? = null
    var activeBfCacheRecheck: Promise<Unit>? = null
    var cancelBfCacheRetry: (() -> Unit)? = null
    var speculativeFontPreload: SpeculativeFontsSlot? = null
    var speculativePreloadCancel: (() -> Unit)? = null
    var authChannel: JsBroadcastChannel? = null
    var workspaceBinding: WorkspaceBinding? = null
    val workspaceActive: Boolean get() = workspaceBinding != null
    var expiryCover: ExpiryCover? = null
    var pageActivationGeneration: Int = 0
    var workspaceOwnerGeneration: Int = 0
    var currentSave: CurrentSaveEntry? = null
    var recoverySaveState: String = "idle"
    var workspaceUpgradeRequired: Boolean = false
    var deferredSaveFailure: SaveNotice? = null
    var bannerSaveNotice: SaveNotice? = null
    var frameOwner: Boolean = false
    var frameHost: ((((Boolean) -> Unit)?) -> Unit)? = null
    var surface: SurfaceState? = null
    var surfaceAttachGeneration: Int = 0
    var rendererFailureReason: String? = null
    var rendererFailureListenerInstalled: Boolean = false
    var appPreviousInert: Boolean? = null
    var navLockEpoch: Int = 0
    var activeReloadLock: Int? = null
    var navFallbackTimer: Int? = null
    var navFrozeAppInert: Boolean = false
    var navDispatched: Boolean = false
    var pageHidden: Boolean = false
    var updateCheck: UpdateTask? = null
    var developmentProtocol: String? = null
    var developmentProtocolPromise: Promise<String>? = null
    var versionPollTimer: Int? = null
    var versionPollController: JsAbortController? = null
    var versionPollEpoch: Int = 0
    var provenUpdateTarget: ProvenTarget? = null

    fun isRecoveryQueryPresent(): Boolean = tryOrNull { JsUrl(location.href.unsafeCast<String>()).searchParams.get("kodex-recover") == "1" } == true
    fun recoveryBootPending(): Boolean = isRecoveringEntry && !recoveredFromRecoveryUrl
    fun isAuthenticatedForPrewarm(): Boolean = workspaceActive || authAdmitted || browserAuthenticated
    fun isFirstVisitFontDonationEligible(): Boolean = !initiallyControlled && !isRecoveringEntry && !recoveredFromRecoveryUrl
    fun readRawSwController(): dynamic = navigator?.serviceWorker?.controller
    fun isExpectedShellController(ctrl: dynamic): Boolean = ctrl != null && optStr(ctrl, "scriptURL") == swScriptUrl
    fun isControlledByOwnScope(): Boolean = isExpectedShellController(readRawSwController())
    fun canUseShellSw(): Boolean =
        isProductionManifest && JsReflect.get(jsGlobal, "isSecureContext") == true && hasFn(navigator?.serviceWorker, "register") &&
            hasFn(JsReflect.get(jsGlobal, "caches"), "has") && hasFn(cryptoSubtle(), "digest")
}
