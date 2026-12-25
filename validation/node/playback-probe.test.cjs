const { readAsset } = require('./assets.cjs');
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const source = readAsset('playback-probe.js');

function fixture(count = 1, options = {}) {
  const listeners = new Map(), timers = new Map(), messages = [], styles = [];
  const observers = [], counts = { scans: 0, rects: 0, styles: 0 };
  let nextTimer = 0;
  const doc = {
    baseURI: 'https://example.com/watch', hidden: false, fullscreenElement: null,
    head: { appendChild(style) { styles.push(style); } },
    // A real style element holds no rules until its text is set, and the probe reads an empty
    // sheet as "the page refuses our styles" — so the fixture models that instead of handing out
    // a populated sheet unconditionally.
    createElement() {
      return { textContent: '', override: undefined,
        // A real style element holds no rules until its text is set, and the probe reads an empty
        // sheet as "the page refuses our styles" — so the fixture models that instead of handing
        // out a populated sheet unconditionally. Tests that simulate a blocked or vanished sheet
        // assign `sheet`, so the property stays writable.
        get sheet() {
          return this.override !== undefined ? this.override : { cssRules: this.textContent ? [{}] : [] };
        },
        set sheet(value) { this.override = value; },
        remove() { const i = styles.indexOf(this); if (i >= 0) styles.splice(i, 1); } };
    },
    addEventListener(name, fn) { if (!listeners.has(name)) listeners.set(name, new Set()); listeners.get(name).add(fn); },
    removeEventListener(name, fn) { listeners.get(name)?.delete(fn); },
    querySelectorAll(name) { counts.scans++; return name === 'video' || name === 'video,audio' ? videos : []; },
  };
  function event(type, target) { for (const fn of listeners.get(type) || []) fn({ type, target }); }
  const videos = Array.from({ length: count }, (_, i) => {
    let rate = 1;
    const attributes = new Map();
    const declarations = new Map();
    const video = {
      // A real element carries an inline declaration block; the probe writes the mirror there
      // because that is the only place a page's own stylesheet cannot outrank.
      style: {
        setProperty(name, value, priority) { declarations.set(name, { value: String(value), priority: priority || '' }); },
        getPropertyValue(name) { const entry = declarations.get(name); return entry ? entry.value : ''; },
        getPropertyPriority(name) { const entry = declarations.get(name); return entry ? entry.priority : ''; },
        removeProperty(name) { declarations.delete(name); },
      },
      tagName: 'VIDEO', currentSrc: `https://example.com/${i}.mp4`, src: '', controls: true,
      paused: false, ended: false, muted: false, currentTime: 20, duration: 120, readyState: 4,
      videoWidth: 1280, videoHeight: 720, defaultPlaybackRate: 1,
      seekable: { length: 1, start: () => 0, end: () => 120 },
      parentElement: null, isConnected: true,
      querySelectorAll: () => [], getBoundingClientRect() { counts.rects++; return { left: 0, top: 0, width: 640, height: 360 }; },
      contains(other) { return other === this; },
      getAttribute(name) { return attributes.get(name) ?? null; },
      setAttribute(name, value) { attributes.set(name, value); },
      removeAttribute(name) { attributes.delete(name); },
      pause() { this.paused = true; event('pause', this); },
      play() { this.paused = false; event('play', this); return Promise.resolve(); },
      get playbackRate() { return rate; },
      set playbackRate(value) { if (value !== rate) { rate = value; event('ratechange', this); } },
    };
    return video;
  });
  const win = {
    document: doc, location: { href: doc.baseURI },
    // Browsers expose URL on the window, and the probe reads it there to attribute MSE traffic.
    URL,
    performance: { getEntriesByType: () => [] },
    // Protocol tests model computed styles; the Android fixture checks actual CSS/layout.
    getComputedStyle(element) {
      counts.styles++;
      const staged = styles.length && element.parentElement?.getAttribute('data-pure-browser-stage');
      const hidden = staged && !element.getAttribute('data-pure-browser-stage') && !element.getAttribute('data-pure-browser-controls');
      return { display: hidden ? 'none' : 'block', visibility: 'visible', opacity: '1',
        // Read back from the inline block, except where the test models a declaration the style
        // engine refuses: Chromium's `:fullscreen` UA rule forces `transform` (and `rotate`, and
        // `filter`) to `none` with `!important`, which no author declaration outranks, while the
        // individual `scale` property is left to the author. `dropTransform` is that reset; the
        // real page that exposed it was a player that fullscreens its own video.
        transform: element.dropTransform ? 'none'
          : (element.style ? element.style.getPropertyValue('transform') : ''),
        scale: element.dropScale ? 'none'
          : ((element.style && element.style.getPropertyValue('scale')) || 'none'),
        ...element.computedStyle };
    },
    setTimeout(fn) { timers.set(++nextTimer, fn); return nextTimer; },
    clearTimeout(id) { timers.delete(id); },
    MutationObserver: class {
      constructor(callback) { this.callback = callback; observers.push(this); }
      observe(target, options) { this.target = target; this.options = options; }
      disconnect() { this.target = null; }
    },
    // Window listeners land in the same map as the document's, so a test can fire a resize and see
    // exactly who is registered for it.
    addEventListener(name, fn) { doc.addEventListener(name, fn); },
    removeEventListener(name, fn) { doc.removeEventListener(name, fn); },
    mybrowserMediaProbe: { postMessage(raw) { messages.push(JSON.parse(raw)); } },
  };
  if (options.mse) {
    let blobs = 0;
    win.URL = { createObjectURL: () => `blob:https://example.com/${++blobs}` };
    // Minimal MediaSource/SourceBuffer pair: enough for the probe's delivery accounting, which is
    // the only part of MSE it touches.
    win.MediaSource = class MediaSource {};
    // appendBuffer lives on the prototype, as it does in a browser: the probe wraps it there.
    win.SourceBuffer = class SourceBuffer {
      appendBuffer(data) { this.appended = (this.appended || 0) + (data?.byteLength || 0); }
    };
    win.MediaSource.prototype.addSourceBuffer = function () { return new win.SourceBuffer(); };
    win.MediaSource.prototype.removeSourceBuffer = function () {
      if (this.removeError) throw this.removeError;
    };
  }
  const api = vm.runInNewContext(`${source}(window)`, { window: win, URL, Date: options.clock || Date });
  let commandId = 0;
  function command(type, values = {}, target = api.snapshot()) {
    return api.command({ type, id: ++commandId, frameId: target.frameId, videoId: target.videoId, ...values });
  }
  function container(children = []) {
    const attributes = new Map(), declarations = new Map();
    const element = {
      style: {
        setProperty(name, value, priority) { declarations.set(name, { value: String(value), priority: priority || '' }); },
        getPropertyValue(name) { const entry = declarations.get(name); return entry ? entry.value : ''; },
        getPropertyPriority(name) { const entry = declarations.get(name); return entry ? entry.priority : ''; },
        removeProperty(name) { declarations.delete(name); },
      },
      tagName: 'DIV', parentElement: null, children, isConnected: true,
      querySelector(selector) {
        const tags = selector.toUpperCase().split(',');
        for (const child of children) {
          if (tags.includes(child.tagName)) return child;
          const nested = child.querySelector?.(selector);
          if (nested) return nested;
        }
        return null;
      },
      // The picture presets derive their letterbox padding from the box they are fitted into.
      clientWidth: 640, clientHeight: 360,
      getBoundingClientRect: () => ({ left: 0, top: 0, width: 640, height: 360 }),
      contains(child) { return child === this || this.children.some(item => item.contains(child)); },
      getAttribute(name) { return attributes.get(name) ?? null; },
      setAttribute(name, value) { attributes.set(name, value); },
      removeAttribute(name) { attributes.delete(name); },
    };
    children.forEach(child => { child.parentElement = element; });
    return element;
  }
  function mutate(records) { observers[0].callback(records); }
  function flush() {
    const pending = [...timers.values()]; timers.clear(); pending.forEach(fn => fn());
  }
  return { api, videos, doc, win, event, command, messages, timers, styles, container,
    mutate, flush, counts, observers,
    listeners: (name) => listeners.get(name)?.size ?? 0 };
}

