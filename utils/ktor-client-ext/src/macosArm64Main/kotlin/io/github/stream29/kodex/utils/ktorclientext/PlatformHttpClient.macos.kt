@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.stream29.kodex.utils.ktorclientext

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.DarwinHttpRequestException
import io.ktor.client.engine.darwin.KtorNSURLSessionDelegate
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.HttpHeaders
import io.ktor.http.isWebsocket
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSLocalizedDescriptionKey
import platform.Foundation.NSLock
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURLErrorBadServerResponse
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLAuthenticationChallenge
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLProtocol
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionAuthChallengeDisposition
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionWebSocketCloseCode
import platform.Foundation.NSURLSessionWebSocketDelegateProtocol
import platform.Foundation.NSURLSessionWebSocketTask
import platform.Foundation.propertyForKey
import platform.Foundation.setProperty
import platform.Foundation.setValue
import platform.Foundation.valueForHTTPHeaderField
import platform.darwin.NSObject
import kotlin.concurrent.atomics.AtomicLong

private const val DarwinMaxConnectionsPerHost: Long = 64L
private const val DarwinUpgradeTrackKey: String = "X-Kodex-Darwin-Ws-Upgrade-Track"
private const val DarwinWebSocketHandshakeFailureReasonKey: String = "_NSURLErrorWebSocketHandshakeFailureReasonKey"
private const val DarwinUpgradeStatusAwaitMillis: Long = 1_000L

