const { readAsset } = require('./assets.cjs');
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const source = readAsset('blob-download.js');

const CHUNK = 1 << 20;
/** Lets the script's own promise chain (slice -> arrayBuffer -> postMessage) run to completion. */
const flush = () => new Promise(resolve => setImmediate(resolve));

/**
 * A page environment whose URL.createObjectURL and click behave the way Chromium's do.
 *
 * [platform] stands in for the browser's own registry: createObjectURL registers a Blob there and
 * revokeObjectURL removes it, which is exactly what the injected script must survive — it keeps its
 * own reference to the Blob so a revoked address is still readable.
 */
function fixture() {
  const posts = [], listeners = [], platform = new Map();
  let nextId = 0;

  class Blob {
    constructor(parts) { this.parts = parts.map(part => Buffer.from(part)); }
    get size() { return this.parts.reduce((total, part) => total + part.length, 0); }
    slice(start, end) {
      const all = Buffer.concat(this.parts);
      const part = all.subarray(start, Math.min(end, all.length));
      return { arrayBuffer: () => Promise.resolve(part.buffer.slice(part.byteOffset, part.byteOffset + part.length)) };
    }
  }

  const document = {
    listeners: {},
    addEventListener(name, callback) { (this.listeners[name] = this.listeners[name] || []).push(callback); },
    click(anchor) { (this.listeners.click || []).forEach(callback => callback({ target: { closest: () => anchor } })); },
  };

  const context = vm.createContext({
    Blob, Promise, JSON, String, Map, ArrayBuffer, console, document,
    URL: {
      createObjectURL(blob) { const url = 'blob:https://example.com/' + (++nextId); platform.set(url, blob); return url; },
      revokeObjectURL(url) { platform.delete(url); },
    },
  });
  context.window = context;
  context.mybrowserPageFile = {
    postMessage(raw) {
      if (raw instanceof ArrayBuffer) posts.push({ bytes: Buffer.from(raw) });
      else posts.push(JSON.parse(raw));
    },
    addEventListener(_, callback) { listeners.push(callback); },
  };
  vm.runInContext(source, context);
  // The script announces itself so the app has a reply channel before it asks anything; that
  // greeting is consumed here because every test below starts after the handshake.
  const greeting = posts.splice(0, posts.length).map(entry => entry.type);
  assert.deepEqual(greeting, ['hello']);

  const send = payload => listeners.forEach(listener => listener({ data: JSON.stringify(payload) }));
  return { context, posts, platform, send, Blob, document, api: context.__purePageFileDownload };
}

/** Groups each control message with the bytes that followed it. */
function drain(posts) {
  const events = [];
  for (const entry of posts) {
    if (entry.bytes) events[events.length - 1].bytes = entry.bytes;
    else events.push({ ...entry });
  }
  posts.length = 0;
  return events;
}

function produce(f, body, name = 'report.bin') {
  const url = f.context.URL.createObjectURL(new f.Blob([body]));
  f.document.click({ href: url, hasAttribute: () => true, getAttribute: () => name });
  return url;
}

test('the page announces itself so the app has a reply channel before it asks', () => {
  const posts = [], listeners = [];
  const context = vm.createContext({ JSON, String, Map, console, document: { addEventListener() {} } });
  context.window = context;
  context.mybrowserPageFile = { postMessage(raw) { posts.push(JSON.parse(raw)); }, addEventListener(_, cb) { listeners.push(cb); } };
  vm.runInContext(source, context);
  assert.deepEqual(posts, [{ type: 'hello' }]);
});

test('a created object URL is remembered and reported with the anchor name', () => {
  const f = fixture();
  const url = produce(f, 'hello');
  f.send({ type: 'inspect', url, probe: 7 });
  assert.deepEqual(drain(f.posts), [{ type: 'info', probe: 7, size: 5, name: 'report.bin' }]);
});

test('a URL the page never created is reported as unknown', () => {
  const f = fixture();
  f.send({ type: 'inspect', url: 'blob:https://example.com/gone', probe: 1 });
  assert.deepEqual(drain(f.posts), [{ type: 'unknown', probe: 1 }]);
});

test('a revoked address is still readable: revoking frees the name, not the Blob', () => {
  const f = fixture();
  const url = produce(f, 'kept');
  f.context.URL.revokeObjectURL(url);
  assert.equal(f.platform.size, 0);
  f.send({ type: 'inspect', url, probe: 2 });
  assert.deepEqual(drain(f.posts), [{ type: 'info', probe: 2, size: 4, name: 'report.bin' }]);
});

