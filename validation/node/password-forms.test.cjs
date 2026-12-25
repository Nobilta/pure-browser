const { readAsset } = require('./assets.cjs');
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {JSDOM} = require('jsdom');
const fs = require('node:fs');
const path = require('node:path');
const source = readAsset('password-forms.js');
function fixture(html) {
  const dom = new JSDOM(html, {url: 'https://login.example.test', runScripts: 'outside-only'});
  const w = dom.window, posts = [];
  w.HTMLElement.prototype.getClientRects = function () { return this.style.display === 'none' ? [] : [{width: 100, height: 40}]; };
  w.PurePasswords = {postMessage: text => posts.push(JSON.parse(text))};
  const clicks = [], listen = w.document.addEventListener.bind(w.document);
  w.document.addEventListener = (type, listener, options) => {
    if (type === 'click') clicks.push(listener);
    listen(type, listener, options);
  };
  w.eval(source);
  w.PurePasswords.onmessage({data: JSON.stringify({...posts[0], type: "config", enabled: true})});
  const focus = selector => { const el = w.document.querySelector(selector); el.focus(); return posts.findLast(p => p.type === 'focus'); };
  const reply = (target, values) => w.PurePasswords.onmessage({data: JSON.stringify({...target, ...values})});
  const submit = () => w.document.querySelector('form').dispatchEvent(new w.Event('submit', {bubbles: true}));
  // jsdom cannot create trusted input; deliver the browser's click boundary before the page handler.
  const click = selector => {
    const el = w.document.querySelector(selector), path = [];
    for (let node = el; node; node = node.parentNode) path.push(node);
    clicks.forEach(listener => listener({isTrusted: true, composedPath: () => path}));
    el.click();
  };
  return {w, posts, focus, reply, submit, click, close: () => w.close()};
}
test('fills the selected form once and dispatches framework input events without submitting', () => {
  const f = fixture('<form><input id="user" autocomplete="username"><input id="pass" type="password" autocomplete="current-password"><input id="otp" autocomplete="one-time-code"></form>');
  let changed = 0, submits = 0;
  f.w.document.addEventListener('input', () => changed++);
  f.w.document.addEventListener('submit', () => submits++);
  const target = f.focus('#pass');
  f.reply(target, {type: 'fill', username: 'alice', password: 'correct'});
  assert.equal(f.w.document.querySelector('#pass').value, 'correct');
  assert.equal(f.w.document.querySelector('#user').value, 'alice');
  assert.equal(f.w.document.querySelector('#otp').value, '');
  assert.equal(changed, 2); assert.equal(submits, 0); f.close();
});
test('dynamic forms work and stale document or replaced fields cannot be filled', () => {
  const f = fixture('<main></main>');
  f.w.document.querySelector('main').innerHTML = '<form><input autocomplete="username"><input id="pass" type="password"></form>';
  const target = f.focus('#pass');
  f.reply({...target, documentId: 'old-document'}, {type: 'fill', username: 'wrong', password: 'wrong'});
  assert.equal(f.w.document.querySelector('#pass').value, '');
  f.w.document.querySelector('#pass').outerHTML = '<input id="pass" type="password">';
  f.reply(target, {type: 'fill', username: 'wrong', password: 'wrong'});
  assert.equal(f.w.document.querySelector('#pass').value, ''); f.close();
});
test('framework focus changes during username input keep the original fill target', () => {
  const f = fixture('<form><input id="user" autocomplete="username"><input id="pass" type="password"></form><form><input id="other" type="password"></form>');
  try {
    f.w.document.querySelector('#user').addEventListener('input', () => f.w.document.querySelector('#other').focus());
    f.reply(f.focus('#pass'), {type: 'fill', username: 'alice', password: 'secret'});
    assert.equal(f.w.document.querySelector('#pass').value, 'secret');
    assert.equal(f.w.document.querySelector('#other').value, '');
  } finally { f.close(); }
});
test('password change fills the old field separately and generates only new fields', () => {
  const f = fixture('<form><input id="old" type="password" autocomplete="current-password"><input id="new" type="password" autocomplete="new-password"><input id="confirm" type="password" autocomplete="new-password"></form>');
  f.reply(f.focus('#old'), {type: 'fill', username: '', password: 'old-secret'});
  assert.equal(f.w.document.querySelector('#new').value, '');
  const target = f.focus('#new'); assert.equal(target.kind, 'new');
  f.reply(target, {type: 'generate', password: 'new-secret'});
  assert.equal(f.w.document.querySelector('#old').value, 'old-secret');
  assert.equal(f.w.document.querySelector('#new').value, 'new-secret');
  assert.equal(f.w.document.querySelector('#confirm').value, 'new-secret');
  f.submit(); assert.equal(f.posts.findLast(p => p.type === 'save').password, 'new-secret'); f.close();
});
test('submitting after revealing a password keeps its role separate from the username', () => {
  for (const autocomplete of ['current-password', '']) {
    const f = fixture('<form><input type="email" value="alice@example.test"><input id="pass" type="password" autocomplete="' + autocomplete + '"></form>');
    try {
      const password = f.w.document.querySelector('#pass');
      if (!autocomplete) f.focus('#pass');
      password.value = 'secret'; password.type = 'text';
      f.submit();
      const saved = f.posts.findLast(p => p.type === 'save');
      assert.equal(saved?.username, 'alice@example.test');
      assert.equal(saved?.password, 'secret');
    } finally { f.close(); }
  }
});
test('an unmarked old password before a marked new password fills separately', () => {
  for (const confirmation of ['', '<input id="confirm" type="password">']) {
    const f = fixture('<form><input id="oldPassword" type="password"><input id="new" type="password" autocomplete="new-password">' + confirmation + '</form>');
    try {
      const old = f.focus('#oldPassword'); assert.equal(old.kind, 'login');
      f.reply(old, {type: 'fill', username: '', password: 'old-secret'});
      assert.equal(f.w.document.querySelector('#oldPassword').value, 'old-secret');
      assert.equal(f.w.document.querySelector('#new').value, '');
      f.reply(f.focus('#new'), {type: 'generate', password: 'new-secret'});
      assert.equal(f.w.document.querySelector('#new').value, 'new-secret');
      if (confirmation) assert.equal(f.w.document.querySelector('#confirm').value, 'new-secret');
      assert.equal(f.w.document.querySelector('#oldPassword').value, 'old-secret');
      f.submit(); assert.equal(f.posts.findLast(p => p.type === 'save')?.password, 'new-secret');
    } finally { f.close(); }
  }
});
test('an ambiguous registration pair cannot receive a saved password', () => {
  const f = fixture('<form><input id="pass" name="account-holder-password" type="password"><input type="password" autocomplete="new-password"></form>');
  try {
    const target = f.focus('#pass');
    assert.equal(target.kind, 'new');
    f.reply(target, {type: 'fill', username: '', password: 'existing-secret'});
    assert.equal(f.w.document.querySelector('#pass').value, '');
  } finally { f.close(); }
});
test('revealing a focused password before automatic fill leaves the cleartext field empty', () => {
  const f = fixture('<form><input id="pass" type="password" autocomplete="current-password"></form>');
  try {
    const target = f.focus('#pass');
    f.w.document.querySelector('#pass').type = 'text';
    f.reply(target, {type: 'fill', automatic: true, username: '', password: 'secret'});
    assert.equal(f.w.document.querySelector('#pass').value, '');
  } finally { f.close(); }
});
test('save capture is deduplicated, OTP excluded, and a second account is distinct', () => {
  const f = fixture('<form><input id="user" autocomplete="username"><input id="pass" type="password"><input id="otp" type="password" autocomplete="one-time-code"></form>');
  f.w.document.querySelector('#user').value = 'first'; f.w.document.querySelector('#pass').value = 'first-secret';
  f.submit(); f.submit(); assert.equal(f.posts.filter(p => p.type === 'save').length, 1);
  f.w.document.querySelector('#user').value = 'second'; f.submit();
  assert.equal(f.posts.filter(p => p.type === 'save').length, 2);
  const previous = f.posts.filter(p => p.type === 'focus').length; f.focus('#otp'); assert.equal(f.posts.filter(p => p.type === 'focus').length, previous); f.close();
});
test('a password field reused as a username reports only the account on submit', () => {
  for (const usernameType of ['text', 'password']) {
    const f = fixture('<form><input id="step" type="password"></form>');
    try {
      f.focus('#step');
      const step = f.w.document.querySelector('#step');
      step.type = usernameType;
      step.autocomplete = 'username';
      step.value = 'step@example.test';
      f.submit();
      assert.equal(f.posts.some(p => p.type === 'save'), false);
      assert.equal(f.posts.findLast(p => p.type === 'username')?.username, 'step@example.test');

      step.type = 'password';
      step.autocomplete = 'current-password';
      step.value = 'step-secret';
      f.submit();
      const saved = f.posts.findLast(p => p.type === 'save');
      assert.equal(saved?.username, 'step@example.test');
      assert.equal(saved?.password, 'step-secret');
    } finally { f.close(); }
  }
});
test('pending password commands respect a field reassigned to username', () => {
  const f = fixture('<form><input id="step" type="password"></form>');
  try {
    const target = f.focus('#step');
    const step = f.w.document.querySelector('#step');
    step.type = 'text';
    step.autocomplete = 'username';
    step.value = 'step@example.test';
    f.reply(target, {type: 'save', requestId: 'save-step'});
    const saved = f.posts.findLast(p => p.type === 'save');
    assert.equal(saved?.requestId, 'save-step');
    assert.equal(saved.password, '');
    f.reply(target, {type: 'fill', username: 'alice', password: 'step-secret'});
    assert.equal(step.value, 'step@example.test');
  } finally { f.close(); }
});
test('username-only step is retained for a later password form', () => {
  const f = fixture('<form><input id="user" type="email" autocomplete="username"></form>');
  f.w.document.querySelector('#user').value = 'multi@example.test'; f.submit();
  assert.equal(f.posts.findLast(p => p.type === 'username').username, 'multi@example.test');
  f.w.document.body.innerHTML = '<form><input id="pass" type="password"></form>';
  f.w.document.querySelector('#pass').value = 'secret'; f.submit();
  assert.equal(f.posts.findLast(p => p.type === 'save').username, 'multi@example.test'); f.close();
});
test('an implicit button waits for a real submission unless it identifies a login action', () => {
  const f = fixture('<form><input autocomplete="username" value="alice">' +
    '<input type="password" value="secret"><button id="show">Show password</button>' +
    '<button id="login">Sign in</button></form>');
  try {
    f.w.document.querySelectorAll('button').forEach(button => button.onclick = event => event.preventDefault());
    f.click('#show');
    assert.equal(f.posts.some(message => ['username', 'save'].includes(message.type)), false);
    f.click('#login');
    assert.equal(f.posts.filter(message => message.type === 'save').length, 1);
    f.w.document.querySelector('input[type=password]').value = 'changed';
    f.submit();
    assert.equal(f.posts.findLast(message => message.type === 'save').password, 'changed');
  } finally { f.close(); }
});
test('next buttons capture a typed username before a page replaces the first login step', () => {
  for (const button of ['<button id="next" type="button">下一步</button>',
    '<button id="next" type="button" aria-label="Continue"><span>→</span></button>',
    '<input id="next" type="button" value="Next">']) {
    const f = fixture('<form><input id="user" autocomplete="username">' + button + '</form>');
    try {
      f.focus('#user'); f.w.document.querySelector('#user').value = 'typed@example.test';
      f.w.document.querySelector('#next').onclick = () => {
        f.w.document.body.innerHTML = '<form><input id="pass" type="password"></form>';
      };
      f.click('#next');
      assert.equal(f.posts.findLast(p => p.type === 'username')?.username, 'typed@example.test');
      assert.equal(f.posts.some(p => p.type === 'save'), false);
      f.w.document.querySelector('#pass').value = 'secret'; f.submit();
      assert.equal(f.posts.findLast(p => p.type === 'save')?.username, 'typed@example.test');
    } finally { f.close(); }
  }
});
test('submitting a long non-login form checks visibility once per input', () => {
  const count = 100;
  const f = fixture('<form>' + '<input name="address">'.repeat(count) + '</form>');
  try {
    let checks = 0;
    f.w.HTMLElement.prototype.getClientRects = () => { checks++; return [{}]; };
    f.submit();
    assert.equal(checks, count);
    assert.equal(f.posts.some(p => p.type === 'username' || p.type === 'save'), false);
  } finally { f.close(); }
});
test('next buttons do not capture unrelated fields, OTP values or untrusted page clicks', () => {
  for (const input of ['<input id="search" value="query">', '<input id="otp" autocomplete="one-time-code" value="123456">']) {
    const f = fixture('<form>' + input + '<button id="next" type="button">Next</button></form>');
    f.click('#next');
    assert.equal(f.posts.some(p => p.type === 'username' || p.type === 'save'), false); f.close();
  }
  const f = fixture('<form><input autocomplete="username" value="alice"><button id="next" type="button">Next</button></form>');
  f.w.document.querySelector('#next').click();
  assert.equal(f.posts.some(p => p.type === 'username'), false); f.close();
});
test('formless next captures the account in its login section instead of an earlier search field', () => {
  for (const otherPassword of ['', '<input type="password" value="unrelated">']) {
    const f = fixture('<header><input id="search" value="query">' + otherPassword + '</header>' +
      '<main><input id="user" autocomplete="username"><button id="next" type="button">Next</button></main>');
    try {
      f.focus('#user'); f.w.document.querySelector('#user').value = 'alice';
      f.w.document.querySelector('#next').onclick = () => {
        f.w.document.querySelector('main').innerHTML = '<form><input id="pass" type="password"></form>';
      };
      f.click('#next');
      assert.equal(f.posts.findLast(p => p.type === 'username')?.username, 'alice');
      assert.equal(f.posts.some(p => p.type === 'save'), false);
      f.w.document.querySelector('#pass').value = 'secret'; f.submit();
      assert.equal(f.posts.findLast(p => p.type === 'save')?.username, 'alice');
    } finally { f.close(); }
  }
});
test('username steps ignore earlier non-account inputs on click and submit', () => {
  for (const method of ['click', 'submit']) {
    const f = fixture('<form><input value="unrelated"><input id="user" autocomplete="username" value="alice">' +
      '<button id="next" type="button">Next</button></form>');
    try {
      if (method === 'click') f.click('#next'); else f.submit();
      assert.equal(f.posts.findLast(p => p.type === 'username')?.username, 'alice', method);
      assert.equal(f.posts.some(p => p.type === 'save'), false);
      f.w.document.body.innerHTML = '<form><input id="pass" type="password" value="secret"></form>';
      f.submit();
      assert.equal(f.posts.findLast(p => p.type === 'save')?.username, 'alice', method);
    } finally { f.close(); }
  }
});
test('moving focus to a non-login field dismisses suggestions and rejects the previous target', () => {
  const f = fixture('<form><input id="pass" type="password"><input id="otp" autocomplete="one-time-code"><textarea id="comment"></textarea></form>');
  for (const selector of ['#otp', '#comment']) {
    const target = f.focus('#pass');
    f.focus(selector);
    assert.equal(f.posts.at(-1).type, 'blur');
    f.reply(target, {type: 'fill', username: 'alice', password: 'secret'});
    assert.equal(f.w.document.querySelector('#pass').value, '');
  }
  f.close();
});
test('clicking associated labels keeps suggestions and the selected form fillable', async () => {
  const f = fixture('<form><label id="user-label"><span>Username</span><input id="user" autocomplete="username"></label><label id="pass-label" for="pass">Password</label><input id="pass" type="password"></form>');
  try {
    for (const selector of ['#user-label span', '#pass-label', '#pass-label']) {
      f.w.document.querySelector(selector).click();
      await new Promise(resolve => f.w.setTimeout(resolve, 0));
      const messages = f.posts.filter(p => p.type === 'focus' || p.type === 'blur');
      assert.equal(messages.at(-1).type, 'focus');
      f.reply(messages.at(-1), {type: 'fill', username: 'alice', password: 'secret'});
      assert.equal(f.w.document.querySelector('#user').value, 'alice');
      assert.equal(f.w.document.querySelector('#pass').value, 'secret');
      f.w.document.querySelector('#pass').value = '';
    }
  } finally { f.close(); }
});
test('a page click that focuses a login field cancels the pending dismissal', async () => {
  const f = fixture('<button id="next" type="button">Next</button><form><input id="pass" type="password"></form>');
  try {
    f.w.document.querySelector('#next').addEventListener('click', () => f.w.document.querySelector('#pass').focus());
    f.w.document.querySelector('#next').click();
    await new Promise(resolve => f.w.setTimeout(resolve, 0));
    assert.equal(f.posts.filter(p => p.type === 'focus' || p.type === 'blur').at(-1).type, 'focus');
    f.reply(f.posts.findLast(p => p.type === 'focus'), {type: 'fill', username: '', password: 'secret'});
    assert.equal(f.w.document.querySelector('#pass').value, 'secret');
    f.w.document.body.click();
    await new Promise(resolve => f.w.setTimeout(resolve, 0));
    assert.equal(f.posts.at(-1).type, 'blur');
  } finally { f.close(); }
});
test('an OTP before the password does not prevent saving the login', () => {
  const f = fixture('<form><input id="otp" type="password" autocomplete="one-time-code" value="123456"><input id="user" autocomplete="username" value="alice"><input id="pass" type="password" value="secret"></form>');
  f.submit();
  const saved = f.posts.findLast(p => p.type === 'save');
  assert.equal(saved?.username, 'alice');
  assert.equal(saved?.password, 'secret');
  f.close();
});
test('disabled capture does not scan forms or read layout and can be enabled again', () => {
  const f = fixture('<form><input id="user" autocomplete="username"><input id="pass" type="password"></form>');
  f.reply(f.posts[0], {type: 'config', enabled: false});
  let scans = 0, layouts = 0;
  const query = f.w.Element.prototype.querySelectorAll;
  f.w.Element.prototype.querySelectorAll = function (...args) { scans++; return query.apply(this, args); };
  f.w.HTMLElement.prototype.getClientRects = function () { layouts++; return [{width: 100, height: 40}]; };
  f.focus('#pass'); f.submit();
  assert.equal(scans, 0); assert.equal(layouts, 0);
  assert.equal(f.posts.filter(p => p.type === 'save' || p.type === 'focus').length, 0);
  f.reply(f.posts[0], {type: 'config', enabled: true});
  f.focus('#user'); const target = f.focus('#pass');
  f.reply(target, {type: 'fill', username: 'alice', password: 'secret'});
  assert.equal(f.w.document.querySelector('#pass').value, 'secret');
  assert.ok(scans > 0 && layouts > 0); f.close();
});

