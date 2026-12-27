const { readAsset } = require('./assets.cjs');
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const source = readAsset('userscript-runtime.js');

function fixture({ url = 'https://www.example.com/page', ready = 'loading', frame = false, bridge = true, privateReplies = false, frameReplies = true } = {}) {
  const documentEvents = {}, windowEvents = {}, listeners = [], posts = [], styles = [], timers = new Map(), observers = [];
  let timerId = 0;
  const root = { appendChild(style) { styles.push(style); } };
  const document = {
    readyState: ready, head: root, documentElement: root,
    createElement(tag) { return { tag, textContent: '', setAttribute(name, value) { this[name] = value; } }; },
    addEventListener(name, callback) { documentEvents[name] = callback; },
  };
  const context = vm.createContext({
    URL, Blob, Response, Headers, TextDecoder, atob, btoa, crypto: require('node:crypto').webcrypto,
    MouseEvent: class { constructor(type) { this.type = type; } },
    location: new URL(url), document, apis: [], warnings: [], opened: [],
    setTimeout(fn) { const id = ++timerId; timers.set(id, fn); return id; },
    clearTimeout(id) { timers.delete(id); },
    addEventListener(name, callback) { (windowEvents[name] ||= []).push(callback); },
    console: { warn(...args) { context.warnings.push(args); }, log() {} },
    MutationObserver: class { constructor(callback) { this.callback = callback; observers.push(this); } observe() {} disconnect() { this.done = true; } },
  });
  context.window = context;
  context.top = frame ? {} : context;
  context.open = (url) => { context.opened.push(url); return null; };
  if (bridge) context.testBridge = {
    postMessage(raw) { posts.push(JSON.parse(raw)); },
    addEventListener(_, callback) { listeners.push(callback); },
  };
  const defaults = { id: 'a', name: 'Fixture', namespace: 'test', version: '1', description: '',
    matches: ['*://*.example.com/*'], includes: [], excludes: [], excludeMatches: [],
    privateReplies, frameReplies, receiver: '__reply',
    runAt: 'document-start', noframes: false, grants: ['none'], needsStorage: false,
    bridge: bridge ? 'testBridge' : '', token: 'private-token', values: '{}', meta: '' };
  return {
    context, posts, styles, observers, timers, document,
    inject(config = {}, code = 'globalThis.apis.push(api);') {
      vm.runInContext(source + '(' + JSON.stringify({ ...defaults, ...config }) + ', function(api){' + code + '})', context);
    },
    event(name, data = {}) { windowEvents[name]?.forEach(fn => fn(data)); },
    privateReply(data = {}, request = posts.at(-1)) {
      context.__reply(JSON.stringify({ id: request.id, token: request.token, document: request.document, requestId: request.requestId, ...data }));
    },
    domReady() { document.readyState = 'interactive'; documentEvents.DOMContentLoaded?.(); },
    timersRun() { const jobs = [...timers.values()]; timers.clear(); jobs.forEach(fn => fn()); },
    reply(index = 0, ok = true, override = {}) {
      const sent = posts[index];
      // Mirrors the native reply, which carries no token: the bridge object is visible to the
      // page's own scripts, so a reply echoing it would hand them a storage write credential.
      const data = JSON.stringify({ id: sent.id, requestId: sent.requestId, ok, ...override });
      listeners.forEach(listener => listener({ data }));
    },
  };
}

test('document-start executes before page DOM readiness', () => {
  const f = fixture(); f.inject();
  assert.equal(f.context.apis.length, 1);
  assert.equal(f.document.readyState, 'loading');
});
test('document-end waits for DOMContentLoaded and does not repeat at page finish', () => {
  const f = fixture(); f.inject({ runAt: 'document-end' });
  assert.equal(f.context.apis.length, 0);
  f.domReady(); f.inject({ runAt: 'document-end' });
  assert.equal(f.context.apis.length, 1);
});
test('document-idle schedules after DOM readiness', () => {
  const f = fixture(); f.inject({ runAt: 'document-idle' });
  f.domReady(); assert.equal(f.context.apis.length, 0);
  f.timersRun(); assert.equal(f.context.apis.length, 1);
});
test('host boundaries and exclusion matches reject unrelated pages', () => {
  for (const url of ['https://notexample.com/page', 'https://example.com.evil.test/page', 'file:///page']) {
    const f = fixture({ url }); f.inject(); assert.equal(f.context.apis.length, 0);
  }
  const f = fixture(); f.inject({ excludeMatches: ['https://www.example.com/*'] });
  assert.equal(f.context.apis.length, 0);
});
test('include and exclude globs work without interpreting regex punctuation', () => {
  const f = fixture({ url: 'https://another.test/a[1].js?q=1' });
  f.inject({ matches: [], includes: ['https://another.test/a[1].js*'] });
  assert.equal(f.context.apis.length, 1);
  const excluded = fixture(); excluded.inject({ excludes: ['*page*'] });
  assert.equal(excluded.context.apis.length, 0);
});
test('noframes suppresses matching subframes while normal scripts can run', () => {
  const f = fixture({ frame: true }); f.inject({ noframes: true });
  assert.equal(f.context.apis.length, 0);
  f.inject({ id: 'b', noframes: false }); assert.equal(f.context.apis.length, 1);
});
test('storage scripts cannot run through the late fallback without a bridge', () => {
  const f = fixture({ bridge: false });
  f.inject({ grants: ['GM_getValue'], needsStorage: true });
  assert.equal(f.context.apis.length, 0);
});
test('grant none never exposes storage, tab APIs or unsafeWindow', () => {
  const f = fixture(); f.inject();
  const api = f.context.apis[0];
  assert.equal(api.GM_getValue, undefined);
  assert.equal(api.GM_openInTab, undefined);
  assert.equal(api.unsafeWindow, undefined);
  assert.equal(api.GM_info.scriptHandler, 'PureBrowser');
});
test('modern storage API resolves only on the matching native acknowledgement', async () => {
  const f = fixture();
  f.inject({ grants: ['GM.getValue', 'GM.setValue'], needsStorage: true, values: '{"count":2}' });
  const api = f.context.apis[0];
  assert.equal(await api.GM.getValue('count', 0), 2);
  let done = false;
  const promise = api.GM.setValue('count', 3).then(() => { done = true; });
  // The request authenticates itself with the token; the reply must never carry it back.
  assert.equal(f.posts[0].token, 'private-token');
  assert.equal(f.posts[0].url, 'https://www.example.com/page');
  f.reply(0, true, { id: 'another-script' }); await Promise.resolve(); assert.equal(done, false);
  f.reply(0, true, { requestId: 9_999 }); await Promise.resolve(); assert.equal(done, false);
  f.reply(); await promise; assert.equal(done, true);
  assert.equal(api.GM_getValue('count'), 3);
});
test('a page-installed toJSON hook never sees the storage credential or a stored value', async () => {
  const f = fixture();
  f.inject({ grants: ['GM.setValue', 'GM.getValue'], needsStorage: true, values: '{"config":{"text":"keep"}}' });
  const api = f.context.apis[0];
  // The page shares this world and may install a hook on Object.prototype at any time. Both the
  // request (which carries the credential) and the values this runtime reads, writes and sends are
  // script-private, so neither may reach that hook — a hook handed a value could read or replace it.
  vm.runInContext(
    'globalThis.__seen = []; Object.prototype.toJSON = function () { globalThis.__seen.push(this); return "x"; };',
    f.context,
  );
  // Synchronous: send serialises and posts before returning. An object value, not a number, so the
  // value itself has to travel through the hook-free copy.
  api.GM.setValue('count', { nested: [1, 2] }).catch(() => {});
  const config = await api.GM.getValue('config', null);
  assert.equal(f.context.__seen.length, 0, 'the page hook must not run at all');
  // The script still gets an ordinary object back, with the stored content intact. Asserted by
  // field, not by stringifying: the hook above is still installed in that realm, so even this
  // test's own comparison would otherwise be answered by the page's function.
  assert.equal(config.text, 'keep');
  assert.equal(f.posts[0].value && f.posts[0].value.nested.length, 2);
});

test('rejected writes restore the previous local value', async () => {
  const f = fixture();
  f.inject({ grants: ['GM_getValue', 'GM_setValue'], needsStorage: true, values: '{"count":2}' });
  const api = f.context.apis[0], pending = api.GM.setValue('count', 9);
  f.reply(0, false);
  await assert.rejects(pending, /rejected/);
  assert.equal(api.GM_getValue('count'), 2);
});

function gmReply(f, request, ok, privateChannel) {
  if (privateChannel) f.privateReply({ ok }, request);
  else f.reply(f.posts.indexOf(request), ok);
}

test('consecutive writes roll back from the last confirmed value across outcomes and reply orders', async () => {
  const combos = [
    [false, false, 2],
    [true, false, 9],
    [false, true, 10],
    [true, true, 10],
  ];
  for (const privateChannel of [false, true]) {
    for (const initial of ['{"count":2}', '{}']) {
      const hasInitial = initial !== '{}';
      for (const [ok9, ok10, expectedTwo] of combos) {
        for (const order of [[0, 1], [1, 0]]) {
          const f = fixture({ privateReplies: privateChannel });
          f.inject({ grants: ['GM_getValue', 'GM_setValue', 'GM_listValues', 'GM.getValue', 'GM.setValue'],
            needsStorage: true, values: initial });
          const api = f.context.apis[0];
          const labels = [];
          const p9 = api.GM.setValue('count', 9).then(() => labels.push(9), () => labels.push('fail9'));
          const p10 = api.GM.setValue('count', 10).then(() => labels.push(10), () => labels.push('fail10'));
          const requests = f.posts.filter(post => post.operation === 'set');
          assert.equal(requests.length, 2);
          assert.equal(api.GM_getValue('count'), 10, 'both optimistic writes are immediately readable');
          const expected = hasInitial ? expectedTwo : (ok10 ? 10 : ok9 ? 9 : undefined);
          const first = order[0], second = order[1];
          gmReply(f, requests[first], first === 0 ? ok9 : ok10, privateChannel);
          await flush();
          // Whichever write is still unconfirmed keeps its optimistic effect, unless a newer
          // write was already confirmed above it.
          const pendingValue = first === 0 ? 10 : (ok10 ? 10 : 9);
          assert.equal(api.GM_getValue('count'), pendingValue,
            `${privateChannel} ${initial} ${ok9}/${ok10} order ${order} after first reply`);
          gmReply(f, requests[second], second === 0 ? ok9 : ok10, privateChannel);
          await Promise.all([p9, p10]);
          assert.equal(api.GM_getValue('count'), expected,
            `initial=${initial} ${ok9}/${ok10} order ${order} private=${privateChannel}`);
          assert.equal(await api.GM.getValue('count', 'default'), expected ?? 'default');
          assert.deepEqual(labels.slice().sort(), (ok9 ? [9] : ['fail9']).concat(ok10 ? [10] : ['fail10']).sort());
          if (expected === undefined) assert.equal(api.GM_listValues().includes('count'), false);
          else assert.ok(api.GM_listValues().includes('count'));
        }
      }
    }
  }
});

