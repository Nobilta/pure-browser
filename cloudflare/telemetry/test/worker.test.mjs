import assert from 'node:assert/strict';
import test from 'node:test';
import { readFileSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';
import { Script } from 'node:vm';
import { computeFingerprint, validateCrash, validatePing } from '../src/worker.js';

const schema = readFileSync(new URL('../schema.sql', import.meta.url), 'utf8');
const migration = readFileSync(new URL('../migrations/0001_version_identity.sql', import.meta.url), 'utf8');

// Keep each test's per-isolate rate window independent, including tests mocking Date.
async function isolatedWorker(t) {
  return (await import(`../src/worker.js?test=${encodeURIComponent(t.name)}`)).default;
}

// Execute the actual schema and numbered D1 statements against a disposable SQLite database.
function createDb(t, initialSchema = schema) {
  const sqlite = new DatabaseSync(':memory:');
  t.after(() => sqlite.close());
  sqlite.exec(initialSchema);
  const runs = [];
  const reads = [];
  return {
    sqlite,
    runs,
    reads,
    prepare(sql) {
      const statement = sqlite.prepare(sql);
      const bound = (params) => ({
        bind(...args) {
          return bound(Object.fromEntries(args.map((value, i) => [i + 1, value])));
        },
        async run() {
          runs.push({ sql, args: Object.values(params) });
          const { changes } = statement.run(params);
          return { success: true, meta: { changes } };
        },
        async all() {
          reads.push(sql);
          return { results: statement.all(params) };
        },
      });
      return bound({});
    },
  };
}

const common = { v: '1.2.0', vc: 118, api: 35, wv: '145', abi: 'arm64-v8a' };
const ping = { ...common, lang: 'zh', daily: true, monthly: false, first: false };
const crash = {
  ...common, kind: 'java_crash', screen: 'settings', exception: 'java.lang.RuntimeException',
  frames: [['com.purebrowser.App', 'onCreate', 42], ['a.b', 'c', -2]],
};

function send(worker, db, report) {
  const path = report.kind ? 'crash' : 'ping';
  return worker.fetch(new Request('https://example.test/v1/' + path, {
    method: 'POST', body: JSON.stringify(report),
  }), { DB: db });
}

test('ping, crash and admin windows are independent and expire after one minute', async (t) => {
  const worker = await isolatedWorker(t);
  const db = createDb(t);
  t.mock.timers.enable({ apis: ['Date'], now: Date.parse('2026-12-29T12:00:00Z') });
  const routes = [
    [() => send(worker, db, ping), 20, 204],
    [() => send(worker, db, crash), 30, 204],
    [() => worker.fetch(new Request('https://example.test/admin/api/summary'), { DB: db }), 60, 401],
  ];
  for (const [request, limit, status] of routes) {
    for (let i = 0; i < limit; i++) assert.equal((await request()).status, status);
    assert.equal((await request()).status, 429);
  }
  t.mock.timers.tick(60_000);
  for (const [request, , status] of routes) assert.equal((await request()).status, status);
});

test('a missing counter falls back to actual capacity in the same write', async (t) => {
  const worker = await isolatedWorker(t);
  const db = createDb(t);
  db.sqlite.exec('DELETE FROM telemetry_row_counts');
  for (const body of [ping, crash]) assert.equal((await send(worker, db, body)).status, 204);
  db.sqlite.exec(`
    WITH RECURSIVE ids(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM ids WHERE i<9999)
    INSERT INTO crash_groups SELECT 'old-'||i,118,'anr','1.2.0','ANR','','[]',34,'145','x86','browser',1,'2026','2026' FROM ids;
  `);
  assert.equal((await send(worker, db, { ...crash, vc: 119 })).status, 503);
  assert.equal((await send(worker, db, crash)).status, 204);
  db.sqlite.exec(schema);
  assert.deepEqual(db.sqlite.prepare('SELECT rows_used FROM telemetry_row_counts ORDER BY metric').all()
    .map(r => r.rows_used), [10000, 1]);
});

test('release names sharing one code count independently, including after an old database upgrade', async (t) => {
  const worker = await isolatedWorker(t);
  const oldSchema = schema.split('CREATE TABLE IF NOT EXISTS telemetry_row_counts')[0]
    .replace('version_code, version_name, android_api', 'version_code, android_api')
    .replace('fingerprint, version_code, version_name', 'fingerprint, version_code')
    .replace(/ CHECK \(.*\),/g, ',');
  const otherPing = { ...ping, v: '2.0' };
  const otherCrash = { ...crash, v: '2.0', screen: 'home' };
  for (const upgrade of [false, true]) {
    const db = createDb(t, upgrade ? oldSchema : schema);
    if (upgrade) {
      db.sqlite.exec(`INSERT INTO crash_groups VALUES ('legacy', 117, 'java_crash', '1.1', 'other',
        'legacy text', 'old format', 34, '145', 'x86', 'browser', 3, '2026', '2026')`);
      db.sqlite.exec(schema);
      assert.equal(db.sqlite.prepare("SELECT rows_used FROM telemetry_row_counts WHERE metric='crash'").get().rows_used, 1);
    }
    for (const body of [otherPing, otherCrash]) assert.equal((await send(worker, db, body)).status, 204);
    if (upgrade) {
      // The new Worker can be deployed before changing the old keys, without mixing labels.
      for (const body of [ping, crash]) assert.equal((await send(worker, db, body)).status, 503);
      db.sqlite.exec('BEGIN;' + migration + 'COMMIT;');
      db.sqlite.exec(schema);
      assert.equal(db.sqlite.prepare("SELECT count FROM crash_groups WHERE fingerprint='legacy'").get().count, 3);
      assert.throws(() => db.sqlite.exec("UPDATE crash_groups SET sample_message='text'"));
      assert.throws(() => db.sqlite.exec("UPDATE crash_groups SET sample_stack='{}'"));
      db.sqlite.exec("DELETE FROM crash_groups WHERE fingerprint='legacy'");
    }
    for (const body of [ping, crash, ping, crash]) assert.equal((await send(worker, db, body)).status, 204);
    assert.deepEqual(db.sqlite.prepare('SELECT * FROM daily_stats ORDER BY version_name').all()
      .map(row => [row.version_name, row.dau]), [['1.2.0', 2], ['2.0', 1]]);
    assert.deepEqual(db.sqlite.prepare('SELECT * FROM crash_groups ORDER BY version_name').all()
      .map(row => [row.version_name, row.count, row.last_screen]), [['1.2.0', 2, 'settings'], ['2.0', 1, 'home']]);
    assert.deepEqual(db.sqlite.prepare('SELECT rows_used FROM telemetry_row_counts').all().map(row => row.rows_used), [2, 2]);
    db.sqlite.exec('DELETE FROM daily_stats; DELETE FROM crash_groups');
    assert.deepEqual(db.sqlite.prepare('SELECT rows_used FROM telemetry_row_counts').all().map(row => row.rows_used), [0, 0]);
  }
});

test('ping and crash require exact keys, types, and bounded common metadata', () => {
  assert.deepEqual(validatePing(ping), { ...ping, daily: 1, monthly: 0, first: 0 });
  for (const bad of [{ daily: false }, { monthly: null }, { first: 1 }, { lang: 'en-US' }]) {
    assert.equal(validatePing({ ...ping, ...bad }), null);
  }
  for (const bad of [
    { unknown: 'extra text' }, { v: 'bad version!' }, { vc: '118' }, { api: 20 }, { api: 99.1 },
    { wv: ['145'] }, { abi: 'arm' }, { v: '1.2.0-beta' }, { v: '1.2.0 ' }, { message: 'private' },
  ]) {
    assert.equal(validatePing({ ...ping, ...bad }), null);
    assert.equal(validateCrash({ ...crash, ...bad }), null);
  }
  for (const [report, validate] of [[ping, validatePing], [crash, validateCrash]]) {
    for (const v of ['0.18', '1.3', '999999999.0.1']) assert.ok(validate({ ...report, v }));
    for (const v of ['1', '01.3', '1.02.3', '1000000000.0', '1.2.3.4']) {
      assert.equal(validate({ ...report, v }), null);
    }
    for (const key in report) {
      const incomplete = { ...report };
      delete incomplete[key];
      assert.equal(validate(incomplete), null);
    }
  }
});

test('only code frames and known error categories survive the wire contract', async () => {
  assert.deepEqual(validateCrash(crash), crash);
  for (const owner of ['cz1', 's80', 'vr2$a']) {
    assert.ok(validateCrash({ ...crash, frames: [[owner, 'a', 10]] }));
  }
  const first = crash.frames[0];
  for (const bad of [
    { message: 'private query' }, { stack: 'at com.purebrowser.App.onCreate(private:42)' },
    { exception: 'other error' }, { screen: 'background' }, { kind: 'arbitrary' },
    { frames: ['private'] }, { frames: [[...first, 'secret.kt']] }, { frames: [first.slice(0, 2)] },
    { frames: [['some.site.example', 'call', 25]] }, { frames: [['abc', 'private query', -1]] },
    { frames: [['abc', 'call', '-1']] }, { frames: [['abc', 'call', -3]] },
    { frames: Array(49).fill(first) }, { frames: [['android.' + 'A'.repeat(160), 'run', 1]] },
  ]) assert.equal(validateCrash({ ...crash, ...bad }), null);
  for (const [kind, exception] of [
    ['anr', 'ANR'], ['native_crash', 'NativeCrash'], ['non_fatal', 'WebViewRenderProcessGone'],
  ]) {
    assert.ok(validateCrash({ ...crash, kind, exception, frames: [] }));
    assert.equal(validateCrash({ ...crash, kind, exception }), null);
    assert.equal(validateCrash({ ...crash, kind, frames: [] }), null);
  }
  const fingerprint = (frames) => computeFingerprint(crash.kind, crash.exception, frames);
  assert.equal(await fingerprint(Array(5).fill(first)), await fingerprint(Array(6).fill(first)));
  assert.notEqual(await fingerprint([first]), await fingerprint([crash.frames[1]]));
});

test('worker routes ping, crash, health, admin security headers, chunked 413, malformed JSON, and scheduled prune', async (t) => {
  const worker = await isolatedWorker(t);
  const db = createDb(t);
  const env = { DB: db, ADMIN_TOKEN: 'top-secret-admin-token' };

  const health = await worker.fetch(new Request('https://pb.net-api.indevs.in/health'), env);
  assert.equal(health.status, 200);

  const adminHtml = await worker.fetch(new Request('https://pb.net-api.indevs.in/admin'), env);
  assert.equal(adminHtml.status, 200);
  const html = await adminHtml.text();
  assert.doesNotThrow(() => new Script(html.split('<script>')[1].split('</script>')[0]));
  assert.ok(!html.includes('sample_message') && !html.includes('sample_stack'));
  assert.equal(adminHtml.headers.get('X-Frame-Options'), 'DENY');
  assert.ok(adminHtml.headers.get('Content-Security-Policy')?.includes("frame-ancestors 'none'"));

  const malformed = await worker.fetch(new Request('https://pb.net-api.indevs.in/v1/ping', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': '10.0.0.10' },
    body: '{bad json',
  }), env);
  assert.equal(malformed.status, 400);

  // Oversized streamed body without Content-Length returns 413.
  const oversizedStream = new ReadableStream({
    start(controller) {
      controller.enqueue(new Uint8Array(4096));
      controller.close();
    },
  });
  const tooBig = await worker.fetch(new Request('https://pb.net-api.indevs.in/v1/ping', {
    method: 'POST',
    headers: { 'CF-Connecting-IP': '10.0.0.11' },
    body: oversizedStream,
    duplex: 'half',
  }), env);
  assert.equal(tooBig.status, 413);

  const pingRes = await worker.fetch(new Request('https://pb.net-api.indevs.in/v1/ping', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': '10.0.0.1' },
    body: JSON.stringify({
      v: '1.2.0', vc: 118, api: 35, wv: '145', abi: 'arm64-v8a', lang: 'zh',
      daily: true, monthly: true, first: true,
    }),
  }), env);
  assert.equal(pingRes.status, 204);
  assert.equal(db.runs.length, 1);
  assert.ok(!JSON.stringify(db.runs[0].args).includes('10.0.0.1'));

  const postCrash = (body) => worker.fetch(new Request('https://pb.net-api.indevs.in/v1/crash', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'CF-Connecting-IP': '10.0.0.2' },
    body: JSON.stringify(body),
  }), env);
  assert.equal((await postCrash({ ...crash, message: 'private query' })).status, 400);
  assert.equal((await postCrash({ ...crash, stack: 'x'.repeat(32768) })).status, 413);
  assert.equal(db.runs.length, 1);
  assert.equal((await postCrash(crash)).status, 204);
  assert.equal(db.runs.length, 2);
  assert.equal(db.runs[1].args[0], await computeFingerprint(crash.kind, crash.exception, crash.frames));
  assert.equal(db.runs[1].args[5], '');
  assert.equal(db.runs[1].args[6], JSON.stringify(crash.frames));
  assert.equal(db.runs[1].args[9], 'arm64-v8a');
  assert.equal((await postCrash(crash)).status, 204);

  const unauth = await worker.fetch(new Request('https://pb.net-api.indevs.in/admin/api/summary'), env);
  assert.equal(unauth.status, 401);

  const wrongTok = await worker.fetch(new Request('https://pb.net-api.indevs.in/admin/api/summary', {
    headers: { Authorization: 'Bearer wrong-token' },
  }), env);
  assert.equal(wrongTok.status, 401);

  const authOk = await worker.fetch(new Request('https://pb.net-api.indevs.in/admin/api/summary', {
    headers: { Authorization: 'Bearer top-secret-admin-token' },
  }), env);
  assert.equal(authOk.status, 200);
  const summary = await authOk.json();
  assert.equal(summary.todayReports, 1);
  assert.equal(summary.monthReports, 1);
  assert.equal(summary.daily[0].first_reports, 1);
  assert.equal(summary.totalEvents, 2);
  assert.equal(summary.crashes.length, 1);
  assert.deepEqual(summary.crashes[0].frames, crash.frames);
  assert.equal(summary.crashes[0].count, 2);
  assert.ok(!('sample_message' in summary.crashes[0]));
  assert.ok(!('sample_stack' in summary.crashes[0]));

  await worker.scheduled({}, env);
  assert.ok(db.runs.some((r) => r.sql.includes("strftime('%Y-%m-%dT%H:%M:%fZ'")));
});