test('a full transfer is pulled one slice at a time, in order, and ends once', async () => {
  const f = fixture();
  const body = Buffer.alloc(2 * CHUNK + 1234, 0x5a);
  const url = produce(f, body);
  f.send({ type: 'inspect', url, probe: 1 });
  f.send({ type: 'start', url, transfer: 42 });
  const opened = drain(f.posts);
  assert.deepEqual(opened[0], { type: 'info', probe: 1, size: body.length, name: 'report.bin' });
  assert.deepEqual(opened[1], { type: 'begin', transfer: 42, size: body.length, name: 'report.bin' });

  const written = [];
  let guard = 0;
  while (guard++ < 8) {
    f.send({ type: 'advance', transfer: 42, written: written.reduce((total, part) => total + part.length, 0) });
    await flush();
    const events = drain(f.posts);
    const end = events.find(event => event.type === 'end');
    if (end) { assert.equal(end.size, body.length); break; }
    const [chunk] = events.filter(event => event.type === 'chunk');
    assert.equal(chunk.offset, written.reduce((total, part) => total + part.length, 0));
    assert.equal(chunk.bytes.length, chunk.length);
    written.push(chunk.bytes);
  }
  assert.equal(Buffer.concat(written).length, body.length);
  assert.ok(Buffer.concat(written).equals(body));
});

test('a slice never exceeds the page-side cap', async () => {
  const f = fixture();
  const url = produce(f, Buffer.alloc(3 * CHUNK));
  f.send({ type: 'start', url, transfer: 1 });
  drain(f.posts);
  f.send({ type: 'advance', transfer: 1, written: 0 });
  await flush();
  const chunk = drain(f.posts).find(event => event.type === 'chunk');
  assert.equal(chunk.length, CHUNK);
});

test('a finished transfer releases its Blob', async () => {
  const f = fixture();
  const body = Buffer.alloc(CHUNK);
  const url = produce(f, body);
  f.send({ type: 'inspect', url, probe: 1 });
  f.send({ type: 'start', url, transfer: 3 });
  drain(f.posts);
  assert.equal(f.api.state().tracked, 1);
  f.send({ type: 'advance', transfer: 3, written: 0 });
  await flush();
  drain(f.posts);
  f.send({ type: 'advance', transfer: 3, written: body.length });
  const events = drain(f.posts);
  assert.equal(events.find(event => event.type === 'end').size, body.length);
  // The bytes are across, so the document must not still be holding the Blob they came from.
  assert.equal(f.api.state().tracked, 0);
});

test('a cancelled transfer releases its Blob', () => {
  const f = fixture();
  const url = produce(f, Buffer.alloc(4 * CHUNK));
  f.send({ type: 'start', url, transfer: 4 });
  drain(f.posts);
  assert.equal(f.api.state().tracked, 1);
  f.send({ type: 'cancel', transfer: 4 });
  assert.equal(f.api.state().tracked, 0);
});

test('a released address cannot be started again', () => {
  const f = fixture();
  const url = produce(f, Buffer.alloc(2 * CHUNK));
  f.send({ type: 'start', url, transfer: 5 });
  drain(f.posts);
  f.send({ type: 'cancel', transfer: 5 });
  f.send({ type: 'start', url, transfer: 6 });
  assert.deepEqual(drain(f.posts), [{ type: 'error', transfer: 6, reason: 'unavailable' }]);
});

test('a channel failure while slicing releases the Blob', async () => {
  const f = fixture();
  const url = produce(f, Buffer.alloc(2 * CHUNK));
  f.send({ type: 'start', url, transfer: 7 });
  drain(f.posts);
  assert.equal(f.api.state().tracked, 1);
  // The bytes cannot be delivered: the channel is gone. The transfer has to end and the Blob go.
  f.context.mybrowserPageFile.postMessage = () => { throw new Error('channel closed'); };
  f.send({ type: 'advance', transfer: 7, written: 0 });
  await flush();
  assert.equal(f.api.state().tracked, 0);
  assert.equal(f.api.state().active, null);
});

test('a second transfer is refused while one is running', () => {
  const f = fixture();
  const first = produce(f, 'one');
  const second = produce(f, 'two');
  f.send({ type: 'start', url: first, transfer: 1 });
  drain(f.posts);
  f.send({ type: 'start', url: second, transfer: 2 });
  assert.deepEqual(drain(f.posts), [{ type: 'error', transfer: 2, reason: 'busy' }]);
});