test('loaded source stays distinct from src attributes and page resource hints', () => {
  const f = fixture(), v = f.videos[0];
  assert.equal(f.api.snapshot().sourceUrl, v.currentSrc);
  v.currentSrc = '';
  v.src = 'https://example.com/pending.mp4';
  f.win.performance.getEntriesByType = () => [{ name: 'https://example.com/unrelated.mp4' }];
  const state = f.api.snapshot();
  assert.equal(state.sourceUrl, null);
  assert.ok(state.urls.includes(v.src));
  assert.ok(state.urls.includes('https://example.com/unrelated.mp4'));
  v.currentSrc = 'blob:https://example.com/loaded';
  assert.equal(f.api.snapshot().sourceUrl, v.currentSrc);
});

test('media names follow the selected element and clear when it has no name', () => {
  const f = fixture(2), [first, second] = f.videos;
  f.doc.title = 'Unrelated page heading';
  f.win.navigator = { mediaSession: { metadata: { title: 'Document-wide track' } } };
  first.setAttribute('title', '  First\n episode  ');
  second.setAttribute('title', 'Second episode');
  f.doc.fullscreenElement = first;
  assert.equal(f.api.snapshot().mediaTitle, 'First episode');
  f.doc.fullscreenElement = second;
  assert.equal(f.api.snapshot().mediaTitle, 'Second episode');
  second.removeAttribute('title');
  assert.equal(f.api.snapshot().mediaTitle, '', 'Ambiguous document metadata must not leak across players');
});

test('explicit labels precede single-player MediaSession metadata', () => {
  const f = fixture(), v = f.videos[0];
  f.doc.getElementById = id => id === 'episode' ? { textContent: 'Episode 3' } : null;
  f.win.navigator = { mediaSession: { metadata: { title: 'Session episode' } } };
  v.setAttribute('aria-labelledby', 'missing episode');
  assert.equal(f.api.snapshot().mediaTitle, 'Episode 3');
  v.setAttribute('title', 'Element episode');
  assert.equal(f.api.snapshot().mediaTitle, 'Element episode');
  v.removeAttribute('title'); v.removeAttribute('aria-labelledby');
  assert.equal(f.api.snapshot().mediaTitle, 'Session episode');
  f.win.navigator.mediaSession.metadata = null;
  assert.equal(f.api.snapshot().mediaTitle, '');
});