test('UTC summary includes exactly 30 days, all 31 month days and zero on a missing day', async (t) => {
  const worker = await isolatedWorker(t);
  t.mock.timers.enable({ apis: ['Date'], now: Date.parse('2026-12-31T01:23:00Z') });
  const db = createDb(t);
  const env = { DB: db, ADMIN_TOKEN: 'local' };
  const insert = db.sqlite.prepare(
    "INSERT INTO daily_stats VALUES (?, 118, '1.2.0', 34, '145', 'x86', 'en', ?, ?, ?)",
  );
  insert.run('2026-11-30', 111, 111, 111);
  insert.run('2026-12-01', 22, 22, 22);
  insert.run('2026-12-02', 3, 3, 3);
  insert.run('2026-12-30', 4, 2, 1);
  const response = await worker.fetch(new Request('https://pb.net-api.indevs.in/admin/api/summary', {
    headers: { Authorization: 'Bearer local' },
  }), env);
  const summary = await response.json();
  assert.equal(summary.todayReports, 0);
  assert.equal(summary.monthReports, 27);
  assert.equal(summary.daily.length, 2);
  assert.equal(summary.versions[0].dau, 7);
  assert.equal(summary.androidApis[0].dau, 7);
  assert.equal(summary.webviews[0].dau, 7);
  assert.equal(summary.languages[0].dau, 7);
});

