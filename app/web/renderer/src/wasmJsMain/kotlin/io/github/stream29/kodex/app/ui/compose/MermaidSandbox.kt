@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.JsAny
import kotlinx.coroutines.suspendCancellableCoroutine

internal class MermaidRenderException(val code: String) : Exception(code)
internal data class MermaidPng(val bitmap: ImageBitmap, val width: Float, val height: Float, val simplified: Boolean)
internal data class MermaidSvg(val svg: String, val width: Float, val height: Float, val simplified: Boolean)

internal object MermaidSandbox : MermaidSandboxController(MermaidRenderDocument)

internal open class MermaidSandboxController(private val template: String) {
    private var bridge: JsAny? = null

    suspend fun renderPng(source: String, dark: Boolean, dpr: Float): MermaidPng {
        val result = submit(source, dark, dpr, "png")
        val bytes = checkNotNull(result.bytes)
        val png = ByteArray(result.length)
        var offset = 0
        while (offset < png.size) {
            val word = pngWord(bytes, offset)
            repeat(minOf(4, png.size - offset)) { index -> png[offset + index] = (word ushr (8 * index)).toByte() }
            offset += 4
        }
        val bitmap = try {
            png.decodeToImageBitmap()
        } catch (_: Exception) {
            throw MermaidRenderException("INVALID_OUTPUT")
        }
        return MermaidPng(bitmap, result.width.toFloat(), result.height.toFloat(), result.simplified)
    }

    suspend fun renderSvg(source: String, dark: Boolean): MermaidSvg {
        val result = submit(source, dark, 1f, "svg")
        return MermaidSvg(checkNotNull(result.svg), result.width.toFloat(), result.height.toFloat(), result.simplified)
    }

    private suspend fun submit(source: String, dark: Boolean, dpr: Float, output: String): MermaidResultJs =
        suspendCancellableCoroutine { continuation ->
            val controller = bridge ?: createMermaidBridge(template).also { bridge = it }
            val id = enqueueMermaid(controller, source, dark, dpr.toDouble(), output) { result ->
                if (continuation.isActive) {
                    val error = result.code
                    if (error == null) continuation.resume(result)
                    else continuation.resumeWithException(MermaidRenderException(error))
                }
            }
            continuation.invokeOnCancellation { cancelMermaid(controller, id) }
        }

    fun close() {
        val controller = bridge ?: return
        bridge = null
        closeMermaid(controller)
    }
}

private external interface MermaidResultJs : JsAny {
    val code: String?
    val width: Double
    val height: Double
    val bytes: JsAny?
    val length: Int
    val svg: String?
    val simplified: Boolean
}

@JsFun("(v, i) => i + 4 <= v.byteLength ? v.getUint32(i, true) | 0 : new Uint8Array(v.buffer, i).reduce((n,b,j) => n | (b << (j*8)), 0)")
private external fun pngWord(view: JsAny, offset: Int): Int

@JsFun("(c, source, dark, dpr, output, cb) => c.enqueue(source, dark, dpr, output, cb)")
private external fun enqueueMermaid(
    controller: JsAny,
    source: String,
    dark: Boolean,
    dpr: Double,
    output: String,
    callback: (MermaidResultJs) -> Unit,
): Double

@JsFun("(c, id) => c.cancel(id)")
private external fun cancelMermaid(controller: JsAny, id: Double)

@JsFun("(c) => c.close()")
private external fun closeMermaid(controller: JsAny)