test('legacy GM_setValue double rejection returns to the confirmed value in both reply orders', async () => {
  for (const order of [[0, 1], [1, 0]]) {
    const f = fixture();
    f.inject({ grants: ['GM_getValue', 'GM_setValue'], needsStorage: true, values: '{"count":2}' });
    const api = f.context.apis[0];
    api.GM_setValue('count', 9);
    api.GM_setValue('count', 10);
    assert.equal(api.GM_getValue('count'), 10);
    f.reply(order[0], false); await flush();
    f.reply(order[1], false); await flush();
    assert.equal(api.GM_getValue('count'), 2);
    assert.equal(f.context.warnings.length, 2);
  }
});

test('delete and write interleavings keep confirmed values under out-of-order failures', async () => {
  const scenarios = [
    // Steps: [kind, value], outcomes [okStep1, okStep2], expected final value (undefined = absent).
    [[['delete'], ['set', 10]], [false, false, 2]],
    [[['delete'], ['set', 10]], [true, false, undefined]],
    [[['delete'], ['set', 10]], [false, true, 10]],
    [[['set', 9], ['delete']], [false, false, 2]],
    [[['set', 9], ['delete']], [true, false, 9]],
    [[['set', 9], ['delete']], [false, true, undefined]],
  ];
  for (const [steps, [ok0, ok1, expected]] of scenarios) {
    for (const order of [[0, 1], [1, 0]]) {
      const f = fixture();
      f.inject({ grants: ['GM_getValue', 'GM_setValue', 'GM_deleteValue', 'GM_listValues'], needsStorage: true, values: '{"count":2}' });
      const api = f.context.apis[0];
      const run = ([kind, value]) => kind === 'delete' ? api.GM.deleteValue('count') : api.GM.setValue('count', value);
      const first = run(steps[0]).catch(() => {}), second = run(steps[1]).catch(() => {});
      if (steps[1][0] === 'delete') assert.equal(api.GM_getValue('count', 'absent'), 'absent');
      else assert.equal(api.GM_getValue('count'), 10);
      f.reply(order[0], order[0] === 0 ? ok0 : ok1); await flush();
      f.reply(order[1], order[1] === 0 ? ok0 : ok1); await Promise.all([first, second]);
      assert.equal(api.GM_getValue('count', 'absent'), expected ?? 'absent',
        `steps ${JSON.stringify(steps)} outcomes ${ok0}/${ok1} order ${order}`);
      assert.equal(api.GM_listValues().includes('count'), expected !== undefined);
    }
  }
});

test('remote updates and deletes during pending writes survive local rollbacks', async () => {
  for (const order of [[0, 1], [1, 0]]) {
    const f = fixture({ privateReplies: true });
    f.inject({ grants: ['GM_getValue', 'GM_setValue', 'GM_listValues', 'GM_addValueChangeListener'], needsStorage: true, values: '{"count":2}' });
    const api = f.context.apis[0];
    const p9 = api.GM.setValue('count', 9).catch(() => {});
    const remote = f.posts.at(-1);
    f.privateReply({ type: 'value', key: 'count', old: 2, value: 50, remote: true });
    const p10 = api.GM.setValue('count', 10).catch(() => {});
    const writes = f.posts.filter(post => post.operation === 'set');
    f.privateReply({ ok: false }, writes[order[0]]); await flush();
    f.privateReply({ ok: false }, writes[order[1]]); await Promise.all([p9, p10]);
    assert.equal(api.GM_getValue('count'), 50, `remote value survives local rollbacks order ${order}`);
    assert.equal(remote.operation, 'set');

    // A remote delete is also confirmed storage state: a later rejected local write must not restore 50.
    const local = api.GM.setValue('count', 7);
    const localRequest = f.posts.at(-1);
    f.privateReply({ type: 'value', key: 'count', old: 50, deleted: true, remote: true });
    f.privateReply({ ok: false }, localRequest);
    await assert.rejects(local);
    assert.equal(api.GM_getValue('count', 'gone'), 'gone');
    assert.equal(api.GM_listValues().includes('count'), false);
  }
});

test('batch writes, single writes and deletes interleave without clobbering newer confirmations', async () => {
  // Older setValues rejected after a newer setValue succeeded on one of its keys.
  for (const order of [[0, 1], [1, 0]]) {
    const f = fixture({ privateReplies: true });
    f.inject({ grants: ['GM_getValues', 'GM_getValue', 'GM_setValue', 'GM_setValues'], needsStorage: true,
      values: '{"x":0,"y":5}' });
    const api = f.context.apis[0];
    const batch = api.GM.setValues({ x: 9, y: 8 }).catch(() => {});
    const single = api.GM.setValue('x', 7).catch(() => {});
    const posts = f.posts.filter(post => post.operation === 'setMany' || post.operation === 'set');
    assert.equal(api.GM_getValues().x, 7);
    assert.equal(api.GM_getValues().y, 8);
    f.privateReply({ ok: order[0] === 1 }, posts[order[0]]); await flush();
    f.privateReply({ ok: order[1] === 1 }, posts[order[1]]);
    await Promise.all([batch, single]);
    assert.deepEqual({ ...api.GM_getValues() }, { x: 7, y: 5 }, `batch vs newer single order ${order}`);
  }

  // setMany, single setValue and deleteValues on overlapping keys, all replied out of order.
  // Initial {a:1,b:2}; op0 setValues({a:10,c:30}) fails, op1 setValue('a',99) succeeds,
  // op2 deleteValues(['b']) fails. Expected: a=99, b=2, c absent.
  for (const order of [[2, 1, 0], [1, 0, 2], [0, 2, 1], [1, 2, 0]]) {
    const f = fixture({ privateReplies: true });
    f.inject({ grants: ['GM_getValues', 'GM_getValue', 'GM_setValue', 'GM_setValues', 'GM_deleteValues'], needsStorage: true,
      values: '{"a":1,"b":2}' });
    const api = f.context.apis[0];
    const p0 = api.GM.setValues({ a: 10, c: 30 }).catch(() => {});
    const p1 = api.GM.setValue('a', 99).catch(() => {});
    const p2 = api.GM.deleteValues(['b']).catch(() => {});
    const posts = f.posts.filter(post => ['setMany', 'set', 'deleteMany'].includes(post.operation));
    assert.equal(posts.length, 3);
    assert.deepEqual({ ...api.GM_getValues() }, { a: 99, c: 30 });
    assert.equal(api.GM_getValue('b', 'gone'), 'gone'); // b was deleted optimistically
    for (const index of order) {
      f.privateReply({ ok: index === 1 }, posts[index]); await flush();
    }
    await Promise.all([p0, p1, p2]);
    assert.deepEqual({ ...api.GM_getValues() }, { a: 99, b: 2 }, `mixed batch order ${order}`);
    assert.equal(api.GM_getValue('c', 'missing'), 'missing');
  }
});

test('batch rollback and legacy batch wrappers stay isolated from page hooks', async () => {
  const f = fixture();
  f.inject({ grants: ['GM_getValue', 'GM_setValues', 'GM_deleteValues', 'GM_getValues'], needsStorage: true,
    values: '{"a":1,"b":2}' });
  const api = f.context.apis[0];
  vm.runInContext(`
    globalThis.hookHits = 0;
    for (const name of ['get', 'set', 'value', 'deleted']) {
      Object.defineProperty(Object.prototype, name, {
        __proto__: null, configurable: true, get() { globalThis.hookHits++; return 'hook'; }
      });
    }
    const originalPush = Array.prototype.push;
    Array.prototype.push = function () { globalThis.hookHits++; return originalPush.apply(this, arguments); };
  `, f.context);
  // Legacy GM_setValues / GM_deleteValues report rejection through warn and still roll back.
  api.GM_setValues({ a: 9, c: 3 });
  api.GM_deleteValues(['b']);
  assert.deepEqual({ ...api.GM_getValues() }, { a: 9, c: 3 });
  f.reply(0, false); await flush();
  assert.deepEqual({ ...api.GM_getValues() }, { a: 1 });
  f.reply(1, false); await flush();
  assert.deepEqual({ ...api.GM_getValues() }, { a: 1, b: 2 });
  assert.equal(f.context.warnings.length, 2);
  assert.equal(f.context.hookHits, 0);
});

test('page replacements of GM data helpers never receive private storage', async () => {
  const f = fixture();
  f.inject({ grants: ['GM_getValue', 'GM_setValue', 'GM_listValues', 'GM_deleteValue'],
    needsStorage: true, values: '{"credential":"other-site-secret","config":{"items":[1,2]}}' });
  vm.runInContext(`
    globalThis.seen = [];
    for (const [owner, name] of [[Object, 'defineProperty'], [Object, 'keys'],
        [Array, 'isArray'], [Array.prototype, 'push'], [Promise, 'resolve'],
        [Set.prototype, 'has'], [Set.prototype, 'add'], [Set.prototype, 'delete']]) {
      const original = owner[name];
      owner[name] = function (...args) {
        seen[seen.length] = args[0];
        return Reflect.apply(original, this, args);
      };
    }
  `, f.context);
  const api = f.context.apis[0];
  assert.equal((await api.GM.getValue('config')).items[1], 2);
  assert.equal((await api.GM.listValues()).length, 2);
  const write = api.GM.setValue('visits', 1);
  f.reply(); await write;
  const deletion = api.GM.deleteValue('credential');
  f.reply(1, false);
  await assert.rejects(deletion, /rejected/);
  assert.equal(api.GM_getValue('credential'), 'other-site-secret');
  assert.equal(f.context.seen.length, 0);
});
test('array index setters installed after initialization cannot observe GM values', async () => {
  const f = fixture();
  f.inject({ runAt: 'document-end', grants: ['GM_getValue', 'GM_setValue'], needsStorage: true,
    values: '{"private":["fictional-secret",{"nested":["nested-secret"]}]}' }, `
    const first = api.GM_getValue('private');
    first[1].nested[0] = 'local edit';
    globalThis.readDone = api.GM.getValue('private').then(value => {
      globalThis.readIntact = value[0] === 'fictional-secret' && value[1].nested[0] === 'nested-secret';
    });
    globalThis.writeDone = api.GM.setValue('private', ['replacement', { nested: ['new value'] }]);
  `);
  vm.runInContext(`
    globalThis.interceptions = 0;
    for (const key of ['0', '1']) Object.defineProperty(Array.prototype, key, {
      configurable: true,
      set(value) {
        globalThis.interceptions++;
        Object.defineProperty(this, key, { value, writable: true, enumerable: true, configurable: true });
      }
    });
  `, f.context);
  f.domReady();
  await f.context.readDone;
  assert.equal(f.context.readIntact, true, 'reads remain ordinary independent JSON arrays');
  assert.deepEqual(f.posts[0].value, ['replacement', { nested: ['new value'] }]);
  f.reply(); await f.context.writeDone;
  assert.equal(f.context.interceptions, 0, 'neither reads nor writes may invoke page index setters');
});