test('cancelling stops the slices', async () => {
  const f = fixture();
  const url = produce(f, Buffer.alloc(2 * CHUNK));
  f.send({ type: 'start', url, transfer: 9 });
  drain(f.posts);
  f.send({ type: 'cancel', transfer: 9 });
  f.send({ type: 'advance', transfer: 9, written: 0 });
  await flush();
  assert.deepEqual(drain(f.posts), []);
});

test('an advance for a transfer that is not running is ignored', async () => {
  const f = fixture();
  const url = produce(f, Buffer.alloc(CHUNK));
  f.send({ type: 'start', url, transfer: 5 });
  drain(f.posts);
  f.send({ type: 'advance', transfer: 6, written: 0 });
  await flush();
  assert.deepEqual(drain(f.posts), []);
});

test('the tracked Blob map is bounded', () => {
  const f = fixture();
  for (let index = 0; index < 40; index++) f.context.URL.createObjectURL(new f.Blob(['x']));
  assert.equal(f.api.state().tracked, 16);
});

test('a navigation without the download attribute is not remembered', () => {
  const f = fixture();
  const url = f.context.URL.createObjectURL(new f.Blob(['x']));
  f.document.click({ href: url, hasAttribute: () => true, getAttribute: () => null, closest: () => null });
  f.send({ type: 'inspect', url, probe: 3 });
  assert.equal(drain(f.posts)[0].name, '');
});

test('a click on a blob: anchor inside a nested element is still seen', () => {
  const f = fixture();
  const url = produce(f, 'x', 'inner.zip');
  f.send({ type: 'inspect', url, probe: 4 });
  assert.equal(drain(f.posts)[0].name, 'inner.zip');
});

test('the page script installs itself once', () => {
  const f = fixture();
  const before = f.context.URL.createObjectURL;
  vm.runInContext(source, f.context);
  assert.equal(f.context.URL.createObjectURL, before);
});


test('a detached programmatic anchor preserves its filename without attaching it', () => {
  const { JSDOM } = require('jsdom');
  const dom = new JSDOM('<!doctype html><body></body>', { url: 'https://example.com', runScripts: 'outside-only' });
  try {
    const win = dom.window, posts = [];
    win.URL.createObjectURL = () => 'blob:https://example.com/detached';
    win.mybrowserPageFile = { postMessage: raw => posts.push(JSON.parse(raw)) };
    win.eval(source);
    const anchor = win.document.createElement('a');
    anchor.href = win.URL.createObjectURL(new win.Blob(['hello']));
    anchor.download = '离线报告.txt';
    let clicks = 0;
    anchor.addEventListener('click', event => { clicks++; event.preventDefault(); });
    assert.equal(anchor.click(), undefined);
    assert.equal(clicks, 1);
    assert.equal(anchor.isConnected, false);
    win.__purePageFileDownload.inspect(anchor.href, 7);
    assert.deepEqual(posts.at(-1), { type: 'info', probe: 7, size: 5, name: '离线报告.txt' });
  } finally { dom.window.close(); }
});


test('filename observation cannot stop a native click when page DOM access throws', () => {
  const { JSDOM } = require('jsdom');
  const dom = new JSDOM('<!doctype html>', { url: 'https://example.com', runScripts: 'outside-only' });
  try {
    const win = dom.window, anchor = win.document.createElement('a');
    anchor.href = 'blob:https://example.com/page-file';
    anchor.download = 'report.txt';
    anchor.getAttribute = () => { throw new Error('page attribute hook'); };
    let clicks = 0;
    anchor.addEventListener('click', event => { clicks++; event.preventDefault(); });
    anchor.click();
    assert.equal(clicks, 1, 'the native click does not read the page replacement');
    win.eval(source);
    assert.doesNotThrow(() => anchor.click());
    assert.equal(clicks, 2, 'metadata failure must not suppress the page event');
  } finally { dom.window.close(); }
});

test('the click wrapper preserves errors raised by the original click', () => {
  const { JSDOM } = require('jsdom');
  const dom = new JSDOM('<!doctype html>', { runScripts: 'outside-only' });
  try {
    const win = dom.window, failure = new Error('original click failure');
    let calls = 0;
    win.HTMLAnchorElement.prototype.click = function () { calls++; throw failure; };
    win.eval(source);
    assert.throws(() => win.document.createElement('a').click(), error => error === failure);
    assert.equal(calls, 1);
  } finally { dom.window.close(); }
});