test('long press restores an arbitrary original rate and never changes the default', () => {
  const f = fixture(), video = f.videos[0];
  video.playbackRate = 1.75;
  assert.equal(f.command('beginBoost', { rate: 3 }), true);
  assert.equal(video.playbackRate, 3);
  assert.equal(video.defaultPlaybackRate, 1);
  assert.equal(f.command('endBoost'), true);
  assert.equal(video.playbackRate, 1.75);
  assert.equal(video.defaultPlaybackRate, 1);
});
test('normal speed and repeated boost releases do not overwrite the selected rate', () => {
  const f = fixture(), v = f.videos[0];
  f.command('setPlaybackRate', { rate: 1.5 });
  f.command('beginBoost', { rate: 2 });
  f.command('endBoost'); f.command('endBoost');
  assert.equal(v.playbackRate, 1.5);
  assert.equal(v.defaultPlaybackRate, 1.5);
});
test('pausing, ending and a new source cancel a temporary boost', () => {
  for (const type of ['pause', 'ended', 'emptied']) {
    const f = fixture(), v = f.videos[0];
    v.playbackRate = 1.25;
    f.command('beginBoost', { rate: 2 });
    f.event(type, v);
    assert.equal(v.playbackRate, 1.25, type);
  }
  const f = fixture(), v = f.videos[0];
  f.command('beginBoost', { rate: 2 });
  v.currentSrc = 'https://example.com/next.mp4'; f.event('loadedmetadata', v);
  assert.equal(v.playbackRate, 1);
});
test('commands continue to target a paused video', async () => {
  const f = fixture(), v = f.videos[0];
  assert.equal(f.command('togglePlayback'), true);
  assert.equal(v.paused, true);
  assert.equal(f.api.snapshot().hasVideo, true);
  assert.equal(f.api.snapshot().playing, false);
  assert.equal(f.command('setPlaybackRate', { rate: 1.5 }), true);
  let ok;
  f.api.command({ ...f.api.snapshot(), type: 'togglePlayback' }, value => { ok = value; });
  await Promise.resolve();
  assert.equal(ok, true); assert.equal(v.paused, false);
});
test('a playback rejection is reported instead of claiming success', async () => {
  const f = fixture(), v = f.videos[0];
  v.paused = true; v.play = () => Promise.reject(new Error('blocked'));
  let ok;
  f.api.command({ ...f.api.snapshot(), type: 'togglePlayback' }, value => { ok = value; });
  await Promise.resolve();
  assert.equal(ok, false);
});
test('commands from another frame or a removed video do not affect a replacement', () => {
  const f = fixture(), target = f.api.snapshot();
  assert.equal(f.command('setPlaybackRate', { rate: 2 }, { ...target, frameId: 'wrong' }), false);
  assert.equal(f.command('setPlaybackRate', { rate: 2 }, { ...target, videoId: 'missing' }), false);
  assert.equal(f.videos[0].playbackRate, 1);
});
test('fullscreen target stays selected when another video starts playing', () => {
  const f = fixture(2), v = f.videos[0];
  f.doc.fullscreenElement = v;
  const target = f.api.snapshot();
  f.command('nativeControls'); v.pause();
  assert.equal(f.api.snapshot().videoId, target.videoId);
  f.command('setPlaybackRate', { rate: 2 });
  assert.equal(v.playbackRate, 2); assert.equal(f.videos[1].playbackRate, 1);
});
test('seek clamps to actual seekable ranges and rejects a live stream', () => {
  const f = fixture(), v = f.videos[0];
  v.seekable = { length: 2, start: i => i ? 60 : 5, end: i => i ? 120 : 30 };
  assert.equal(f.command('seek', { position: -10 }), true); assert.equal(v.currentTime, 5);
  assert.equal(f.command('seek', { position: 50 }), true); assert.equal(v.currentTime, 60);
  assert.equal(f.command('seek', { position: 500 }), true); assert.equal(v.currentTime, 120);
  v.duration = Infinity;
  assert.equal(f.command('seek', { position: 50 }), false);
  assert.equal(f.api.snapshot().duration, 0);
});
test('a new fullscreen element replaces a still-mounted native control target', () => {
  const f = fixture(2), first = f.videos[0], next = f.videos[1];
  f.doc.fullscreenElement = first;
  const previous = f.api.snapshot();
  f.command('nativeControls');
  f.doc.fullscreenElement = next;
  const replacement = f.api.snapshot();
  assert.notEqual(replacement.videoId, previous.videoId);
  f.command('restoreControls', {}, previous);
  f.command('nativeControls', {}, replacement);
  f.command('setPlaybackRate', { rate: 2 }, replacement);
  assert.equal(first.controls, true);
  assert.equal(first.playbackRate, 1);
  assert.equal(next.controls, false);
  assert.equal(next.playbackRate, 2);
});
test('native mode restores the exact original controls setting and speed', () => {
  const f = fixture(), v = f.videos[0];
  f.doc.fullscreenElement = v;
  assert.equal(f.command('nativeControls'), true); assert.equal(v.controls, false);
  assert.equal(f.api.snapshot().nativeControlsAvailable, true);
  f.command('beginBoost', { rate: 2 });
  f.command('restoreControls'); assert.equal(v.controls, true); assert.equal(v.playbackRate, 1);
});
test('native fullscreen suppresses Chromium auto-rotation and restores the original controls list', () => {
  for (const original of [null, '', 'nodownload', 'noremoteplayback nofullscreen']) {
    const f = fixture(), v = f.videos[0];
    if (original !== null) v.setAttribute('controlslist', original);
    f.doc.fullscreenElement = v;
    assert.equal(f.command('nativeControls'), true);
    assert.match(v.getAttribute('controlslist'), /(^|\s)nofullscreen(\s|$)/);
    f.command('restoreControls');
    assert.equal(v.getAttribute('controlslist'), original);
  }
});
test('a page taking back its fullscreen controls restores native takeover state', () => {
  const f = fixture(), v = f.videos[0];
  f.doc.fullscreenElement = v;
  assert.equal(f.command('nativeControls'), true);
  v.removeAttribute('controlslist');
  assert.equal(f.api.snapshot().nativeControlsAvailable, false);
  assert.equal(v.controls, true);
  assert.equal(v.getAttribute('data-pure-browser-controls'), null);
  assert.equal(f.styles.length, 0);
});
test('inline video stays with the page and fullscreen does not require a controls attribute', () => {
  const f = fixture(), v = f.videos[0];
  assert.equal(f.api.snapshot().nativeControlsAvailable, false);
  assert.equal(f.command('nativeControls'), false);
  assert.equal(v.controls, true);
  assert.equal(f.styles.length, 0);
  for (let i = 0; i < 5; i++) f.api.snapshot();
  assert.equal(v.controls, true);
  assert.equal(f.styles.length, 0);
  f.doc.fullscreenElement = v;
  v.controls = false;
  assert.equal(f.command('nativeControls'), true);
  f.command('restoreControls');
  assert.equal(v.controls, false);
});
test('custom fullscreen keeps the loaded signed source, DOM, progress and audio state', () => {
  const f = fixture(), v = f.videos[0], button = f.container();
  v.controls = false;
  v.currentSrc = 'https://cdn.example.com/play?token=a%2Fb%3D&expires=9999999999';
  v.playbackRate = 1.75; v.muted = true;
  const nested = f.container([v]), root = f.container([nested, button]);
  root.setAttribute('data-pure-browser-stage', 'old-stage');
  root.setAttribute('data-pure-browser-fullscreen', 'old-root');
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  assert.equal(f.api.snapshot().nativeControlsAvailable, true);
  assert.equal(f.win.getComputedStyle(button).display, 'none');
  assert.equal(v.parentElement, nested);
  assert.equal(v.currentSrc, 'https://cdn.example.com/play?token=a%2Fb%3D&expires=9999999999');
  assert.equal(v.currentTime, 20); assert.equal(v.playbackRate, 1.75);
  assert.equal(v.muted, true); assert.equal(v.paused, false);
  f.command('restoreControls');
  assert.equal(v.controls, false);
  assert.equal(root.getAttribute('data-pure-browser-stage'), 'old-stage');
  assert.equal(root.getAttribute('data-pure-browser-fullscreen'), 'old-root');
  assert.equal(nested.getAttribute('data-pure-browser-stage'), null);
  assert.equal(f.win.getComputedStyle(button).display, 'block');
  assert.equal(f.styles.length, 0);
});
test('custom Blob/MSE playback can hand off without copying its source to another player', () => {
  const f = fixture(), v = f.videos[0];
  v.currentSrc = 'blob:https://example.com/mse'; v.controls = false;
  f.doc.fullscreenElement = f.container([v, f.container()]);
  assert.equal(f.command('nativeControls'), true);
  assert.equal(v.currentSrc, 'blob:https://example.com/mse');
  assert.equal(v.currentTime, 20);
});
test('unloaded videos and URL hints cannot cause a fullscreen handoff', () => {
  const f = fixture(), v = f.videos[0];
  v.readyState = 0; v.videoWidth = v.videoHeight = 0;
  f.win.performance.getEntriesByType = () => [{ name: 'https://example.com/unrelated.mp4' }];
  f.doc.fullscreenElement = f.container([v]);
  assert.equal(f.command('nativeControls'), false);
  assert.equal(f.styles.length, 0);
});
test('a paused custom player remains selected when a sibling video starts playing', () => {
  const f = fixture(2), [v, other] = f.videos;
  other.paused = true; other.currentTime = 0;
  f.doc.fullscreenElement = f.container([v, other]);
  const target = f.api.snapshot();
  assert.equal(f.command('nativeControls'), true);
  v.pause(); other.play();
  assert.equal(f.api.snapshot().videoId, target.videoId);
  f.command('setPlaybackRate', { rate: 2 });
  assert.equal(v.playbackRate, 2); assert.equal(other.playbackRate, 1);
});
test('failed container layout or unsuppressed site controls restore the original player', () => {
  for (const failure of ['geometry', 'site-controls']) {
    const f = fixture(), v = f.videos[0], button = f.container();
    v.controls = false;
    const root = f.container([v, button]);
    f.doc.fullscreenElement = root;
    if (failure === 'geometry') v.getBoundingClientRect = () => ({ left: 20, top: 0, width: 300, height: 200 });
    else button.computedStyle = { display: 'block' };
    assert.equal(f.command('nativeControls'), false, failure);
    assert.equal(v.controls, false);
    assert.equal(root.getAttribute('data-pure-browser-stage'), null);
    assert.equal(v.getAttribute('data-pure-browser-controls'), null);
    assert.equal(f.styles.length, 0);
  }
});
test('lost container isolation restores the page once and permits the next fullscreen session', () => {
  const f = fixture(), v = f.videos[0], button = f.container();
  const root = f.container([v, button]);
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  f.command('beginBoost', { rate: 2 });
  button.computedStyle = { display: 'block' };
  assert.equal(f.api.snapshot().nativeControlsAvailable, false);
  assert.equal(v.controls, true); assert.equal(v.playbackRate, 1);
  assert.equal(f.styles.length, 0);
  assert.equal(f.command('nativeControls'), false);
  delete button.computedStyle;
  f.doc.fullscreenElement = null; f.event('fullscreenchange', f.doc);
  f.doc.fullscreenElement = root; f.event('fullscreenchange', f.doc);
  assert.equal(f.command('nativeControls'), true);
});
test('moving a custom video or removing the stylesheet releases all temporary markers', () => {
  for (const failure of ['reparent', 'stylesheet', 'marker']) {
    const f = fixture(), v = f.videos[0], root = f.container([v]);
    f.doc.fullscreenElement = root;
    assert.equal(f.command('nativeControls'), true);
    if (failure === 'reparent') v.parentElement = f.container();
    else if (failure === 'stylesheet') f.styles[0].sheet = null;
    else root.removeAttribute('data-pure-browser-stage');
    assert.equal(f.api.snapshot().nativeControlsAvailable, false, failure);
    assert.equal(v.controls, true);
    assert.equal(root.getAttribute('data-pure-browser-fullscreen'), null);
    assert.equal(f.styles.length, 0);
  }
});
test('UA control suppression is scoped and restores the exact previous marker', () => {
  const f = fixture(2), v = f.videos[0];
  v.setAttribute('data-pure-browser-controls', 'existing-value');
  f.doc.fullscreenElement = v;
  assert.equal(f.command('nativeControls'), true);
  assert.equal(f.styles.length, 1);
  const marker = v.getAttribute('data-pure-browser-controls');
  assert.notEqual(marker, 'existing-value');
  assert.match(f.styles[0].textContent, /::-webkit-media-controls/);
  assert.ok(f.styles[0].textContent.includes(`video[data-pure-browser-controls="${marker}"]`));
  assert.equal(f.videos[1].getAttribute('data-pure-browser-controls'), null);
  assert.equal(f.command('nativeControls'), true);
  assert.equal(f.styles.length, 1);
  f.command('restoreControls');
  assert.equal(f.styles.length, 0);
  assert.equal(v.getAttribute('data-pure-browser-controls'), 'existing-value');
  assert.equal(v.controls, true);
});
test('failed suppression restores the page instead of leaving half a handoff', () => {
  const f = fixture(), v = f.videos[0];
  f.doc.fullscreenElement = v;
  f.doc.head.appendChild = () => { throw new Error('DOM unavailable'); };
  assert.equal(f.command('nativeControls'), false);
  assert.equal(v.controls, true);
  assert.equal(v.getAttribute('data-pure-browser-controls'), null);
  assert.equal(f.styles.length, 0);
});
test('a content policy blocking the stylesheet keeps the web player intact', () => {
  const f = fixture(), v = f.videos[0];
  f.doc.fullscreenElement = v;
  f.doc.head.appendChild = style => { f.styles.push(style); style.sheet = null; };
  assert.equal(f.command('nativeControls'), false);
  assert.equal(v.controls, true);
  assert.equal(v.getAttribute('data-pure-browser-controls'), null);
  assert.equal(f.styles.length, 0);
});
test('loaded videos use the same handoff rules on YouTube and other hosts', () => {
  for (const host of ['youtube.com', 'm.youtube.com', 'www.youtube.com', 'www.youtube-nocookie.com']) {
    const f = fixture(), v = f.videos[0];
    f.win.location.href = `https://${host}/watch?v=abc`;
    f.doc.fullscreenElement = v;
    assert.equal(f.api.snapshot().nativeControlsAvailable, true, host);
    assert.equal(f.command('nativeControls'), true, host);
    assert.equal(v.controls, false, host);
  }
});
test('lookalike hostnames do not change standard video ownership', () => {
  const f = fixture();
  f.win.location.href = 'https://notyoutube.com/watch';
  f.doc.fullscreenElement = f.videos[0];
  assert.equal(f.command('nativeControls'), true);
});
test('Blob source and direct casting are independent of fullscreen UI ownership', () => {
  const f = fixture(), v = f.videos[0];
  v.currentSrc = 'blob:https://example.com/local-video';
  f.doc.fullscreenElement = v;
  assert.equal(f.command('nativeControls'), true);
  assert.equal(v.controls, false);
});
test('page-driven fullscreen exit restores controls and a held speed', () => {
  const f = fixture(), v = f.videos[0];
  f.doc.fullscreenElement = v;
  f.command('nativeControls'); f.command('beginBoost', { rate: 2 });
  f.doc.fullscreenElement = null;
  f.event('fullscreenchange', f.doc);
  assert.equal(v.controls, true); assert.equal(v.playbackRate, 1);
  assert.equal(f.api.snapshot().nativeControlsAvailable, false);
  assert.equal(f.command('nativeControls'), false);
});
test('late restore for a previous video cannot release its replacement', () => {
  const f = fixture(2), [first, next] = f.videos;
  f.doc.fullscreenElement = first;
  const previous = f.api.snapshot();
  f.command('nativeControls');
  f.doc.fullscreenElement = next;
  f.command('nativeControls');
  assert.equal(f.command('restoreControls', {}, previous), false);
  assert.equal(first.controls, true);
  assert.equal(next.controls, false);
});
test('unsafe speeds and unknown commands leave the player unchanged', () => {
  const f = fixture();
  for (const rate of [0, -1, 100, NaN, Infinity, 'alert(1)']) assert.equal(f.command('setPlaybackRate', { rate }), false);
  assert.equal(f.command('evaluate', { script: 'anything' }), false);
  assert.equal(f.videos[0].playbackRate, 1);
});
test('reply messages acknowledge the exact command id and frame', () => {
  const f = fixture(), target = f.api.snapshot();
  f.win.mybrowserMediaProbe.onmessage({ data: JSON.stringify({ type: 'setPlaybackRate', id: 73, rate: 2, frameId: target.frameId, videoId: target.videoId }) });
  const ack = f.messages.find(m => m.type === 'ack');
  assert.equal(ack.id, 73); assert.equal(ack.frameId, target.frameId); assert.equal(ack.ok, true);
});
test('disposing a detached WebView removes timers and restores transient state', () => {
  const f = fixture(), v = f.videos[0];
  f.doc.fullscreenElement = v;
  f.command('nativeControls'); f.command('beginBoost', { rate: 2 });
  f.api.dispose();
  assert.equal(v.controls, true); assert.equal(v.playbackRate, 1);
  assert.equal(v.getAttribute('data-pure-browser-controls'), null);
  assert.equal(f.styles.length, 0);
  assert.equal(f.timers.size, 0); assert.equal(f.win.__pureBrowserVideoV2, undefined);
});
test('video-free pages do not keep a recurring scan timer', () => {
  const f = fixture(0); f.api.post();
  assert.equal(f.api.snapshot().hasVideo, false);
  assert.equal(f.timers.size, 0);
});
test('hiding the document restores a held speed immediately', () => {
  const f = fixture(); f.videos[0].playbackRate = 1.25;
  f.command('beginBoost', { rate: 2 });
  f.doc.hidden = true; f.event('visibilitychange', f.doc);
  assert.equal(f.videos[0].playbackRate, 1.25);
});