test('explicit saves are correlated even when an empty form produces no candidate', () => {
  const f = fixture('<form><input id="user" autocomplete="username" value="alice"><input id="pass" type="password"></form>');
  try {
    const target = f.focus('#pass');
    f.reply(target, {type: 'save', requestId: 'request-1'});
    assert.equal(f.posts.findLast(p => p.type === 'save').requestId, 'request-1');
    assert.equal(f.posts.findLast(p => p.type === 'save').password, '');
    f.w.document.querySelector('#pass').value = 'secret'; f.submit();
    assert.equal(f.posts.findLast(p => p.type === 'save').requestId, null);
  } finally { f.close(); }
});
test('username steps need no password and anonymous entries preserve a typed account', () => {
  const f = fixture('<form><input id="user" autocomplete="username" value="typed"></form>');
  try {
    assert.equal(f.focus('#user').kind, 'username');
    f.w.document.querySelector('form').insertAdjacentHTML('beforeend', '<input id="pass" type="password">');
    const target = f.focus('#pass');
    f.reply(target, {type: 'fill', username: '', password: 'secret'});
    assert.equal(f.w.document.querySelector('#user').value, 'typed');
    assert.equal(f.w.document.querySelector('#pass').value, 'secret');
    const count = f.posts.filter(p => p.type === 'focus').length;
    f.click('#pass');
    assert.equal(f.posts.filter(p => p.type === 'focus').length > count, true);
  } finally { f.close(); }
});
test('unlabelled username fallback uses the nearest text field before a password', () => {
  const f = fixture('<form><input id="search" value="query"><input id="account-field" value="alice"><input id="pass" type="password"></form>');
  try {
    f.w.document.querySelector('#account-field').id = 'second';
    f.reply(f.focus('#pass'), {type: 'fill', username: 'bob', password: 'secret'});
    assert.equal(f.w.document.querySelector('#search').value, 'query');
    assert.equal(f.w.document.querySelector('#second').value, 'bob');
  } finally { f.close(); }
});