test('legacy text and malformed frames are hidden and expired rows are pruned', async (t) => {
  const worker = await isolatedWorker(t);
  const db = createDb(t);
  const env = { DB: db, ADMIN_TOKEN: 'local' };
  // Model an older table without the new CHECK constraints.
  db.sqlite.exec('PRAGMA ignore_check_constraints=ON');
  const add = db.sqlite.prepare(
    `INSERT INTO crash_groups VALUES (?, 118, 'java_crash', '1.2.0', 'java.lang.RuntimeException',
      ?, ?, 34, '145', 'x86', 'browser', 1, '2025-01-01T00:00:00Z', ?)`,
  );
  const today = new Date().toISOString();
  add.run('1111111111111111', 'private diagnostic', '[]', today);
  add.run('2222222222222222', '', 'at secret.java', today);
  add.run('3333333333333333', '', '[["a","private query",5]]', today);
  add.run('4444444444444444', '', '[]', '1999-12-01T00:00:00Z');
  db.sqlite.exec('PRAGMA ignore_check_constraints=OFF');
  db.sqlite.exec("INSERT INTO daily_stats VALUES ('1999-12-01',118,'1.2.0',34,'145','x86','en',1,1,1)");
  await worker.scheduled({}, env);
  assert.equal(db.sqlite.prepare('SELECT count(*) n FROM daily_stats').get().n, 0);
  assert.equal(db.sqlite.prepare('SELECT count(*) n FROM crash_groups').get().n, 3);
  const response = await worker.fetch(new Request('https://pb.net-api.indevs.in/admin/api/summary', {
    headers: { Authorization: 'Bearer local' },
  }), env);
  const summary = await response.json();
  assert.equal(summary.totalEvents, 3);
  assert.deepEqual(summary.crashes, []);
  assert.ok(!JSON.stringify(summary).includes('private'));
});


