(function () {
  'use strict';
  if (window.__purePasswordForms) return;
  window.__purePasswordForms = true;
  const bridge = window.PurePasswords;
  if (!bridge || !/^https?:$/.test(location.protocol)) return;
  const documentId = Array.from(crypto.getRandomValues(new Uint32Array(4))).join('-');
  let sequence = 0, target = null, submitted = '', lastUsername = '', enabled = false;
  let blurTimer;
  const visible = el => el && el.isConnected && !el.disabled && !el.readOnly &&
    el.type !== 'hidden' && el.getClientRects().length > 0 && getComputedStyle(el).visibility !== 'hidden';
  const hint = el => (el.autocomplete || '').toLowerCase().split(/\s+/);
  const send = (type, data = {}) => bridge.postMessage(JSON.stringify({type, documentId, ...data}));
  function inputs(root) {
    const result = root instanceof HTMLFormElement ? Array.from(root.elements).filter(el => el instanceof HTMLInputElement) : Array.from(root.querySelectorAll('input'));
    root.querySelectorAll('*').forEach(el => { if (el.shadowRoot) result.push(...inputs(el.shadowRoot)); });
    return result;
  }
  const formRoot = el => el.form || el.closest('[role="dialog"]') || el.parentElement?.closest('section,main') || el.getRootNode();
  // Only a form or dialog bounds its own fields; a section, main or document can host sibling forms.
  const fallbackRoot = owner => !(owner instanceof HTMLFormElement) && !(owner instanceof Element && owner.matches('[role="dialog"]'));
  const eligible = el => !hint(el).includes('one-time-code') && visible(el);
  const knownPasswords = new WeakSet();
  function isPassword(el) {
    const tokens = hint(el);
    const passwordHint = tokens.includes('current-password') || tokens.includes('new-password');
    if (!passwordHint && tokens.some(token => token && token !== 'on' && token !== 'off')) {
      knownPasswords.delete(el);
      return false;
    }
    if (el.type === 'password') { knownPasswords.add(el); return true; }
    return el.type === 'text' && (passwordHint || knownPasswords.has(el));
  }
  function analyze(fields) {
    const passwords = fields.filter(isPassword);
    const users = fields.filter(el => ['text', 'email', 'tel'].includes(el.type) && !isPassword(el));
    const user = fields.find(el => hint(el).includes('username') && ['text', 'email', 'tel', 'password'].includes(el.type)) || users.find(el =>
      el.type === 'email' || /user|login|email|account/i.test(el.name + ' ' + el.id)) ||
      (passwords.length ? users.slice().reverse().find(el => el.compareDocumentPosition(passwords[0]) & Node.DOCUMENT_POSITION_FOLLOWING) : null);
    const fresh = passwords.filter(el => hint(el).includes('new-password'));
    let current = passwords.find(el => hint(el).includes('current-password'));
    if (!current && fresh.length && passwords.indexOf(fresh[0]) === 1 && !passwords[0].autocomplete) {
      // Two fields can also be a registration form with only its confirmation marked.
      const first = passwords[0];
      const fieldName = (first.name + ' ' + first.id).replace(/([a-z])([A-Z])/g, '$1 $2');
      if (passwords.length > 2 || /(?:^|[^a-z])(?:old|current|previous|existing)(?:pass(?:word)?|pwd)?(?:$|[^a-z])/i.test(fieldName)) current = first;
    }
    if (!current && !fresh.length && passwords.length !== 2) current = passwords[0];
    // Confirmation fields often omit autocomplete. Include unmarked fields following the
    // explicit new password, but never an earlier/current-password field.
    const newFields = fresh.length ? passwords.filter(el => fresh.includes(el) ||
      (!el.autocomplete && (fresh[0].compareDocumentPosition(el) & Node.DOCUMENT_POSITION_FOLLOWING))) :
      passwords.length >= 2 ? passwords.slice(current ? 1 : 0) : [];
    return {passwords, user, current, newFields};
  }
  // Sibling forms under a fallback root cannot be told apart, so several password fields there are ambiguous.
  function groupForm(owner, owned) {
    return fallbackRoot(owner) && owned.filter(isPassword).length > 1 ? null : analyze(owned);
  }
  function describe(field) {
    if (!(field instanceof HTMLInputElement) || !eligible(field)) return null;
    const owner = formRoot(field);
    const form = groupForm(owner, inputs(owner).filter(eligible));
    if (!form || (field !== form.user && !form.passwords.includes(field))) return null;
    return {...form, field, kind: !form.passwords.length ? 'username' :
      form.newFields.includes(field) || (!form.current && form.newFields.length) ? 'new' : 'login'};
  }
  function focus(field, suggest = false) {
    clearTimeout(blurTimer);
    if (!enabled) return;
    if (target?.field === field && !suggest) return;
    const form = describe(field);
    if (!form) { if (target) send('blur'); target = null; return; }
    target = {...form, id: String(++sequence)};
    const empty = form.kind === 'new' ? form.newFields.includes(field) && form.newFields.every(el => !el.value) :
      form.current ? !form.current.value : !field.value;
    send('focus', {target: target.id, kind: target.kind, suggest: suggest && empty,
      username: form.user ? form.user.value : lastUsername || null});
  }
  document.addEventListener('focusin', event => focus(event.composedPath()[0]), true);
  document.addEventListener('keyup', event => {
    if (event.isTrusted && event.key === 'Tab') focus(event.composedPath()[0], true);
  }, true);
  document.addEventListener('click', event => {
    clearTimeout(blurTimer);
    const field = event.composedPath()[0];
    if (field instanceof HTMLInputElement) {
      focus(field, event.isTrusted);
    } else if (enabled && target) {
      // A forwarded label click or page focus handler cancels this pending dismissal.
      blurTimer = setTimeout(() => { target = null; send('blur'); }, 0);
    }
  }, true);
  function capture(form, requestId = null) {
    if (!enabled || !form) return;
    const username = form.user?.value || lastUsername;
    if (username) { lastUsername = username; send('username', {username}); }
    const password = form.newFields[0]?.value || form.current?.value || '';
    if (!password || password.length > 4096 || username.length > 1024) return;
    if (form.newFields.length > 1 && form.newFields.some(el => el.value !== password)) return;
    const fingerprint = username + '\u0000' + password;
    if (requestId === null && fingerprint === submitted) return;
    submitted = fingerprint;
    send('save', {username, password, requestId});
    return true;
  }
  function captureInputs(root) {
    const fields = inputs(root).filter(eligible);
    const password = fields.find(isPassword);
    const forms = new Map();
    for (const field of password ? [password] : fields) {
      const owner = formRoot(field);
      if (!forms.has(owner)) {
        const owned = owner === root ? fields : inputs(owner).filter(eligible);
        forms.set(owner, groupForm(owner, owned));
      }
      const form = forms.get(owner);
      if (form && (field === form.user || form.passwords.includes(field))) { capture(form); return; }
    }
  }
  document.addEventListener('submit', event => {
    if (!enabled) return;
    captureInputs(event.target);
  }, true);
  document.addEventListener('click', event => {
    if (!enabled || !event.isTrusted) return;
    const button = event.composedPath().find(el => el instanceof Element && el.matches('button,input[type=submit],input[type=button],[role=button]'));
    // An ordinary <button> reports type "submit" even if its click handler only
    // toggles the form. The submit listener handles actual implicit submissions.
    if (!button || !/submit|login|sign.?in|register|save|next|continue|登录|登入|注册|註冊|保存|儲存|下一步|继续|繼續/i.test(
      (button.getAttribute('type') || '') + ' ' + (button.value || '') + ' ' + button.textContent + ' ' + (button.getAttribute('aria-label') || ''))) return;
    captureInputs(formRoot(button));
  }, true);
  function setValue(field, value) {
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(field, value);
    field.dispatchEvent(new Event('input', {bubbles: true, composed: true}));
    field.dispatchEvent(new Event('change', {bubbles: true}));
  }
  bridge.onmessage = event => {
    const command = JSON.parse(event.data);
    if (command.documentId !== documentId) return;
    if (command.type === 'reset') { target = null; submitted = ''; lastUsername = ''; return; }
    if (command.type === 'config') {
      enabled = command.enabled;
      if (!enabled) { target = null; submitted = ''; lastUsername = ''; }
      return;
    }
    if (!enabled || !target || target.id !== command.target || !visible(target.field)) return;
    // Input handlers may synchronously move focus or replace a form while filling it.
    const form = describe(target.field);
    if (command.type === 'save') {
      if (!form || form.kind !== target.kind || !capture(form, command.requestId)) {
        send('save', {requestId: command.requestId, username: '', password: ''});
      }
      return;
    }
    if (!form || form.kind !== target.kind) return;
    if (command.type === 'fill') {
      if (command.automatic && (form.current?.type === 'text' || form.current?.value ||
          (form.user?.value && form.user.value !== command.username))) return;
      if (command.username && form.user && visible(form.user)) setValue(form.user, command.username);
      if (form.current && visible(form.current) && isPassword(form.current) &&
          (!command.automatic || form.current.type === 'password')) setValue(form.current, command.password);
      lastUsername = command.username;
    } else if (command.type === 'generate') {
      form.newFields.filter(visible).forEach(el => setValue(el, command.password));
    }
  };
  window.addEventListener('pagehide', () => { target = null; submitted = ''; lastUsername = ''; send('leave'); });
  window.addEventListener('pageshow', () => send('ready'));
  send('ready');
})();