test('a same-origin iframe Blob passed to the parent URL.createObjectURL is still tracked', () => {
  const { JSDOM } = require('jsdom');
  const dom = new JSDOM('<!doctype html><body><iframe id="child"></iframe></body>', {
    url: 'https://example.com',
    runScripts: 'outside-only',
  });
  try {
    const win = dom.window, posts = [];
    const childWin = win.document.getElementById('child').contentWindow;
    win.URL.createObjectURL = () => 'blob:https://example.com/cross-realm';
    win.mybrowserPageFile = { postMessage: raw => posts.push(JSON.parse(raw)) };
    win.eval(source);
    const foreignBlob = new childWin.Blob(['cross-realm-bytes']);
    assert.equal(foreignBlob instanceof win.Blob, false);
    const url = win.URL.createObjectURL(foreignBlob);
    const anchor = win.document.createElement('a');
    anchor.href = url;
    anchor.download = 'from-iframe.bin';
    anchor.addEventListener('click', event => event.preventDefault());
    anchor.click();
    win.__purePageFileDownload.inspect(url, 9);
    assert.deepEqual(posts.at(-1), { type: 'info', probe: 9, size: 17, name: 'from-iframe.bin' });
  } finally { dom.window.close(); }
});

test('a same-origin iframe calling its own createObjectURL and anchor click streams through top frame', async () => {
  const { JSDOM } = require('jsdom');
  const dom = new JSDOM('<!doctype html><iframe id="child"></iframe>', {
    url: 'https://example.com/',
    runScripts: 'outside-only',
  });
  try {
    const win = dom.window, posts = [];
    const childWin = win.document.getElementById('child').contentWindow;
    win.URL.createObjectURL = () => 'blob:https://example.com/top-unused';
    childWin.URL.createObjectURL = () => 'blob:https://example.com/child-own-url';
    win.mybrowserPageFile = { postMessage: raw => posts.push(typeof raw === 'string' ? JSON.parse(raw) : raw) };
    childWin.mybrowserPageFile = { postMessage: () => { throw new Error('subframe must not require direct native bridge'); } };
    win.eval(source);
    childWin.eval(source);

    const rawBytes = Buffer.from('iframe-self-bytes', 'utf8');
    const payload = new childWin.Blob([rawBytes]);
    const origSlice = payload.slice.bind(payload);
    payload.slice = (start, end) => {
      const part = origSlice(start, end);
      part.arrayBuffer = async () => rawBytes.subarray(start, end).buffer.slice(
        rawBytes.byteOffset + start,
        rawBytes.byteOffset + Math.min(end, rawBytes.length),
      );
      return part;
    };
    const url = childWin.URL.createObjectURL(payload);
    const anchor = childWin.document.createElement('a');
    anchor.href = url;
    anchor.download = 'child-own.bin';
    anchor.addEventListener('click', event => event.preventDefault());
    anchor.click();

    // Main frame inspects and transfers the Blob registered by the same-origin subframe.
    assert.equal(win.__purePageFileDownload.inspect(url, 11), true);
    assert.deepEqual(posts.at(-1), { type: 'info', probe: 11, size: 17, name: 'child-own.bin' });

    assert.equal(win.__purePageFileDownload.start(url, 7), true);
    assert.deepEqual(posts.at(-1), { type: 'begin', transfer: 7, size: 17, name: 'child-own.bin' });
    win.__purePageFileDownload.advance(7, 0);
    await new Promise(resolve => setTimeout(resolve, 25));
    const buf = posts.find(p => p instanceof ArrayBuffer || ArrayBuffer.isView(p));
    assert.ok(buf, 'Expected ArrayBuffer chunk posted from main frame');
    assert.equal(Buffer.from(buf).toString('utf8'), 'iframe-self-bytes');
    win.__purePageFileDownload.advance(7, 17);
    assert.deepEqual(posts.at(-1), { type: 'end', transfer: 7, size: 17 });
  } finally { dom.window.close(); }
});

test('a cross-origin subframe whose top access throws stays isolated without crashing', () => {
  const vm = require('node:vm');
  class FakeBlob {
    constructor(size) { this.size = size; }
    slice() { return this; }
    get [Symbol.toStringTag]() { return 'Blob'; }
  }
  const fakeWin = {
    document: { readyState: 'complete', addEventListener() {} },
    Blob: FakeBlob,
    URL: { createObjectURL: () => 'blob:https://child.example/local' },
    HTMLAnchorElement: { prototype: { click() {} } },
  };
  Object.defineProperty(fakeWin, 'top', {
    get() { throw new Error('SecurityError'); },
  });
  fakeWin.window = fakeWin;
  vm.runInNewContext(source, fakeWin);
  const url = fakeWin.URL.createObjectURL(new FakeBlob(10));
  assert.equal(url, 'blob:https://child.example/local');
  assert.equal(fakeWin.__purePageFileDownload.state().tracked, 1);
});