test('parking pauses media and prevents a page or remote command from restarting it', () => {
  for (const count of [1, 130]) {
    const f = fixture(count), v = f.videos[0], last = f.videos.at(-1);
    last.tagName = 'AUDIO';
    f.api.suspend(true); assert.ok(f.videos.every(media => media.paused));
    last.play(); assert.equal(last.paused, true);
    v.play(); assert.equal(v.paused, true);
    f.command('play'); assert.equal(v.paused, true);
    f.api.suspend(false); f.command('play'); assert.equal(v.paused, false);
    f.command('pause'); assert.equal(v.paused, true);
  }
});
test('audio elements report media without claiming fullscreen video controls', () => {
  const f = fixture(), v = f.videos[0]; v.tagName = 'AUDIO';
  const state = f.api.snapshot();
  assert.equal(state.hasMedia, true); assert.equal(state.hasVideo, false);
  assert.equal(state.nativeControlsAvailable, false); assert.equal(state.playing, true);
});

test('system pause silences all audio/video elements while allowing explicit resume', () => {
  for (const count of [3, 130]) {
    const f = fixture(count); f.videos.at(-1).tagName = 'AUDIO';
    f.command('beginBoost', { rate: 2 });
    assert.equal(f.command('pauseAll'), true);
    assert.ok(f.videos.every(v => v.paused));
    assert.equal(f.videos[0].playbackRate, 1);
    f.command('play');
    assert.equal(f.api.snapshot().playing, true);
  }
});

test('ended, unloaded and hidden paused videos retire system playback without removing page controls', () => {
  for (const close of [v => { v.ended = true; }, v => { v.readyState = 0; },
    v => { v.computedStyle = { display: 'none' }; }, v => { v.error = { code: 4 }; }]) {
    const f = fixture(), v = f.videos[0]; v.paused = true; close(v);
    const state = f.api.snapshot();
    assert.equal(state.hasMedia, true);
    assert.equal(state.playbackAvailable, false);
  }
});

test('ordinary pause remains resumable and hidden playing media can continue in background', () => {
  const f = fixture(), v = f.videos[0];
  v.paused = true;
  assert.equal(f.api.snapshot().playbackAvailable, true);
  v.computedStyle = { display: 'none' };
  v.paused = false;
  assert.equal(f.api.snapshot().playbackAvailable, true);
  v.paused = true; v.tagName = 'AUDIO';
  assert.equal(f.api.snapshot().playbackAvailable, true);
});

test('a rate the slider produced survives the float32 round trip', () => {
  const f = fixture(), v = f.videos[0];
  // 4.7f widens to 4.699999809265137 as a double, and the page used to reject exactly this kind of
  // value: the app sends what the slider produced, so the grid check has to tolerate it.
  for (const tenths of [5, 12, 15, 42, 43, 47, 48, 50]) {
    const rate = Math.fround(tenths / 10);
    assert.equal(f.command('setPlaybackRate', { rate }), true, `rate ${tenths / 10}`);
    assert.ok(Math.abs(v.playbackRate - tenths / 10) < 1e-6, `applied ${v.playbackRate}`);
  }
  for (const rate of [0.4, 4.75, 5.1, 0.05]) {
    assert.equal(f.command('setPlaybackRate', { rate }), false, `rate ${rate}`);
  }
});