test('inherited descriptor get and set hooks cannot observe GM reads, writes or rollbacks', async () => {
  for (const field of ['get', 'set']) {
    const f = fixture();
    f.inject({ grants: ['GM_getValue', 'GM_setValue', 'GM_deleteValue', 'GM_listValues'], needsStorage: true,
      values: '{"private":["synthetic-secret",{"nested":["nested-secret"]}],"old":"original","removed":"restore-me"}' });
    vm.runInContext(`
      const observed = Object.create(null);
      observed.hits = 0;
      globalThis.descriptorProbe = observed;
      Object.defineProperty(Object.prototype, ${JSON.stringify(field)}, {
        __proto__: null, configurable: true, get() { observed.hits++; return undefined; }
      });
    `, f.context);
    const api = f.context.apis[0];
    assert.equal(api.GM_getValue('private')[1].nested[0], 'nested-secret');
    assert.equal((await api.GM.getValue('private'))[0], 'synthetic-secret');
    assert.deepEqual(Array.from(await api.GM.listValues()), ['private', 'old', 'removed']);
    const write = api.GM.setValue('new', { list: ['new-value'] });
    f.reply(0); await write;
    assert.deepEqual(f.posts[0].value, { list: ['new-value'] });
    const overwrite = api.GM.setValue('old', 'replacement');
    f.reply(1, false); await assert.rejects(overwrite, /rejected/);
    assert.equal(api.GM_getValue('old'), 'original');
    const removal = api.GM.deleteValue('removed');
    f.reply(2, false); await assert.rejects(removal, /rejected/);
    assert.equal(api.GM_getValue('removed'), 'restore-me');
    assert.equal(f.context.descriptorProbe.hits, 0, field + ' must never receive a GM descriptor');
  }
});

test('prototype keys are isolated values and objects are copied on read', async () => {
  const f = fixture();
  f.inject({ grants: ['GM_getValue', 'GM_setValue'], needsStorage: true });
  const api = f.context.apis[0], pending = api.GM.setValue('__proto__', { answer: 42 });
  f.reply(); await pending;
  const read = api.GM_getValue('__proto__'); read.answer = 0;
  assert.equal(api.GM_getValue('__proto__').answer, 42);
  assert.equal(api.GM_getValue('answer', 'none'), 'none');
});
test('async GM reads do not expose private JSON values to prototype then getters', async () => {
  const f = fixture();
  f.inject({ grants: ['GM_getValue', 'GM_listValues'], needsStorage: true,
    values: '{"config":{"secret":"keep"},"list":["private"],"explicit":{"then":"stored"}}' });
  vm.runInContext(`
    globalThis.seen = [];
    Object.defineProperty(Object.prototype, 'then', { configurable: true, get() {
      seen[seen.length] = this;
      return undefined;
    } });
  `, f.context);
  const api = f.context.apis[0];
  assert.equal((await api.GM.getValue('config')).secret, 'keep');
  assert.equal((await api.GM.getValue('list'))[0], 'private');
  assert.deepEqual(Array.from(await api.GM.listValues()), ['config', 'list', 'explicit']);
  assert.equal((await api.GM.getValue('explicit')).then, 'stored');
  assert.equal(f.context.seen.length, 0);
  assert.equal(JSON.stringify(await api.GM.getValue('config')), '{"secret":"keep"}');
  assert.deepEqual(Object.keys(await api.GM.getValue('config')), ['secret']);
  assert.equal(Object.hasOwn(api.GM_getValue('config'), 'then'), false);
  assert.equal(await api.GM.getValue('missing', { then(resolve) { resolve('fallback'); } }), 'fallback');
});
test('delete is acknowledged and missing values return defaults', async () => {
  const f = fixture();
  f.inject({ grants: ['GM_getValue', 'GM_deleteValue', 'GM_listValues'], needsStorage: true, values: '{"x":1}' });
  const api = f.context.apis[0], pending = api.GM.deleteValue('x');
  f.reply(); await pending;
  assert.equal(api.GM_getValue('x', 9), 9);
  assert.equal(api.GM_listValues().length, 0);
});
test('addStyle waits for a document root and inserts text without executing it', () => {
  const f = fixture(); f.document.head = null; f.document.documentElement = null;
  f.inject({ grants: ['GM_addStyle'] });
  const style = f.context.apis[0].GM_addStyle('.ad { display: none }');
  assert.equal(f.styles.length, 0);
  f.document.head = { appendChild(s) { f.styles.push(s); } };
  f.observers[0].callback();
  assert.equal(f.styles[0], style);
  assert.equal(style.textContent, '.ad { display: none }');
});
test('openInTab permits web URLs and rejects app and script protocols', () => {
  const f = fixture(); f.inject({ grants: ['GM_openInTab'] });
  const api = f.context.apis[0];
  api.GM_openInTab('/other');
  assert.equal(f.context.opened[0], 'https://www.example.com/other');
  assert.throws(() => api.GM_openInTab('javascript:alert(1)'), /HTTP/);
  assert.throws(() => api.GM_openInTab('intent://outside'), /HTTP/);
});
test('one broken script does not prevent the next installed script from running', () => {
  const f = fixture(); f.inject({}, 'throw new Error("fixture failure")');
  f.inject({ id: 'second' });
  assert.equal(f.context.warnings.length, 1);
  assert.equal(f.context.apis.length, 1);
});

test('resource APIs are grant-scoped and cannot name undeclared resources', async () => {
  const f=fixture();f.inject({ grants:['GM_getResourceText','GM.getResourceUrl'],resources:{theme:{text:'body{color:red}',url:'data:text/css;base64,Ym9keQ=='}} });
  const api=f.context.apis[0];assert.equal(api.GM_getResourceText('theme'),'body{color:red}');
  assert.equal(await api.GM.getResourceUrl('theme'),'data:text/css;base64,Ym9keQ==');
  assert.throws(()=>api.GM_getResourceText('__proto__'),/Unknown userscript resource/);
  assert.throws(()=>api.GM_getResourceURL('missing'),/Unknown userscript resource/);
  const other=fixture();other.inject({resources:{theme:{text:'secret',url:'data:'}}});
  assert.equal(other.context.apis[0].GM_getResourceText,undefined);
});
test('grant spellings are interchangeable in both directions', () => {
  // The runtime asks about the underscore names, but a script may declare either spelling. Both
  // directions have to resolve, or a script granted `GM_setValue` is handed no GM.setValue.
  const legacy = fixture();
  legacy.inject({ grants: ['GM_setValue'], needsStorage: true, values: '{"a":1}' });
  assert.equal(typeof legacy.context.apis[0].GM_setValue, 'function');
  assert.equal(typeof legacy.context.apis[0].GM.setValue, 'function');

  const modern = fixture();
  modern.inject({ grants: ['GM.setValue'], needsStorage: true, values: '{"a":1}' });
  assert.equal(typeof modern.context.apis[0].GM_setValue, 'function');
  assert.equal(typeof modern.context.apis[0].GM.setValue, 'function');

  // The resource-URL trio is one API under three spellings.
  const resource = fixture();
  resource.inject({ grants: ['GM_getResourceURL'], resources: { theme: { text: 't', url: 'data:text/css,x' } } });
  assert.equal(resource.context.apis[0].GM_getResourceURL('theme'), 'data:text/css,x');

  // An undeclared grant stays undeclared whichever spelling it is written in.
  const none = fixture();
  none.inject({ grants: ['GM_getValue'], needsStorage: true, values: '{}' });
  assert.equal(none.context.apis[0].GM_setValue, undefined);
  assert.equal(none.context.apis[0].GM.setValue, undefined);
});


test('invalid JSON values reject asynchronously and legacy writes report through warn', async () => {
  const f = fixture(); f.inject({ grants: ['GM_setValue', 'GM_getValue'], needsStorage: true });
  const api = f.context.apis[0];
  const circular = {}; circular.self = circular;
  for (const value of [1n, circular]) {
    let promise;
    assert.doesNotThrow(() => { promise = api.GM.setValue('invalid', value); });
    await assert.rejects(promise);
    assert.doesNotThrow(() => api.GM_setValue('invalid', value));
    assert.equal(api.GM_getValue('invalid', 'unchanged'), 'unchanged');
  }
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(f.posts.length, 0);
  assert.equal(f.context.warnings.length, 2);
});


test('literal URL asterisks preserve match and exclusion semantics', () => {
  const url = 'https://www.example.com/*asset';
  const pattern = 'https://www.example.com/*';
  for (const config of [{ matches: [pattern] }, { matches: [], includes: [pattern] }]) {
    const f = fixture({ url }); f.inject(config); assert.equal(f.context.apis.length, 1);
  }
  for (const config of [{ excludes: [pattern] }, { excludeMatches: [pattern] }]) {
    const f = fixture({ url }); f.inject({ matches: ['<all_urls>'], ...config });
    assert.equal(f.context.apis.length, 0);
  }
});

test('page replacements cannot intercept resource promises or storage bookkeeping', async () => {
  const f = fixture();
  f.inject({ grants: ['GM.setValue', 'GM.getValue', 'GM.getResourceText', 'GM.getResourceURL'],
    needsStorage: true, resources: { private: { text: 'private resource', url: 'data:text/plain,private' } } });
  const api = f.context.apis[0];
  vm.runInContext(`
    globalThis.seen = [];
    const replaced = function(...args) { seen.push(args); throw new Error('page replacement'); };
    Map.prototype.get = Map.prototype.set = Map.prototype.delete = replaced;
    Object.defineProperty(Map.prototype, 'size', { get: replaced });
    Promise.resolve = Promise.reject = replaced;
    Promise.prototype.then = Promise.prototype.catch = replaced;
    globalThis.Promise = replaced;
    globalThis.setTimeout = globalThis.clearTimeout = replaced;
  `, f.context);
  // Observe returned native promises from the host, without using the replaced realm's methods.
  const read = p => new Promise((resolve, reject) => Promise.prototype.then.call(p, resolve, reject));
  assert.equal(await read(api.GM.getResourceText('private')), 'private resource');
  assert.equal(await read(api.GM.getResourceURL('private')), 'data:text/plain,private');
  const written = read(api.GM.setValue('secret', 'kept'));
  f.reply(); await written;
  assert.equal(await read(api.GM.getValue('secret')), 'kept');
  assert.equal(f.timers.size, 0);
  assert.equal(f.context.seen.length, 0);
});

const flush = () => new Promise(resolve => setImmediate(resolve));
function capable(grants) {
  const f = fixture({ privateReplies: true });
  f.inject({ grants, needsStorage: true });
  f.privateReply({ ok: true }, f.posts[0]);
  return f;
}
function httpHeaders(f, request, extra = {}) {
  f.privateReply({ type: 'headers', status: 200, statusText: 'OK', finalUrl: 'https://api.test/final',
    mime: 'application/json; charset=utf-8', responseHeaders: 'Content-Type: application/json\r\n', total: 0,
    lengthComputable: false, ...extra }, request);
}
function httpChunk(f, request, bytes, loaded = bytes.length) {
  f.privateReply({ type: 'progress', chunk: Buffer.from(bytes).toString('base64'), loaded }, request);
}