test('automatic filling needs user interaction and preserves edits made before delivery', () => {
  const f = fixture('<form><input id="user" autocomplete="username"><input id="pass" type="password"></form>');
  try {
    assert.equal(f.focus('#pass').suggest, false);
    f.click('#pass');
    const target = f.posts.findLast(message => message.type === 'focus');
    assert.equal(target.suggest, true);
    f.w.document.querySelector('#user').value = 'bob';
    f.reply(target, {type: 'fill', automatic: true, username: 'alice', password: 'secret'});
    assert.equal(f.w.document.querySelector('#user').value, 'bob');
    assert.equal(f.w.document.querySelector('#pass').value, '');
    f.w.document.querySelector('#pass').value = 'typed';
    f.click('#pass');
    const filled = f.posts.findLast(message => message.type === 'focus');
    assert.equal(filled.suggest, false);
    f.reply(filled, {type: 'fill', automatic: true, username: 'bob', password: 'secret'});
    assert.equal(f.w.document.querySelector('#pass').value, 'typed');
  } finally { f.close(); }
});

test('a password-only login saves without an account and fills on a trusted tap after a fresh visit', () => {
  const form = '<form><input id="pass" type="password" autocomplete="current-password"></form>';
  const first = fixture(form);
  let saved;
  try {
    first.w.document.querySelector('#pass').value = 'site-secret';
    first.submit();
    saved = first.posts.findLast(message => message.type === 'save');
    assert.equal(saved.username, '');
    assert.equal(saved.password, 'site-secret');
  } finally { first.close(); }

  const next = fixture(form);
  try {
    assert.equal(next.focus('#pass').suggest, false);
    next.click('#pass');
    const target = next.posts.findLast(message => message.type === 'focus' && message.suggest);
    assert.equal(target.kind, 'login');
    assert.equal(target.username, null);
    next.reply(target, {type: 'fill', automatic: true, username: saved.username, password: saved.password});
    assert.equal(next.w.document.querySelector('#pass').value, saved.password);
    assert.equal(next.posts.some(message => message.type === 'save'), false);
  } finally { next.close(); }
});

