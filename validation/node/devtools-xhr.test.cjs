const { readAsset } = require('./assets.cjs');
'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const { once } = require('node:events');
const { JSDOM } = require('jsdom');

test('XHR wrapper passes original open/setRequestHeader arguments before observing them', () => {
  const dom = new JSDOM('<!doctype html><html><body></body></html>', {
    url: 'http://127.0.0.1:8875/xhr',
    runScripts: 'outside-only',
  });
  const { window } = dom;
  class FakeXHR {
    open(method, url) {
      this.openMethod = method;
      this.openUrl = url;
      this.openCallsAtOriginal = method && method.calls;
    }
    setRequestHeader(name, value) {
      this.headerName = name;
      this.headerValue = value;
      this.headerCallsAtOriginal = value && value.calls;
    }
    send() {}
    abort() {}
    addEventListener() {}
    removeEventListener() {}
  }
  window.XMLHttpRequest = FakeXHR;
  window.__bridge = { postMessage: () => {} };
  const ns = '__pureXhrTest';
  const source = readAsset('devtools-capture.js')
    .replace('__BRIDGE__', '__bridge')
    .replace('__TOKEN__', 'token')
    .replace('__NAMESPACE__', ns);
  window.eval(source);

  const xhr = new window.XMLHttpRequest();
  const method = { calls: 0, toString() { this.calls++; return this.calls === 1 ? 'POST' : 'GET'; } };
  xhr.open(method, '/api/echo');
  assert.strictEqual(xhr.openMethod, method, 'open received a converted method');
  assert.strictEqual(method.calls, 0, 'method was converted before the real open');

  const header = { calls: 0, toString() { this.calls++; return this.calls === 1 ? 'first' : 'second'; } };
  xhr.setRequestHeader('X-Order', header);
  assert.strictEqual(xhr.headerValue, header, 'setRequestHeader received a converted value');
  assert.strictEqual(xhr.headerCallsAtOriginal, 0, 'header was converted before the real setRequestHeader');
  assert.strictEqual(header.calls, 0, 'capture coerced or re-evaluated the header value');
  dom.window.close();
});

test('ordinary XHR emits start, request, response and end with the actual request metadata', async () => {
  const requests = [];
  const server = http.createServer((request, response) => {
    request.resume();
    request.on('end', () => {
      requests.push({ method: request.method, url: request.url, header: request.headers['x-evidence'] });
      const body = JSON.stringify({ ok: true });
      response.writeHead(201, {
        'Content-Type': 'application/json; charset=utf-8',
        'Content-Length': Buffer.byteLength(body),
        'X-Reply': 'captured',
      });
      response.end(body);
    });
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const address = server.address();
  const origin = `http://127.0.0.1:${address.port}`;
  let dom;
  try {
    dom = new JSDOM('<!doctype html><html><body></body></html>', {
      url: `${origin}/page`, runScripts: 'outside-only',
    });
    const { window } = dom;
    const messages = [];
    window.__bridge = { postMessage: raw => messages.push(JSON.parse(raw)) };
    window.eval(readAsset('devtools-capture.js')
      .replace('__BRIDGE__', '__bridge').replace('__TOKEN__', 'token')
      .replace('__NAMESPACE__', '__pureXhrPositiveTest'));

    const xhr = new window.XMLHttpRequest();
    const loaded = new Promise((resolve, reject) => {
      xhr.addEventListener('loadend', resolve, { once: true });
      xhr.addEventListener('error', () => reject(new Error('ordinary XHR failed')), { once: true });
    });
    xhr.open('POST', '/api/echo?source=xhr');
    xhr.setRequestHeader('X-Evidence', 'request-header');
    xhr.send('request-body');
    await loaded;
    // The capture listener is installed after the page's loadend listener.
    await new Promise(resolve => setImmediate(resolve));

    const start = messages.find(message => message.type === 'net-start');
    const request = messages.find(message => message.type === 'net-request');
    const response = messages.find(message => message.type === 'net-response');
    const end = messages.find(message => message.type === 'net-end');
    for (const [name, event] of Object.entries({ start, request, response, end })) {
      assert.ok(event, `missing net-${name} event: ${JSON.stringify(messages)}`);
    }
    assert.strictEqual(start.kind, 'xhr');
    assert.strictEqual(start.method, 'POST');
    assert.strictEqual(start.methodKnown, true);
    assert.strictEqual(start.url, `${origin}/api/echo?source=xhr`);
    assert.deepStrictEqual(request.headers, [['X-Evidence', 'request-header']]);
    assert.strictEqual(request.headersUnavailable, false);
    assert.strictEqual(response.status, 201);
    assert.strictEqual(response.statusText, 'Created');
    assert.strictEqual(response.responseUrl, `${origin}/api/echo?source=xhr`);
    assert.strictEqual(response.contentType, 'application/json');
    assert.ok(response.headers.some(([name, value]) =>
      name.toLowerCase() === 'x-reply' && value === 'captured'));
    assert.strictEqual(end.outcome, 'completed');
    assert.strictEqual(end.sizeBytes, Buffer.byteLength('{"ok":true}'));
    assert.ok(new Set([start.id, request.id, response.id, end.id]).size === 1,
      'all four events must describe the same XHR');
    assert.deepStrictEqual(requests,
      [{ method: 'POST', url: '/api/echo?source=xhr', header: 'request-header' }]);
  } finally {
    if (dom) dom.window.close();
    await new Promise(resolve => server.close(resolve));
  }
});