test('HTTP requests expose streamed UTF-8, final response, context and private callbacks', async () => {
  const f = capable(['GM.xmlHttpRequest']), events = [], context = { source: 'script' };
  const p = f.context.apis[0].GM.xmlHttpRequest({ url: '/api', context, responseType: 'json',
    onreadystatechange: r => events.push(r.readyState), onprogress: r => events.push(r.responseText) });
  await flush();
  const request = f.posts.at(-1);
  assert.equal(request.operation, 'http'); assert.equal(request.value.url, 'https://www.example.com/api');
  httpHeaders(f, request);
  const bytes = Buffer.from('{"text":"汉😀"}'), split = bytes.indexOf(0xe6) + 1;
  httpChunk(f, request, bytes.subarray(0, split), split);
  httpChunk(f, request, bytes.subarray(split), bytes.length);
  f.privateReply({ type: 'load', loaded: bytes.length }, request);
  const result = await p;
  assert.equal(result.response.text, '汉😀'); assert.equal(result.responseText, '{"text":"汉😀"}');
  assert.equal(result.context, context); assert.equal(result.finalUrl, 'https://api.test/final');
  assert.deepEqual(events.filter(v => typeof v === 'number'), [1, 2, 3, 3, 4]);
});

test('HTTP binary results and request bodies preserve bytes, including binary strings', async () => {
  for (const responseType of ['arraybuffer', 'blob']) {
    const f = capable(['GM_xmlhttpRequest']);
    const p = f.context.apis[0].GM.xmlHttpRequest({ url: 'https://api.test/', method: 'POST',
      data: '\u0000\u0080\u00ff', binary: true, responseType });
    await flush(); const request = f.posts.at(-1);
    assert.deepEqual([...Buffer.from(request.value.body, 'base64')], [0, 128, 255]);
    httpHeaders(f, request, { mime: 'application/octet-stream' });
    httpChunk(f, request, [0, 255, 127]); f.privateReply({ type: 'load' }, request);
    const result = await p;
    const buffer = responseType === 'blob' ? await result.response.arrayBuffer() : result.response;
    assert.deepEqual([...new Uint8Array(buffer)], [0, 255, 127]);
  }
});

test('HTTP cancellation is immediate and late callbacks cannot resurrect the request', async () => {
  const f = capable(['GM_xmlhttpRequest']), events = [];
  const p = f.context.apis[0].GM.xmlHttpRequest({ url: 'https://api.test/', onabort: r => events.push(r.error), onload: () => events.push('load') });
  await flush(); const request = f.posts.at(-1);
  p.abort(); await assert.rejects(p, r => r.error === 'abort');
  assert.equal(f.posts.at(-1).operation, 'abort'); assert.equal(f.posts.at(-1).key, request.requestId);
  httpHeaders(f, request); f.privateReply({ type: 'load' }, request); p.abort();
  assert.deepEqual(events, ['abort']);
});

test('explicit and pagehide cancellation ignore inherited ok and error fields', async () => {
  for (const cancel of ['abort', 'pagehide']) {
    const f = capable(['GM_xmlhttpRequest']), events = [];
    const p = f.context.apis[0].GM.xmlHttpRequest({ url: '/api',
      onabort: r => events.push(['abort', r.error, r.readyState]),
      onerror: r => events.push(['error', r.error]) });
    await flush();
    const request = f.posts.at(-1);
    vm.runInContext(`
      globalThis.inheritedReads = 0;
      Object.defineProperty(Object.prototype, 'ok', {
        __proto__: null, configurable: true, get() { inheritedReads++; return false; }
      });
      Object.defineProperty(Object.prototype, 'error', {
        __proto__: null, configurable: true, get() { inheritedReads++; return 'page error'; }
      });
    `, f.context);
    if (cancel === 'abort') p.abort(); else f.event('pagehide');
    await assert.rejects(p, r => r.error === 'abort' && r.readyState === 4);
    assert.deepEqual(events, [['abort', 'abort', 4]], cancel);
    httpHeaders(f, request); f.privateReply({ type: 'load' }, request); p.abort();
    assert.equal(events.length, 1, cancel + ' stays terminal');
    assert.equal(f.context.inheritedReads, 0, cancel + ' never reads page event fields');
  }
});

test('HTTP invalid URLs, denied requests, timeouts and unsupported options fail visibly', async () => {
  const f = capable(['GM_xmlhttpRequest']), api = f.context.apis[0].GM;
  await assert.rejects(api.xmlHttpRequest({ url: 'http://[' }), r => /Invalid URL/.test(r.error));
  for (const type of ['error', 'timeout']) {
    const p = api.xmlHttpRequest({ url: '/api' }); await flush();
    f.privateReply({ type, error: type === 'error' ? 'Connection was not allowed' : undefined });
    await assert.rejects(p, r => r.error.includes(type === 'error' ? 'not allowed' : type));
  }
  assert.throws(() => api.xmlHttpRequest({ url: '/api', responseType: 'stream' }), /Unsupported/);
  assert.throws(() => api.xmlHttpRequest({ url: '/api', cookiePartition: {} }), /Unsupported/);
  assert.throws(() => api.xmlHttpRequest({ url: '/api', fetch: true }), /Unsupported/);
});

test('private replies ignore forged public acknowledgements and foreign documents', async () => {
  const f = capable(['GM_setClipboard']); let done = false;
  const p = f.context.apis[0].GM.setClipboard('private clipboard').then(() => { done = true; });
  const request = f.posts.at(-1);
  f.reply(f.posts.length - 1); await flush(); assert.equal(done, false);
  f.privateReply({ ok: true, document: 'wrong' }, request); await flush(); assert.equal(done, false);
  f.privateReply({ ok: true }, request); await p; assert.equal(done, true);
});

test('bulk values roll back atomically and later remote updates survive a rejected write', async () => {
  const f = capable(['GM_getValues', 'GM_setValues', 'GM_deleteValues', 'GM_addValueChangeListener', 'GM_removeValueChangeListener']);
  const api = f.context.apis[0];
  const write = api.GM.setValues({ one: 1, two: 2 }); const request = f.posts.at(-1);
  assert.equal(api.GM_getValues().two, 2);
  f.privateReply({ ok: false, error: 'Quota' }, request); await assert.rejects(write, /Quota/);
  assert.equal(Object.keys(api.GM_getValues()).length, 0);
  const seen = [], id = api.GM_addValueChangeListener('one', (...args) => seen.push(args));
  const pending = api.GM.setValues({ one: 'optimistic' }); const pendingRequest = f.posts.at(-1);
  f.privateReply({ type: 'value', key: 'one', value: null, deleted: false, remote: true });
  f.privateReply({ ok: false }, pendingRequest); await assert.rejects(pending);
  assert.equal(api.GM_getValues().one, null); assert.equal(seen[0][3], true);
  api.GM_removeValueChangeListener(id);
  f.privateReply({ type: 'value', key: 'one', old: null, deleted: true, remote: false });
  assert.equal(seen.length, 1); assert.equal(api.GM_getValues({ one: 'fallback' }).one, 'fallback');
  await assert.rejects(api.GM.deleteValues([23]), /array of keys/);
});

test('script menus update and unregister their callbacks and survive a bfcache round trip', async () => {
  const f = capable(['GM_registerMenuCommand', 'GM_unregisterMenuCommand', 'GM_getValues']), api = f.context.apis[0];
  const clicks = [];
  const id = api.GM_registerMenuCommand('Original', () => clicks.push('old'));
  f.privateReply({ ok: true });
  assert.equal(api.GM_registerMenuCommand('Updated', e => clicks.push(e.type), { id, autoClose: false }), id);
  assert.equal(f.posts.at(-1).value.autoClose, false); f.privateReply({ ok: true });
  f.privateReply({ type: 'command', command: id }); assert.deepEqual(clicks, ['click']);
  f.event('pagehide'); f.event('pageshow', { persisted: true });
  assert.equal(f.posts.at(-2).operation, 'hello'); assert.equal(f.posts.at(-2).key, 'resume');
  assert.equal(f.posts.at(-1).operation, 'menuSet'); assert.equal(f.posts.at(-1).value.name, 'Updated');
  f.privateReply({ type: 'snapshot', values: { restored: 9 } });
  assert.equal(api.GM_getValues().restored, 9);
  api.GM_unregisterMenuCommand(id); f.privateReply({ ok: true });
  f.privateReply({ type: 'command', command: id }); assert.deepEqual(clicks, ['click']);
  await flush();
});

test('new APIs do not pass private clipboard or HTTP bytes to page serialization hooks', async () => {
  const f = capable(['GM_setClipboard', 'GM_xmlhttpRequest']), api = f.context.apis[0];
  vm.runInContext(`globalThis.seen = []; Object.prototype.toJSON = function() { seen.push(this); return 'leaked'; };
    String.prototype.charCodeAt = function() { seen.push(String(this)); return 0; };
    Array.prototype[Symbol.iterator] = function() { seen.push(this); return { next() { return { done: true }; } }; };`, f.context);
  const clipboard = api.GM.setClipboard('clipboard secret'); f.privateReply({ ok: true }); await clipboard;
  assert.equal(f.posts.at(-1).value.text, 'clipboard secret');
  const p = api.GM.xmlHttpRequest({ url: '/api', responseType: 'blob' }); await flush(); const request = f.posts.at(-1);
  httpHeaders(f, request); httpChunk(f, request, Buffer.from('response secret'));
  f.privateReply({ type: 'load' }, request); const result = await p;
  assert.equal(await result.response.text(), 'response secret'); assert.equal(f.context.seen.length, 0);
});

test('private-capability scripts skip old-provider subframes and addElement uses the declared parent', () => {
  const f = fixture({ privateReplies: true, frameReplies: false, frame: true });
  f.inject({ grants: ['GM_xmlhttpRequest'], needsPrivateReplies: true }); assert.equal(f.context.apis.length, 0);
  const dom = fixture(); dom.inject({ grants: ['GM_addElement'] });
  const el = dom.context.apis[0].GM_addElement('span', { id: 'example', textContent: 'text' });
  assert.equal(dom.styles[0], el); assert.equal(el.id, 'example'); assert.equal(el.textContent, 'text');
});


test('openInTab validation does not use the replaced page URL constructor', () => {
  const f = fixture(); f.inject({ grants: ['GM_openInTab'] });
  vm.runInContext('URL = function() { return { protocol: "https:", href: "javascript:alert(1)" }; }', f.context);
  assert.throws(() => f.context.apis[0].GM_openInTab('javascript:alert(1)'), /HTTP/);
  f.context.apis[0].GM_openInTab('/allowed');
  assert.deepEqual(f.context.opened, ['https://www.example.com/allowed']);
});

test('snapshot notifications only read own old values, including prototype-shaped keys', () => {
  const f = capable(['GM_addValueChangeListener', 'GM_getValues']), api = f.context.apis[0];
  const changes = [];
  api.GM_addValueChangeListener('toString', (...args) => changes.push(args));
  api.GM_addValueChangeListener('polluted', (...args) => changes.push(args));
  vm.runInContext('globalThis.getterCalls = 0; Object.defineProperty(Object.prototype, "polluted", { configurable: true, get() { getterCalls++; return "fake-old"; } });', f.context);
  f.privateReply({ type: 'snapshot', values: { toString: 'own', polluted: 'real' } });
  assert.equal(f.context.getterCalls, 0);
  assert.equal(changes.length, 2);
  assert.equal(changes[0][1], undefined);
  assert.equal(changes[1][1], undefined);
  assert.equal(api.GM_getValues().toString, 'own');
});

