package io.github.stream29.kodex.app.ui.compose

// Only the nonce is substituted. The trusted renderer's output arrives on a private port.
internal const val MermaidViewerDocument = """
<!doctype html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-__NONCE__'; style-src 'unsafe-inline'; img-src 'none'; connect-src 'none'; font-src 'none'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'">
<style>
html,body{margin:0;width:100%;height:100%;overflow:hidden;touch-action:none;user-select:none;cursor:grab;font-family:system-ui,sans-serif}
body:active{cursor:grabbing}
main{position:absolute;left:0;top:0;transform-origin:0 0;pointer-events:none;overflow:hidden}
</style></head><body><main></main><script nonce="__NONCE__">
(() => {
    'use strict';
    document.currentScript.remove();
""" + MermaidPassiveSurfaceScript + """
    const stage = document.querySelector('main');
    let surfaceLayer = null, surfaceShadow = null;
    addEventListener('click', e => {
        if (e.target?.closest?.('a,area') || e.composedPath().some(n => n?.localName === 'a' || n?.localName === 'area')) {
            e.preventDefault();
        }
    }, true);
    function attach(e) {
        const initial = e.data;
        if (e.source !== parent || initial?.type !== 'attach' || e.ports.length !== 1) return;
        removeEventListener('message', attach);
        const port = e.ports[0], pointers = new Map();
        let current = initial, shown = 0, visible = false, fit = true, scale = 1, x = 0, y = 0, w, h, vw, vh;
        const send = (type, v = current) => port.postMessage({
            type, viewerGen:v.viewerGen, renderSeq:v.renderSeq, themeBg:v.themeBg,
            scale, code:type === 'viewerError' ? 'INVALID_OUTPUT' : undefined
        });
        const usable = () => visible && innerWidth > ${MediaViewportConstants.MinUsableViewportCssPx} && innerHeight > ${MediaViewportConstants.MinUsableViewportCssPx};
        function release() {
            for (const id of pointers.keys()) if (document.body.hasPointerCapture(id)) document.body.releasePointerCapture(id);
            pointers.clear();
        }
        function paint() {
            if (!usable() || !shown) return;
            if (fit) {
                scale = Math.min(innerWidth / w, innerHeight / h);
                x = (innerWidth - w * scale) / 2;
                y = (innerHeight - h * scale) / 2;
            } else if (vw) {
                x += (innerWidth - vw) / 2;
                y += (innerHeight - vh) / 2;
            }
            vw = innerWidth;
            vh = innerHeight;
            stage.style.transform = 'translate(' + x + 'px,' + y + 'px) scale(' + scale + ')';
        }
        function transform(next, ax, ay, bx = ax, by = ay) {
            if (!usable() || !shown) return;
            if (!Number.isFinite(next) || next <= 0 ||
                !Number.isFinite(scale) || scale <= 0 ||
                !Number.isFinite(ax) || !Number.isFinite(ay) ||
                !Number.isFinite(bx) || !Number.isFinite(by)) return;
            fit = false;
            next = Math.max(Math.min(${MediaViewportConstants.MinScale}, scale), Math.min(Math.max(${MediaViewportConstants.MaxScale}, scale), next));
            x = bx + (x - ax) * next / scale;
            y = by + (y - ay) * next / scale;
            scale = next;
            paint();
        }
        let showId, reported;
        function reportViewport() {
            if (!visible || !shown) return;
            const value = usable();
            if (reported === value) return;
            reported = value;
            port.postMessage({...current, type:'viewport', showId, usable:value});
        }
        function repaint() {
            if (!usable() || (vw != null && vh != null && (innerWidth !== vw || innerHeight !== vh))) release();
            paint();
        }
        const resize = new ResizeObserver(() => {
            reportViewport();
            repaint();
        });
        function observeShown() {
            if (!visible || !shown) return;
            // Reset the observer's last delivered size as well as our boolean baseline.
            resize.disconnect();
            resize.observe(document.body);
            reported = undefined;
            reportViewport();
        }
        addEventListener('wheel', e => {
            e.preventDefault();
            if (!usable() || !shown || !Number.isFinite(e.deltaY) || e.deltaY === 0) return;
            const unit = e.deltaMode === 1 ? ${MediaViewportConstants.WheelLinePx} : e.deltaMode === 2 ? innerHeight : 1;
            transform(scale * Math.exp(-e.deltaY * unit / ${MediaViewportConstants.WheelDecay}), e.clientX, e.clientY);
        }, {passive:false});
        function gesture() {
            const [a, b = a] = pointers.values();
            return [(a.clientX+b.clientX)/2, (a.clientY+b.clientY)/2, Math.hypot(a.clientX-b.clientX,a.clientY-b.clientY)];
        }
        addEventListener('pointerdown', e => {
            if (!usable() || e.button !== 0 || pointers.size >= 2) return;
            document.body.setPointerCapture(e.pointerId);
            pointers.set(e.pointerId, e);
        });
        addEventListener('pointermove', e => {
            if (!pointers.has(e.pointerId)) return;
            const [ax,ay,a] = gesture();
            pointers.set(e.pointerId,e);
            const [bx,by,b] = gesture();
            if (ax === bx && ay === by && a === b) return;
            transform(a && b ? scale*b/a : scale, ax, ay, bx, by);
        });
        for (const event of ['pointerup','lostpointercapture'])
            addEventListener(event, e => pointers.delete(e.pointerId));
        addEventListener('pointercancel', release);
        addEventListener('blur', release);
        addEventListener('pagehide', release);
        addEventListener('keydown', e => {
            if (!usable() || e.key !== 'Escape' || e.isComposing || e.keyCode === 229) return;
            e.preventDefault();
            if (!e.repeat && !e.shiftKey && !e.ctrlKey && !e.altKey && !e.metaKey) send('requestClose');
        }, true);
        port.onmessage = ({data:v}) => {
            if (v?.viewerGen !== initial.viewerGen || !Number.isSafeInteger(v.renderSeq) || v.renderSeq < shown) return;
            if (v.type === 'setVisible') {
                const wasVisible = visible;
                visible = v.visible === true;
                showId = v.showId;
                if (!visible) { resize.disconnect(); release(); }
                else if (!wasVisible && shown) { repaint(); observeShown(); }
            } else if (v.type === 'display' && v.renderSeq > shown) {
                try {
                    const image = verifyPassiveSvg(v.svg);
                    const layer = document.createElement('div');
                    layer.style.cssText = 'display:block;width:' + image.width + 'px;height:' + image.height +
                        'px;overflow:hidden;pointer-events:none;user-select:none';
                    const shadow = layer.attachShadow({ mode: 'closed' });
                    shadow.appendChild(image.node);
                    document.documentElement.style.backgroundColor = v.themeBg;
                    stage.style.width = image.width + 'px';
                    stage.style.height = image.height + 'px';
                    stage.replaceChildren(layer);
                    surfaceLayer = layer;
                    surfaceShadow = shadow;
                    w = image.width;
                    h = image.height;
                    current = {viewerGen:v.viewerGen, renderSeq:v.renderSeq, themeBg:v.themeBg};
                    shown = v.renderSeq;
                    repaint();
                    send('displayed');
                    observeShown();
                } catch { send('viewerError', v); }
            } else if (v.type === 'view' && shown === v.renderSeq && usable()) {
                if (v.action === 'fit') { fit = true; paint(); }
                else {
                    const next = {actual:1, zoomIn:scale*${MediaViewportConstants.StepFactor}, zoomOut:scale/${MediaViewportConstants.StepFactor}}[v.action];
                    if (Number.isFinite(next)) transform(next, innerWidth/2, innerHeight/2);
                }
            }
        };
        document.documentElement.style.backgroundColor = initial.themeBg;
        send('viewerReady');
    }
    addEventListener('message', attach);
})();
</script></body></html>
"""
