(function pureUserScript(config, run) {
  'use strict';
  var MAX_VALUE_KEY_CHARS = 256;
  if (!/^https?:$/.test(location.protocol)) return;
  if (config.noframes && window.top !== window) return;
  config.privateReplies = !!config.privateReplies && (!!config.frameReplies || window.top === window);
  if (config.needsPrivateReplies && !config.privateReplies) return;
  function glob(pattern, value) {
    var p = 0, v = 0, star = -1, mark = 0;
    while (v < value.length) {
      if (p < pattern.length && pattern[p] === '*') { star = p++; mark = v; }
      else if (p < pattern.length && pattern[p] === value[v]) { p++; v++; }
      else if (star >= 0) { p = star + 1; v = ++mark; }
      else return false;
    }
    while (p < pattern.length && pattern[p] === '*') p++;
    return p === pattern.length;
  }
  function match(pattern) {
    if (pattern === '<all_urls>') return true;
    var parts = /^(\*|https?):\/\/(\*|\*\.[a-zA-Z0-9.-]+|[a-zA-Z0-9.-]+|\[[0-9a-fA-F:]+\])(\/.*)$/.exec(pattern);
    if (!parts) return false;
    if (parts[1] !== '*' && parts[1] + ':' !== location.protocol) return false;
    var host = parts[2].toLowerCase(), actual = location.hostname.toLowerCase();
    if (host !== '*' && host !== actual &&
        !(host.startsWith('*.') && (actual === host.slice(2) || actual.endsWith(host.slice(1))))) return false;
    return glob(parts[3], location.pathname + location.search);
  }
  if (!(config.matches.some(match) || config.includes.some(function (p) { return glob(p, location.href); })) ||
      config.excludes.some(function (p) { return glob(p, location.href); }) || config.excludeMatches.some(match)) return;
  var marker = '__pureUserScriptDone_' + config.id;
  if (window[marker]) return;
  var bridge = config.bridge ? window[config.bridge] : null;
  if (config.needsStorage && !bridge) return;
  Object.defineProperty(window, marker, { value: true, configurable: false });

  // Capture the transport and JSON helpers before page scripts can replace their globals.
  var encode = JSON.stringify.bind(JSON), decode = JSON.parse.bind(JSON);
  var post = bridge ? bridge.postMessage.bind(bridge) : null;
  var own = Function.call.bind(Object.prototype.hasOwnProperty);
  var create = Object.create.bind(Object);
  // These helpers receive private GM values after page code has started running.
  var defineProperty = Object.defineProperty.bind(Object), keys = Object.keys.bind(Object);
  var isArray = Array.isArray.bind(Array);
  var NativeSet = Set, setHas = Function.call.bind(Set.prototype.has);
  var setAdd = Function.call.bind(Set.prototype.add), setDelete = Function.call.bind(Set.prototype.delete);
  var NativePromise = Promise, resolve = Promise.resolve.bind(Promise), reject = Promise.reject.bind(Promise);
  var then = Function.call.bind(Promise.prototype.then);
  var mapGet = Function.call.bind(Map.prototype.get), mapSet = Function.call.bind(Map.prototype.set);
  var mapDelete = Function.call.bind(Map.prototype.delete);
  var mapSize = Function.call.bind(Object.getOwnPropertyDescriptor(Map.prototype, 'size').get);
  var schedule = setTimeout.bind(window), cancelTimer = clearTimeout.bind(window);
  var documentId = '', documentLeft = false;
  if (config.privateReplies) {
    var random = new Uint8Array(16); crypto.getRandomValues(random);
    for (var ri = 0; ri < random.length; ri++) documentId += random[ri].toString(16).padStart(2, '0');
  }
  var values = decode(config.values), confirmed = create(null), confirmedSeq = create(null), confirmedCommit = create(null);
  var initialKeys = keys(values);
  for (var ik = 0; ik < initialKeys.length; ik++) confirmed[initialKeys[ik]] = values[initialKeys[ik]];
  var journals = new Map(), writeSerial = 0, pending = new Map(), pendingWrites = 0, serial = 0;
  var warn = console.warn.bind(console), log = console.log.bind(console);
  // Mirrors UserScriptRuntime.WRITE_OPERATIONS; only storage writes share the native write budget.
  var isStorageWrite = function (operation) {
    return operation === 'set' || operation === 'delete' || operation === 'setMany' || operation === 'deleteMany';
  };
  // Single removal path for `pending` so `pendingWrites` never drifts from in-flight write entries.
  var dropPending = function (requestId) {
    var task = mapGet(pending, requestId);
    if (!task) return undefined;
    mapDelete(pending, requestId);
    if (task.write) pendingWrites--;
    return task;
  };
  var send = function (operation, key, value) {
    if (documentLeft) return reject(new Error('Document left'));
    var write = isStorageWrite(operation);
    if (!post || (write && pendingWrites >= 32)) return reject(new Error('GM storage unavailable or busy'));
    return new NativePromise(function (resolve, reject) {
      var requestId = ++serial;
      var timer = schedule(function () {
        dropPending(requestId);
        reject(new Error('GM storage timeout'));
      }, 15000);
      mapSet(pending, requestId, { resolve: resolve, reject: reject, timer: timer, write: write });
      if (write) pendingWrites++;
      try {
        // The request is built without a prototype. `JSON.stringify` asks any object for
        // `toJSON` before serialising it, so a `toJSON` the page installs on
        // `Object.prototype` would be handed the whole request — credential included — even
        // though the reply no longer carries it. A null prototype has nothing to look up, so
        // the hook never runs and the token stays in this closure.
        var message = create(null);
        message.id = config.id;
        message.token = config.token;
        message.requestId = requestId;
        message.document = documentId;
        message.operation = operation;
        message.key = key;
        message.value = bare(value);
        message.url = location.href;
        post(encode(message));
      } catch (error) {
        cancelTimer(timer); dropPending(requestId); reject(error);
      }
    });
  };
  if (bridge) bridge.addEventListener('message', function (event) {
    if (config.privateReplies) return;
    var data;
    try { data = decode(event.data); } catch (_) { return; }
    if (data.id !== config.id) return;
    var task = dropPending(data.requestId);
    if (!task) return;
    cancelTimer(task.timer);
    if (data.ok) task.resolve(data.commitSeq); else task.reject(new Error(data.error || 'GM storage write rejected'));
  });
  // `@grant` is written both ways in the wild; both sides normalise to the underscore form so the
  // answer never depends on which spelling the script declared. Kept in step with
  // UserScriptMetadata.canonicalGrant.
  function canonicalGrant(api) {
    var underscore = String(api).replace(/GM\./g, 'GM_').replace(/GM-/g, 'GM_');
    if (underscore === 'GM_getResourceUrl' || underscore === 'GM_getResourceURL') return 'GM_getResourceURL';
    if (underscore === 'GM_xmlHttpRequest') return 'GM_xmlhttpRequest';
    return underscore;
  }
  function allowed(name) {
    var wanted = canonicalGrant(name);
    for (var i = 0; i < config.grants.length; i++) {
      if (canonicalGrant(config.grants[i]) === wanted) return true;
    }
    return false;
  }
  // A copy with no prototype anywhere in its graph. `JSON.stringify` asks every object it walks
  // for `toJSON`, and the page shares this realm, so a hook it installed on `Object.prototype`
  // would otherwise be handed script-private storage values as `this` — the same reason the
  // request object itself is built without a prototype.
  function bare(value, ancestors) {
    if (value === null || typeof value !== 'object') return value;
    ancestors = ancestors || new NativeSet();
    if (setHas(ancestors, value)) throw new TypeError('Circular GM value');
    setAdd(ancestors, value);
    if (isArray(value)) {
      var list = [];
      // Own indices bypass inherited setters; null-prototype descriptors also keep the
      // native defineProperty call from exposing their values to inherited get/set hooks.
      for (var i = 0; i < value.length; i++) defineProperty(list, i, {
        __proto__: null,
        value: bare(value[i], ancestors), writable: true, enumerable: true, configurable: true
      });
      // An array cannot lose its prototype and stay an array, so it gets an own, non-enumerable
      // `toJSON` instead: `JSON.stringify` only calls the property when it is a function, and an
      // own one shadows whatever the page put on Array.prototype or Object.prototype.
      defineProperty(list, 'toJSON', { __proto__: null, value: undefined });
      setDelete(ancestors, value);
      return list;
    }
    var copy = create(null);
    for (var key in value) if (own(value, key)) copy[key] = bare(value[key], ancestors);
    setDelete(ancestors, value);
    return copy;
  }
  /** The form this runtime keeps and sends: serialised through a hook-free graph. */
  function stored(value) {
    return value === undefined ? undefined : bare(decode(encode(bare(value))));
  }
  /** The form the script receives: an ordinary JSON value, so its own methods keep working. */
  function expose(value) {
    return value === undefined ? undefined : decode(encode(bare(value)));
  }
  function getValue(key, fallback) {
    key = String(key);
    return own(values, key) ? expose(values[key]) : fallback;
  }
  function resolveData(value) {
    // Promise resolution reads `then`; a page-installed prototype getter must not see GM data.
    if (value !== null && typeof value === 'object' && !own(value, 'then')) {
      defineProperty(value, 'then', { __proto__: null, value: undefined, writable: true, configurable: true });
    }
    return resolve(value);
  }
  // Each unconfirmed write contributes a journal entry per touched key on top of `confirmed`,
  // the latest value native storage committed. `confirmedCommit` is that commit's native sequence:
  // broadcasts and write acks carry the same sequence, so a late acknowledgement or event from an
  // older commit never overwrites state from a newer commit. Local `confirmedSeq` only masks older
  // still-pending local journal entries and never suppresses an unconfirmed local write.
  function applyJournal(key) {
    var next = own(confirmed, key) ? confirmed[key] : undefined;
    var since = confirmedSeq[key] || 0, journal = mapGet(journals, key);
    if (journal) eachMap(journal, function (value, seq) { if (seq > since) next = value; });
    if (next === undefined) delete values[key];
    else defineProperty(values, key, { __proto__: null, value: next, writable: true, enumerable: true, configurable: true });
  }
  function settleJournal(changes, sequence, ok, commitSeq) {
    eachMap(changes, function (next, key) {
      var journal = mapGet(journals, key);
      if (journal) {
        mapDelete(journal, sequence);
        if (!mapSize(journal)) mapDelete(journals, key);
      }
      if (ok) {
        var hasCommit = typeof commitSeq === 'number' && commitSeq > 0;
        if (hasCommit) {
          if (sequence > (confirmedSeq[key] || 0)) confirmedSeq[key] = sequence;
          if (commitSeq >= (confirmedCommit[key] || 0)) {
            confirmedCommit[key] = commitSeq;
            if (next === undefined) delete confirmed[key];
            else confirmed[key] = next;
          }
        } else if (sequence >= (confirmedSeq[key] || 0)) {
          confirmedSeq[key] = sequence;
          if (next === undefined) delete confirmed[key];
          else confirmed[key] = next;
        }
      }
      applyJournal(key);
    });
  }
  function trackWrite(changes, operation, key, value) {
    var sequence = ++writeSerial;
    eachMap(changes, function (next, name) {
      var journal = mapGet(journals, name);
      if (!journal) { journal = new Map(); mapSet(journals, name, journal); }
      mapSet(journal, sequence, next);
      applyJournal(name);
    });
    return then(send(operation, key, value), function (commitSeq) {
      settleJournal(changes, sequence, true, commitSeq);
    }, function (error) {
      settleJournal(changes, sequence, false);
      throw error;
    });
  }
  function setValue(key, value) {
    try {
      key = String(key);
      if (key.length > MAX_VALUE_KEY_CHARS || value === undefined) throw new Error('Invalid GM value');
      value = stored(value);
    } catch (error) { return reject(error); }
    var changes = new Map();
    mapSet(changes, key, value);
    return trackWrite(changes, 'set', key, value);
  }
  function deleteValue(key) {
    key = String(key);
    var changes = new Map();
    mapSet(changes, key, undefined);
    return trackWrite(changes, 'delete', key, null);
  }
  function addStyle(css) {
    var style = document.createElement('style');
    style.textContent = String(css);
    function attach() {
      var root = document.head || document.documentElement;
      if (!root) return false;
      root.appendChild(style);
      return true;
    }
    if (!attach()) {
      var observer = new MutationObserver(function () { if (attach()) observer.disconnect(); });
      observer.observe(document, { childList: true, subtree: true });
    }
    return style;
  }
  var listeners = new Map(), listenerSerial = 0, commands = new Map(), commandSerial = 0;
  var requests = new Map();
  var NativeBlob = window.Blob, NativeResponse = window.Response, NativeURL = window.URL;
  var responseBuffer = NativeResponse ? Function.call.bind(NativeResponse.prototype.arrayBuffer) : null;
  var responseHeaders = NativeResponse ? Function.call.bind(Object.getOwnPropertyDescriptor(NativeResponse.prototype, 'headers').get) : null;
  var headerGet = window.Headers ? Function.call.bind(Headers.prototype.get) : null;
  var fromCharCode = String.fromCharCode.bind(String);
  var NativeMouseEvent = window.MouseEvent;
  var NativeBytes = window.Uint8Array, NativeDecoder = window.TextDecoder, NativeDOMParser = window.DOMParser;
  var bytePrototype = NativeBytes ? Object.getPrototypeOf(NativeBytes.prototype) : null;
  var byteLength = bytePrototype ? Function.call.bind(Object.getOwnPropertyDescriptor(bytePrototype, 'length').get) : null;
  var byteBuffer = bytePrototype ? Function.call.bind(Object.getOwnPropertyDescriptor(bytePrototype, 'buffer').get) : null;
  var charCodeAt = Function.call.bind(String.prototype.charCodeAt);
  var decodeBytes = window.atob ? window.atob.bind(window) : null;
  var encodeBytes = window.btoa ? window.btoa.bind(window) : null;
  var byteSet = NativeBytes ? Function.call.bind(NativeBytes.prototype.set) : null;
  var textDecode = NativeDecoder ? Function.call.bind(NativeDecoder.prototype.decode) : null;
  var parseDocument = NativeDOMParser ? Function.call.bind(NativeDOMParser.prototype.parseFromString) : null;
  var eachMap = Function.call.bind(Map.prototype.forEach);
  function notifyValue(data) {
    var hasCommit = typeof data.commitSeq === 'number' && data.commitSeq > 0;
    if (!hasCommit || data.commitSeq >= (confirmedCommit[data.key] || 0)) {
      if (hasCommit) confirmedCommit[data.key] = data.commitSeq;
      if (data.deleted) delete confirmed[data.key];
      else confirmed[data.key] = stored(data.value);
    }
    applyJournal(data.key);
    eachMap(listeners, function(listener) {
      if (listener.key !== data.key) return;
      try { listener.callback(data.key, expose(data.old), expose(data.value), data.remote); }
      catch (error) { warn(error); }
    });
  }
  function sendEvent(operation, key, value, requestId) {
    if (!post || !config.privateReplies) throw new Error('Update Android System WebView to use this GM API');
    var message = create(null);
    message.id = config.id; message.token = config.token; message.document = documentId;
    message.operation = operation; message.key = key; message.value = bare(value);
    message.requestId = requestId; message.url = location.href;
    post(encode(message));
  }
  function callback(task, name, response) {
    if (typeof task.details[name] === 'function') {
      try { task.details[name](response); } catch (error) { warn(error); }
    }
  }
  function httpEvent(data) {
    var task = mapGet(requests, data.requestId);
    if (!task || task.done) return;
    var response = task.response, type = data.type;
    if (data.ok === false) { type = 'error'; response.error = data.error; }
    if (type === 'headers') {
      response.status = data.status; response.statusText = data.statusText;
      response.finalUrl = data.finalUrl; response.responseHeaders = data.responseHeaders;
      response.total = data.total; response.lengthComputable = data.lengthComputable;
      response.readyState = 2; task.mime = data.mime;
      var charset = /charset\s*=\s*["']?([^;"'\s]+)/i.exec(data.mime || '');
      try { task.decoder = new NativeDecoder(charset ? charset[1] : 'utf-8'); }
      catch (_) { task.decoder = new NativeDecoder('utf-8'); }
      callback(task, 'onreadystatechange', response);
      callback(task, 'onloadstart', response);
      return;
    }
    if (type === 'progress') {
      var raw = decodeBytes(data.chunk), bytes = new NativeBytes(raw.length);
      for (var i = 0; i < raw.length; i++) bytes[i] = charCodeAt(raw, i);
      task.chunks[task.chunkCount++] = bytes;
      response.loaded = data.loaded; response.readyState = 3;
      if (!task.binary) response.responseText += textDecode(task.decoder, bytes, { stream: true });
      response.response = response.responseText;
      callback(task, 'onreadystatechange', response); callback(task, 'onprogress', response);
      return;
    }
    if (type !== 'load' && type !== 'error' && type !== 'timeout' && type !== 'abort') return;
    task.done = true; mapDelete(requests, data.requestId); response.readyState = 4;
    if (type === 'load') {
      if (!task.binary) response.responseText += textDecode(task.decoder, new NativeBytes(0));
      var kind = task.details.responseType || 'text';
      if (task.binary) {
        var all = new NativeBytes(response.loaded), offset = 0;
        for (var c = 0; c < task.chunkCount; c++) { byteSet(all, task.chunks[c], offset); offset += byteLength(task.chunks[c]); }
        // Blob consumes an iterable. Do not hand private bytes to a page's Array iterator hook.
        var parts = create(null);
        parts[Symbol.iterator] = function() {
          var done = false;
          return { __proto__: null, next: function() {
            var result = { __proto__: null, value: done ? undefined : all, done: done };
            done = true; return result;
          } };
        };
        response.response = kind === 'blob' ? new NativeBlob(parts, { __proto__: null, type: task.mime || '' }) : byteBuffer(all);
      } else if (kind === 'json') {
        try { response.response = decode(response.responseText); } catch (_) { response.response = null; }
      } else if (kind === 'document') {
        response.response = parseDocument(new NativeDOMParser(), response.responseText,
          /html/i.test(task.mime) ? 'text/html' : 'application/xml');
        response.responseXML = response.response;
      } else response.response = response.responseText;
      if (!response.responseXML && /(?:xml|html)/i.test(task.mime) && !task.binary && kind !== 'json') {
        response.responseXML = parseDocument(new NativeDOMParser(), response.responseText, /html/i.test(task.mime) ? 'text/html' : 'application/xml');
      }
    } else response.error = data.error || type;
    callback(task, 'onreadystatechange', response); callback(task, 'on' + type, response);
    if (type === 'load') task.resolve(response); else task.reject(response);
  }
  if (config.privateReplies) {
    var receivePrivate = function(raw) {
      var data;
      try { data = bare(decode(raw)); } catch (_) { return; }
      if (data.token !== config.token || data.document !== documentId || data.id !== config.id) return;
      if (data.type === 'value') { notifyValue(data); return; }
      if (data.type === 'snapshot') {
        var currentKeys = keys(values), next = data.values;
        for (var si = 0; si < currentKeys.length; si++) {
          var oldKey = currentKeys[si];
          if (!own(next, oldKey)) notifyValue({ __proto__: null, key: oldKey, old: values[oldKey], deleted: true, remote: true });
        }
        for (var key in next) if (!own(values, key) || encode(bare(values[key])) !== encode(bare(next[key]))) {
          notifyValue({ __proto__: null, key: key, old: own(values, key) ? values[key] : undefined, value: next[key], remote: true });
        }
        return;
      }
      if (data.type === 'command') {
        var command = mapGet(commands, data.command);
        if (command) { try { command.callback(new NativeMouseEvent('click')); } catch (error) { warn(error); } }
        return;
      }
      if (mapGet(requests, data.requestId)) { httpEvent(data); return; }
      var task = dropPending(data.requestId);
      if (!task) return;
      cancelTimer(task.timer);
      if (data.ok) task.resolve(data.commitSeq); else task.reject(new Error(data.error || 'GM operation failed'));
    };
    if (config.frameReplies) defineProperty(window, config.receiver, { __proto__: null, value: receivePrivate });
    else {
      // A dedicated MessagePort is transferred before page listeners can observe it. Capture
      // event accessors and propagation now: later page prototype hooks must not see replies.
      var eventData = Function.call.bind(Object.getOwnPropertyDescriptor(MessageEvent.prototype, 'data').get);
      var eventPorts = Function.call.bind(Object.getOwnPropertyDescriptor(MessageEvent.prototype, 'ports').get);
      var stopEvent = Function.call.bind(Event.prototype.stopImmediatePropagation);
      var addListener = Function.call.bind(EventTarget.prototype.addEventListener);
      var startPort = Function.call.bind(MessagePort.prototype.start);
      addListener(window, 'message', function(event) {
        var raw = eventData(event), header;
        if (typeof raw !== 'string') return;
        try { header = bare(decode(raw)); } catch (_) { return; }
        if (header.pureScript !== config.id || header.document !== documentId) return;
        stopEvent(event);
        var port = eventPorts(event)[0];
        if (!port) return;
        addListener(port, 'message', function(message) { receivePrivate(eventData(message)); });
        startPort(port);
      }, true);
    }
    then(send('hello', '', null), undefined, warn);
    window.addEventListener('pagehide', function() {
      try { sendEvent('leave', '', null, ++serial); } catch (_) {}
      // Cancellation callbacks can call GM APIs synchronously after the reply channel closed.
      documentLeft = true;
      eachMap(requests, function(task, id) { httpEvent({ __proto__: null, requestId: id, type: 'abort' }); });
      eachMap(pending, function(task, id) {
        dropPending(id); cancelTimer(task.timer); task.reject(new Error('Document left'));
      });
    });
    window.addEventListener('pageshow', function(event) {
      if (!event.persisted) return;
      documentLeft = false;
      then(send('hello', 'resume', null), undefined, warn);
      eachMap(commands, function(command, id) { then(send('menuSet', id, command.options), undefined, warn); });
    });
  }
  function xmlHttpRequest(details, promiseMode) {
    if (documentLeft) {
      if (promiseMode) return reject(new Error('Document left'));
      throw new Error('Document left');
    }
    if (!details || typeof details !== 'object') throw new TypeError('Request details are required');
    if (!config.privateReplies) throw new Error('Update Android System WebView to use GM_xmlhttpRequest');
    var kind = details.responseType || 'text';
    if (['text', 'json', 'document', 'blob', 'arraybuffer'].indexOf(kind) < 0) throw new Error('Unsupported responseType: ' + kind);
    if (details.synchronous || details.proxy || details.cookiePartition || details.fetch) throw new Error('Unsupported GM request option');
    var requestId = ++serial, task = create(null), response = create(null);
    task.details = details; task.done = false; task.chunks = create(null); task.chunkCount = 0; task.binary = kind === 'blob' || kind === 'arraybuffer';
    response.readyState = 1; response.status = 0; response.statusText = ''; response.finalUrl = '';
    response.responseHeaders = ''; response.responseText = ''; response.response = null; response.responseXML = null;
    response.loaded = 0; response.total = 0; response.lengthComputable = false; response.context = details.context;
    task.response = response;
    var result = new NativePromise(function(resolve, reject) { task.resolve = resolve; task.reject = reject; });
    mapSet(requests, requestId, task);
    var abort = function() {
      if (task.done) return;
      try { sendEvent('abort', requestId, null, ++serial); } finally { httpEvent({ __proto__: null, requestId: requestId, type: 'abort' }); }
    };
    defineProperty(result, 'abort', { __proto__: null, value: abort });
    if (!promiseMode) then(result, undefined, function() {});
    callback(task, 'onreadystatechange', response);
    var wire = create(null), prepared;
    try {
    wire.url = new NativeURL(details.url, location.href).href;
    wire.method = details.method || 'GET'; wire.headers = bare(details.headers || {});
    for (var oi = 0, options = ['timeout', 'anonymous', 'redirect', 'overrideMimeType', 'cookie', 'user', 'password', 'nocache', 'revalidate']; oi < options.length; oi++) {
      var option = options[oi]; if (details[option] !== undefined) wire[option] = details[option];
    }
      if (details.data == null) prepared = resolve();
      else if (details.binary) {
        if (typeof details.data !== 'string') throw new TypeError('binary data must be a string');
        if (details.data.length > 8 * 1024 * 1024) throw new Error('Request exceeds 8 MiB');
        wire.body = encodeBytes(details.data); prepared = resolve();
      }
      else {
        var body = new NativeResponse(details.data);
        var mime = headerGet(responseHeaders(body), 'content-type');
        var headerNames = keys(wire.headers), hasContentType = false;
        for (var hi = 0; hi < headerNames.length; hi++) if (headerNames[hi].toLowerCase() === 'content-type') hasContentType = true;
        if (mime && !hasContentType) wire.headers['Content-Type'] = mime;
        prepared = then(responseBuffer(body), function(buffer) {
          var bytes = new NativeBytes(buffer), raw = '';
          if (byteLength(bytes) > 8 * 1024 * 1024) throw new Error('Request exceeds 8 MiB');
          for (var bi = 0; bi < byteLength(bytes); bi++) raw += fromCharCode(bytes[bi]);
          wire.body = encodeBytes(raw);
        });
      }
      then(then(prepared, function() { if (!task.done) sendEvent('http', '', wire, requestId); }), undefined,
        function(error) { httpEvent({ __proto__: null, requestId: requestId, type: 'error', error: String(error) }); });
    } catch (error) { httpEvent({ __proto__: null, requestId: requestId, type: 'error', error: String(error) }); }
    return promiseMode ? result : { abort: abort };
  }
  function getValues(selection) {
    var result = create(null), names = selection === undefined ? keys(values) : isArray(selection) ? selection : keys(selection);
    for (var i = 0; i < names.length; i++) {
      var key = String(names[i]);
      result[key] = getValue(key, !isArray(selection) && selection !== undefined ? selection[key] : undefined);
    }
    return result;
  }
  function changeMany(operation, input) {
    var next, names;
    try {
      if (operation === 'setMany' && (!input || typeof input !== 'object' || isArray(input))) throw new TypeError('Expected a value object');
      next = stored(input); names = operation === 'setMany' ? keys(next) : next;
      if (!isArray(names) || (operation === 'deleteMany' && names.some(function(key) { return typeof key !== 'string'; }))) throw new TypeError('Expected an array of keys');
    } catch (error) { return reject(error); }
    for (var ni = 0; ni < names.length; ni++) if (String(names[ni]).length > MAX_VALUE_KEY_CHARS || String(names[ni]).indexOf('\0') >= 0) return reject(new Error('Invalid GM key'));
    var changes = new Map(), seen = create(null);
    for (var i = 0; i < names.length; i++) {
      var key = String(names[i]);
      if (own(seen, key)) continue;
      seen[key] = true;
      mapSet(changes, key, operation === 'deleteMany' ? undefined : next[key]);
    }
    return trackWrite(changes, operation, '', next);
  }
  function registerMenu(name, callback, options) {
    if (!config.privateReplies) throw new Error('Update Android System WebView to use script menus');
    options = options && typeof options === 'object' ? options : { accessKey: options };
    var id = options.id != null ? String(options.id) : String(++commandSerial);
    if (typeof callback !== 'function') throw new TypeError('Menu callback is required');
    var entry = { name: String(name), autoClose: options.autoClose !== false };
    if (options.clickedFrame) throw new Error('clickedFrame menu commands are not supported');
    mapSet(commands, id, { callback: callback, options: entry });
    then(send('menuSet', id, entry), undefined, warn);
    return id;
  }
  function unregisterMenu(id) { id = String(id); mapDelete(commands, id); return send('menuDelete', id, null); }
  function clipboard(text, info) {
    return send('clipboard', '', { text: String(text), type: typeof info === 'string' ? info : info && (info.mimetype || info.type) || 'text' });
  }
  function addElement(parent, tag, attributes) {
    if (typeof parent === 'string') { attributes = tag; tag = parent; parent = document.head || document.documentElement; }
    var element = document.createElement(tag);
    for (var key in attributes) if (own(attributes, key)) {
      if (key === 'textContent') element.textContent = attributes[key]; else element.setAttribute(key, attributes[key]);
    }
    if (!parent) throw new Error('No document element yet');
    parent.appendChild(element); return element;
  }
  var open = window.open.bind(window);
  function openInTab(raw) {
    var url = new NativeURL(raw, location.href);
    if (!/^https?:$/.test(url.protocol)) throw new Error('Only HTTP(S) tabs are supported');
    return open(url.href, '_blank');
  }
  var info = { scriptHandler: 'PureBrowser', version: config.browserVersion || '',
    script: { name: config.name, namespace: config.namespace, version: config.version,
      description: config.description, matches: config.matches, includes: config.includes,
      excludes: config.excludes, grants: config.grants, 'run-at': config.runAt },
    scriptMetaStr: config.meta };
  var api = { GM_info: info, GM: { info: info } };
  if (config.grants.indexOf('unsafeWindow') >= 0) api.unsafeWindow = window;
  if (allowed('GM_getValue')) {
    api.GM_getValue = getValue;
    api.GM.getValue = function (k, d) {
      k = String(k);
      return own(values, k) ? resolveData(expose(values[k])) : resolve(d);
    };
  }
  if (allowed('GM_listValues')) { api.GM_listValues = function () { return keys(values); }; api.GM.listValues = function () { return resolveData(keys(values)); }; }
  if (allowed('GM_setValue')) { api.GM_setValue = function (k, v) { then(setValue(k, v), undefined, warn); }; api.GM.setValue = setValue; }
  if (allowed('GM_deleteValue')) { api.GM_deleteValue = function (k) { then(deleteValue(k), undefined, warn); }; api.GM.deleteValue = deleteValue; }
  if (allowed('GM_addStyle')) { api.GM_addStyle = addStyle; api.GM.addStyle = addStyle; }
  if (allowed('GM_log')) { api.GM_log = log; api.GM.log = log; }
  if (allowed('GM_openInTab')) { api.GM_openInTab = openInTab; api.GM.openInTab = openInTab; }
  if (allowed('GM_xmlhttpRequest')) { api.GM_xmlhttpRequest = function(d) { return xmlHttpRequest(d, false); }; api.GM.xmlHttpRequest = function(d) { return xmlHttpRequest(d, true); }; }
  if (allowed('GM_addElement')) { api.GM_addElement = addElement; api.GM.addElement = function(p, t, a) { try { return resolve(addElement(p, t, a)); } catch (error) { return reject(error); } }; }
  if (allowed('GM_getValues')) { api.GM_getValues = getValues; api.GM.getValues = function(s) { return resolveData(getValues(s)); }; }
  if (allowed('GM_setValues')) { api.GM_setValues = function(v) { then(changeMany('setMany', v), undefined, warn); }; api.GM.setValues = function(v) { return changeMany('setMany', v); }; }
  if (allowed('GM_deleteValues')) { api.GM_deleteValues = function(v) { then(changeMany('deleteMany', v), undefined, warn); }; api.GM.deleteValues = function(v) { return changeMany('deleteMany', v); }; }
  if (allowed('GM_addValueChangeListener')) {
    api.GM_addValueChangeListener = function(key, callback) { var id = ++listenerSerial; mapSet(listeners, id, { key: String(key), callback: callback }); return id; };
    api.GM.addValueChangeListener = function(k, c) { return resolve(api.GM_addValueChangeListener(k, c)); };
  }
  if (allowed('GM_removeValueChangeListener')) { api.GM_removeValueChangeListener = function(id) { mapDelete(listeners, id); }; api.GM.removeValueChangeListener = function(id) { mapDelete(listeners, id); return resolve(); }; }
  if (allowed('GM_registerMenuCommand')) { api.GM_registerMenuCommand = registerMenu; api.GM.registerMenuCommand = function(n, c, o) { return resolve(registerMenu(n, c, o)); }; }
  if (allowed('GM_unregisterMenuCommand')) { api.GM_unregisterMenuCommand = function(id) { then(unregisterMenu(id), undefined, warn); }; api.GM.unregisterMenuCommand = unregisterMenu; }
  if (allowed('GM_setClipboard')) { api.GM_setClipboard = function(t, i, cb) { then(clipboard(t, i), cb, warn); }; api.GM.setClipboard = clipboard; }
  function resource(name, field) {
    name = String(name);
    if (!config.resources || !own(config.resources, name)) throw new Error('Unknown userscript resource');
    return config.resources[name][field];
  }
  if (allowed('GM_getResourceText')) {
    api.GM_getResourceText = function(name) { return resource(name, 'text'); };
    api.GM.getResourceText = function(name) { return resolve(resource(name, 'text')); };
  }
  if (allowed('GM_getResourceURL')) {
    api.GM_getResourceURL = function(name) { return resource(name, 'url'); };
    api.GM.getResourceUrl = api.GM.getResourceURL = function(name) { return resolve(resource(name, 'url')); };
  }
  function execute() {
    try { run(api); } catch (error) { warn('PureBrowser userscript: ' + config.name, error); }
  }
  function ready() {
    if (config.runAt === 'document-idle') schedule(execute, 0); else execute();
  }
  if (config.runAt === 'document-start') execute();
  else if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', ready, { once: true });
  else ready();
})
