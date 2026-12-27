(function (w, css, scriptletsJson, proceduralJson) {
    'use strict';
    if (!/^https?:$/.test(w.location.protocol)) return;

    // Capture native intrinsics before scriptlets (json-prune / no-setTimeout-if) wrap them.
    const nativeJsonParse = w.JSON.parse.bind(w.JSON);
    const nativeSetTimeout = w.setTimeout.bind(w);
    const nativeClearTimeout = w.clearTimeout.bind(w);

    // 1. Safe built-in scriptlets (parameterized JSON only, run once per document-start).
    const scriptletKey = '__pureScriptletsRanV1';
    if (scriptletsJson && !w[scriptletKey]) {
        try { Object.defineProperty(w, scriptletKey, { value: true, configurable: false }); }
        catch (_) { w[scriptletKey] = true; }
        try {
            const list = nativeJsonParse(scriptletsJson);
            if (Array.isArray(list)) runScriptlets(w, list);
        } catch (_) {}
    }

    // 2. Cosmetic CSS (standard hiding + :style(...) rules) in top frame and http(s) iframes.
    const key = '__pureCosmeticStyleV1';
    const previous = w[key];
    const nextProc = proceduralJson || '';
    if (previous && previous.css === css && previous.proc === nextProc) return;
    if (previous) previous.stop();
    if (!css && !nextProc) { delete w[key]; return; }

    const document = w.document;
    const adopted = css && 'adoptedStyleSheets' in document &&
        w.CSSStyleSheet && typeof w.CSSStyleSheet.prototype.replaceSync === 'function';
    const sheet = adopted ? new w.CSSStyleSheet() : null;
    const style = css && !adopted ? document.createElement('style') : null;
    if (sheet) sheet.replaceSync(css);
    else if (style) { style.id = '__pureAdStyle'; style.textContent = css; }

    function attach() {
        if (sheet) {
            if (!document.adoptedStyleSheets.includes(sheet)) {
                document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];
            }
        } else if (style && !style.isConnected && document.documentElement) {
            (document.head || document.documentElement).appendChild(style);
        }
    }

    // 3. Domain-scoped :has-text(...) procedural hiding.
    const PROCEDURAL_DELAY_MS = 150;
    const MIN_CANDIDATES_PER_RULE = 50;
    const CANDIDATE_BUDGET = 500;
    let procedural = [];
    if (nextProc) {
        try {
            const parsed = nativeJsonParse(nextProc);
            if (Array.isArray(parsed)) procedural = parsed;
        } catch (_) {}
    }
    let stopped = false;
    let procTimer = 0;
    const hiddenNodes = [];
    function restoreHiddenNode(rec) {
        try {
            rec.el.removeAttribute('data-pure-hidden');
            if (rec.display) rec.el.style.setProperty('display', rec.display, rec.priority);
            else rec.el.style.removeProperty('display');
        } catch (_) {}
    }
    function applyProcedural() {
        procTimer = 0;
        if (stopped || !procedural.length || !document.documentElement) return;
        // Drop detached nodes so long-lived SPAs do not retain stale elements.
        for (let k = hiddenNodes.length - 1; k >= 0; k--) {
            if (!hiddenNodes[k].el.isConnected) restoreHiddenNode(hiddenNodes.splice(k, 1)[0]);
        }
        const perRuleBudget = Math.max(MIN_CANDIDATES_PER_RULE, Math.floor(CANDIDATE_BUDGET / procedural.length));
        for (let i = 0; i < procedural.length; i++) {
            const rule = procedural[i];
            if (!rule || !rule.selector || !rule.text) continue;
            let nodes;
            try { nodes = document.querySelectorAll(rule.selector); } catch (_) { continue; }
            let remaining = perRuleBudget;
            for (let j = 0; j < nodes.length && remaining > 0; j++) {
                const el = nodes[j];
                if (!el || !el.style || el.getAttribute('data-pure-hidden') === '1') continue;
                remaining--;
                const text = el.textContent || '';
                if (text.indexOf(rule.text) !== -1) {
                    hiddenNodes.push({
                        el,
                        display: el.style.getPropertyValue('display'),
                        priority: el.style.getPropertyPriority('display'),
                    });
                    el.setAttribute('data-pure-hidden', '1');
                    el.style.setProperty('display', 'none', 'important');
                }
            }
        }
    }
    function scheduleProcedural() {
        if (stopped || !procedural.length || procTimer) return;
        procTimer = nativeSetTimeout(applyProcedural, PROCEDURAL_DELAY_MS);
    }

    const observer = new w.MutationObserver(function () {
        if (stopped) return;
        attach();
        scheduleProcedural();
    });
    observer.observe(document, { childList: true, subtree: true });
    w[key] = {
        css,
        proc: nextProc,
        stop() {
            stopped = true;
            observer.disconnect();
            if (procTimer) { nativeClearTimeout(procTimer); procTimer = 0; }
            if (sheet) document.adoptedStyleSheets = document.adoptedStyleSheets.filter(item => item !== sheet);
            else if (style) style.remove();
            for (let i = 0; i < hiddenNodes.length; i++) restoreHiddenNode(hiddenNodes[i]);
            hiddenNodes.length = 0;
        },
    };
    attach();
    if (procedural.length) {
        applyProcedural();
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', applyProcedural, { once: true });
        }
    }

    function runScriptlets(win, specs) {
        const magic = '__pureAbort_' + Math.random().toString(36).slice(2);
        win.addEventListener('error', function (event) {
            if (event && typeof event.message === 'string' && event.message.indexOf(magic) !== -1) {
                event.preventDefault();
            }
        }, true);
        function makeAbort() {
            return function () { throw new win.ReferenceError(magic); };
        }
        const own = Function.call.bind(Object.prototype.hasOwnProperty);
        function isForbiddenSegment(seg) {
            return seg === '__proto__' || seg === 'prototype' || seg === 'constructor';
        }
        function defineChain(root, path, leafDescriptor) {
            const segs = path.split('.');
            if (segs.some(isForbiddenSegment)) return;
            function trap(owner, idx) {
                if (!owner || (typeof owner !== 'object' && typeof owner !== 'function')) return;
                const prop = segs[idx];
                if (idx === segs.length - 1) {
                    let prevVal;
                    try { prevVal = owner[prop]; } catch (_) { prevVal = undefined; }
                    try { Object.defineProperty(owner, prop, leafDescriptor(prevVal)); } catch (_) {}
                    return;
                }
                const existing = Object.getOwnPropertyDescriptor(owner, prop);
                const prevGet = existing && typeof existing.get === 'function' ? existing.get : null;
                const prevSet = existing && typeof existing.set === 'function' ? existing.set : null;
                let current;
                try { current = prevGet ? prevGet.call(owner) : owner[prop]; } catch (_) { return; }
                if (current && (typeof current === 'object' || typeof current === 'function')) {
                    trap(current, idx + 1);
                    return;
                }
                try {
                    Object.defineProperty(owner, prop, {
                        configurable: true,
                        get() { return prevGet ? prevGet.call(this) : current; },
                        set(next) {
                            current = next;
                            if (prevSet) prevSet.call(this, next);
                            if (next && (typeof next === 'object' || typeof next === 'function')) {
                                trap(next, idx + 1);
                            }
                        },
                    });
                } catch (_) {}
            }
            trap(root, 0);
        }
        function constantValue(token) {
            switch (token) {
                case 'true': return true;
                case 'false': return false;
                case 'undefined': return undefined;
                case 'null': return null;
                case "''": return '';
                case 'noopFunc': return function () {};
                case 'trueFunc': return function () { return true; };
                case 'falseFunc': return function () { return false; };
                case 'emptyObj': return {};
                case 'emptyArr': return [];
                default: {
                    const n = parseInt(token, 10);
                    return Number.isFinite(n) ? n : undefined;
                }
            }
        }
        function wrapTimer(fnName, needle, delayArg) {
            const orig = win[fnName];
            if (typeof orig !== 'function') return;
            const wantDelay = delayArg !== undefined && delayArg !== '' ? parseInt(delayArg, 10) : NaN;
            win[fnName] = function (cb, delay) {
                try {
                    const text = typeof cb === 'function' ? Function.prototype.toString.call(cb) : String(cb);
                    const actualDelay = delay === undefined ? 0 : Number(delay);
                    const delayMatch = Number.isNaN(wantDelay) || actualDelay === wantDelay;
                    if (delayMatch && text.indexOf(needle) !== -1) return 0;
                } catch (_) {}
                return orig.apply(this == null ? win : this, arguments);
            };
        }
        function pruneObject(obj, pathStr) {
            if (!obj || typeof obj !== 'object') return;
            const paths = pathStr.split(/\s+/).filter(Boolean);
            for (let i = 0; i < paths.length; i++) {
                const segs = paths[i].split('.');
                if (segs.some(isForbiddenSegment)) continue;
                let cur = obj;
                for (let j = 0; j < segs.length - 1; j++) {
                    if (!cur || typeof cur !== 'object' || !own(cur, segs[j])) { cur = null; break; }
                    cur = cur[segs[j]];
                }
                const last = segs[segs.length - 1];
                if (cur && typeof cur === 'object' && own(cur, last)) {
                    try { delete cur[last]; } catch (_) {}
                }
            }
        }
        const prunePaths = [];
        for (let i = 0; i < specs.length; i++) {
            const s = specs[i];
            if (!s || !s.name || !Array.isArray(s.args)) continue;
            try {
                if (s.name === 'abort-on-property-read' && s.args.length === 1) {
                    defineChain(win, s.args[0], () => ({ configurable: true, get: makeAbort(), set() {} }));
                } else if (s.name === 'abort-on-property-write' && s.args.length === 1) {
                    defineChain(win, s.args[0], (prev) => ({ configurable: true, get() { return prev; }, set: makeAbort() }));
                } else if (s.name === 'set-constant' && s.args.length === 2) {
                    const token = s.args[1];
                    const mutable = token === 'emptyObj' || token === 'emptyArr';
                    const val = mutable ? null : constantValue(token);
                    defineChain(win, s.args[0], () => ({
                        configurable: true,
                        get() { return mutable ? constantValue(token) : val; },
                        set() {},
                    }));
                } else if (s.name === 'no-setTimeout-if' && s.args.length >= 1) {
                    wrapTimer('setTimeout', s.args[0], s.args[1]);
                } else if (s.name === 'no-setInterval-if' && s.args.length >= 1) {
                    wrapTimer('setInterval', s.args[0], s.args[1]);
                } else if (s.name === 'json-prune' && s.args.length === 1) {
                    prunePaths.push(s.args[0]);
                }
            } catch (_) {}
        }
        if (prunePaths.length) {
            const origParse = win.JSON.parse;
            win.JSON.parse = function () {
                const parsed = origParse.apply(this, arguments);
                for (let i = 0; i < prunePaths.length; i++) pruneObject(parsed, prunePaths[i]);
                return parsed;
            };
            if (win.Response && win.Response.prototype && typeof win.Response.prototype.json === 'function') {
                const origJson = win.Response.prototype.json;
                win.Response.prototype.json = function () {
                    return origJson.apply(this, arguments).then(function (parsed) {
                        for (let i = 0; i < prunePaths.length; i++) pruneObject(parsed, prunePaths[i]);
                        return parsed;
                    });
                };
            }
        }
    }
})
