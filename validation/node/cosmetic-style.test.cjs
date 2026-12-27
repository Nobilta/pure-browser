const { test } = require('node:test');
const assert = require('node:assert/strict');
const { JSDOM } = require('jsdom');
const { readAsset } = require('./assets.cjs');
const source = readAsset('cosmetic-style.js');
const tick = () => new Promise(resolve => setImmediate(resolve));

test('adopted filtering replaces and removes only its own sheet', () => {
    const dom = new JSDOM('<div class="ad"></div>', { url: 'https://example.com/', runScripts: 'outside-only' });
    const w = dom.window;
    // jsdom has CSS rules but no adopted-sheet rendering; verify ownership here and CSP in Chromium.
    w.CSSStyleSheet.prototype.replaceSync = function (css) { this.insertRule(css); };
    const siteSheet = new w.CSSStyleSheet();
    w.document.adoptedStyleSheets = [siteSheet];
    const apply = w.eval(source);
    try {
        apply(w, '.ad{display:none!important}');
        const filtering = w.document.adoptedStyleSheets[1];
        assert.ok(filtering);
        assert.equal(w.document.querySelector('#__pureAdStyle'), null);
        apply(w, '.ad{display:none!important}');
        assert.equal(w.document.adoptedStyleSheets.length, 2);
        assert.equal(w.document.adoptedStyleSheets[1], filtering);
        apply(w, '.sponsor{display:none!important}');
        assert.equal(w.document.adoptedStyleSheets[0], siteSheet);
        assert.equal(w.document.adoptedStyleSheets.length, 2);
        assert.notEqual(w.document.adoptedStyleSheets[1], filtering);
        apply(w, '');
        assert.equal(w.document.adoptedStyleSheets.length, 1);
        assert.equal(w.document.adoptedStyleSheets[0], siteSheet);
    } finally { w.close(); }
});

test('early stylesheet waits for html, hides later matches and repairs a replaced head', async () => {
    const dom = new JSDOM('<html><head></head><body><div class="ad">ad</div><main>content</main></body></html>', {
        url: 'https://example.com/', runScripts: 'outside-only',
    });
    const w = dom.window;
    try {
        const root = w.document.documentElement;
        root.remove();
        w.eval(source)(w, '.ad{display:none!important}');
        w.document.appendChild(root);
        await tick();
        assert.equal(w.getComputedStyle(w.document.querySelector('.ad')).display, 'none');
        assert.notEqual(w.getComputedStyle(w.document.querySelector('main')).display, 'none');
        const dynamic = w.document.createElement('div');
        w.document.body.appendChild(dynamic);
        dynamic.className = 'ad';
        assert.equal(w.getComputedStyle(dynamic).display, 'none');
        w.document.head.replaceWith(w.document.createElement('head'));
        await tick();
        assert.equal(w.getComputedStyle(dynamic).display, 'none');
        assert.equal(w.document.querySelectorAll('#__pureAdStyle').length, 1);
    } finally { w.close(); }
});

test('refresh replaces rules and disabling restores content without an observer reinserting CSS', async () => {
    const dom = new JSDOM('<div class="ad"></div><div class="sponsor"></div>', {
        url: 'https://example.com/', runScripts: 'outside-only',
    });
    const w = dom.window, apply = w.eval(source);
    try {
        apply(w, '.ad{display:none!important}');
        apply(w, '.ad{display:none!important}');
        assert.equal(w.document.querySelectorAll('#__pureAdStyle').length, 1);
        apply(w, '.sponsor{display:none!important}');
        assert.notEqual(w.getComputedStyle(w.document.querySelector('.ad')).display, 'none');
        assert.equal(w.getComputedStyle(w.document.querySelector('.sponsor')).display, 'none');
        apply(w, '');
        w.document.body.appendChild(w.document.createElement('aside'));
        await tick();
        assert.equal(w.document.querySelector('#__pureAdStyle'), null);
        assert.notEqual(w.getComputedStyle(w.document.querySelector('.sponsor')).display, 'none');
    } finally { w.close(); }
});