test('snapshot additions and removals ignore inherited deleted and value fields', () => {
  const f = capable(['GM_addValueChangeListener', 'GM_getValues']), api = f.context.apis[0];
  f.privateReply({ type: 'snapshot', values: { removed: 'old', changed: 'before', kept: 'same' } });
  const changes = [];
  for (const key of ['removed', 'changed', 'added', 'kept']) {
    api.GM_addValueChangeListener(key, (...args) => changes.push(args));
  }
  vm.runInContext(`
    globalThis.inheritedReads = 0;
    Object.defineProperty(Object.prototype, 'deleted', {
      __proto__: null, configurable: true, get() { inheritedReads++; return true; }
    });
    Object.defineProperty(Object.prototype, 'value', {
      __proto__: null, configurable: true, get() { inheritedReads++; return 'page value'; }
    });
  `, f.context);
  f.privateReply({ type: 'snapshot', values: { changed: 'after', added: null, kept: 'same' } });
  assert.deepEqual({ ...api.GM_getValues() }, { changed: 'after', added: null, kept: 'same' });
  assert.deepEqual(changes, [
    ['removed', 'old', undefined, true],
    ['changed', 'before', 'after', true],
    ['added', undefined, null, true],
  ]);
  assert.equal(f.context.inheritedReads, 0, 'snapshot events never read page prototype fields');
});

test('storage queue limit is per-script pending writes and never blocks HTTP or leave requests', async () => {
  const f = capable(['GM_setValue', 'GM_xmlhttpRequest', 'GM_getValues']);
  const api = f.context.apis[0];
  const writes = [];
  for (let i = 0; i < 32; i++) writes.push(api.GM.setValue('key' + i, i).catch(error => error));
  // The runtime client stops accepting new writes locally once its own queue is full.
  await assert.rejects(api.GM.setValue('overflow', 1), /GM storage unavailable or busy/);
  // Other native operations still post while the write queue is full: an HTTP request and
  // the pagehide leave do not share the write budget.
  const before = f.posts.length;
  const pendingHttp = api.GM.xmlHttpRequest({ url: '/api' }).catch(error => error);
  await flush();
  f.event('pagehide');
  await flush();
  const operations = f.posts.slice(before).map(post => post.operation);
  assert.ok(operations.includes('http'), operations.join(','));
  assert.ok(operations.includes('leave'), operations.join(','));
  assert.equal((await pendingHttp).error, 'abort');
  // The 33rd local refusal never reached the native side. Pagehide rejects every pending write
  // locally instead of leaving it to its 15-second timeout.
  assert.equal(f.posts.filter(post => post.operation === 'set').length, 32);
  assert.deepEqual((await Promise.all(writes)).map(error => error.message), Array(32).fill('Document left'));
  // Only a persisted pageshow reopens this document's reply channel.
  const left = f.posts.length;
  const late = api.GM.setValue('late', 1);
  assert.equal(f.posts.length, left);
  await assert.rejects(late, /Document left/);
  assert.equal(f.timers.size, 0);
  f.event('pageshow', { persisted: true });
  assert.equal(f.posts.at(-1).operation, 'hello');
  assert.equal(f.posts.at(-1).key, 'resume');
  f.privateReply({ ok: true });
  const next = api.GM.setValue('after', 1);
  assert.equal(f.posts.at(-1).operation, 'set');
  assert.equal(f.posts.at(-1).key, 'after');
  f.privateReply({ ok: true });
  await next;
});

test('32 pending writes only reject the 33rd write, never clipboard or menu RPCs', async () => {
  const f = capable(['GM_getValue', 'GM.setValue', 'GM.setClipboard', 'GM.registerMenuCommand', 'GM.unregisterMenuCommand']);
  const api = f.context.apis[0];
  const writes = [];
  for (let i = 0; i < 32; i++) {
    const promise = api.GM.setValue('k' + i, i + 1);
    writes.push({ promise, post: f.posts.at(-1) });
  }
  await assert.rejects(api.GM.setValue('overflow', 1), /GM storage unavailable or busy/);

  // Clipboard RPCs do not share the storage-write budget.
  const clipPromise = api.GM.setClipboard('copied', 'text');
  const clipPost = f.posts.at(-1);
  assert.equal(clipPost.operation, 'clipboard');
  f.privateReply({ ok: true }, clipPost);
  await clipPromise;

  // Menu registration and unregistration both reach native; no ghost local-only menu.
  const nativeMenus = new Set();
  const menuIdPromise = api.GM.registerMenuCommand('Copy action', () => {});
  const menuSetPost = f.posts.at(-1);
  assert.equal(menuSetPost.operation, 'menuSet');
  nativeMenus.add(menuSetPost.key);
  f.privateReply({ ok: true }, menuSetPost);
  const menuId = await menuIdPromise;

  const removePromise = api.GM.unregisterMenuCommand(menuId);
  const menuDelPost = f.posts.at(-1);
  assert.equal(menuDelPost.operation, 'menuDelete');
  assert.equal(menuDelPost.key, menuId);
  nativeMenus.delete(menuDelPost.key);
  f.privateReply({ ok: true }, menuDelPost);
  await removePromise;
  assert.equal(nativeMenus.size, 0);
  assert.equal(f.context.warnings.length, 0);

  // Reads still see optimistic local values.
  assert.equal(api.GM_getValue('k0'), 1);
  assert.equal(await api.GM.getValue('k31'), 32);

  writes.forEach((w, i) => f.privateReply({ ok: true, commitSeq: i + 1 }, w.post));
  await Promise.all(writes.map(w => w.promise));
  assert.equal(f.timers.size, 0);
});

test('many pending clipboard RPCs neither block 32 writes nor free write slots on reply', async () => {
  const f = capable(['GM.setValue', 'GM.setClipboard']);
  const api = f.context.apis[0];
  const clips = [];
  for (let i = 0; i < 40; i++) {
    clips.push({ promise: api.GM.setClipboard('text' + i, 'text'), post: f.posts.at(-1) });
  }
  assert.equal(clips.filter(c => c.post.operation === 'clipboard').length, 40);

  const writes = [];
  for (let i = 0; i < 32; i++) {
    writes.push({ promise: api.GM.setValue('k' + i, i), post: f.posts.at(-1) });
  }
  assert.equal(f.posts.filter(p => p.operation === 'set').length, 32);
  await assert.rejects(api.GM.setValue('overflow', 1), /GM storage unavailable or busy/);

  // Completing non-write replies must not corrupt the in-flight write count.
  clips.slice(0, 20).forEach(c => f.privateReply({ ok: true }, c.post));
  await Promise.all(clips.slice(0, 20).map(c => c.promise));
  await assert.rejects(api.GM.setValue('still-full', 1), /GM storage unavailable or busy/);

  // Completing one write frees exactly one write slot.
  f.privateReply({ ok: true, commitSeq: 1 }, writes[0].post);
  await writes[0].promise;
  const replacement = api.GM.setValue('replacement', 1);
  const replacementPost = f.posts.at(-1);
  assert.equal(replacementPost.operation, 'set');
  await assert.rejects(api.GM.setValue('overflow-again', 1), /GM storage unavailable or busy/);

  writes.slice(1).forEach((w, i) => f.privateReply({ ok: true, commitSeq: i + 2 }, w.post));
  f.privateReply({ ok: true, commitSeq: 34 }, replacementPost);
  clips.slice(20).forEach(c => f.privateReply({ ok: true }, c.post));
  await Promise.all(writes.slice(1).map(w => w.promise).concat([replacement], clips.map(c => c.promise)));
  assert.equal(f.timers.size, 0);
});

test('pagehide clears pending write budget and a resumed document starts at zero', async () => {
  const f = capable(['GM_setValue', 'GM_setClipboard']);
  const api = f.context.apis[0];
  const writes = [], clips = [];
  for (let i = 0; i < 32; i++) writes.push(api.GM.setValue('k' + i, i).catch(e => e.message));
  for (let i = 0; i < 5; i++) clips.push(api.GM.setClipboard('c' + i, 'text').catch(e => e.message));
  await assert.rejects(api.GM.setValue('overflow', 1), /GM storage unavailable or busy/);

  f.event('pagehide');
  assert.deepEqual(await Promise.all(writes), Array(32).fill('Document left'));
  assert.deepEqual(await Promise.all(clips), Array(5).fill('Document left'));
  assert.equal(f.timers.size, 0);

  f.event('pageshow', { persisted: true });
  const hello = f.posts.at(-1);
  assert.equal(hello.operation, 'hello');
  f.privateReply({ ok: true }, hello);

  const resumed = [];
  for (let i = 0; i < 32; i++) {
    resumed.push({ promise: api.GM.setValue('r' + i, i), post: f.posts.at(-1) });
  }
  assert.ok(resumed.every(w => w.post.operation === 'set'));
  await assert.rejects(api.GM.setValue('overflow-after-resume', 1), /GM storage unavailable or busy/);
  resumed.forEach((w, i) => f.privateReply({ ok: true, commitSeq: i + 1 }, w.post));
  await Promise.all(resumed.map(w => w.promise));
  assert.equal(f.timers.size, 0);
});

test('public bridge replies and timeouts release write slots through the shared pending cleanup', async () => {
  const f = fixture({ privateReplies: false });
  f.inject({ grants: ['GM_setValue', 'GM_setClipboard'], needsStorage: true });
  const api = f.context.apis[0];
  const first = [];
  for (let i = 0; i < 32; i++) {
    const promise = api.GM.setValue('k' + i, i);
    first.push({ promise, index: f.posts.length - 1 });
  }
  assert.equal(f.posts.filter(p => p.operation === 'set').length, 32);
  // One write settles via the public bridge reply path.
  f.reply(first[0].index, true);
  await first[0].promise;
  const extra = api.GM.setValue('extra', 1);
  const extraIndex = f.posts.length - 1;
  f.reply(extraIndex, true);
  await extra;
  // Remaining 31 writes time out; timeout removal must also decrement pendingWrites.
  const timedOut = first.slice(1).map(w => w.promise.catch(e => e.message));
  f.timersRun();
  assert.deepEqual(await Promise.all(timedOut), Array(31).fill('GM storage timeout'));

  const after = [];
  for (let i = 0; i < 32; i++) {
    after.push({ promise: api.GM.setValue('n' + i, i), index: f.posts.length - 1 });
  }
  await assert.rejects(api.GM.setValue('overflow', 1), /GM storage unavailable or busy/);
  after.forEach(w => f.reply(w.index, true));
  await Promise.all(after.map(w => w.promise));
  assert.equal(f.timers.size, 0);
});