// The queue is owned by the page. A cancelled active layout still owns the frame until its reply or destruction.
@JsFun("""(template) => {
    const queue = [];
    let frame, port, active, timer, generation = 0, sequence = 0, ready = false;
    function reset() {
        generation++;
        clearTimeout(timer);
        port?.close();
        frame?.remove();
        frame = port = null;
        ready = false;
    }
    function finish(result, destroy = false) {
        clearTimeout(timer);
        if (destroy) reset();
        const task = active;
        active = null;
        task?.callback?.(result);
        pump();
    }
    function timeout(ms) {
        clearTimeout(timer);
        timer = setTimeout(() => finish({code:'TIMEOUT'}, true), ms);
    }
    function send() {
        if (!active.callback) return finish(null);
        timeout(3000);
        port.postMessage({type:'render', sandboxGen:generation, ...active.message});
    }
    function validated(data) {
        if (data.output !== active.message.output || !Number.isFinite(data.width) || !(data.width > 0) ||
            !Number.isFinite(data.height) || !(data.height > 0) || typeof data.simplified !== 'boolean') return null;
        if (data.output === 'svg') {
            if (typeof data.svg !== 'string' || !data.svg || data.bytes || data.simplified !== false) return null;
            return {...data, code:null};
        }
        if (!(data.bytes instanceof ArrayBuffer) || data.svg) return null;
        const v = new DataView(data.bytes);
        if (v.byteLength < 33 || v.byteLength > 33554432 || v.getUint32(0) !== 0x89504e47 ||
            v.getUint32(4) !== 0x0d0a1a0a || v.getUint32(8) !== 13 || v.getUint32(12) !== 0x49484452) return null;
        const w = v.getUint32(16), h = v.getUint32(20);
        if (!w || !h || w > 8192 || h > 8192 || w * h > 4194304) return null;
        return {...data, bytes:v, length:v.byteLength, code:null};
    }
    function boot() {
        const sandboxGen = ++generation;
        timeout(10000);
        const nonce = btoa(String.fromCharCode(...crypto.getRandomValues(new Uint8Array(24))));
        frame = document.createElement('iframe');
        frame.style.cssText = 'position:fixed;left:-10000px;top:0;width:1024px;height:768px;visibility:hidden;pointer-events:none;border:none';
        frame.tabIndex = -1;
        frame.setAttribute('aria-hidden','true');
        frame.setAttribute('sandbox','allow-scripts');
        frame.setAttribute('data-kodex-mermaid','render');
        frame.srcdoc = template.replaceAll('__NONCE__', nonce);
        let phase = 'bootstrap';
        frame.onload = () => {
            if (sandboxGen !== generation) return;
            if (port) return finish({code:'BOOT'}, true);
            const channel = new MessageChannel();
            port = channel.port1;
            port.onmessageerror = () => {
                if (generation === sandboxGen) finish({code:'INVALID_OUTPUT'}, true);
            };
            port.onmessage = async ({data}) => {
                if (sandboxGen !== generation) return;
                if (!active) { reset(); return; }
                if (data?.sandboxGen !== sandboxGen) return finish({code:'INVALID_OUTPUT'}, true);
                if (phase === 'bootstrap' && data.type === 'bootstrapReady') {
                    phase = 'loading';
                    try {
                        const bytes = await globalThis.kodexBrowserAuth.loadMermaidEngine();
                        if (sandboxGen !== generation) return;
                        phase = 'engine';
                        port.postMessage({type:'engine', sandboxGen, bytes}, [bytes]);
                    } catch (e) {
                        if (sandboxGen === generation) finish({code:e?.code === 'INTEGRITY' ? 'INTEGRITY' : 'ASSET_UNAVAILABLE'}, true);
                    }
                    return;
                }
                if (phase === 'engine' && data.type === 'engineReady') {
                    phase = 'render';
                    ready = true;
                    return send();
                }
                if (!ready) return finish({code:'BOOT'}, true);
                if (data.requestId !== active.message.requestId) return finish({code:'INVALID_OUTPUT'}, true);
                const clean = data.resetConfirmed === true;
                if (data.type === 'error') {
                    const code = ['SYNTAX','INPUT_LIMIT','RASTER_LIMIT','RASTER','INVALID_OUTPUT'].includes(data.code)
                        ? data.code : 'RENDER';
                    return finish({code}, !clean);
                }
                const result = data.type === 'result' && validated(data);
                if (result) finish(result, !clean);
                else finish({code:'INVALID_OUTPUT'}, true);
            };
            frame.contentWindow.postMessage({type:'attach', sandboxGen}, '*', [channel.port2]);
        };
        document.body.appendChild(frame);
    }
    function pump() {
        if (active || !queue.length) return;
        active = queue.shift();
        try { if (ready) send(); else boot(); }
        catch { finish({code:'BOOT'}, true); }
    }
    function close() {
        removeEventListener('pagehide', close);
        const tasks = [active, ...queue];
        queue.length = 0;
        active = null;
        reset();
        for (const task of tasks) task?.callback?.({code:'BOOT'});
    }
    return {
        enqueue(source, dark, dpr, output, callback) {
            addEventListener('pagehide', close);
            const requestId = ++sequence;
            const dprBucket = Number.isFinite(dpr) && dpr > 0 ? Math.min(dpr, 2) : 1;
            queue.push({message:{requestId,source,dark,dprBucket,output}, callback});
            pump();
            return requestId;
        },
        cancel(id) {
            if (active?.message.requestId === id) active.callback = null;
            const i = queue.findIndex(task => task.message.requestId === id);
            if (i >= 0) queue.splice(i, 1);
        },
        close
    };
}""")
private external fun createMermaidBridge(template: String): JsAny