test('retained buckets keep their label and continue counting at capacity', async (t) => {
  const worker = await isolatedWorker(t);
  const db = createDb(t);
  const env = { DB: db, ADMIN_TOKEN: 'local' };
  const post = (path, body) => worker.fetch(new Request('https://example.test/v1/' + path, {
    method: 'POST', headers: { 'CF-Connecting-IP': 'fixture-capacity' }, body: JSON.stringify(body),
  }), env);
  assert.equal((await post('ping', ping)).status, 204);
  assert.equal((await post('crash', crash)).status, 204);
  assert.deepEqual(db.sqlite.prepare('SELECT rows_used FROM telemetry_row_counts').all().map(r => r.rows_used), [1, 1]);
  db.sqlite.exec("UPDATE telemetry_row_counts SET rows_used=CASE metric WHEN 'daily' THEN 200000 ELSE 10000 END");
  assert.equal((await post('ping', { ...ping, v: '2.0.0' })).status, 503);
  assert.equal((await post('crash', { ...crash, v: '2.0.0' })).status, 503);
  assert.equal((await post('ping', { ...ping, vc: 119 })).status, 503);
  assert.equal((await post('crash', { ...crash, vc: 119 })).status, 503);
  assert.equal((await post('ping', ping)).status, 204);
  assert.equal((await post('crash', crash)).status, 204);
  assert.deepEqual(db.sqlite.prepare('SELECT version_name,dau FROM daily_stats').all().map(r => [r.version_name, r.dau]),
    [['1.2.0', 2]]);
  assert.equal(db.sqlite.prepare('SELECT SUM(count) AS n FROM crash_groups').get().n, 2);
  db.sqlite.exec('DELETE FROM daily_stats; DELETE FROM crash_groups');
  assert.equal((await post('ping', { ...ping, vc: 119 })).status, 204);
  assert.equal((await post('crash', { ...crash, vc: 119 })).status, 204);
  assert.equal(db.sqlite.prepare('SELECT version_code FROM daily_stats').get().version_code, 119);
  assert.equal(db.sqlite.prepare('SELECT version_code FROM crash_groups').get().version_code, 119);
});