test('a pagehide abort callback cannot post fresh work before the document resumes', async () => {
  const f = capable(['GM_xmlhttpRequest', 'GM_setValue']);
  const api = f.context.apis[0].GM;
  let late;
  const request = api.xmlHttpRequest({ url: '/api', onabort() { late = api.setValue('late', 1); } });
  await flush();
  f.event('pagehide');
  await assert.rejects(request, r => r.error === 'abort');
  await assert.rejects(late, /Document left/);
  await assert.rejects(api.xmlHttpRequest({ url: '/late' }), /Document left/);
  assert.throws(() => f.context.apis[0].GM_xmlhttpRequest({ url: '/late' }), /Document left/);
  assert.deepEqual(f.posts.map(p => p.operation), ['hello', 'http', 'leave']);
});

test('old WebView subframes retain storage through the public reply channel', async () => {
  const f = fixture({ privateReplies: true, frameReplies: false, frame: true });
  f.inject({ grants: ['GM_setValue'], needsStorage: true });
  const written = f.context.apis[0].GM.setValue('key', 1);
  assert.equal(f.posts.length, 1);
  assert.equal(f.posts[0].document, '');
  assert.equal(f.posts[0].operation, 'set');
  f.reply();
  await written;
});

test('public bridge replies surface the native rejection reason', async () => {
  const f = fixture({ privateReplies: false, frameReplies: false });
  f.inject({ grants: ['GM_setValue'], needsStorage: true });
  const api = f.context.apis[0];
  const pending = api.GM.setValue('key', 1);
  f.reply(0, false, { error: 'Too many pending writes' });
  await assert.rejects(pending, /Too many pending writes/);
  // Older replies without a reason keep the generic message.
  const fallback = api.GM.setValue('key', 2);
  f.reply(1, false);
  await assert.rejects(fallback, /GM storage write rejected/);
});



function permutationsOf(n) {
  const permute = list => list.length <= 1 ? [list] : list.flatMap((item, i) =>
    permute(list.slice(0, i).concat(list.slice(i + 1))).map(rest => [item, ...rest]));
  return permute(Array.from({ length: n }, (_, i) => i));
}

function seededOrders(n, count, seed = 0x9e3779b9) {
  let state = seed >>> 0;
  const rand = () => { state = (Math.imul(state, 1664525) + 1013904223) >>> 0; return state / 4294967296; };
  const orders = [];
  for (let k = 0; k < count; k++) {
    const order = Array.from({ length: n }, (_, i) => i);
    for (let i = n - 1; i > 0; i--) {
      const j = Math.floor(rand() * (i + 1));
      const tmp = order[i]; order[i] = order[j]; order[j] = tmp;
    }
    orders.push(order);
  }
  return orders;
}

const STORAGE_GRANTS = [
  'GM_getValue', 'GM_setValue', 'GM_deleteValue', 'GM_listValues', 'GM_getValues',
  'GM_setValues', 'GM_deleteValues', 'GM.getValue', 'GM.setValue', 'GM.deleteValue', 'GM.setValues', 'GM.deleteValues',
];

function runLocalOp(api, op) {
  switch (op.kind) {
    case 'set': return api.GM.setValue(op.key, op.value);
    case 'delete': return api.GM.deleteValue(op.key);
    case 'setMany': return api.GM.setValues(op.values);
    case 'deleteMany': return api.GM.deleteValues(op.keys);
    default: throw new Error('Unknown local op ' + op.kind);
  }
}

function entriesForOp(op) {
  if (op.kind === 'set') return [[op.key, op.value]];
  if (op.kind === 'delete') return [[op.key, undefined]];
  if (op.kind === 'setMany') return Object.keys(op.values).map(key => [key, op.values[key]]);
  return op.keys.map(key => [key, undefined]);
}

// Issues localOps in JS issue order, then applies commitPlan in native commit order against a
// simulated native store. Messages carry native commitSeq exactly as UserScriptServices/UserScriptRuntime
// deliver them: broadcasts for each touched key and (for local commits) an acknowledgement with the
// same commitSeq. Failed local writes mutate neither storage nor commitSeq and ack with ok=false.
function prepareInterleaving({ initial = { count: 2 }, privateChannel = true, localOps = [], commitPlan = [] }) {
  const f = fixture({ privateReplies: privateChannel });
  f.inject({ grants: STORAGE_GRANTS, needsStorage: true, values: JSON.stringify(initial) });
  const api = f.context.apis[0];
  const postIndexes = [], promises = [], expectedOutcomes = [];
  for (const op of localOps) {
    const before = f.posts.length;
    promises.push(runLocalOp(api, op).then(() => 'ok', () => 'rejected'));
    assert.equal(f.posts.length, before + 1, 'each local write posts one request');
    postIndexes.push(f.posts.length - 1);
  }
  const storage = { ...initial }, messages = [];
  let commitSeq = 0;
  for (const step of commitPlan) {
    const isLocal = typeof step.op === 'number';
    if (isLocal && step.ok === false) {
      expectedOutcomes[step.op] = 'rejected';
      messages.push({ payload: { ok: false }, postIndex: postIndexes[step.op], isValue: false });
      continue;
    }
    commitSeq++;
    const entries = isLocal ? entriesForOp(localOps[step.op]) : step.entries;
    for (const [key, value] of entries) {
      const hadOld = Object.prototype.hasOwnProperty.call(storage, key), old = storage[key];
      if (value === undefined) delete storage[key]; else storage[key] = value;
      if (privateChannel && (!isLocal || step.selfEvent !== false)) {
        const payload = { type: 'value', key, remote: !isLocal, commitSeq };
        if (hadOld) payload.old = old;
        if (value === undefined) payload.deleted = true; else payload.value = value;
        messages.push({ payload, postIndex: postIndexes[0], isValue: true });
      }
    }
    if (isLocal) {
      expectedOutcomes[step.op] = 'ok';
      messages.push({ payload: { ok: true, commitSeq }, postIndex: postIndexes[step.op], isValue: false });
    }
  }
  return { f, api, privateChannel, messages, storage, promises, expectedOutcomes, initial };
}

async function deliverOrder(h, order, flushEach = false) {
  for (const index of order) {
    const m = h.messages[index];
    if (m.isValue || h.privateChannel) h.f.privateReply(m.payload, h.f.posts[m.postIndex]);
    else h.f.reply(m.postIndex, m.payload.ok, m.payload.commitSeq ? { commitSeq: m.payload.commitSeq } : {});
    if (flushEach) await flush();
  }
  await flush();
  assert.deepEqual(await Promise.all(h.promises), h.expectedOutcomes, 'write promise outcomes');
  await flush();
}

function assertMatchesStorage(api, storage, label) {
  assert.deepEqual({ ...api.GM_getValues() }, storage, label);
  assert.deepEqual(Array.from(api.GM_listValues()).sort(), Object.keys(storage).sort(), label + ' keys');
}

async function verifyInterleaving(config, orders, flushEach = false) {
  for (const order of orders) {
    const h = prepareInterleaving(config);
    await deliverOrder(h, order, flushEach);
    assertMatchesStorage(h.api, h.storage, 'initial ' + JSON.stringify(config.initial) + ' order ' + order.join(','));
  }
}

test('the five reported GM ack/remote interleavings converge to native storage', async () => {
  const set9 = [{ kind: 'set', key: 'count', value: 9 }];
  // 1 & 2: local 9 commits first (commit 1), remote 50 commits second (commit 2): storage is 50.
  for (const selfEvent of [false, true]) {
    const base = { initial: { count: 2 }, localOps: set9,
      commitPlan: [{ op: 0, selfEvent }, { entries: [['count', 50]] }] };
    await verifyInterleaving(base, permutationsOf(selfEvent ? 3 : 2), true);
  }
  // Named scenario 2: remote 50 broadcast first, local write 9 success ack after.
  {
    const h = prepareInterleaving({ initial: { count: 2 }, localOps: set9,
      commitPlan: [{ op: 0, selfEvent: false }, { entries: [['count', 50]] }] });
    assert.equal(h.messages.length, 2);
    assert.equal(h.messages[1].payload.value, 50);
    await deliverOrder(h, [1, 0], true);
    assert.equal(h.api.GM_getValue('count'), 50);
  }

  // 3: local 9 commits first, remote delete commits second: storage has no count key.
  for (const selfEvent of [false, true]) {
    const base = { initial: { count: 2 }, localOps: set9,
      commitPlan: [{ op: 0, selfEvent }, { entries: [['count', undefined]] }] };
    await verifyInterleaving(base, permutationsOf(selfEvent ? 3 : 2), true);
  }

  // 4: remote 50 commits; local write 9 fails on native (no commit, failure ack without commitSeq).
  await verifyInterleaving({ initial: { count: 2 }, localOps: set9,
    commitPlan: [{ entries: [['count', 50]] }, { op: 0, ok: false }] }, [[1, 0], [0, 1]], true);

  // 5: local delete commits first, remote write 50 commits second: storage is 50.
  const del = [{ kind: 'delete', key: 'count' }];
  for (const selfEvent of [false, true]) {
    await verifyInterleaving({ initial: { count: 2 }, localOps: del,
      commitPlan: [{ op: 0, selfEvent }, { entries: [['count', 50]] }] },
    permutationsOf(selfEvent ? 3 : 2), true);
  }
});

test('unconfirmed local writes stay readable and old acks never roll back newer state', async () => {
  // Remote 50 commits at C1, local write 9 commits at C2, local write 10 still pending then fails.
  for (const selfEvent of [false, true]) {
    const h = prepareInterleaving({
      initial: { count: 2 },
      localOps: [{ kind: 'set', key: 'count', value: 9 }, { kind: 'set', key: 'count', value: 10 }],
      commitPlan: [{ entries: [['count', 50]] }, { op: 0, selfEvent }, { op: 1, ok: false }],
    });
    // Immediately after issuing both local writes, the newer optimistic value is readable.
    assert.equal(h.api.GM_getValue('count'), 10);
    // Deliver remote 50 broadcast, then write-9 ack (or value event + ack), leaving write 10 pending.
    const remoteIndex = h.messages.findIndex(m => m.isValue);
    await deliverOrderPartial(h, [remoteIndex], false);
    assert.equal(h.api.GM_getValue('count'), 10, 'pending write 10 still overlays remote 50');
    const otherIndices = h.messages.map((_, i) => i).filter(i => i !== remoteIndex);
    await deliverOrder(h, otherIndices, true);
    assert.equal(h.api.GM_getValue('count'), 9, 'failed write 10 falls back to newer committed write 9');
    assertMatchesStorage(h.api, h.storage);
  }

  // Local write 9 commits at C1, remote 50 commits at C2: late write-9 ack must not clobber 50,
  // while still-pending write 10 keeps its optimistic value until it fails back to 50.
  const h = prepareInterleaving({
    initial: { count: 2 },
    localOps: [{ kind: 'set', key: 'count', value: 9 }, { kind: 'set', key: 'count', value: 10 }],
    commitPlan: [{ op: 0, selfEvent: false }, { entries: [['count', 50]] }, { op: 1, ok: false }],
  });
  // messages: [ack9(C1), EV50(C2), ackFail10]
  await deliverOrderPartial(h, [1, 0], true);
  assert.equal(h.api.GM_getValue('count'), 10, 'old ack9 cannot overwrite 50 or newer pending write 10');
  await deliverOrder(h, [2], false);
  assert.equal(h.api.GM_getValue('count'), 50);

  // Originally absent key: pending write reads immediately, failure restores absence even after
  // a remote delete, and a failed local delete never resurrects a remotely written value.
  const absent = prepareInterleaving({
    initial: {},
    localOps: [{ kind: 'set', key: 'fresh', value: 9 }, { kind: 'set', key: 'kept', value: 5 }],
    commitPlan: [{ entries: [['kept', 40]] }, { entries: [['fresh', 3]] }, { entries: [['fresh', undefined]] },
      { op: 0, ok: false }, { op: 1, ok: false }],
  });
  assert.equal(absent.api.GM_getValue('fresh'), 9);
  assert.equal(absent.api.GM_getValue('kept'), 5);
  await deliverOrder(absent, absent.messages.map((_, i) => i).reverse(), true);
  assert.deepEqual(absent.api.GM_getValue('fresh', 'absent'), 'absent');
  assertMatchesStorage(absent.api, absent.storage);

  // A failed local delete after a remote write keeps the remote value.
  await verifyInterleaving({ initial: { count: 2 }, localOps: [{ kind: 'delete', key: 'count' }],
    commitPlan: [{ entries: [['count', 50]] }, { op: 0, ok: false }] }, [[1, 0], [0, 1]], true);
});

