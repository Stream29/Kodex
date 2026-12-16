package io.github.stream29.kodex.app.ui.compose

// Only the nonce is substituted. The trusted renderer's output arrives on a private port.
internal const val MermaidViewerDocument = """
<!doctype html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-__NONCE__'; style-src 'unsafe-inline'; img-src 'none'; connect-src 'none'; font-src 'none'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'">
<style>
html,body{margin:0;width:100%;height:100%;overflow:hidden;touch-action:none;user-select:none;cursor:grab}
body:active{cursor:grabbing}main{position:absolute;transform-origin:0 0;pointer-events:none}
</style></head><body><main></main><script nonce="__NONCE__">
(() => {
    'use strict';
    document.currentScript.remove();
    const stage = document.querySelector('main');
    const svg = new Set(('svg g defs style title desc path polygon polyline line rect circle ellipse text tspan ' +
        'textPath marker clipPath mask pattern linearGradient radialGradient stop symbol use foreignObject').split(' '));
    const html = new Set('div span p b i strong em br small sub sup s code pre ul ol li'.split(' '));
    const attrs = new Set(('class id style role aria-label aria-roledescription aria-describedby aria-labelledby ' +
        'x y width height viewBox preserveAspectRatio d points x1 x2 y1 y2 r rx ry cx cy dx dy fx fy transform ' +
        'refX refY orient markerWidth markerHeight markerUnits clipPathUnits gradientUnits gradientTransform offset ' +
        'patternUnits patternTransform textLength lengthAdjust startOffset rotate fill fill-opacity fill-rule ' +
        'color opacity stroke stroke-width stroke-opacity stroke-linecap stroke-linejoin stroke-dasharray stroke-dashoffset ' +
        'marker-start marker-mid marker-end font-family font-size font-style font-weight text-decoration text-anchor ' +
        'dominant-baseline alignment-baseline letter-spacing display visibility overflow stop-color stop-opacity ' +
        'clip-path mask vector-effect shape-rendering').split(' '));
    function parse(text) {
        const doc = new DOMParser().parseFromString(text, 'image/svg+xml'), root = doc.documentElement;
        if (doc.doctype || doc.querySelector('parsererror') || root.localName !== 'svg' ||
            root.namespaceURI !== 'http://www.w3.org/2000/svg') throw Error();
        for (const node of [root, ...root.querySelectorAll('*')]) {
            const vector = node.namespaceURI === root.namespaceURI;
            if (!(vector && svg.has(node.localName)) && !(node.namespaceURI === 'http://www.w3.org/1999/xhtml' &&
                    node.closest('foreignObject') && html.has(node.localName))) {
                node.remove();
                continue;
            }
            for (const a of Array.from(node.attributes)) {
                if (a.localName === 'href' && vector && /^#[\w:.-]+$/.test(a.value)) continue;
                if (a.namespaceURI || !attrs.has(a.name)) node.removeAttributeNode(a);
            }
        }
        const {width, height} = root.viewBox.baseVal;
        if (![width, height].every(n => Number.isFinite(n) && n > 0)) throw Error();
        return {node:document.importNode(root, true), width, height};
    }
    addEventListener('click', e => { if (e.target.closest('a,area')) e.preventDefault(); }, true);
    function attach(e) {
        const initial = e.data;
        if (e.source !== parent || initial?.type !== 'attach' || e.ports.length !== 1) return;
        removeEventListener('message', attach);
        const port = e.ports[0], pointers = new Map();
        let current = initial, shown = 0, visible = false, fit = true, scale = 1, x = 0, y = 0, w, h, vw, vh;
        const send = (type, v = current) => port.postMessage({
            type, viewerGen:v.viewerGen, renderSeq:v.renderSeq, themeBg:v.themeBg,
            preserveViewport:v.preserveViewport, scale, code:type === 'viewerError' ? 'INVALID_OUTPUT' : undefined
        });
        const usable = () => visible && innerWidth > 16 && innerHeight > 16;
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
            fit = false;
            next = Math.max(Math.min(0.05, scale), Math.min(Math.max(32, scale), next));
            x = bx + (x - ax) * next / scale;
            y = by + (y - ay) * next / scale;
            const changed = scale !== next;
            scale = next;
            paint();
            if (changed) send('scaleChanged');
        }
        const resize = new ResizeObserver(() => {
            if (!usable()) return release();
            const old = scale;
            paint();
            if (old !== scale) send('scaleChanged');
        });
        addEventListener('wheel', e => {
            e.preventDefault();
            const unit = e.deltaMode === 1 ? 16 : e.deltaMode === 2 ? innerHeight : 1;
            transform(scale * Math.exp(-e.deltaY * unit / 500), e.clientX, e.clientY);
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
            transform(a && b ? scale*b/a : scale, ax, ay, bx, by);
        });
        for (const event of ['pointerup','pointercancel','lostpointercapture'])
            addEventListener(event, e => pointers.delete(e.pointerId));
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
                visible = v.visible === true;
                if (!visible) { resize.disconnect(); release(); }
                else { resize.observe(document.body); paint(); }
            } else if (v.type === 'display' && v.renderSeq > shown) {
                try {
                    const image = parse(v.svg);
                    document.documentElement.style.backgroundColor = v.themeBg;
                    if (!v.preserveViewport || !shown) fit = true;
                    stage.replaceChildren(image.node);
                    w = image.width;
                    h = image.height;
                    current = {viewerGen:v.viewerGen, renderSeq:v.renderSeq, themeBg:v.themeBg, preserveViewport:v.preserveViewport};
                    shown = v.renderSeq;
                    paint();
                    send('displayed');
                } catch { send('viewerError', v); }
            } else if (v.type === 'view' && shown === v.renderSeq && usable()) {
                if (v.action === 'fit') { fit = true; paint(); send('scaleChanged'); }
                else {
                    const next = {actual:1, zoomIn:scale*1.25, zoomOut:scale/1.25}[v.action];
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