test('summary returns the active versions and fills the crash list past hidden legacy rows', async (t) => {
  const worker = await isolatedWorker(t);
  const db = createDb(t);
  const day = new Date().toISOString().slice(0, 10);
  const addVersion = db.sqlite.prepare("INSERT INTO daily_stats VALUES (?, ?, '1.0.0', 34, '145', 'x86', 'en', ?, 0, 0)");
  const addCrash = db.sqlite.prepare(
    "INSERT INTO crash_groups VALUES (?,118,'java_crash','1.2.0','java.lang.RuntimeException','',?,34,'145','x86','browser',1,?,?)",
  );
  for (let i = 1; i <= 55; i++) addVersion.run(day, i, i);
  addCrash.run('kept', JSON.stringify(crash.frames), day, day);
  for (let i = 0; i < 55; i++) addCrash.run('legacy-' + i, '["legacy"]', day, day);
  const response = await worker.fetch(new Request('https://example.test/admin/api/summary', {
    headers: { Authorization: 'Bearer local' },
  }), { DB: db, ADMIN_TOKEN: 'local' });
  const summary = await response.json();
  assert.equal(summary.versions.length, 50);
  assert.equal(summary.versions.at(-1).version_code, 6);
  assert.deepEqual(summary.crashes.map(row => row.fingerprint), ['kept']);
  assert.equal(summary.totalEvents, 56);
});