async function deliverOrderPartial(h, indices, flushEach = false) {
  for (const index of indices) {
    const m = h.messages[index];
    if (m.isValue || h.privateChannel) h.f.privateReply(m.payload, h.f.posts[m.postIndex]);
    else h.f.reply(m.postIndex, m.payload.ok, m.payload.commitSeq ? { commitSeq: m.payload.commitSeq } : {});
    if (flushEach) await flush();
  }
  await flush();
}

test('batch writes and deletes interleaved with remote commits converge in every delivery order', async () => {
  // Local setValues commits first, remote write touches only one of its keys afterwards.
  await verifyInterleaving({
    initial: { x: 1, y: 2, z: 3 },
    localOps: [{ kind: 'setMany', values: { x: 9, y: 8 } }],
    commitPlan: [{ op: 0 }, { entries: [['x', 50]] }],
  }, permutationsOf(4), true);

  // Remote write first, local batch commits second (storage takes the batch values).
  await verifyInterleaving({
    initial: { x: 1, y: 2, z: 3 },
    localOps: [{ kind: 'setMany', values: { x: 9, y: 8 } }],
    commitPlan: [{ entries: [['x', 50]] }, { op: 0 }],
  }, permutationsOf(4), true);

  // Batch delete vs remote write on the same key, in both native commit orders.
  for (const commitPlan of [
    [{ op: 0 }, { entries: [['x', 50]] }],
    [{ entries: [['x', 50]] }, { op: 0 }],
  ]) {
    await verifyInterleaving({ initial: { x: 1, y: 2 },
      localOps: [{ kind: 'deleteMany', keys: ['x'] }], commitPlan }, permutationsOf(3), true);
  }

  // Rejected batch rolls back all its keys without overwriting a remote write to one of them.
  await verifyInterleaving({ initial: { x: 1, y: 2 },
    localOps: [{ kind: 'setMany', values: { x: 9, y: 8 } }],
    commitPlan: [{ entries: [['x', 50]] }, { op: 0, ok: false }] },
  permutationsOf(2), true);

  // Legacy GM_setValues wrapper on the private channel settles via its commitSeq ack too.
  const f = fixture({ privateReplies: true });
  f.inject({ grants: STORAGE_GRANTS, needsStorage: true, values: '{"x":1,"y":2}' });
  const api = f.context.apis[0];
  api.GM_setValues({ x: 9, y: 8 });
  assert.deepEqual({ ...api.GM_getValues() }, { x: 9, y: 8 });
  f.privateReply({ type: 'value', key: 'x', old: 1, value: 50, remote: true, commitSeq: 12 });
  f.privateReply({ ok: true, commitSeq: 11 }, f.posts.find(post => post.operation === 'setMany'));
  await flush();
  assert.deepEqual({ ...api.GM_getValues() }, { x: 50, y: 8 });
});

test('two consecutive local writes interleaved with three remote commits converge', async () => {
  const localOps = [
    { kind: 'set', key: 'count', value: 9 },
    { kind: 'set', key: 'count', value: 12 },
  ];
  const r1 = { entries: [['count', 50]] }, r2 = { entries: [['count', undefined]] }, r3 = { entries: [['count', 70]] };
  const schedules = [
    [{ op: 0 }, r1, { op: 1 }, r2, r3],
    // Crossed native mutex acquisition: local op 1 commits before local op 0.
    [{ op: 1 }, r1, { op: 0 }, r2, r3],
    [r1, r2, r3, { op: 0 }, { op: 1 }],
    [r1, { op: 0 }, r3, { op: 1 }, r2],
    [{ op: 0 }, r1, r2, r3, { op: 1 }],
  ];
  for (const commitPlan of schedules) {
    // Without self broadcasts there are 5 messages -> exhaustive 120 permutations.
    await verifyInterleaving({ initial: { count: 2, keep: 1 }, localOps,
      commitPlan: commitPlan.map(step => step.op !== undefined ? { ...step, selfEvent: false } : step) },
    permutationsOf(5), false);
    // With self broadcasts there are 7 messages -> seeded random plus adversarial orders.
    const h = prepareInterleaving({ initial: { count: 2, keep: 1 }, localOps, commitPlan });
    const n = h.messages.length;
    const ackIndices = h.messages.map((m, i) => m.isValue ? -1 : i).filter(i => i >= 0);
    const evtIndices = h.messages.map((m, i) => m.isValue ? i : -1).filter(i => i >= 0);
    const adversarial = [
      Array.from({ length: n }, (_, i) => i),
      Array.from({ length: n }, (_, i) => n - 1 - i),
      ackIndices.concat(evtIndices),
      ackIndices.slice().reverse().concat(evtIndices.slice().reverse()),
      evtIndices.slice().reverse().concat(ackIndices),
    ];
    await verifyInterleaving({ initial: { count: 2, keep: 1 }, localOps, commitPlan },
      adversarial.concat(seededOrders(n, 120)), true);
  }
});

test('legacy non-private reply path honours commitSeq for out-of-order and crossed commits', async () => {
  // Legacy channel receives no broadcasts; local acks still carry commitSeq and resolve in storage order.
  await verifyInterleaving({
    privateChannel: false, initial: { count: 2 },
    localOps: [{ kind: 'set', key: 'count', value: 9 }, { kind: 'set', key: 'count', value: 10 }],
    commitPlan: [{ op: 0 }, { op: 1 }],
  }, permutationsOf(2), true);

  // Native commits crossed relative to JS issue order: storage ends at local op0's value 9,
  // and the late op0 ack has a newer commitSeq than op1's earlier ack despite smaller local sequence.
  await verifyInterleaving({
    privateChannel: false, initial: { count: 2 },
    localOps: [{ kind: 'set', key: 'count', value: 9 }, { kind: 'set', key: 'count', value: 10 }],
    commitPlan: [{ op: 1 }, { op: 0 }],
  }, permutationsOf(2), true);

  // Failed legacy acks drop only their own journal entry and never overwrite a confirmed newer write.
  await verifyInterleaving({
    privateChannel: false, initial: { count: 2 },
    localOps: [{ kind: 'set', key: 'count', value: 9 }, { kind: 'delete', key: 'count' }],
    commitPlan: [{ op: 0 }, { op: 1, ok: false }],
  }, permutationsOf(2), true);
});

test('v1.2 matching supports @match ports, .tld magic TLD, and safe regex @include/@exclude', () => {
  const portMatch = fixture({ url: 'http://localhost:8080/app/index' });
  portMatch.inject({ matches: ['http://localhost:8080/app*'] });
  assert.equal(portMatch.context.apis.length, 1);

  const wrongPort = fixture({ url: 'http://localhost:9090/app/index' });
  wrongPort.inject({ matches: ['http://localhost:8080/app*'] });
  assert.equal(wrongPort.context.apis.length, 0);

  const tldJp = fixture({ url: 'https://www.google.co.jp/search?q=1' });
  tldJp.inject({ matches: [], includes: ['https://www.google.tld/search*'] });
  assert.equal(tldJp.context.apis.length, 1);

  const tldSpoof = fixture({ url: 'https://www.google.com.evil.net/search?q=1' });
  tldSpoof.inject({ matches: [], includes: ['https://www.google.tld/search*'] });
  assert.equal(tldSpoof.context.apis.length, 0);

  const tldPathSpoof = fixture({ url: 'https://evil.com/x/.google.com/' });
  tldPathSpoof.inject({ matches: [], includes: ['https://*.google.tld/*'] });
  assert.equal(tldPathSpoof.context.apis.length, 0);

  const tldLiteralPath = fixture({ url: 'https://example.com/file.tld' });
  tldLiteralPath.inject({ matches: [], includes: ['https://example.com/file.tld'] });
  assert.equal(tldLiteralPath.context.apis.length, 1);

  const tldTrailingDot = fixture({ url: 'https://www.google.com./search?q=1' });
  tldTrailingDot.inject({ matches: [], includes: ['https://www.google.tld/search*'] });
  assert.equal(tldTrailingDot.context.apis.length, 1);

  const regexHit = fixture({ url: 'https://m.example.com/ARTICLE/99' });
  regexHit.inject({ matches: [], includes: ['/^https?:\\/\\/(?:www\\.|m\\.)?example\\.com\\/article\\/[0-9]+/i'] });
  assert.equal(regexHit.context.apis.length, 1);

  const regexExcluded = fixture({ url: 'https://m.example.com/ARTICLE/99?secret=7' });
  regexExcluded.inject({
    matches: [],
    includes: ['/^https?:\\/\\/(?:www\\.|m\\.)?example\\.com\\/article\\/[0-9]+/i'],
    excludes: ['/secret=[0-9]+/'],
  });
  assert.equal(regexExcluded.context.apis.length, 0);
});

test('document-body executes once as soon as document.body appears', () => {
  const f = fixture({ ready: 'loading' });
  f.document.body = null;
  f.inject({ runAt: 'document-body' });
  assert.equal(f.context.apis.length, 0);
  f.document.body = {};
  f.observers[0].callback();
  assert.equal(f.context.apis.length, 1);
  // Later DOMContentLoaded must not run the script a second time.
  f.domReady();
  assert.equal(f.context.apis.length, 1);
});