test('the held rate moves without losing the rate to restore', () => {
  const f = fixture(), v = f.videos[0];
  assert.equal(f.command('setBoostRate', { rate: 3 }), false, 'no boost is running yet');
  f.command('setPlaybackRate', { rate: 1.5 });
  assert.equal(f.command('beginBoost', { rate: 2 }), true);
  assert.equal(f.command('setBoostRate', { rate: Math.fround(4.7) }), true);
  assert.ok(Math.abs(v.playbackRate - 4.7) < 1e-6, `applied ${v.playbackRate}`);
  assert.equal(f.command('endBoost'), true);
  assert.ok(Math.abs(v.playbackRate - 1.5) < 1e-6, 'release restores the selected rate');
  assert.ok(Math.abs(v.defaultPlaybackRate - 1.5) < 1e-6, 'a held gesture never rewrites the default');
});

test('delivery bytes belong to the video that produced them', () => {
  const f = fixture(2, { mse: true });
  const [mine, neighbour] = f.videos;
  neighbour.paused = true;
  const myMedia = new f.win.MediaSource();
  mine.currentSrc = f.win.URL.createObjectURL(myMedia);
  const neighbourMedia = new f.win.MediaSource();
  neighbour.currentSrc = f.win.URL.createObjectURL(neighbourMedia);
  const myBuffer = myMedia.addSourceBuffer('video/mp4');
  const neighbourBuffer = neighbourMedia.addSourceBuffer('video/mp4');

  myBuffer.appendBuffer({ byteLength: 1000 });
  // An ad or a preloading player must not inflate this video's rate.
  neighbourBuffer.appendBuffer({ byteLength: 1_000_000 });

  assert.equal(f.api.snapshot().receivedBytes, 1000, "an ad's appends must not count for this video");
  // The counter follows the selected video, so swapping which one plays swaps the number.
  mine.paused = true;
  neighbour.paused = false;
  assert.equal(f.api.snapshot().receivedBytes, 1_000_000);
});

test('repeated source buffer removal releases tracking without resetting delivery bytes', () => {
  const f = fixture(1, { mse: true }), video = f.videos[0];
  const media = new f.win.MediaSource();
  video.currentSrc = f.win.URL.createObjectURL(media);
  const retained = media.addSourceBuffer('video/mp4');
  retained.appendBuffer({ byteLength: 40 });
  let expected = 40;
  for (let cycle = 1; cycle <= 6; cycle++) {
    const buffer = media.addSourceBuffer('video/mp4');
    buffer.appendBuffer({ byteLength: cycle * 10 });
    expected += cycle * 10;
    assert.equal(f.api.snapshot().receivedBytes, expected);
    media.removeSourceBuffer(buffer);
    assert.equal(f.api.snapshot().receivedBytes, expected, 'removal must not erase earlier appends');
    // Keeping this fake buffer usable after removal exposes stale registry references: if the probe
    // still holds it in entry.buffers, these bytes are incorrectly charged to the video again.
    buffer.appendBuffer({ byteLength: 10000 });
    assert.equal(f.api.snapshot().receivedBytes, expected, `cycle ${cycle} released its buffer`);
  }
  retained.appendBuffer({ byteLength: 5 });
  assert.equal(f.api.snapshot().receivedBytes, expected + 5, 'other active buffers remain continuous');
});

test('failed source buffer removal retains tracking and rethrows the original failure', () => {
  const f = fixture(1, { mse: true }), video = f.videos[0];
  const media = new f.win.MediaSource();
  video.currentSrc = f.win.URL.createObjectURL(media);
  const first = media.addSourceBuffer('video/mp4');
  const second = media.addSourceBuffer('video/mp4');
  first.appendBuffer({ byteLength: 100 });
  second.appendBuffer({ byteLength: 200 });
  const refusal = new Error('buffer is busy');
  media.removeError = refusal;
  assert.throws(() => media.removeSourceBuffer(first), error => error === refusal);
  assert.equal(f.api.snapshot().receivedBytes, 300);
  first.appendBuffer({ byteLength: 25 });
  assert.equal(f.api.snapshot().receivedBytes, 325, 'failed removal must retain its accounting');
  delete media.removeError;
  media.removeSourceBuffer(first);
  assert.equal(f.api.snapshot().receivedBytes, 325);
  second.appendBuffer({ byteLength: 25 });
  assert.equal(f.api.snapshot().receivedBytes, 350, 'the other buffer remains active');
  first.appendBuffer({ byteLength: 1000 });
  assert.equal(f.api.snapshot().receivedBytes, 350, 'only successful removal releases the reference');
});

test('a jump into unbuffered data reports buffering once it is not instant', async () => {
  const f = fixture(), v = f.videos[0];
  v.readyState = 2;
  v.seeking = true;
  assert.equal(f.api.snapshot().buffering, false, 'positioning is not a stall yet');
  await new Promise(resolve => setTimeout(resolve, 750));
  assert.equal(f.api.snapshot().buffering, true, 'waiting for the target data is a stall');
  v.seeking = false;
  v.currentTime += 1;
  assert.equal(f.api.snapshot().buffering, false);
});

test('a ratio preset is stretched into its box and the mirror is written onto the element', () => {
  const f = fixture(), v = f.videos[0], root = f.container([v, f.container()]);
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'RATIO_3_4' }), true);
  const rules = f.styles[0].textContent;
  // The ratio travels in the takeover's own stylesheet, which is what keeps the element's box —
  // the thing the takeover's layout check and the device regression measure — exactly where the
  // takeover put it. It stretches the picture into that box (`fill`), because picking a ratio asks
  // to see the picture at that shape rather than letterboxed inside it. The mirror is not here at
  // all: a page stylesheet outranks this sheet, which is why the flip did nothing on pages that
  // style their own player, so it is written on the element instead.
  assert.doesNotMatch(rules, /transform:scaleX/);
  assert.match(rules, /box-sizing:border-box!important/);
  assert.match(rules, /object-fit:fill!important/);
  // The takeover's baseline still declares contain; the preset has to be the later declaration,
  // because a sheet's own rules are settled by source order.
  assert.ok(
    rules.lastIndexOf('object-fit:fill!important') > rules.lastIndexOf('object-fit:contain!important'),
    'the stretch must be declared after the letterbox baseline',
  );
  assert.equal(v.style.getPropertyValue('transform'), 'scaleX(-1)');
  // A 640x360 viewport holding a 3:4 box leaves 270 px for the picture: 185 px of side padding.
  assert.match(rules, /padding:0\.00px 185\.00px!important/);
  // The ratio writes nothing onto the element, and neither the marker nor the controls list is
  // touched by a preset change: the only thing this feature puts on the element is the mirror.
  const marker = v.getAttribute('data-pure-browser-controls');
  const controlsList = v.getAttribute('controlslist');
  assert.ok(marker, 'the takeover marker owns the element');
  assert.equal(v.getAttribute('style'), null);

  // Filling the screen crops instead of stretching, and the mirror stays on the element.
  assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'FILL' }), true);
  assert.equal(v.style.getPropertyValue('transform'), 'scaleX(-1)');
  assert.equal(v.style.getPropertyPriority('transform'), 'important');
  const filled = f.styles[0].textContent;
  assert.match(filled, /object-fit:cover!important/);
  assert.doesNotMatch(filled, /padding:\d+\.\d\dpx/);

  assert.equal(v.getAttribute('data-pure-browser-controls'), marker);
  assert.equal(v.getAttribute('controlslist'), controlsList);
  assert.equal(v.getAttribute('style'), null);

  // Back to the source's own ratio and orientation: the extra rules leave with the choice.
  assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'NATURAL' }), true);
  assert.equal(v.style.getPropertyValue('transform'), '', 'clearing the mirror frees the element');
  const natural = f.styles[0].textContent;
  assert.doesNotMatch(natural, /transform:scaleX/);
  assert.doesNotMatch(natural, /object-fit:cover/);
  assert.doesNotMatch(natural, /object-fit:contain!important;box-sizing/);
  assert.doesNotMatch(natural, /padding:\d+\.\d\dpx/);
});

