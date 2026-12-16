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
    const SVG = 'http://www.w3.org/2000/svg', HTML = 'http://www.w3.org/1999/xhtml';
    const font = 'system-ui, sans-serif';
    const bounds = Element.prototype.getBoundingClientRect;
    Element.prototype.getBoundingClientRect = function() {
        const r = bounds.call(this), w = parseFloat(this.style?.maxWidth);
        if (this.style?.whiteSpace === 'nowrap' && Math.abs(r.width - w) <= 1 && this.scrollWidth > r.width - 1)
            return new DOMRect(r.x, r.y, w, r.height);
        return r;
    };
    const passiveHtml = new Set('div span p b i strong em br small sub sup s code pre ul ol li'.split(' '));
    const passiveSvg = new Set(('svg g defs style title desc path polygon polyline line rect circle ellipse text tspan ' +
        'textPath marker clipPath mask pattern linearGradient radialGradient stop symbol use foreignObject').split(' '));
    const presentation = new Set(('fill fill-opacity fill-rule color background-color opacity stroke stroke-width stroke-opacity ' +
        'stroke-linecap stroke-linejoin stroke-dasharray stroke-dashoffset marker-start marker-mid marker-end ' +
        'font-family font-size font-style font-weight line-height text-decoration text-align text-anchor dominant-baseline ' +
        'alignment-baseline vertical-align white-space overflow-wrap word-break word-spacing letter-spacing ' +
        'display visibility overflow box-sizing width height min-width min-height max-width max-height flex-direction ' +
        'margin margin-top margin-bottom margin-left margin-right padding padding-top padding-bottom padding-left padding-right ' +
        'border border-radius border-color border-width border-style transform transform-origin rx ry ' +
        'stop-color stop-opacity clip-path mask vector-effect shape-rendering').split(' '));
    const localUrl = /^url\(\s*(['"]?)#[\w:.-]+\1\s*\)$/i;
    function passiveValue(value) {
        if (localUrl.test(value)) return true;
        // Values are already parsed by CSSOM. Only inert numeric/colour/transform functions survive.
        if (/[\\@{}]/.test(value)) return false;
        for (const call of value.matchAll(/([\w-]+)\s*\(/g)) {
            if (!/^(rgb|rgba|hsl|hsla|calc|min|max|clamp|translate[xy]?|scale[xy]?|rotate|matrix)$/i.test(call[1])) return false;
        }
        return true;
    }
    function cleanDeclarations(style) {
        for (const name of Array.from(style)) {
            if (!presentation.has(name) || !passiveValue(style.getPropertyValue(name))) style.removeProperty(name);
        }
        return style.cssText;
    }
    function cleanSheet(text) {
        const sheet = new CSSStyleSheet();
        sheet.replaceSync(text);
        return Array.from(sheet.cssRules).filter(rule => rule instanceof CSSStyleRule)
            .map(rule => rule.selectorText + '{' + cleanDeclarations(rule.style) + '}').join('\n');
    }
    function sanitize(raw, rich) {
        const xml = new DOMParser().parseFromString(raw, 'image/svg+xml');
        const strict = !xml.querySelector('parsererror');
        const tree = DOMPurify.sanitize(raw, {
            PARSER_MEDIA_TYPE: strict ? 'application/xhtml+xml' : 'text/html',
            HTML_INTEGRATION_POINTS: { foreignobject: true },
            // XML mode preserves case, but DOMPurify's default SVG lists use HTML spelling.
            ADD_TAGS: [...passiveSvg],
            ADD_ATTR: ['viewBox', 'preserveAspectRatio', 'markerWidth', 'markerHeight', 'markerUnits',
                'refX', 'refY', 'gradientUnits', 'gradientTransform', 'patternUnits', 'patternTransform',
                'clipPathUnits', 'textLength', 'lengthAdjust', 'startOffset'],
            FORBID_TAGS: ['script','iframe','object','embed','image','img','audio','video','meta','link','base','form'],
            RETURN_DOM_FRAGMENT: true
        });
        const root = tree.firstElementChild;
        if (!root || root.localName !== 'svg' || root.namespaceURI !== SVG || tree.childElementCount !== 1)
            throw 'INVALID_OUTPUT';
        for (const node of [root, ...root.querySelectorAll('*')]) {
            const tag = node.localName;
            if (tag === 'a') { node.replaceWith(...node.childNodes); continue; }
            if (!(node.namespaceURI === SVG && passiveSvg.has(tag)) &&
                !(node.namespaceURI === HTML && passiveHtml.has(tag) && node.closest('foreignObject'))) {
                node.remove();
                continue;
            }
            if (tag === 'style') node.textContent = cleanSheet(node.textContent);
            for (const attr of Array.from(node.attributes)) {
                const name = attr.localName.toLowerCase(), value = attr.value.trim();
                if (name.startsWith('on') || ['src','srcset','target','action','formaction','base','tabindex','autofocus','contenteditable','ping'].includes(name) ||
                    (name === 'href' && (node.namespaceURI !== SVG || !/^#[\w:.-]+$/.test(value))) ||
                    (name !== 'style' && (presentation.has(name) || name === 'filter' || name === 'cursor') && !passiveValue(value))) {
                    node.removeAttributeNode(attr);
                }
            }
            if (node.hasAttribute('style')) cleanDeclarations(node.style);
        }
        if (!rich && root.querySelector('foreignObject')) throw 'INVALID_OUTPUT';
        const box = root.viewBox.baseVal;
        if (![box.x, box.y, box.width, box.height].every(Number.isFinite) || box.width <= 0 || box.height <= 0)
            throw 'INVALID_OUTPUT';
        const width = box.width, height = box.height;
        root.style.removeProperty('max-width');
        root.setAttribute('width', String(width));
        root.setAttribute('height', String(height));
        const style = document.createElementNS(SVG, 'style');
        style.textContent = 'text,tspan,foreignObject *{font-family:' + font + ' !important}';
        root.prepend(style);
        const svg = new XMLSerializer().serializeToString(root);
        if (new DOMParser().parseFromString(svg, 'image/svg+xml').querySelector('parsererror')) throw 'INVALID_OUTPUT';
        return { width, height, svg, labelMode: rich ? 'rich' : 'simple' };
    }
    async function layout(request, rich) {
        const config = {
            startOnLoad: false, securityLevel: 'strict', suppressErrorRendering: true,
            theme: request.dark ? 'dark' : 'default', fontFamily: font,
            themeVariables: { fontFamily: font }, htmlLabels: rich, flowchart: { htmlLabels: rich },
            dompurifyConfig: { HTML_INTEGRATION_POINTS: { foreignobject: true } }
        };
        const defaults = mermaid.mermaidAPI.getConfig();
        config.secure = [...new Set([...defaults.secure, ...Object.keys(config), 'themeCSS', 'secure',
            'maxTextSize', 'maxEdges', 'sequence', 'class', 'state', 'er', 'gantt', 'pie', 'timeline', 'mindmap', 'gitGraph'])];
        mermaid.initialize(config);
        const root = document.createElement('div');
        document.body.append(root);
        try {
            const id = 'kodex' + request.requestId + (rich ? 'r' : 's');
            const result = await mermaid.render(id, request.source, root);
            return sanitize(result.svg, rich);
        } finally {
            root.remove();
        }
    }
    async function raster(image, dpr) {
        const {width, height, svg, labelMode} = image;
        const scale = Math.min(dpr, 2, 8192 / width, 8192 / height, Math.sqrt(4194304 / (width * height)));
        const w = Math.max(1, Math.floor(width * scale)), h = Math.max(1, Math.floor(height * scale));
        if (!Number.isFinite(scale) || scale <= 0 || w * h > 4194304) throw 'LIMIT';
        const img = new Image(), canvas = document.createElement('canvas');
        try {
            img.src = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(svg);
            await img.decode();
            canvas.width = w;
            canvas.height = h;
            const ctx = canvas.getContext('2d', {willReadFrequently:true});
            ctx.drawImage(img, 0, 0, w, h);
            const data = ctx.getImageData(0, 0, w, h).data;
            let visible = false;
            for (let i = 3; i < data.length; i += 4) {
                if (data[i]) { visible = true; break; }
            }
            if (!visible) throw 'RASTER';
            const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'));
            if (!blob) throw 'RASTER';
            return {width, height, labelMode, bytes:await blob.arrayBuffer()};
        } finally {
            img.removeAttribute('src');
            canvas.width = canvas.height = 0;
        }
    }
    async function render(request) {
        const source = request.source;
        if (typeof source !== 'string' || !source.trim()) throw 'SYNTAX';
        if (/%%\s*\{/.test(source) || /^\s*---\s*(?:\r?\n|$)/.test(source)) throw 'POLICY';
        if (source.length > mermaid.mermaidAPI.getConfig().maxTextSize) throw 'LIMIT';
        const rich = await layout(request, true);
        if (request.output === 'svg') return rich;
        try {
            return await raster(rich, request.dprBucket);
        } catch {
            try {
                return await raster(await layout(request, false), request.dprBucket);
            } catch (error) {
                throw error === 'LIMIT' ? 'LIMIT' : 'RASTER';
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
                    if (!window.mermaid?.initialize || !window.mermaid?.render || !window.DOMPurify?.sanitize) throw 'BOOT';
                    mermaid.initialize({startOnLoad:false, securityLevel:'strict', suppressErrorRendering:true});
                    ready = true;
                    port.postMessage({type:'engineReady', sandboxGen});
                } catch {
                    port.postMessage({type:'error', sandboxGen, code:'BOOT', phase:'engine'});
                } finally { script.remove(); }
                return;
            }
            if (!ready || data.type !== 'render') return;
            busy = true;
            const {requestId, output} = data;
            try {
                const result = await render(data);
                port.postMessage({type:'result', sandboxGen, requestId, output, ...result}, result.bytes ? [result.bytes] : []);
            } catch (error) {
                const code = ['SYNTAX','POLICY','LIMIT','RASTER','INVALID_OUTPUT'].includes(error) ? error :
                    error?.hash ? 'SYNTAX' : 'RENDER';
                port.postMessage({type:'error', sandboxGen, requestId, phase:'render', code});
            } finally { busy = false; }
        };
        port.postMessage({type:'bootstrapReady', sandboxGen});
    }
    addEventListener('message', attach);
})();
</script></body></html>
"""