test('window.onurlchange dispatches SPA pushState/replaceState/popstate/hashchange events', () => {
  const f = fixture();
  const dispatched = [];
  f.context.CustomEvent = class { constructor(type, init) { this.type = type; this.detail = init?.detail; } };
  f.context.dispatchEvent = (evt) => { dispatched.push(evt); };
  f.context.History = function History() {};
  f.context.History.prototype.pushState = function (_s, _t, next) { f.context.location = new URL(next, f.context.location); };
  f.context.History.prototype.replaceState = function (_s, _t, next) { f.context.location = new URL(next, f.context.location); };
  f.context.history = new f.context.History();
  f.inject({ grants: ['window.onurlchange'] });
  assert.equal(f.context.window.onurlchange, null);
  const direct = [];
  f.context.window.onurlchange = (info) => direct.push(info.url);
  f.context.history.pushState({}, '', '/spa/1');
  f.context.History.prototype.replaceState.call(f.context.history, {}, '', '/spa/2');
  f.context.location = new URL('https://www.example.com/spa/2#sec');
  f.event('hashchange');
  assert.deepEqual(direct, [
    'https://www.example.com/spa/1',
    'https://www.example.com/spa/2',
    'https://www.example.com/spa/2#sec',
  ]);
  assert.deepEqual(dispatched.map(e => e.url), direct);
});

test('window.close and window.focus stay isolated on privileged proxy without mutating page window', () => {
  const f = capable(['window.close', 'window.focus']);
  // Mirror Chromium's [LegacyUnforgeable] non-configurable window/top & non-configurable arrow fn.
  vm.runInContext(
    'Object.defineProperty(window, "window", { value: window, writable: false, configurable: false });' +
    'Object.defineProperty(window, "top", { value: top, writable: false, configurable: false });' +
    'Object.defineProperty(window, "fixedArrow", { value: () => 42, writable: false, configurable: false });',
    f.context,
  );
  const pageCloseCalled = [];
  f.context.close = () => pageCloseCalled.push(true);
  const api = f.context.apis[0];
  assert.ok(api.__window);
  assert.equal(
    vm.runInContext(
      'const w = apis[0].__window; w === w.window && w === w.self && w === w.top && w.fixedArrow() === 42',
      f.context,
    ),
    true,
  );
  api.__window.close();
  api.__window.focus();
  assert.equal(pageCloseCalled.length, 0);
  assert.equal(f.posts.some(p => p.operation === 'windowClose'), true);
  assert.equal(f.posts.some(p => p.operation === 'windowFocus'), true);
  // Prototype preservation and non-configurable Object.defineProperty must obey Proxy invariants.
  assert.equal(
    vm.runInContext(
      'Object.getPrototypeOf(apis[0].__window) === Object.getPrototypeOf(window) && (apis[0].__window instanceof Object)',
      f.context,
    ),
    true,
  );
  Object.defineProperty(api.__window, 'lockedProp', { value: 42, configurable: false });
  assert.equal(api.__window.lockedProp, 42);
  assert.equal(Object.getOwnPropertyDescriptor(api.__window, 'lockedProp').configurable, false);
  Object.defineProperty(api.__window, 'mutLockedProp', { value: 1, writable: true, configurable: false });
  api.__window.mutLockedProp = 2;
  assert.equal(api.__window.mutLockedProp, 2);
  // Partial freeze on an existing non-configurable writable property, non-configurable arrow fn,
  // non-configurable close override, and external freeze on real window must all obey Proxy invariants.
  Object.defineProperty(api.__window, 'mutLockedProp', { writable: false });
  assert.equal(Object.getOwnPropertyDescriptor(api.__window, 'mutLockedProp').writable, false);
  Object.defineProperty(api.__window, 'proxyArrow', { value: () => 99, writable: false, configurable: false });
  assert.equal(api.__window.proxyArrow(), 99);
  Object.defineProperty(api.__window, 'extFreeze', { value: 7, writable: true, configurable: false });
  Object.defineProperty(f.context, 'extFreeze', { writable: false });
  assert.equal(Object.getOwnPropertyDescriptor(api.__window, 'extFreeze').writable, false);
  // Page's own window.close remains untouched.
  f.context.close();
  assert.equal(pageCloseCalled.length, 1);
});

test('GM_openInTab over private bridge honors options and close handle', async () => {
  const f = fixture({ privateReplies: true });
  f.inject({ grants: ['GM_openInTab'] });
  const api = f.context.apis[0];
  let closedEvents = 0;
  const handle = api.GM_openInTab('/child', { active: false, insert: true });
  handle.onclose = () => { closedEvents++; };
  const openReq = f.posts.find(p => p.operation === 'openTab');
  assert.ok(openReq);
  assert.equal(openReq.value.url, 'https://www.example.com/child');
  assert.equal(openReq.value.active, false);
  // Close before tabId reply arrives; closed flips only once native confirms closeOpenedTab.
  handle.close();
  assert.equal(handle.closed, false);
  assert.equal(closedEvents, 0);
  f.privateReply({ ok: true, tabId: 'tab-42' }, openReq);
  await flush();
  const closeReq = f.posts.find(p => p.operation === 'closeOpenedTab');
  assert.ok(closeReq);
  assert.equal(closeReq.key, 'tab-42');
  f.privateReply({ ok: true }, closeReq);
  await flush();
  assert.equal(handle.closed, true);
  assert.equal(closedEvents, 1);
});

test('GM_openInTab reconciles live handles when a cached document returns', async () => {
  const f = fixture({ privateReplies: true });
  f.inject({ grants: ['GM_openInTab'] });
  const api = f.context.apis[0];
  const kept = api.GM_openInTab('/kept');
  assert.deepEqual(f.posts.at(-1).value, { url: 'https://www.example.com/kept', active: true, insert: true });
  f.privateReply({ ok: true, tabId: 'kept' });
  const gone = api.GM_openInTab('/gone', true);
  assert.equal(f.posts.at(-1).value.active, false);
  f.privateReply({ ok: true, tabId: 'gone' });
  await flush();
  let closes = 0;
  gone.onclose = () => { closes++; };
  f.event('pagehide', { persisted: true });
  assert.equal(f.posts.at(-1).value.persisted, true);
  f.event('pageshow', { persisted: true });
  assert.equal(f.posts.at(-1).key, 'resume');
  f.privateReply({ type: 'snapshot', values: {}, openedTabs: ['kept'] });
  f.privateReply({ type: 'tabClosed', tabId: 'gone' });
  assert.equal(closes, 1);
  assert.equal(gone.closed, true);
  assert.equal(kept.closed, false);
  kept.close();
  assert.equal(f.posts.at(-1).key, 'kept');
});

test('GM_openInTab reports tabs closed by the browser and makes close idempotent', async () => {
  const f = fixture({ privateReplies: true });
  f.inject({ grants: ['GM_openInTab'] });
  const handle = f.context.apis[0].GM_openInTab('/child', { active: false });
  const openReq = f.posts.find(p => p.operation === 'openTab');
  f.privateReply({ ok: true, tabId: 'closed-externally' }, openReq);
  await flush();
  let closedEvents = 0;
  handle.onclose = () => { closedEvents++; };
  f.privateReply({ type: 'tabClosed', tabId: 'closed-externally' }, openReq);
  assert.equal(handle.closed, true);
  assert.equal(closedEvents, 1);
  handle.close();
  await flush();
  assert.equal(closedEvents, 1);
  assert.equal(f.posts.some(p => p.operation === 'closeOpenedTab'), false);
});

test('GM_download and GM_notification dispatch callbacks over private replies', async () => {
  const f = capable(['GM_download', 'GM_notification']);
  const api = f.context.apis[0];
  let loaded = false, errored = '';
  api.GM_download({
    url: 'https://cdn.example.com/file.pdf',
    name: 'report.pdf',
    headers: { Referer: 'https://www.example.com/page' },
    onload: () => { loaded = true; },
    onerror: (e) => { errored = e.error; },
  });
  const dlReq = f.posts.find(p => p.operation === 'download');
  assert.ok(dlReq);
  assert.equal(dlReq.value.name, 'report.pdf');
  assert.equal(dlReq.value.referer, 'https://www.example.com/page');
  f.privateReply({ ok: true }, dlReq);
  await flush();
  assert.equal(loaded, true);
  assert.equal(errored, '');

  let clicked = false, doneClicked = null;
  api.GM_notification({
    title: 'Pure',
    text: 'Done',
    onclick: () => { clicked = true; },
    ondone: (byClick) => { doneClicked = byClick; },
  });
  const notifyReq = f.posts.find(p => p.operation === 'notify');
  assert.ok(notifyReq);
  assert.equal(notifyReq.value.hasOnClick, true);
  f.privateReply({ ok: true }, notifyReq);
  f.privateReply({ type: 'notifyClick', notifyId: notifyReq.key }, notifyReq);
  f.privateReply({ type: 'notifyDone', notifyId: notifyReq.key, clicked: true }, notifyReq);
  assert.equal(clicked, true);
  assert.equal(doneClicked, true);

  // Duplicate notification rejected after notifyDone must not fire ondone twice.
  let dupDoneCount = 0;
  api.GM_notification({ title: 'Pure', text: 'Dup', ondone: () => { dupDoneCount++; } });
  const dupReq = f.posts.filter(p => p.operation === 'notify')[1];
  f.privateReply({ type: 'notifyDone', notifyId: dupReq.key, clicked: false }, dupReq);
  f.privateReply({ ok: false, error: 'Notifications unavailable' }, dupReq);
  await flush();
  assert.equal(dupDoneCount, 1);
});

test('regex @include and @exclude handle oversized URLs fail-safe and fail-closed respectively', () => {
  const longUrl = 'https://www.example.com/page?' + 'a'.repeat(4200);
  // Regex @include on >4096 char URL does not match (fail-safe against ReDoS).
  const f1 = fixture({ url: longUrl });
  f1.inject({ matches: [], includes: ['/example\\.com\\/page/'] });
  assert.equal(f1.context.apis.length, 0);

  // Regex @exclude on >4096 char URL MUST fail closed even when @match matched.
  const f2 = fixture({ url: longUrl });
  f2.inject({ matches: ['https://www.example.com/*'], excludes: ['/secret/'] });
  assert.equal(f2.context.apis.length, 0);

  // Normal-length URL still evaluates regex @exclude accurately.
  const f3 = fixture({ url: 'https://www.example.com/public' });
  f3.inject({ matches: ['https://www.example.com/*'], excludes: ['/secret/'] });
  assert.equal(f3.context.apis.length, 1);
});

test('window.onurlchange survives clobbered Function.prototype.apply and ignores foreign history receiver', () => {
  const f = fixture({ url: 'https://www.example.com/start' });
  const events = [];
  f.context.History = function History() {};
  f.context.History.prototype.pushState = function (_s, _t, url) {
    if (this === f.context.history) f.context.location.href = 'https://www.example.com' + url;
  };
  f.context.History.prototype.replaceState = function (_s, _t, url) {
    if (this === f.context.history) f.context.location.href = 'https://www.example.com' + url;
  };
  f.context.history = Object.create(f.context.History.prototype);
  f.inject({ grants: ['window.onurlchange'] });
  f.context.onurlchange = (e) => events.push(e.url);
  vm.runInContext('Function.prototype.apply = function () { throw new Error("clobbered"); };', f.context);
  // Foreign receiver on History.prototype must not fire window.onurlchange.
  f.context.History.prototype.pushState.call({}, null, '', '/ignored');
  assert.deepEqual(events, []);
  // Real window.history fires normally despite clobbered Function.prototype.apply.
  f.context.history.pushState(null, '', '/next');
  assert.deepEqual(events, ['https://www.example.com/next']);
});