test('a preset survives leaving fullscreen, and an unreadable one is not guessed at', () => {
  const f = fixture(), v = f.videos[0], root = f.container([v, f.container()]);
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'RATIO_16_9' }), true);
  assert.match(f.styles[0].textContent, /padding:0\.00px 0\.00px!important/);

  assert.equal(f.command('restoreControls'), true);
  assert.equal(f.styles.length, 0, 'leaving fullscreen takes the preset rules with it');
  assert.equal(v.controls, true);
  assert.equal(f.api.snapshot().videoMirror, true);
  assert.equal(f.api.snapshot().videoFit, 'RATIO_16_9');

  // Re-entering fullscreen restores the choice: its rules belong to whichever takeover is live.
  assert.equal(f.command('nativeControls'), true);
  assert.equal(v.style.getPropertyValue('transform'), 'scaleX(-1)');
  assert.match(f.styles[0].textContent, /padding:\d+\.\d\dpx/);

  // A preset this build does not know is not a licence to guess: the picture keeps its own ratio.
  assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'RATIO_9_16' }), true);
  const rules = f.styles[0].textContent;
  assert.doesNotMatch(rules, /padding:\d+\.\d\dpx/);
  assert.doesNotMatch(rules, /transform:scaleX/);
});

test('picture preferences belong to each media element and do not leak to the next video', () => {
  const f = fixture(2), first = f.videos[0], second = f.videos[1];
  f.doc.fullscreenElement = first;
  f.command('nativeControls');
  f.command('setVideoTransform', { mirror: true, fit: 'RATIO_3_4' });
  f.command('restoreControls');
  f.doc.fullscreenElement = second;
  f.event('fullscreenchange', f.doc);
  assert.equal(f.command('nativeControls'), true);
  assert.equal(f.api.snapshot().videoMirror, false);
  assert.equal(f.api.snapshot().videoFit, 'NATURAL');
  assert.equal(second.style.getPropertyValue('transform'), '');
  assert.doesNotMatch(f.styles[0].textContent, /padding:\d+\.\d\dpx/);
  f.command('restoreControls');
  f.doc.fullscreenElement = first;
  f.event('fullscreenchange', f.doc);
  assert.equal(f.command('nativeControls'), true);
  assert.equal(first.style.getPropertyValue('transform'), 'scaleX(-1)');
  assert.equal(f.api.snapshot().videoFit, 'RATIO_3_4');
});

test('a replacement loaded source resets media preferences and rejects stale commands', () => {
  const f = fixture(), video = f.videos[0];
  f.doc.fullscreenElement = video;
  f.command('nativeControls');
  f.command('setVideoTransform', { mirror: true, fit: 'FILL' });
  f.command('setPlaybackRate', { rate: 1.7 });
  const previous = f.api.snapshot();
  video.currentSrc = '';
  f.event('emptied', video);
  assert.equal(f.api.snapshot().videoId, previous.videoId, 'loading is not a new source');
  video.currentSrc = 'https://example.com/next-episode.mp4';
  f.event('loadedmetadata', video);
  const next = f.api.snapshot();
  assert.notEqual(next.videoId, previous.videoId);
  assert.equal(next.videoMirror, false);
  assert.equal(next.videoFit, 'NATURAL');
  assert.equal(video.playbackRate, 1);
  assert.equal(video.defaultPlaybackRate, 1);
  assert.equal(video.style.getPropertyValue('transform'), '');
  assert.doesNotMatch(f.styles[0].textContent, /object-fit:cover/);
  assert.equal(f.command('setPlaybackRate', { rate: 2 }, previous), false);
  assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'FILL' }, previous), false);
  assert.equal(video.playbackRate, 1);
  assert.equal(f.api.snapshot().videoMirror, false);
});

test('the mirror gives the page back its own inline transform', () => {
  const f = fixture(), v = f.videos[0], root = f.container([v, f.container()]);
  // A page that lays its video out with an inline transform has to get it back on exit.
  v.style.setProperty('transform', 'translateZ(0)', 'important');
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'NATURAL' }), true);
  assert.equal(v.style.getPropertyValue('transform'), 'scaleX(-1)');
  assert.equal(f.command('restoreControls'), true);
  assert.equal(v.style.getPropertyValue('transform'), 'translateZ(0)');
  assert.equal(v.style.getPropertyPriority('transform'), 'important');
});

for (const [property, value] of [['transform', 'scaleX(-1)'], ['scale', '-1 1']]) {
  test(`a page's existing ${property} mirror survives browser controls`, () => {
    const f = fixture(), v = f.videos[0], root = f.container([v]);
    f.doc.fullscreenElement = root;
    v.dropTransform = property === 'scale';
    v.style.setProperty(property, value, 'important');
    assert.equal(f.command('nativeControls'), true);
    assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'NATURAL' }), true);
    assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'NATURAL' }), true);
    assert.equal(v.style.getPropertyValue(property), value);
    assert.equal(v.style.getPropertyPriority(property), 'important');
    assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'NATURAL' }), true);
    assert.equal(f.command('restoreControls'), true);
    assert.equal(v.style.getPropertyValue(property), value);
    assert.equal(v.style.getPropertyPriority(property), 'important');
  });
}

test('a video the fullscreen UA rule strips transforms from is mirrored through scale', () => {
  const f = fixture(), v = f.videos[0], root = f.container([v, f.container()]);
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  // The video is the fullscreen element: `transform: scaleX(-1)` is written, accepted by the style
  // object, and then resolved to `none` by the UA rule for `:fullscreen`. `scale` is the
  // declaration that reaches the screen there, so it has to be what the element carries.
  v.dropTransform = true;
  assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'NATURAL' }), true);
  assert.equal(v.style.getPropertyValue('scale'), '-1 1');
  assert.equal(v.style.getPropertyPriority('scale'), 'important');
  assert.equal(v.style.getPropertyValue('transform'), '', 'the refused declaration is not left behind');
  assert.equal(root.style.getPropertyValue('transform'), '', 'the video itself carried the mirror');
  assert.equal(root.style.getPropertyValue('scale'), '');
  // Turning it off restores the property that was actually used.
  assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'NATURAL' }), true);
  assert.equal(v.style.getPropertyValue('scale'), '');
  // ...and a page's own scale survives the round trip, like its transform does.
  v.style.setProperty('scale', '1.2 1.2', 'important');
  assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'NATURAL' }), true);
  assert.equal(v.style.getPropertyValue('scale'), '-1 1');
  assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'NATURAL' }), true);
  assert.equal(v.style.getPropertyValue('scale'), '1.2 1.2');
  assert.equal(v.style.getPropertyPriority('scale'), 'important');
});

test('a video that refuses both declarations still mirrors through the takeover wrapper', () => {
  const f = fixture(), v = f.videos[0], root = f.container([v, f.container()]);
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  // A page can refuse the declaration on the video itself: its own !important, an id-scoped rule, a
  // frozen style object, or a player that paints the video outside the element. The wrapper is the
  // next layer showing the same thing, and it is the one the takeover already owns.
  v.dropTransform = true;
  v.dropScale = true;
  assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'NATURAL' }), true);
  assert.equal(v.style.getPropertyValue('transform'), '', 'the video is left as the page had it');
  assert.equal(root.style.getPropertyValue('transform'), 'scaleX(-1)');
  assert.equal(root.style.getPropertyPriority('transform'), 'important');
  // Leaving fullscreen restores that wrapper and nothing else.
  assert.equal(f.command('restoreControls'), true);
  assert.equal(root.style.getPropertyValue('transform'), '');
});

test('a mirror no layer accepts is reported as failed with its reason', () => {
  const f = fixture(), v = f.videos[0], root = f.container([v, f.container()]);
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  v.dropTransform = true;
  v.dropScale = true;
  root.dropTransform = true;
  root.dropScale = true;
  assert.equal(f.command('setVideoTransform', { mirror: true, fit: 'NATURAL' }), false);
  const state = f.messages.filter((message) => message.type === 'state').pop();
  assert.match(String(state.lastCommandError), /no layer accepted the mirror declaration/);
  assert.match(String(state.lastCommandError), /2 elements, 4 declarations/, 'the report says what was tried');
});