test('summary stops scanning after one retention window of malformed legacy groups', async (t) => {
  const worker = await isolatedWorker(t);
  const db = createDb(t);
  db.sqlite.exec(`
    WITH RECURSIVE ids(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM ids WHERE i<10100)
    INSERT INTO crash_groups SELECT 'old-'||i,118,'anr','1.2.0','ANR','','[0]',34,'145','x86','browser',1,'2026','2026' FROM ids;
  `);
  const response = await worker.fetch(new Request('https://example.test/admin/api/summary', {
    headers: { Authorization: 'Bearer local' },
  }), { DB: db, ADMIN_TOKEN: 'local' });
  const summary = await response.json();
  assert.equal(summary.totalEvents, 10100);
  assert.deepEqual(summary.crashes, []);
  assert.ok(db.reads.length <= 48);
});

async function openDashboard(t, fetch) {
  const worker = await isolatedWorker(t);
  const response = await worker.fetch(new Request('https://example.test/admin'), {});
  const script = (await response.text()).match(/<script>([\s\S]*?)<\/script>/)[1];
  const elements = Object.fromEntries(['tok', 'status', 'out', 'load', 'clear'].map(id => [id, {}]));
  const storage = new Map();
  new Script(script).runInNewContext({
    document: { getElementById: id => elements[id] },
    sessionStorage: {
      getItem: key => storage.get(key),
      setItem: (key, value) => storage.set(key, value),
      removeItem: key => storage.delete(key),
    },
    fetch,
  });
  return { elements, storage };
}

test('dashboard renders the summary with escaped text and frames', async (t) => {
  const { elements } = await openDashboard(t, () => Response.json({
    generatedAt: '2026-12-31', todayReports: 5, monthReports: 4, totalEvents: 2,
    daily: [{ day: '2026-12-31', dau: 5, mau: 4, first_reports: 1 }],
    versions: [{ version_name: "a&b<>'\"" }], androidApis: [], webviews: [], languages: [],
    crashes: [{ kind: 'java_crash', frames: [['com.purebrowser.App', '<init>', 42]] }],
  }));
  elements.tok.value = 'local';
  await elements.load.onclick();
  assert.match(elements.out.innerHTML, /a&amp;b&lt;&gt;&#39;&quot;/);
  assert.match(elements.out.innerHTML, /App\.&lt;init&gt; \(42\)/);
  assert.ok(!elements.out.innerHTML.includes('<init>'));
});

test('dashboard keeps a saved token on temporary failures and clears it on rejection', async (t) => {
  let status = 429;
  const { elements, storage } = await openDashboard(t, () => new Response(null, { status }));
  elements.tok.value = 'local';
  storage.set('pb_admin_token', 'local');
  for (status of [429, 503]) {
    await elements.load.onclick();
    assert.equal(storage.get('pb_admin_token'), 'local');
    assert.match(elements.status.textContent, new RegExp(String(status)));
  }
  status = 401;
  await elements.load.onclick();
  assert.equal(storage.size, 0);
});

test('logging out while the dashboard loads keeps the token and report cleared', async (t) => {
  const pendingFetch = Promise.withResolvers();
  const { elements, storage } = await openDashboard(t, () => pendingFetch.promise);

  elements.tok.value = 'test-token';
  const load = elements.load.onclick();
  elements.clear.onclick();
  pendingFetch.resolve(Response.json({
    daily: [], versions: [], androidApis: [], webviews: [], languages: [], crashes: [],
  }));
  await load;
  assert.equal(storage.size, 0);
  assert.equal(elements.out.innerHTML, '');
  assert.equal(elements.status.textContent, '');
});
