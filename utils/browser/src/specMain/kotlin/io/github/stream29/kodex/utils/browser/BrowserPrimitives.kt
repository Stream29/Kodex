@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.utils.browser

import kotlin.js.JsAny

/** Disposable registration handle for a browser event listener or page-hide flush hook. */
public fun interface BrowserSubscription {
    public fun dispose()
}

/** Document-level `pagehide` flush round shared by SQLite clients and web persistence. */
public interface BrowserPageHideFlushRound {
    public val epoch: Long
    public val startedAtMillis: Double
    public val settled: Boolean
    public fun awaitSettled(callback: () -> Unit)
}

/** Raised when a bounded browser `ReadableStream` exceeds its configured byte limit. */
public class BrowserStreamLimitExceededException(
    public val maxBytes: Int,
    public val receivedBytes: Long,
) : IllegalStateException("Browser stream exceeded limit of $maxBytes bytes (received $receivedBytes).")

/** Returns [source]'s `byteLength` if it is a current-realm `Uint8Array` within `Int`, else `-1`. */
public expect fun browserUint8ArrayLength(source: JsAny?): Int

/**
 * Copies [count] bytes starting at view-relative [sourceOffset] from [source] into
 * `[destinationOffset, destinationOffset + count)` of [destination], validating before any write
 * (including zero-length copies) and respecting `Uint8Array.byteOffset`.
 */
public expect fun copyBrowserBytes(
    source: JsAny, sourceOffset: Int, destination: ByteArray, destinationOffset: Int, count: Int,
): Unit

/** Allocates a current-realm `Uint8Array` containing [count] bytes from [source] at [offset]. */
public expect fun browserUint8ArrayFromByteArray(
    source: ByteArray, offset: Int = 0, count: Int = source.size - offset,
): JsAny

/** Returns [buffer]'s `byteLength` if it is a current-realm `ArrayBuffer` within `Int`, else `-1`. */
public expect fun browserArrayBufferLength(buffer: JsAny?): Int

/** Creates a `Uint8Array` view over a validated current-realm `ArrayBuffer` [buffer]. */
public expect fun browserUint8ArrayView(
    buffer: JsAny, byteOffset: Int = 0, length: Int = -1,
): JsAny

/** Creates a new browser `AbortController`. */
public expect fun createBrowserAbortController(): JsAny

/** Returns the `AbortSignal` owned by a browser `AbortController`. */
public expect fun browserAbortSignal(controller: JsAny): JsAny

/** Returns `true` when [signal] is an `AbortSignal` whose `aborted` property is `true`. */
public expect fun isBrowserAbortSignalAborted(signal: JsAny): Boolean

/** Aborts [controller] without propagating host exceptions. */
public expect fun abortBrowserController(controller: JsAny): Unit

/** Reads [stream] chunk-by-chunk up to [maxBytes], aborting/cancelling on error and releasing in `finally`. */
public expect suspend fun readBoundedBrowserStream(
    stream: JsAny,
    maxBytes: Int,
    abortController: JsAny? = null,
    onChunk: (chunk: JsAny, chunkByteLength: Int, totalReceived: Int) -> Unit,
): Int

/** Reads [stream] into a [ByteArray] bounded by [maxBytes], optionally reporting byte progress. */
public expect suspend fun readBoundedBrowserStreamBytes(
    stream: JsAny,
    maxBytes: Int,
    abortController: JsAny? = null,
    initialCapacity: Int = 0,
    onProgress: ((Int) -> Unit)? = null,
): ByteArray

/** Registers a DOM event listener on [target], reusing the same JS listener reference on dispose. */
public expect fun addBrowserEventListener(
    target: JsAny,
    type: String,
    capture: Boolean = false,
    passive: Boolean = false,
    once: Boolean = false,
    listener: (JsAny) -> Unit,
): BrowserSubscription

/** Registers a document-level `pagehide` pre-close flush hook invoked synchronously on round start. */
public expect fun registerBeforePageHideFlush(hook: () -> JsAny?): BrowserSubscription

/** Starts or returns the active document-level `pagehide` flush round for native [event] identity. */
public expect fun beginBrowserPageHideFlushRound(event: JsAny?): BrowserPageHideFlushRound

/** Returns the active document-level `pagehide` flush round, or `null` when none is active. */
public expect fun currentBrowserPageHideFlushRound(): BrowserPageHideFlushRound?

/** Idempotently installs the capture-phase `pageshow` listener clearing stale `pagehide` rounds. */
public expect fun ensureBrowserPageHideRoundLifecycle(): Unit

/** Monotonically increasing count of distinct document-level `pagehide` flush rounds started. */
public expect fun browserPageHideEpoch(): Long

/** Number of registered `pagehide` flush hooks currently in flight across all rounds. */
public expect fun browserPageHideInFlightFlushCount(): Int

/** Walks `document.activeElement` through open `shadowRoot` chains and returns the deepest element. */
public expect fun browserDeepActiveElement(): JsAny?

/** Returns the enclosing `ShadowRoot` of DOM [node], or `null` outside shadow trees. */
public expect fun browserShadowRootOf(node: JsAny): JsAny?

/** Returns the `activeElement` of the root (`Document` or `ShadowRoot`) containing DOM [node]. */
public expect fun browserRootActiveElement(node: JsAny): JsAny?

/** Returns `true` when `document.visibilityState === "hidden"` or `document.hidden === true`. */
public expect fun isBrowserDocumentHidden(): Boolean

/** Returns a monotonic browser timestamp in milliseconds (`performance.now()`, fallback `Date.now()`). */
public expect fun browserMonotonicNowMs(): Double