test('the ratio box comes from the viewport, not from the box our own padding sized', () => {
  const f = fixture(), v = f.videos[0], root = f.container([v, f.container()]);
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  // Measured on an API 37 device after a rotation: the element reported 606x914 against a 411x914
  // portrait viewport — the stale landscape padding plus a collapsed content box. Its client box
  // contains the padding this feature wrote, so deriving the next padding from it computes the
  // padding from its own output. The viewport is the box the takeover pins the element to.
  f.win.innerWidth = 411;
  f.win.innerHeight = 914;
  root.clientWidth = 606;
  root.clientHeight = 914;
  assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'RATIO_3_4' }), true);
  assert.match(f.styles[0].textContent, /padding:183\.00px 0\.00px!important/);
});

test('a rotation that reports a zero-sized box is retried until the box is usable', () => {
  const f = fixture(), v = f.videos[0], root = f.container([v, f.container()]);
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'RATIO_3_4' }), true);
  assert.match(f.styles[0].textContent, /padding:0\.00px 185\.00px!important/);
  // A rotation reports the box at 0x0 for a frame while the new layout is being committed. Deriving
  // the padding from that would drop it for good: the rotation is the last resize the page hears
  // about, so nothing would put it back and the picture would stay stretched into a box nothing
  // sized.
  const before = f.timers.size;
  root.clientWidth = 0;
  root.clientHeight = 0;
  f.event('resize');
  assert.doesNotMatch(f.styles[0].textContent, /padding:\d+\.\d\dpx/, 'no padding can be derived from 0x0');
  assert.equal(f.timers.size, before + 1, 'the probe has to ask again for a usable box');
  root.clientWidth = 320;
  root.clientHeight = 640;
  const pending = [...f.timers.values()];
  f.timers.clear();
  pending.forEach(fn => fn());
  assert.match(f.styles[0].textContent, /padding:106\.67px 0\.00px!important/);
});

test('a box that never becomes usable is retried a bounded number of times', () => {
  const f = fixture(), v = f.videos[0], root = f.container([v, f.container()]);
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'RATIO_3_4' }), true);
  const retries = [];
  f.win.setTimeout = (fn) => { retries.push(fn); return retries.length; };
  root.clientWidth = 0;
  root.clientHeight = 0;
  f.event('resize');
  assert.equal(retries.length, 1, 'a zero-sized box is asked about again');
  let rounds = 0;
  while (retries.length && rounds < 6) { retries.shift()(); rounds++; }
  // Three attempts after the initial one, then quiet: a page whose box never becomes usable must
  // not leave a timer polling behind it.
  assert.equal(rounds, 3, 'the retry chain is bounded');
  assert.equal(retries.length, 0);
});

test('a ratio preset follows the viewport and releases its listener when it ends', () => {
  const f = fixture(), v = f.videos[0], root = f.container([v, f.container()]);
  f.doc.fullscreenElement = root;
  assert.equal(f.command('nativeControls'), true);
  assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'RATIO_3_4' }), true);
  // A rotated viewport changes the padding, so the page has to be listening for it.
  assert.equal(f.listeners('resize'), 1, 'the ratio preset has to hear about a new viewport');
  assert.equal(f.listeners('orientationchange'), 1);
  const before = f.styles[0].textContent;
  root.clientWidth = 320;
  root.clientHeight = 640;
  f.event('resize');
  assert.notEqual(f.styles[0].textContent, before, 'the padding is derived from the viewport');
  // Choosing another preset releases it...
  assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'NATURAL' }), true);
  assert.equal(f.listeners('resize'), 0, 'a preset that no longer needs a viewport must stop listening');
  // ...and so does leaving fullscreen, which is the only path that clears a live ratio.
  assert.equal(f.command('setVideoTransform', { mirror: false, fit: 'RATIO_16_9' }), true);
  assert.equal(f.listeners('resize'), 1);
  assert.equal(f.command('restoreControls'), true);
  assert.equal(f.listeners('resize'), 0, 'leaving fullscreen releases the listener');
  assert.equal(f.listeners('orientationchange'), 0);
});


test('a looping video resets the stall baseline when playback wraps backwards', () => {
  let now = 10000;
  const f = fixture(1, { clock: { now: () => now } });
  const video = f.videos[0];
  video.currentTime = 119;
  f.api.snapshot();
  now += 1600;
  video.readyState = 2;
  assert.equal(f.api.snapshot().buffering, true, 'a real stall must still be detected');
  video.currentTime = 0.1;
  assert.equal(f.api.snapshot().buffering, false, 'loop playback is movement');
  now += 1000;
  video.currentTime = 0.8;
  assert.equal(f.api.snapshot().buffering, false, 'progress after wrapping must clear the old baseline');
  now += 1600;
  assert.equal(f.api.snapshot().buffering, true, 'a subsequent real stall remains detectable');
});


test('candidate ranking preserves document ties, selection boost, fullscreen priority and score', () => {
  const f = fixture(3), [first, second, third] = f.videos;
  const initial = f.api.snapshot();
  assert.equal(initial.sourceUrl, first.currentSrc, 'document order breaks initial ties');
  assert.equal(initial.score, 1588.04, 'the published score includes the newly selected bonus');
  f.videos.reverse();
  assert.equal(f.api.snapshot().sourceUrl, first.currentSrc, 'the selected bonus beats document order');
  second.currentTime = 0;
  second.paused = true;
  second.readyState = 1;
  second.computedStyle = { display: 'none' };
  f.doc.fullscreenElement = f.container([second]);
  const fullscreen = f.api.snapshot();
  assert.equal(fullscreen.sourceUrl, second.currentSrc, 'fullscreen beats a visible playing candidate');
  assert.equal(fullscreen.score, 10108.04);
  f.doc.fullscreenElement = null;
  assert.equal(f.api.snapshot().sourceUrl, third.currentSrc, 'fresh equal candidates retain current DOM order');
});

test('one snapshot measures each candidate once', () => {
  const f = fixture(64);
  f.api.snapshot();
  assert.deepEqual(f.counts, { scans: 1, rects: 64, styles: 64 });
});

test('ordinary DOM updates on a media-free page do not scan or emit states', () => {
  const f = fixture(0);
  f.flush();
  assert.deepEqual(f.counts, { scans: 1, rects: 0, styles: 0 });
  assert.equal(f.messages.length, 1);
  for (let i = 0; i < 20; i++) {
    const node = f.container([f.container()]);
    f.mutate([{ type: 'childList', target: f.doc, addedNodes: [node], removedNodes: [] }]);
    f.mutate([{ type: 'childList', target: node, addedNodes: [{ nodeType: 3 }], removedNodes: [] }]);
    f.flush();
  }
  assert.equal(f.counts.scans, 1);
  assert.equal(f.messages.length, 1);
  assert.equal(f.timers.size, 0);
});

test('nested media insertion and removal wake and retire a media-free page', () => {
  const f = fixture(1), video = f.videos.pop();
  f.flush();
  const wrapper = f.container([f.container([video])]);
  f.videos.push(video);
  f.mutate([{ type: 'childList', target: f.doc, addedNodes: [wrapper], removedNodes: [] }]);
  assert.equal(f.timers.size, 1);
  f.flush();
  assert.equal(f.messages.at(-1).hasMedia, true);
  assert.equal(f.messages.at(-1).sourceUrl, video.currentSrc);
  f.videos.pop();
  f.mutate([{ type: 'childList', target: f.doc, addedNodes: [], removedNodes: [wrapper] }]);
  f.flush();
  assert.equal(f.messages.at(-1).hasMedia, false);
  assert.equal(f.timers.size, 0);
});