test('username inference works without Array.findLast on older WebViews', () => {
  const f = fixture('<form><input id="identity"><input id="pass" type="password"></form>');
  try {
    f.w.Array.prototype.findLast = undefined;
    const target = f.focus('#pass');
    assert.ok(target);
    f.reply(target, {type: 'fill', username: 'alice', password: 'secret'});
    assert.equal(f.w.document.querySelector('#identity').value, 'alice');
  } finally { f.close(); }
});
test('an unmarked confirmation follows an explicit new password and must match before saving', () => {
  const f = fixture('<form><input autocomplete="username" value="alice"><input id="old" type="password" autocomplete="current-password"><input id="new" type="password" autocomplete="new-password"><input id="confirm" type="password"></form>');
  try {
    f.w.document.querySelector('#old').value = 'old-secret';
    f.reply(f.focus('#new'), {type: 'generate', password: 'new-secret'});
    assert.equal(f.w.document.querySelector('#old').value, 'old-secret');
    assert.equal(f.w.document.querySelector('#confirm').value, 'new-secret');
    f.w.document.querySelector('#confirm').value = 'different'; f.submit();
    assert.equal(f.posts.some(p => p.type === 'save'), false);
    f.w.document.querySelector('#confirm').value = 'new-secret'; f.submit();
    assert.equal(f.posts.findLast(p => p.type === 'save').password, 'new-secret');
  } finally { f.close(); }
});
test('a form or dialog holding several password fields still offers to save', () => {
  const fields = '<input autocomplete="username" value="alice"><input id="new" type="password" autocomplete="new-password" value="new-secret">' +
    '<input id="confirm" type="password" autocomplete="new-password" value="new-secret"><button id="submit" type="button">Register</button>';
  for (const [open, close] of [['<form>', '</form>'], ['<div role="dialog">', '</div>']]) {
    const f = fixture(open + fields + close);
    try {
      f.click('#submit');
      const saved = f.posts.findLast(p => p.type === 'save');
      assert.equal(saved?.username, 'alice');
      assert.equal(saved?.password, 'new-secret');
    } finally { f.close(); }
  }
});
test('two div-based forms sharing one main never merge their fields', () => {
  const group = (id, account, secret, label) => '<div id="' + id + '"><input autocomplete="username" value="' + account + '">' +
    '<input id="' + id + '-pass" type="password" value="' + secret + '"><button id="' + id + '-submit" type="button">' + label + '</button></div>';
  const f = fixture('<main>' + group('login', 'alice', 'login-secret', 'Sign in') + group('signup', 'bob', 'signup-secret', 'Register') + '</main>');
  try {
    for (const selector of ['#signup-submit', '#login-submit']) {
      f.click(selector);
      assert.equal(f.posts.some(p => p.type === 'save' || p.type === 'username'), false, selector);
    }
  } finally { f.close(); }
});
test('two div-based forms in sibling sections analyse only the clicked group', () => {
  const group = (id, account, secret, label) => '<section id="' + id + '"><div><input autocomplete="username" value="' + account + '">' +
    '<input id="' + id + '-pass" type="password" value="' + secret + '"><button id="' + id + '-submit" type="button">' + label + '</button></div></section>';
  const f = fixture('<main>' + group('login', 'alice', 'login-secret', 'Sign in') + group('signup', 'bob', 'signup-secret', 'Register') + '</main>');
  try {
    f.click('#signup-submit');
    const saved = f.posts.findLast(p => p.type === 'save');
    assert.equal(saved?.username, 'bob');
    assert.equal(saved?.password, 'signup-secret');
    assert.equal(f.posts.some(p => p.username === 'alice' || p.password === 'login-secret'), false);
  } finally { f.close(); }
});
test('a fallback root with more than one password field offers nothing', () => {
  const fields = '<input id="user" autocomplete="username" value="alice"><input id="first" type="password" value="one">' +
    '<input id="second" type="password" value="two"><button id="next" type="button">Next</button>';
  for (const [open, close] of [['<section>', '</section>'], ['<main>', '</main>'], ['', '']]) {
    const f = fixture(open + fields + close);
    try {
      f.click('#next');
      assert.equal(f.posts.some(p => p.type === 'save' || p.type === 'username'), false, open || 'document');
    } finally { f.close(); }
  }
});
test('an ambiguous fallback root offers no suggestion and answers no save or generate command', () => {
  const group = (id, account, secret) => '<div id="' + id + '"><input autocomplete="username" value="' + account + '">' +
    '<input id="' + id + '-pass" type="password" value="' + secret + '"></div>';
  const f = fixture('<main>' + group('login', 'alice', 'login-secret') + group('signup', 'bob', 'signup-secret') + '</main>');
  try {
    const target = f.focus('#signup-pass');
    assert.equal(target, undefined);
    // The app answers a posted target; without one the command must still post nothing.
    const command = target || {...f.posts[0], target: '1'};
    f.reply(command, {type: 'save', requestId: 'request-1'});
    f.reply(command, {type: 'generate', password: 'generated-secret'});
    assert.equal(f.posts.some(p => p.type === 'save' || p.type === 'username'), false);
    assert.equal(f.w.document.querySelector('#login-pass').value, 'login-secret');
    assert.equal(f.w.document.querySelector('#signup-pass').value, 'signup-secret');
  } finally { f.close(); }
});
test('a single form with several password fields still suggests, generates and saves explicitly', () => {
  const f = fixture('<form><input id="user" autocomplete="username" value="alice"><input id="old" type="password" autocomplete="current-password" value="old-secret">' +
    '<input id="new" type="password" autocomplete="new-password"><input id="confirm" type="password" autocomplete="new-password"></form>');
  try {
    const target = f.focus('#new');
    assert.equal(target.kind, 'new');
    assert.equal(target.username, 'alice');
    f.reply(target, {type: 'generate', password: 'generated-secret'});
    assert.equal(f.w.document.querySelector('#old').value, 'old-secret');
    assert.equal(f.w.document.querySelector('#new').value, 'generated-secret');
    assert.equal(f.w.document.querySelector('#confirm').value, 'generated-secret');
    f.reply(target, {type: 'save', requestId: 'request-1'});
    const saved = f.posts.findLast(p => p.type === 'save');
    assert.equal(saved?.requestId, 'request-1');
    assert.equal(saved?.username, 'alice');
    assert.equal(saved?.password, 'generated-secret');
  } finally { f.close(); }
});
test('the split login keeps its username step and still suggests on a div-based password step', () => {
  const f = fixture('<form><input id="user" type="email" autocomplete="username"></form>');
  try {
    assert.equal(f.focus('#user').kind, 'username');
    f.w.document.querySelector('#user').value = 'multi@example.test';
    f.submit();
    assert.equal(f.posts.findLast(p => p.type === 'username').username, 'multi@example.test');
    f.w.document.body.innerHTML = '<main><input id="pass" type="password"></main>';
    const target = f.focus('#pass');
    assert.equal(target.kind, 'login');
    assert.equal(target.username, 'multi@example.test');
    f.reply(target, {type: 'fill', username: 'multi@example.test', password: 'secret'});
    assert.equal(f.w.document.querySelector('#pass').value, 'secret');
  } finally { f.close(); }
});