public actual fun createPlatformHttpClient(
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient {
    var installedTracker: DarwinWebSocketUpgradeStatusTracker? = null
    val client = HttpClient(Darwin) {
        engine {
            configureDarwinTrust()
            configureSession {
                setHTTPMaximumConnectionsPerHost(DarwinMaxConnectionsPerHost)
            }
        }
        block()
        engine {
            if (preconfiguredSession == null && proxy == null) {
                val tracker = DarwinWebSocketUpgradeStatusTracker()
                installedTracker = tracker
                configureRequest {
                    val trackId = valueForHTTPHeaderField(DarwinUpgradeTrackKey)
                    if (trackId != null) {
                        setValue(null, forHTTPHeaderField = DarwinUpgradeTrackKey)
                        NSURLProtocol.setProperty(trackId, forKey = DarwinUpgradeTrackKey, inRequest = this)
                    }
                }
                val configuration = NSURLSessionConfiguration.defaultSessionConfiguration().apply {
                    setHTTPCookieStorage(null)
                    sessionConfig(this)
                }
                val ktorDelegate = KtorNSURLSessionDelegate(challengeHandler)
                val requestQueue = when (val queue = NSOperationQueue.currentQueue) {
                    NSOperationQueue.mainQueue -> NSOperationQueue()
                    else -> queue
                }
                val session = NSURLSession.sessionWithConfiguration(
                    configuration = configuration,
                    delegate = DarwinWebSocketUpgradeStatusDelegate(ktorDelegate, tracker),
                    delegateQueue = requestQueue,
                )
                usePreconfiguredSession(session, ktorDelegate)
            }
        }
    }
    installedTracker?.let { tracker ->
        client.plugin(HttpSend).intercept { request ->
            val isWebSocketRequest = request.url.protocol.isWebsocket() ||
                request.headers[HttpHeaders.Upgrade]?.equals("websocket", ignoreCase = true) == true
            if (!isWebSocketRequest) {
                return@intercept execute(request)
            }
            val trackId = tracker.register()
            request.headers.remove(DarwinUpgradeTrackKey)
            request.headers.append(DarwinUpgradeTrackKey, trackId)
            try {
                execute(request)
            } catch (failure: Throwable) {
                if (failure.isDarwinWebSocketBadServerResponse()) {
                    val statusCode = withContext(NonCancellable) {
                        withTimeoutOrNull(DarwinUpgradeStatusAwaitMillis) {
                            tracker.await(trackId)
                        }
                    }
                    if (statusCode != null && statusCode != 101 && statusCode in 100..599) {
                        throw IOException("WebSocket upgrade rejected with HTTP status $statusCode", failure)
                    }
                }
                throw failure
            } finally {
                tracker.remove(trackId)
            }
        }
    }
    return client
}

private fun Throwable.isDarwinWebSocketBadServerResponse(): Boolean =
    generateSequence(this) { current -> current.cause?.takeIf { it !== current } }
        .filterIsInstance<DarwinHttpRequestException>()
        .any { exception ->
            val origin = exception.origin
            origin.domain == NSURLErrorDomain &&
                origin.code == NSURLErrorBadServerResponse &&
                origin.userInfo[DarwinWebSocketHandshakeFailureReasonKey] != null
        }

private class DarwinWebSocketUpgradeStatusTracker {
    private val nextId = AtomicLong(0L)
    private val lock = NSLock()
    private val pending = mutableMapOf<String, CompletableDeferred<Int?>>()

    fun register(): String {
        val id = nextId.addAndFetch(1L).toString()
        val deferred = CompletableDeferred<Int?>()
        lock.lock()
        try {
            pending[id] = deferred
        } finally {
            lock.unlock()
        }
        return id
    }

    fun complete(id: String, statusCode: Int?) {
        val deferred = lock.withLocked { pending[id] }
        deferred?.complete(statusCode)
    }

    suspend fun await(id: String): Int? {
        val deferred = lock.withLocked { pending[id] } ?: return null
        return deferred.await()
    }

    fun remove(id: String) {
        val deferred = lock.withLocked { pending.remove(id) }
        deferred?.complete(null)
    }

    private inline fun <T> NSLock.withLocked(block: () -> T): T {
        lock()
        return try {
            block()
        } finally {
            unlock()
        }
    }
}

/**
 * Ktor's Darwin WebSocket implementation launches `receiveMessage` immediately before `didOpen`
 * and drops non-401 HTTP rejection status codes (such as 403 or 426) from
 * `NSURLSessionWebSocketTask.response`. Forwarding delegate callbacks captures the HTTP status
 * on task completion without sending any extra network requests or wire headers.
 */
private class DarwinWebSocketUpgradeStatusDelegate(
    private val delegate: KtorNSURLSessionDelegate,
    private val tracker: DarwinWebSocketUpgradeStatusTracker,
) : NSObject(), NSURLSessionDataDelegateProtocol, NSURLSessionWebSocketDelegateProtocol {
    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveData: NSData,
    ) {
        delegate.URLSession(session, dataTask = dataTask, didReceiveData = didReceiveData)
    }

    @ObjCSignatureOverride
    override fun URLSession(
        session: NSURLSession,
        taskIsWaitingForConnectivity: NSURLSessionTask,
    ) {
        delegate.URLSession(session, taskIsWaitingForConnectivity = taskIsWaitingForConnectivity)
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        val statusCode = (task.response as? NSHTTPURLResponse)?.statusCode?.toInt()
        val trackId = task.originalRequest?.let { originalRequest ->
            NSURLProtocol.propertyForKey(DarwinUpgradeTrackKey, inRequest = originalRequest) as? String
        }
        if (trackId != null) {
            tracker.complete(trackId, statusCode)
        }
        val enrichedError = if (didCompleteWithError != null && task is NSURLSessionWebSocketTask) {
            enrichWebSocketUpgradeError(statusCode, didCompleteWithError)
        } else {
            didCompleteWithError
        }
        delegate.URLSession(session, task = task, didCompleteWithError = enrichedError)
    }

    override fun URLSession(
        session: NSURLSession,
        webSocketTask: NSURLSessionWebSocketTask,
        didOpenWithProtocol: String?,
    ) {
        delegate.URLSession(session, webSocketTask = webSocketTask, didOpenWithProtocol = didOpenWithProtocol)
    }

    override fun URLSession(
        session: NSURLSession,
        webSocketTask: NSURLSessionWebSocketTask,
        didCloseWithCode: NSURLSessionWebSocketCloseCode,
        reason: NSData?,
    ) {
        delegate.URLSession(session, webSocketTask = webSocketTask, didCloseWithCode = didCloseWithCode, reason = reason)
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) {
        delegate.URLSession(
            session,
            task = task,
            willPerformHTTPRedirection = willPerformHTTPRedirection,
            newRequest = newRequest,
            completionHandler = completionHandler,
        )
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didReceiveChallenge: NSURLAuthenticationChallenge,
        completionHandler: (NSURLSessionAuthChallengeDisposition, NSURLCredential?) -> Unit,
    ) {
        delegate.URLSession(
            session,
            task = task,
            didReceiveChallenge = didReceiveChallenge,
            completionHandler = completionHandler,
        )
    }
}

private fun enrichWebSocketUpgradeError(
    statusCode: Int?,
    error: NSError,
): NSError {
    if (statusCode == null || statusCode == 101 || statusCode !in 100..599) return error
    val baseDescription = error.localizedDescription
    if ("HTTP status $statusCode" in baseDescription) return error
    val existingUserInfo: Map<Any?, Any?> = error.userInfo
    val updatedUserInfo = LinkedHashMap<Any?, Any?>(existingUserInfo.size + 1).apply {
        putAll(existingUserInfo)
        put(NSLocalizedDescriptionKey, "$baseDescription (HTTP status $statusCode)")
    }
    return NSError.errorWithDomain(
        domain = error.domain,
        code = error.code,
        userInfo = updatedUserInfo,
    )
}