test('source edits and nested source replacements schedule a fresh state', () => {
  const f = fixture(1), video = f.videos[0];
  f.doc.hidden = true; video.paused = true;
  f.flush();
  assert.equal(f.timers.size, 0);
  assert.equal(f.observers[0].options.attributes, true);
  assert.deepEqual([...f.observers[0].options.attributeFilter], ['src']);
  const sourceNode = { tagName: 'SOURCE', src: 'https://example.com/new.mp4' };
  video.querySelectorAll = () => [sourceNode];
  f.mutate([{ type: 'attributes', target: sourceNode, attributeName: 'src' }]);
  f.flush();
  assert.ok(f.messages.at(-1).urls.includes(sourceNode.src));
  const previous = f.messages.at(-1).videoId;
  video.currentSrc = sourceNode.src;
  f.mutate([{ type: 'attributes', target: video, attributeName: 'src' }]);
  f.flush();
  assert.notEqual(f.messages.at(-1).videoId, previous);
  assert.equal(f.messages.at(-1).sourceUrl, sourceNode.src);
  f.mutate([{ type: 'childList', target: video, addedNodes: [], removedNodes: [sourceNode] }]);
  assert.equal(f.timers.size, 1);
  f.flush();
  const wrapper = f.container([sourceNode]);
  f.mutate([{ type: 'childList', target: f.doc, addedNodes: [wrapper], removedNodes: [] }]);
  assert.equal(f.timers.size, 1);
  f.flush();
  f.mutate([{ type: 'attributes', target: { tagName: 'IMG' }, attributeName: 'src' }]);
  assert.equal(f.timers.size, 0);
});

test('default speed initializes once and never overwrites a rate chosen while paused before first play', () => {
  const f = fixture(), v = f.videos[0];
  v.paused = true;
  assert.equal(f.api.snapshot().playing, false);
  // Manual slider choice before the first play while the video is still paused.
  assert.equal(f.command('setPlaybackRate', { rate: 1.6 }), true);
  assert.equal(v.playbackRate, 1.6);
  // A later default-speed request (for example on the first playing signal) is a no-op.
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 2 }), true);
  assert.equal(v.playbackRate, 1.6);
  assert.equal(v.defaultPlaybackRate, 1.6);
  v.play(); f.event('play', v); f.event('playing', v);
  assert.equal(v.playbackRate, 1.6, 'resuming after pre-play speed choice keeps the explicit rate');
});

test('default speed applies once, keeps boost independent, and resets on a new source', () => {
  const f = fixture(), v = f.videos[0];
  const firstId = f.api.snapshot().videoId;
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 2 }), true);
  assert.equal(v.playbackRate, 2);

  // A default request arriving during a hold-boost must not disturb the boost or its saved rate.
  assert.equal(f.command('beginBoost', { rate: 3 }), true);
  assert.equal(v.playbackRate, 3);
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 1.5 }), true);
  assert.equal(v.playbackRate, 3, 'default speed is not applied over a live boost');
  f.event('timeupdate', v);
  f.command('endBoost');
  assert.equal(v.playbackRate, 2, 'boost release restores the initialized default rate');

  v.pause(); v.play(); f.event('play', v);
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 2 }), true);
  assert.equal(v.playbackRate, 2);

  // Manual choice and exit/re-enter fullscreen keep the same media state.
  assert.equal(f.command('setPlaybackRate', { rate: 1.3 }), true);
  f.doc.fullscreenElement = v;
  assert.equal(f.command('nativeControls'), true);
  f.doc.fullscreenElement = null;
  f.event('fullscreenchange', f.doc);
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 2 }), true);
  assert.equal(v.playbackRate, 1.3, 'fullscreen round trip never re-applies default over manual choice');

  // Changing the media source creates a fresh media identity and restores the default speed.
  v.currentSrc = 'https://example.com/next.mp4';
  const nextId = f.api.snapshot().videoId;
  assert.notEqual(nextId, firstId);
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 2 }), true);
  assert.equal(v.playbackRate, 2, 'a new media source starts at the default speed again');
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 0 }), false, 'out-of-range rate rejected');
});

test('failed default playback rate is not marked applied and retries on later requests', () => {
  for (const mode of ['throw', 'ignore', 'truncate']) {
    const f = fixture(), v = f.videos[0];
    let currentRate = 1, failuresLeft = 2;
    Object.defineProperty(v, 'playbackRate', {
      get() { return currentRate; },
      set(value) {
        if (failuresLeft-- > 0) {
          if (mode === 'throw') throw new Error('site rejected playbackRate');
          if (mode === 'ignore') return;
          currentRate = 1.1; return;
        }
        if (value !== currentRate) { currentRate = value; f.event('ratechange', v); }
      },
    });
    assert.equal(f.command('applyDefaultPlaybackRate', { rate: 1.8 }), false, `${mode} #1`);
    assert.notEqual(v.playbackRate, 1.8, `${mode} #1 did not apply target rate`);
    assert.equal(f.command('applyDefaultPlaybackRate', { rate: 1.8 }), false, `${mode} #2`);
    assert.notEqual(v.playbackRate, 1.8, `${mode} #2 did not apply target rate`);
    // Exception path must not break bridge acks or later media event listeners.
    f.win.mybrowserMediaProbe.onmessage({ data: JSON.stringify({ type: 'applyDefaultPlaybackRate', id: 77,
      frameId: f.api.snapshot().frameId, videoId: f.api.snapshot().videoId, rate: 1.8 }) });
    const ack = f.messages.filter(m => m.type === 'ack').pop();
    assert.equal(ack.id, 77);
    assert.equal(ack.ok, true);
    assert.equal(v.playbackRate, 1.8, `${mode} succeeds on third attempt`);
    f.event('ratechange', v);
    assert.equal(v.playbackRate, 1.8);

    // Once applied, further default requests never override the initialized rate.
    assert.equal(f.command('applyDefaultPlaybackRate', { rate: 1.4 }), true);
    assert.equal(v.playbackRate, 1.8);
  }
});

test('default retries and late commands never overwrite manual speed or active boost', () => {
  const f = fixture(), v = f.videos[0];
  let currentRate = 1, failNext = true;
  Object.defineProperty(v, 'playbackRate', {
    get() { return currentRate; },
    set(value) {
      if (failNext) { failNext = false; throw new Error('transient failure'); }
      if (value !== currentRate) { currentRate = value; f.event('ratechange', v); }
    },
  });
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 2 }), false);
  assert.equal(v.playbackRate, 1);

  // Manual choice after a failed default: default retries are a no-op success.
  assert.equal(f.command('setPlaybackRate', { rate: 1.5 }), true);
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 2 }), true);
  assert.equal(v.playbackRate, 1.5);
  assert.equal(v.defaultPlaybackRate, 1.5);

  // New source clears manual state; manual boost before first default is untouched.
  v.currentSrc = 'https://example.com/second.mp4';
  f.event('loadedmetadata', v);
  assert.equal(v.playbackRate, 1);
  assert.equal(f.command('beginBoost', { rate: 3 }), true);
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 2 }), true);
  assert.equal(v.playbackRate, 3);
  f.command('endBoost');
  assert.equal(v.playbackRate, 1, 'boost restores original speed, not unapplied default');

  // New source after failure can apply default normally.
  v.currentSrc = 'https://example.com/third.mp4';
  f.event('loadedmetadata', v);
  assert.equal(f.command('applyDefaultPlaybackRate', { rate: 2 }), true);
  assert.equal(v.playbackRate, 2);
});

// Operation counts compare identical fixtures against either source or generated assets.
if (process.env.PURE_MEDIA_COUNTS) {
  for (const size of [0, 1, 16, 64]) {
    const f = fixture(size);
    f.api.snapshot();
    console.log('media snapshot counts', JSON.stringify({ candidates: size, ...f.counts }));
  }
  const f = fixture(0);
  f.flush();
  for (let i = 0; i < 20; i++) {
    f.mutate([{ type: 'childList', target: f.doc, addedNodes: [f.container()], removedNodes: [] }]);
    f.flush();
  }
  console.log('media-free 20 updates', JSON.stringify({ ...f.counts, messages: f.messages.length }));
}