test('built-in scriptlets apply set-constant, abort traps, timer filters and json-prune safely', () => {
    const dom = new JSDOM('<html><body></body></html>', {
        url: 'https://example.com/', runScripts: 'outside-only',
    });
    const w = dom.window;
    const scheduled = [];
    w.setTimeout = function (cb, delay) { scheduled.push([cb, delay]); return scheduled.length; };
    const apply = w.eval(source);
    try {
        const specs = JSON.stringify([
            { name: 'set-constant', args: ['ads.enabled', 'false'] },
            { name: 'set-constant', args: ['ads.check', 'trueFunc'] },
            { name: 'abort-on-property-read', args: ['antiAdblock.detect'] },
            { name: 'abort-on-property-write', args: ['antiAdblock.flag'] },
            { name: 'no-setTimeout-if', args: ['showAdWall', '500'] },
            { name: 'no-setTimeout-if', args: ['zeroDelayAd', '0'] },
            { name: 'json-prune', args: ['adSlots meta.sponsor'] },
        ]);
        apply(w, '', specs, '');
        w.ads = {};
        assert.equal(w.ads.enabled, false);
        assert.equal(w.ads.check(), true);
        w.antiAdblock = {};
        assert.throws(() => w.antiAdblock.detect, /__pureAbort_/);
        assert.throws(() => { w.antiAdblock.flag = 1; }, /__pureAbort_/);
        assert.equal(w.setTimeout(function showAdWall() {}, 500), 0);
        assert.equal(w.setTimeout(function zeroDelayAd() {}), 0);
        assert.equal(scheduled.length, 0);
        assert.equal(w.setTimeout(function normalWork() {}, 500), 1);
        assert.equal(scheduled.length, 1);
        const pruned = w.JSON.parse('{"adSlots":[1],"meta":{"sponsor":"x","keep":2},"ok":true}');
        assert.equal('adSlots' in pruned, false);
        assert.equal('sponsor' in pruned.meta, false);
        assert.equal(pruned.meta.keep, 2);
        assert.equal(pruned.ok, true);
    } finally { w.close(); }
});

test('procedural :has-text hides matching nodes and restores them when disabled', async () => {
    const dom = new JSDOM(
        '<html><body><div class="card">Sponsored Deal</div><div class="card">Organic Post</div></body></html>',
        { url: 'https://example.com/', runScripts: 'outside-only' },
    );
    const w = dom.window;
    const apply = w.eval(source);
    try {
        const proc = JSON.stringify([{ selector: '.card', text: 'Sponsored' }]);
        apply(w, '', '', proc);
        const cards = w.document.querySelectorAll('.card');
        assert.equal(w.getComputedStyle(cards[0]).display, 'none');
        assert.notEqual(w.getComputedStyle(cards[1]).display, 'none');
        // Disabling filtering restores inline display state cleanly.
        apply(w, '', '', '');
        assert.notEqual(w.getComputedStyle(cards[0]).display, 'none');
        assert.equal(cards[0].getAttribute('data-pure-hidden'), null);
    } finally { w.close(); }
});

test('procedural hiding restores detached nodes before dropping its references', async () => {
    const dom = new JSDOM(
        '<html><body><div class="card" style="display:inline-block!important">Sponsored Deal</div></body></html>',
        { url: 'https://example.com/', runScripts: 'outside-only' },
    );
    const w = dom.window, apply = w.eval(source);
    try {
        apply(w, '', '', JSON.stringify([{ selector: '.card', text: 'Sponsored' }]));
        const card = w.document.querySelector('.card');
        card.remove();
        await tick();
        assert.equal(card.getAttribute('data-pure-hidden'), null);
        assert.equal(card.style.getPropertyValue('display'), 'inline-block');
        assert.equal(card.style.getPropertyPriority('display'), 'important');
        w.document.body.appendChild(card);
        await new Promise(resolve => w.setTimeout(resolve, 180));
        assert.equal(card.getAttribute('data-pure-hidden'), '1');
        apply(w, '', '', '');
        assert.equal(card.style.getPropertyValue('display'), 'inline-block');
        assert.equal(card.style.getPropertyPriority('display'), 'important');
    } finally { w.close(); }
});

test('json-prune scriptlet does not break procedural rule parsing', () => {
    const dom = new JSDOM(
        '<html><body><div class="card">Sponsored</div></body></html>',
        { url: 'https://example.com/', runScripts: 'outside-only' },
    );
    const w = dom.window;
    const apply = w.eval(source);
    try {
        const specs = JSON.stringify([{ name: 'json-prune', args: ['selector text'] }]);
        const proc = JSON.stringify([{ selector: '.card', text: 'Sponsored' }]);
        apply(w, '', specs, proc);
        assert.equal(w.getComputedStyle(w.document.querySelector('.card')).display, 'none');
    } finally { w.close(); }
});
