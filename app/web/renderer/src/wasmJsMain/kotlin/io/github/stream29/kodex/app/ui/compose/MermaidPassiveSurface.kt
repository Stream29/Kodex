package io.github.stream29.kodex.app.ui.compose

// Shared passive SVG/XHTML/CSSOM policy embedded by both MermaidRenderDocument and MermaidViewerDocument.
// Keeps sanitization and independent viewer verification on a single rule set without drift.
internal const val MermaidPassiveSurfaceScript = """
    const SVG = 'http://www.w3.org/2000/svg';
    const HTML = 'http://www.w3.org/1999/xhtml';
    const XMLNS = 'http://www.w3.org/2000/xmlns/';
    const XLINK = 'http://www.w3.org/1999/xlink';
    const XML = 'http://www.w3.org/XML/1998/namespace';
    const PASSIVE_SVG = new Set(('svg g defs style title desc path polygon polyline line rect circle ellipse ' +
        'text tspan textPath marker clipPath mask pattern linearGradient radialGradient stop symbol use ' +
        'foreignObject').split(' '));
    const PASSIVE_HTML = new Set(('div span p b i strong em br small sub sup s u del ins mark code pre ' +
        'blockquote hr ul ol li dl dt dd table thead tbody tfoot tr th td h1 h2 h3 h4 h5 h6 bdi bdo').split(' '));
    const PASSIVE_CSS = new Set(('fill fill-opacity fill-rule color background-color opacity stroke stroke-width ' +
        'stroke-opacity stroke-linecap stroke-linejoin stroke-dasharray stroke-dashoffset stroke-miterlimit ' +
        'paint-order marker-start marker-mid marker-end clip-path clip-rule mask stop-color stop-opacity ' +
        'vector-effect shape-rendering text-rendering font-family font-size font-style font-weight font-stretch ' +
        'font-variant font-variant-caps font-variant-ligatures font-variant-numeric font-variant-east-asian ' +
        'font-variant-alternates font-variant-position font-variant-emoji font-kerning font-optical-sizing ' +
        'font-feature-settings font-variation-settings font-size-adjust line-height text-decoration ' +
        'text-decoration-line text-decoration-style text-decoration-color text-decoration-thickness ' +
        'text-underline-offset text-align text-anchor dominant-baseline alignment-baseline baseline-shift ' +
        'vertical-align text-overflow text-transform text-indent direction unicode-bidi writing-mode ' +
        'text-orientation white-space white-space-collapse text-wrap text-wrap-mode text-wrap-style ' +
        'overflow-wrap word-break word-spacing letter-spacing hyphens tab-size display visibility overflow ' +
        'overflow-x overflow-y box-sizing width height min-width min-height max-width max-height flex-direction ' +
        'flex-wrap flex-grow flex-shrink flex-basis align-items align-content align-self justify-content ' +
        'justify-items justify-self gap row-gap column-gap margin margin-top margin-bottom margin-left ' +
        'margin-right padding padding-top padding-bottom padding-left padding-right border border-color ' +
        'border-width border-style border-radius border-top-width border-right-width border-bottom-width ' +
        'border-left-width border-top-style border-right-style border-bottom-style border-left-style ' +
        'border-top-color border-right-color border-bottom-color border-left-color border-top-left-radius ' +
        'border-top-right-radius border-bottom-right-radius border-bottom-left-radius border-collapse ' +
        'border-spacing table-layout list-style-type list-style-position box-shadow text-shadow transform ' +
        'transform-origin rx ry').split(' '));
    const URL_REF_PROPS = new Set(['marker-start','marker-mid','marker-end','clip-path','mask','fill','stroke']);
    const PASSIVE_ATTRS = new Set(('id class role aria-label aria-roledescription aria-describedby ' +
        'aria-labelledby aria-hidden title x y width height viewBox preserveAspectRatio d points x1 x2 y1 y2 ' +
        'r rx ry cx cy dx dy fx fy fr transform transform-origin refX refY orient markerWidth markerHeight ' +
        'markerUnits clipPathUnits maskUnits maskContentUnits gradientUnits gradientTransform spreadMethod ' +
        'offset patternUnits patternContentUnits patternTransform textLength lengthAdjust startOffset rotate ' +
        'pathLength colspan rowspan scope start reversed value lang').split(' '));
    const SVG_PRESENTATION_ATTRS = new Set(('fill fill-opacity fill-rule color opacity stroke stroke-width ' +
        'stroke-opacity stroke-linecap stroke-linejoin stroke-dasharray stroke-dashoffset stroke-miterlimit ' +
        'paint-order marker-start marker-mid marker-end font-family font-size font-style font-weight ' +
        'font-stretch font-variant text-decoration text-anchor dominant-baseline alignment-baseline ' +
        'baseline-shift direction unicode-bidi writing-mode letter-spacing word-spacing display visibility ' +
        'overflow stop-color stop-opacity clip-path clip-rule mask vector-effect shape-rendering ' +
        'text-rendering').split(' '));
    const CUSTOM_PROP = /^--[A-Za-z0-9_-]+$/;
    const LOCAL_URL = /^url\(\s*(['"]?)#([^\s'"()\\]+)\1\s*\)$/i;
    const LOCAL_HASH = /^#([^\s'"()\\]+)$/;
    const ALLOWED_CSS_FN = /^(?:rgb|rgba|hsl|hsla|hwb|lab|lch|oklab|oklch|color-mix|color|calc|min|max|clamp|translate(?:x|y|3d)?|scale(?:x|y)?|rotate|skew(?:x|y)?|matrix|var)$/i;
    const FORBIDDEN_SELECTOR = /(?::host(?:-context)?\b|::?(?:slotted|part)\b|url\s*\(|[\\@<]|expression\s*\(|(?:javascript|vbscript)\s*:)/i;
    const FORBIDDEN_CSS_RAW = /(?:@(?:import|font-face|charset|namespace|keyframes|media|supports|layer|page|property|container)\b|:host(?:-context)?\b|::?(?:slotted|part)\b|(?:expression|image-set|cross-fade)\s*\(|(?:javascript|vbscript)\s*:|(?:behavior|-moz-binding)\s*:|[\\<])/i;
    const SAFE_SVG_ID = /^[A-Za-z_][\w-]*$/;

    function isAllowedElement(node) {
        const tag = node.localName;
        if (node.namespaceURI === SVG) return PASSIVE_SVG.has(tag);
        if (node.namespaceURI === HTML) return PASSIVE_HTML.has(tag) && Boolean(node.closest('foreignObject'));
        return false;
    }
    function collectLocalIds(root) {
        const ids = new Set();
        for (const node of [root, ...root.querySelectorAll('[id]')]) {
            const id = node.getAttribute('id');
            if (id) ids.add(id);
        }
        return ids;
    }
    function isAllowedCssProperty(name) {
        return PASSIVE_CSS.has(name) || CUSTOM_PROP.test(name);
    }
    function passiveCssValue(prop, rawValue, ids) {
        const value = String(rawValue ?? '').trim();
        if (!value || /[\\@{};<>]/.test(value) || FORBIDDEN_CSS_RAW.test(value)) return false;
        if (/url\s*\(/i.test(value)) {
            if (!URL_REF_PROPS.has(prop)) return false;
            const match = value.match(LOCAL_URL);
            return Boolean(match && ids.has(match[2]));
        }
        for (const call of value.matchAll(/([\w-]+)\s*\(/g)) {
            if (!ALLOWED_CSS_FN.test(call[1])) return false;
        }
        for (const ref of value.matchAll(/\bvar\s*\(\s*([^,)]+)/gi)) {
            if (!CUSTOM_PROP.test(ref[1].trim())) return false;
        }
        return true;
    }
    function splitSelectors(selectorText) {
        const list = [];
        let start = 0, paren = 0, bracket = 0, quote = '';
        for (let i = 0; i < selectorText.length; i++) {
            const ch = selectorText[i];
            if (quote) {
                if (ch === '\\') { i++; continue; }
                if (ch === quote) quote = '';
                continue;
            }
            if (ch === '"' || ch === "'") { quote = ch; continue; }
            if (ch === '(') paren++;
            else if (ch === ')' && paren > 0) paren--;
            else if (ch === '[') bracket++;
            else if (ch === ']' && bracket > 0) bracket--;
            else if (ch === ',' && paren === 0 && bracket === 0) {
                const part = selectorText.slice(start, i).trim();
                if (part) list.push(part);
                start = i + 1;
            }
        }
        const tail = selectorText.slice(start).trim();
        if (tail) list.push(tail);
        return list;
    }
    function normalizeSelector(selector, svgId) {
        const trimmed = selector.trim();
        if (!trimmed || FORBIDDEN_SELECTOR.test(trimmed)) return null;
        const rootTarget = svgId && SAFE_SVG_ID.test(svgId) ? '#' + svgId : 'svg';
        let out = trimmed;
        if (rootTarget.startsWith('#')) {
            const lower = out.toLowerCase();
            const scoped = rootTarget.toLowerCase() + ' :root';
            if (lower === scoped) out = rootTarget;
            else if (lower.startsWith(scoped) && /[\s>+~.:[#]/.test(out[scoped.length] || '')) {
                out = rootTarget + out.slice(scoped.length);
            }
        }
        out = out.replace(/:root\b/gi, rootTarget);
        return FORBIDDEN_SELECTOR.test(out) ? null : out;
    }
    function cleanDeclarations(style, ids) {
        const kept = [];
        for (const name of Array.from(style)) {
            const value = style.getPropertyValue(name).trim();
            if (!value || !isAllowedCssProperty(name) || !passiveCssValue(name, value, ids)) continue;
            const priority = style.getPropertyPriority(name);
            kept.push(name + ':' + value + (priority ? ' !' + priority : ''));
        }
        return kept.join(';');
    }
    function cleanStyleSheet(text, svgId, ids) {
        const sheet = new CSSStyleSheet();
        sheet.replaceSync(String(text ?? ''));
        const rules = [];
        for (const rule of Array.from(sheet.cssRules)) {
            if (!(rule instanceof CSSStyleRule)) continue;
            const selectors = splitSelectors(rule.selectorText)
                .map(sel => normalizeSelector(sel, svgId))
                .filter(Boolean);
            if (!selectors.length) continue;
            const declarations = cleanDeclarations(rule.style, ids);
            if (!declarations) continue;
            rules.push(selectors.join(',') + '{' + declarations + '}');
        }
        return rules.join('\n');
    }
    function cleanInlineStyle(raw, ids) {
        const trimmed = String(raw ?? '').trim();
        if (!trimmed) return '';
        const sheet = new CSSStyleSheet();
        sheet.replaceSync('x{' + trimmed + '}');
        const parts = [];
        for (const rule of Array.from(sheet.cssRules)) {
            if (rule instanceof CSSStyleRule) {
                const cleaned = cleanDeclarations(rule.style, ids);
                if (cleaned) parts.push(cleaned);
            }
        }
        return parts.join(';');
    }
    function verifyRawCssUrls(text, ids) {
        let pos = 0;
        const lower = text.toLowerCase();
        while (true) {
            const idx = lower.indexOf('url', pos);
            if (idx === -1) return true;
            if (idx > 0 && /[\w-]/.test(lower[idx - 1])) { pos = idx + 3; continue; }
            let j = idx + 3;
            while (j < text.length && /\s/.test(text[j])) j++;
            if (text[j] !== '(') { pos = idx + 3; continue; }
            const end = text.indexOf(')', j + 1);
            if (end === -1) return false;
            const match = text.slice(idx, end + 1).match(LOCAL_URL);
            if (!match || !ids.has(match[2])) return false;
            pos = end + 1;
        }
    }
    function verifyStyleSheet(text, ids) {
        const trimmed = String(text ?? '').trim();
        if (!trimmed) return true;
        if (FORBIDDEN_CSS_RAW.test(trimmed) || !verifyRawCssUrls(trimmed, ids)) return false;
        const sheet = new CSSStyleSheet();
        sheet.replaceSync(trimmed);
        for (const rule of Array.from(sheet.cssRules)) {
            if (!(rule instanceof CSSStyleRule)) return false;
            const selectors = splitSelectors(rule.selectorText);
            if (!selectors.length || selectors.some(sel => FORBIDDEN_SELECTOR.test(sel))) return false;
            for (const name of Array.from(rule.style)) {
                const value = rule.style.getPropertyValue(name).trim();
                if (!value || !isAllowedCssProperty(name) || !passiveCssValue(name, value, ids)) return false;
            }
        }
        return true;
    }
    function verifyInlineStyle(raw, ids) {
        const trimmed = String(raw ?? '').trim();
        if (!trimmed) return true;
        if (FORBIDDEN_CSS_RAW.test(trimmed) || !verifyRawCssUrls(trimmed, ids)) return false;
        const sheet = new CSSStyleSheet();
        sheet.replaceSync('x{' + trimmed + '}');
        if (sheet.cssRules.length !== 1 || !(sheet.cssRules[0] instanceof CSSStyleRule)) return false;
        const style = sheet.cssRules[0].style;
        for (const name of Array.from(style)) {
            const value = style.getPropertyValue(name).trim();
            if (!value || !isAllowedCssProperty(name) || !passiveCssValue(name, value, ids)) return false;
        }
        return true;
    }
    function isAllowedAttribute(node, attr, ids) {
        const ns = attr.namespaceURI;
        const name = attr.name;
        const local = attr.localName;
        const value = attr.value.trim();
        if (ns === XMLNS) {
            return (name === 'xmlns' && (value === SVG || value === HTML)) ||
                (name.startsWith('xmlns:') && (value === XLINK || value === SVG || value === HTML));
        }
        if (ns === XML) {
            return (local === 'space' && (value === 'preserve' || value === 'default')) || local === 'lang';
        }
        if (ns === XLINK) {
            if (local !== 'href' || node.namespaceURI !== SVG) return false;
            const match = value.match(LOCAL_HASH);
            return Boolean(match && ids.has(match[1]));
        }
        if (ns) return false;
        if (name.toLowerCase().startsWith('on')) return false;
        if (name === 'href') {
            if (node.namespaceURI !== SVG) return false;
            const match = value.match(LOCAL_HASH);
            return Boolean(match && ids.has(match[1]));
        }
        if (name === 'dir') return /^(?:ltr|rtl|auto)$/i.test(value);
        if (name === 'style') return verifyInlineStyle(attr.value, ids);
        if (SVG_PRESENTATION_ATTRS.has(name)) {
            if (node.namespaceURI !== SVG) return false;
            return passiveCssValue(name, value, ids);
        }
        return PASSIVE_ATTRS.has(name);
    }
    function verifyPassiveSvg(svgText) {
        const doc = new DOMParser().parseFromString(svgText, 'image/svg+xml');
        const root = doc.documentElement;
        if (doc.doctype || doc.querySelector('parsererror') || !root ||
            root.localName !== 'svg' || root.namespaceURI !== SVG) {
            throw Error('INVALID_OUTPUT');
        }
        for (const child of Array.from(doc.childNodes)) {
            if (child.nodeType === Node.PROCESSING_INSTRUCTION_NODE || child.nodeType === Node.DOCUMENT_TYPE_NODE) {
                throw Error('INVALID_OUTPUT');
            }
        }
        const piWalker = doc.createTreeWalker(root, NodeFilter.SHOW_PROCESSING_INSTRUCTION);
        if (piWalker.nextNode()) throw Error('INVALID_OUTPUT');
        const ids = collectLocalIds(root);
        for (const node of [root, ...root.querySelectorAll('*')]) {
            if (!isAllowedElement(node)) throw Error('INVALID_OUTPUT');
            if (node.namespaceURI === SVG && node.localName === 'style') {
                if (!verifyStyleSheet(node.textContent, ids)) throw Error('INVALID_OUTPUT');
            }
            for (const attr of Array.from(node.attributes)) {
                if (!isAllowedAttribute(node, attr, ids)) throw Error('INVALID_OUTPUT');
            }
        }
        const box = root.viewBox.baseVal;
        if (![box.x, box.y, box.width, box.height].every(Number.isFinite) || box.width <= 0 || box.height <= 0) {
            throw Error('INVALID_OUTPUT');
        }
        return { node: document.importNode(root, true), width: box.width, height: box.height };
    }
"""
