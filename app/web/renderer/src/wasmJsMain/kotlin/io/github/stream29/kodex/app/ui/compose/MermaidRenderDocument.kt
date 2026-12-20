package io.github.stream29.kodex.app.ui.compose

// Only the random nonce is substituted. Diagram text and verified engine bytes travel over a private port.
internal const val MermaidRenderDocument = """
<!doctype html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-__NONCE__'; style-src 'unsafe-inline'; img-src data:; connect-src 'none'; font-src 'none'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'">
<style>html,body{margin:0;width:1024px;font-family:system-ui,sans-serif}</style>
</head><body><script nonce="__NONCE__">
(() => {
    'use strict';
    const nonce = document.currentScript.nonce;
    document.currentScript.remove();
""" + MermaidPassiveSurfaceScript + """
    const font = 'system-ui, sans-serif';
    const bounds = Element.prototype.getBoundingClientRect;
    Element.prototype.getBoundingClientRect = function() {
        const r = bounds.call(this), w = parseFloat(this.style?.maxWidth);
        if (this.style?.whiteSpace === 'nowrap' && Math.abs(r.width - w) <= 1 && this.scrollWidth > r.width - 1)
            return new DOMRect(r.x, r.y, w, r.height);
        return r;
    };
    const PURIFY_ATTRS = Object.freeze([
        'viewBox', 'preserveAspectRatio', 'markerWidth', 'markerHeight', 'markerUnits',
        'refX', 'refY', 'gradientUnits', 'gradientTransform', 'spreadMethod',
        'patternUnits', 'patternContentUnits', 'patternTransform',
        'clipPathUnits', 'maskUnits', 'maskContentUnits',
        'textLength', 'lengthAdjust', 'startOffset', 'pathLength',
        'dir', 'direction', 'unicode-bidi', 'writing-mode',
        'dominant-baseline', 'alignment-baseline', 'baseline-shift',
        'paint-order', 'stroke-miterlimit', 'clip-rule', 'text-rendering',
        'transform-origin', 'marker-start', 'marker-mid', 'marker-end',
        'xmlns:xlink', 'xlink:href'
    ]);
    const FORBID_TAGS = Object.freeze([
        'script','iframe','object','embed','image','img','audio','video','source','track','picture',
        'canvas','meta','link','base','form','input','button','select','textarea','option',
        'animate','animateMotion','animateTransform','set','mpath','feImage','portal','slot','template','noscript'
    ]);
    let baseSecure = [];
    let maxTextSize = 50000;
    let maxEdges = 500;
    let baselineHead = new Set();
    let baselineBody = new Set();
    let tainted = false;
    let foreignObjectTextSupported = null;

    function buildConfig(dark, simplify) {
        const secure = [
            ...baseSecure,
            'secure',
            'startOnLoad',
            'securityLevel',
            'suppressErrorRendering',
            'dompurifyConfig',
            'maxTextSize',
            'maxEdges',
            'arrowMarkerAbsolute'
        ];
        const config = {
            startOnLoad: false,
            securityLevel: 'strict',
            suppressErrorRendering: true,
            maxTextSize,
            maxEdges,
            arrowMarkerAbsolute: false,
            theme: dark ? 'dark' : 'default',
            fontFamily: font,
            themeVariables: { fontFamily: font },
            dompurifyConfig: {
                HTML_INTEGRATION_POINTS: { foreignobject: true },
                FORBID_TAGS: ['style']
            }
        };
        if (simplify) {
            config.htmlLabels = false;
            config.flowchart = { htmlLabels: false };
            config.class = { htmlLabels: false };
            secure.push('htmlLabels');
        }
        config.secure = [...new Set(secure)];
        return config;
    }

    function resetLayoutState() {
        try {
            for (const node of Array.from(document.body.childNodes)) {
                if (!baselineBody.has(node)) node.remove();
            }
            for (const node of Array.from(document.head.childNodes)) {
                if (!baselineHead.has(node)) node.remove();
            }
            document.documentElement.removeAttribute('style');
            document.body.removeAttribute('style');
            if (Array.isArray(document.adoptedStyleSheets) && document.adoptedStyleSheets.length) {
                document.adoptedStyleSheets = [];
            }
            mermaid.mermaidAPI.globalReset?.();
            mermaid.mermaidAPI.reset?.();
            mermaid.initialize(buildConfig(false, false));
            const after = mermaid.mermaidAPI.getConfig?.();
            if (document.body.childNodes.length !== baselineBody.size ||
                document.head.childNodes.length !== baselineHead.size) return false;
            for (const node of Array.from(document.body.childNodes)) {
                if (!baselineBody.has(node)) return false;
            }
            for (const node of Array.from(document.head.childNodes)) {
                if (!baselineHead.has(node)) return false;
            }
            return Boolean(after) &&
                after.securityLevel === 'strict' &&
                after.startOnLoad === false &&
                after.suppressErrorRendering === true &&
                after.maxTextSize === maxTextSize &&
                after.maxEdges === maxEdges &&
                after.theme === 'default' &&
                !after.themeCSS;
        } catch {
            return false;
        }
    }

    function resolveSurfaceBackground(requestDark, initialEffective, effectiveConfig) {
        const hostTheme = requestDark ? 'dark' : 'default';
        const hostBg = String(initialEffective?.themeVariables?.background ?? (requestDark ? '#333' : 'white')).trim().toLowerCase();
        const effTheme = effectiveConfig?.theme || hostTheme;
        const effDark = Boolean(effectiveConfig?.darkMode || effectiveConfig?.themeVariables?.darkMode || effTheme === 'dark');
        const effBg = typeof effectiveConfig?.themeVariables?.background === 'string'
            ? effectiveConfig.themeVariables.background.trim()
            : '';
        const themeDeviated = effTheme !== hostTheme || effDark !== requestDark;
        const bgDeviated = Boolean(effBg) && effBg.toLowerCase() !== hostBg;
        if (!themeDeviated && !bgDeviated) return null;
        if (effBg.toLowerCase() === 'transparent') return null;
        let candidate = effBg;
        if (!candidate || (effDark && effTheme === 'base' && candidate.toLowerCase() === '#f4f4f4')) {
            candidate = effDark ? '#333' : '#ffffff';
        }
        const probe = document.createElement('div');
        probe.style.backgroundColor = candidate;
        const resolved = probe.style.backgroundColor.trim();
        if (resolved && passiveCssValue('background-color', resolved, new Set())) return resolved;
        return effDark ? 'rgb(51, 51, 51)' : 'rgb(255, 255, 255)';
    }

    function sanitize(raw, simplify, surfaceBg) {
        const xml = new DOMParser().parseFromString(raw, 'image/svg+xml');
        const strict = !xml.querySelector('parsererror');
        const tree = DOMPurify.sanitize(raw, {
            PARSER_MEDIA_TYPE: strict ? 'application/xhtml+xml' : 'text/html',
            HTML_INTEGRATION_POINTS: { foreignobject: true },
            ADD_TAGS: [...PASSIVE_SVG, ...PASSIVE_HTML],
            ADD_ATTR: [...PURIFY_ATTRS],
            FORBID_TAGS: [...FORBID_TAGS],
            RETURN_DOM_FRAGMENT: true
        });
        const root = tree.firstElementChild;
        if (!root || root.localName !== 'svg' || root.namespaceURI !== SVG || tree.childElementCount !== 1)
            throw 'INVALID_OUTPUT';
        const anchors = Array.from(root.querySelectorAll('a')).reverse();
        for (const anchor of anchors) anchor.replaceWith(...anchor.childNodes);
        for (const node of [...root.querySelectorAll('*')]) {
            if (!isAllowedElement(node)) node.remove();
        }
        root.style.removeProperty('max-width');
        const ids = collectLocalIds(root);
        for (const node of [root, ...root.querySelectorAll('*')]) {
            if (node.namespaceURI === SVG && node.localName === 'style') {
                const cleanedSheet = cleanStyleSheet(node.textContent, root.id, ids);
                if (!cleanedSheet) {
                    node.remove();
                    continue;
                }
                node.textContent = cleanedSheet;
            }
            for (const attr of Array.from(node.attributes)) {
                if (!attr.namespaceURI && attr.name === 'style') {
                    const cleanedStyle = cleanInlineStyle(attr.value, ids);
                    if (cleanedStyle) node.setAttribute('style', cleanedStyle);
                    else node.removeAttribute('style');
                    continue;
                }
                if (!attr.namespaceURI && attr.name === 'font-family' && node.namespaceURI === SVG) {
                    const trimmedFont = attr.value.trim().replace(/;+$/, '').trim();
                    if (trimmedFont !== attr.value) attr.value = trimmedFont;
                }
                if (!isAllowedAttribute(node, attr, ids)) {
                    node.removeAttributeNode(attr);
                }
            }
        }
        const hasRichLabels = Boolean(root.querySelector('foreignObject'));
        if (simplify && hasRichLabels) throw 'INVALID_OUTPUT';
        const box = root.viewBox.baseVal;
        if (![box.x, box.y, box.width, box.height].every(Number.isFinite) || box.width <= 0 || box.height <= 0)
            throw 'INVALID_OUTPUT';
        const width = box.width, height = box.height;
        root.setAttribute('width', String(width));
        root.setAttribute('height', String(height));
        if (surfaceBg) {
            const bgStyle = document.createElementNS(SVG, 'style');
            bgStyle.textContent = 'svg{background-color:' + surfaceBg + '}';
            root.prepend(bgStyle);
        }
        const svg = new XMLSerializer().serializeToString(root);
        try {
            verifyPassiveSvg(svg);
        } catch {
            throw 'INVALID_OUTPUT';
        }
        return { width, height, svg, hasRichLabels, hasSurfaceBg: Boolean(surfaceBg) };
    }

    async function layout(request, simplify, state) {
        mermaid.mermaidAPI.globalReset?.();
        mermaid.mermaidAPI.reset?.();
        const hostConfig = buildConfig(request.dark, simplify);
        mermaid.initialize(hostConfig);
        const initialEffective = mermaid.mermaidAPI.getConfig?.() || hostConfig;
        const root = document.createElement('div');
        document.body.append(root);
        try {
            const id = 'kodex' + request.requestId + (simplify ? 's' : 'r');
            const result = await mermaid.render(id, request.source, root);
            const effectiveConfig = mermaid.mermaidAPI.getConfig?.() || initialEffective;
            const surfaceBg = resolveSurfaceBackground(request.dark, initialEffective, effectiveConfig);
            return sanitize(result.svg, simplify, surfaceBg);
        } finally {
            root.remove();
            if (!resetLayoutState()) {
                state.resetOk = false;
                tainted = true;
            }
        }
    }

    async function probeForeignObjectText() {
        if (foreignObjectTextSupported !== null) return foreignObjectTextSupported;
        const probeSvg = '<svg xmlns="http://www.w3.org/2000/svg" width="96" height="32" viewBox="0 0 96 32">' +
            '<foreignObject x="0" y="0" width="96" height="32">' +
            '<div xmlns="http://www.w3.org/1999/xhtml" style="margin:0;padding:0;background-color:transparent;color:#000;font-family:system-ui,sans-serif;font-size:16px;line-height:20px">Aa中文</div>' +
            '</foreignObject></svg>';
        const img = new Image(), canvas = document.createElement('canvas');
        try {
            img.src = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(probeSvg);
            await img.decode();
            canvas.width = 96;
            canvas.height = 32;
            const ctx = canvas.getContext('2d', { willReadFrequently: true });
            if (!ctx) return (foreignObjectTextSupported = false);
            ctx.drawImage(img, 0, 0, 96, 32);
            const data = ctx.getImageData(0, 0, 96, 32).data;
            for (let i = 3; i < data.length; i += 4) {
                if (data[i] > 0) return (foreignObjectTextSupported = true);
            }
            return (foreignObjectTextSupported = false);
        } catch {
            return (foreignObjectTextSupported = false);
        } finally {
            img.removeAttribute('src');
            canvas.width = canvas.height = 0;
        }
    }

    async function raster(image, dpr, simplified) {
        const { width, height, svg, hasRichLabels, hasSurfaceBg } = image;
        const scale = Math.min(dpr, 2, 8192 / width, 8192 / height, Math.sqrt(4194304 / (width * height)));
        const w = Math.max(1, Math.floor(width * scale)), h = Math.max(1, Math.floor(height * scale));
        if (!Number.isFinite(scale) || scale <= 0 || w > 8192 || h > 8192 || w * h > 4194304) throw 'RASTER_LIMIT';
        if (hasRichLabels && !(await probeForeignObjectText())) throw 'RASTER_COMPAT';
        const img = new Image(), canvas = document.createElement('canvas');
        try {
            img.src = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(svg);
            try {
                await img.decode();
            } catch {
                throw hasRichLabels ? 'RASTER_COMPAT' : 'RASTER';
            }
            canvas.width = w;
            canvas.height = h;
            const ctx = canvas.getContext('2d', { willReadFrequently: true });
            if (!ctx) throw 'RASTER_LIMIT';
            let data;
            try {
                ctx.drawImage(img, 0, 0, w, h);
                data = ctx.getImageData(0, 0, w, h).data;
            } catch {
                throw hasRichLabels ? 'RASTER_COMPAT' : 'RASTER';
            }
            const r0 = data[0], g0 = data[1], b0 = data[2], a0 = data[3];
            let hasVisible = false, hasContrast = false;
            for (let i = 0; i < data.length; i += 4) {
                const a = data[i + 3];
                if (a > 0) hasVisible = true;
                if (data[i] !== r0 || data[i + 1] !== g0 || data[i + 2] !== b0 || a !== a0) {
                    hasContrast = true;
                    break;
                }
            }
            // Do not treat an opaque uniform background alone as proof that diagram content rendered.
            if (!hasVisible || ((hasSurfaceBg || a0 > 0) && !hasContrast)) {
                throw hasRichLabels ? 'RASTER_COMPAT' : 'RASTER';
            }
            let blob;
            try {
                blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'));
            } catch {
                throw hasRichLabels ? 'RASTER_COMPAT' : 'RASTER';
            }
            if (!blob) throw 'RASTER';
            if (blob.size > 33554432) throw 'RASTER_LIMIT';
            return { width, height, simplified, bytes: await blob.arrayBuffer() };
        } finally {
            img.removeAttribute('src');
            canvas.width = canvas.height = 0;
        }
    }

    async function render(request, state) {
        const source = request.source;
        if (typeof source !== 'string' || !source.trim()) throw 'SYNTAX';
        if (source.length > maxTextSize) throw 'INPUT_LIMIT';
        const normal = await layout(request, false, state);
        if (request.output === 'svg') {
            return { width: normal.width, height: normal.height, svg: normal.svg, simplified: false };
        }
        try {
            return await raster(normal, request.dprBucket, false);
        } catch (error) {
            if (error !== 'RASTER_COMPAT' || !normal.hasRichLabels) throw error;
            try {
                const fallback = await layout(request, true, state);
                return await raster(fallback, request.dprBucket, true);
            } catch (fallbackError) {
                throw fallbackError === 'RASTER_LIMIT' ? 'RASTER_LIMIT' : 'RASTER';
            }
        }
    }

    function attach(event) {
        if (event.source !== parent || event.data?.type !== 'attach' || event.ports.length !== 1) return;
        removeEventListener('message', attach);
        const port = event.ports[0], sandboxGen = event.data.sandboxGen;
        let ready = false, busy = false;
        port.onmessage = async ({data}) => {
            if (data?.sandboxGen !== sandboxGen || busy) return;
            if (!ready && data.type === 'engine') {
                const script = document.createElement('script');
                try {
                    script.nonce = nonce;
                    script.textContent = new TextDecoder('utf-8', {fatal:true}).decode(data.bytes);
                    document.head.appendChild(script);
                    if (!window.mermaid?.initialize || !window.mermaid?.render || !window.mermaid?.mermaidAPI ||
                        !window.DOMPurify?.sanitize) throw 'BOOT';
                    const rawDefault = mermaid.mermaidAPI.defaultConfig || mermaid.mermaidAPI.getSiteConfig?.() ||
                        mermaid.mermaidAPI.getConfig?.() || {};
                    baseSecure = Array.isArray(rawDefault.secure) ? [...rawDefault.secure] : [];
                    maxTextSize = Number.isFinite(rawDefault.maxTextSize) && rawDefault.maxTextSize > 0
                        ? rawDefault.maxTextSize : 50000;
                    maxEdges = Number.isFinite(rawDefault.maxEdges) && rawDefault.maxEdges > 0
                        ? rawDefault.maxEdges : 500;
                    mermaid.mermaidAPI.globalReset?.();
                    mermaid.mermaidAPI.reset?.();
                    mermaid.initialize(buildConfig(false, false));
                } catch {
                    script.remove();
                    port.postMessage({type:'error', sandboxGen, code:'BOOT', phase:'engine'});
                    return;
                }
                script.remove();
                baselineHead = new Set(Array.from(document.head.childNodes));
                baselineBody = new Set(Array.from(document.body.childNodes));
                ready = true;
                port.postMessage({type:'engineReady', sandboxGen});
                return;
            }
            if (!ready || data.type !== 'render') return;
            const {requestId, output} = data;
            if (tainted) {
                port.postMessage({type:'error', sandboxGen, requestId, phase:'render', code:'RENDER', resetConfirmed:false});
                return;
            }
            busy = true;
            const state = { resetOk: true };
            try {
                const result = await render(data, state);
                const resetConfirmed = state.resetOk && !tainted;
                port.postMessage(
                    {type:'result', sandboxGen, requestId, output, resetConfirmed, ...result},
                    result.bytes ? [result.bytes] : []
                );
            } catch (error) {
                const code = ['SYNTAX','INPUT_LIMIT','RASTER_LIMIT','RASTER','INVALID_OUTPUT'].includes(error)
                    ? error
                    : (error?.hash || error?.name === 'UnknownDiagramError' || error?.name === 'YAMLException')
                        ? 'SYNTAX'
                        : 'RENDER';
                const resetConfirmed = state.resetOk && !tainted;
                port.postMessage({type:'error', sandboxGen, requestId, phase:'render', code, resetConfirmed});
            } finally { busy = false; }
        };
        port.postMessage({type:'bootstrapReady', sandboxGen});
    }
    addEventListener('message', attach);
})();
</script></body></html>
"""
