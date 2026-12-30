/**
 * Pure Browser anonymous crash & version telemetry Worker.
 *
 * Privacy contract:
 * - Never writes client IP addresses to D1 or console logs.
 * - Accepts no device identifiers, browsing URLs, titles, cookies, or user content.
 * - Only accepts enumerated errors and bounded structured frames, never diagnostic text.
 */

const MAX_PING_BYTES = 2048;
const MAX_CRASH_BYTES = 32768;
const MAX_FRAMES = 48;

const ALLOWED_ABIS = new Set(['arm64-v8a', 'armeabi-v7a', 'x86_64', 'x86', 'unknown']);
const ALLOWED_LANGS = new Set(['zh', 'zh-Hant', 'en', 'other']);
const ALLOWED_SCREENS = new Set([
  'browser', 'home', 'settings', 'cloud_sync', 'downloads', 'bookmarks',
  'history', 'tabs', 'reader', 'translation', 'devtools', 'passwords',
  'scripts', 'filters', 'unknown',
]);

// Keep the wire contract in sync with Android's TelemetrySanitizer.
const COMMON_FIELDS = ['v', 'vc', 'api', 'wv', 'abi'];
const PING_FIELDS = [...COMMON_FIELDS, 'lang', 'daily', 'monthly', 'first'];
const CRASH_FIELDS = [...COMMON_FIELDS, 'screen', 'kind', 'exception', 'frames'];
const JAVA_TYPES = new Set([
  'java.lang.IllegalArgumentException', 'java.lang.IllegalStateException',
  'java.lang.NullPointerException', 'java.lang.IndexOutOfBoundsException',
  'java.lang.ArrayIndexOutOfBoundsException', 'java.lang.ClassCastException',
  'java.lang.RuntimeException', 'java.lang.OutOfMemoryError', 'java.lang.StackOverflowError',
  'java.lang.UnsupportedOperationException', 'java.lang.SecurityException',
  'android.database.sqlite.SQLiteException', 'android.view.WindowManager$BadTokenException',
  'java.io.IOException', 'java.util.ConcurrentModificationException', 'other',
]);
const OTHER_KINDS = new Map([
  ['native_crash', 'NativeCrash'], ['anr', 'ANR'], ['non_fatal', 'WebViewRenderProcessGone'],
]);
const VERSION_NAME_RE = /^(?:0|[1-9][0-9]{0,8})(?:\.(?:0|[1-9][0-9]{0,8})){1,2}$/;
const WEBVIEW_MAJOR_RE = /^(?:[0-9]{1,4}|unknown)$/;
const OWNER_RE = /^(?:(?:com\.purebrowser|android|androidx|java|javax|kotlin|kotlinx|okhttp3|okio|org\.chromium)\.(?:[A-Za-z_$][A-Za-z0-9_$]*\.)*[A-Za-z_$][A-Za-z0-9_$]*|[A-Za-z][A-Za-z0-9]{0,3}(?:\$[A-Za-z0-9]{1,3})?(?:\.[A-Za-z][A-Za-z0-9]{0,3}(?:\$[A-Za-z0-9]{1,3})?)?)$/;
const METHOD_RE = /^(?:[A-Za-z_$][A-Za-z0-9_$-]*|<init>|<clinit>)$/;

// In-memory per-isolate burst guard (ephemeral, never persisted, never logged).
const rateBuckets = new Map();
const RATE_WINDOW_MS = 60_000;
const RATE_MAX_BUCKETS = 4096;
const RATE_LIMIT_PING = 20;
const RATE_LIMIT_CRASH = 30;
const RATE_LIMIT_ADMIN = 60;
const MAX_DAILY_BUCKETS = 200_000;
const MAX_CRASH_GROUPS = 10_000;
const SUMMARY_LIMIT = 50;

export async function sha256Hex(text) {
  const bytes = new TextEncoder().encode(text);
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, '0')).join('');
}

export async function computeFingerprint(kind, exceptionClass, frames) {
  const full = await sha256Hex(JSON.stringify([kind, exceptionClass, frames.slice(0, 5)]));
  return full.slice(0, 16);
}

function validReport(body, fields) {
  return body !== null && typeof body === 'object' && !Array.isArray(body) &&
    Object.keys(body).length === fields.length && fields.every((key) => Object.hasOwn(body, key)) &&
    typeof body.v === 'string' && VERSION_NAME_RE.test(body.v) &&
    Number.isInteger(body.vc) && body.vc >= 1 && body.vc <= 1_000_000 &&
    Number.isInteger(body.api) && body.api >= 29 && body.api <= 99 &&
    typeof body.wv === 'string' && WEBVIEW_MAJOR_RE.test(body.wv) && ALLOWED_ABIS.has(body.abi);
}

export function validatePing(body) {
  if (!validReport(body, PING_FIELDS) || !ALLOWED_LANGS.has(body.lang) || body.daily !== true ||
      typeof body.monthly !== 'boolean' || typeof body.first !== 'boolean') return null;
  return { ...body, daily: 1, monthly: Number(body.monthly), first: Number(body.first) };
}

function validFrame(frame) {
  if (!Array.isArray(frame) || frame.length !== 3) return false;
  const [owner, method, line] = frame;
  return typeof owner === 'string' && owner.length <= 160 && OWNER_RE.test(owner) &&
    typeof method === 'string' && method.length <= 100 && METHOD_RE.test(method) &&
    Number.isInteger(line) && line >= -2 && line <= 10_000_000;
}

export function validateCrash(body) {
  if (!validReport(body, CRASH_FIELDS) || !ALLOWED_SCREENS.has(body.screen)) return null;
  const { kind, exception, frames } = body;
  if (!Array.isArray(frames) || frames.length > MAX_FRAMES) return null;
  if (kind === 'java_crash') {
    if (!JAVA_TYPES.has(exception) || !frames.every(validFrame)) return null;
  } else if (!OTHER_KINDS.has(kind) || OTHER_KINDS.get(kind) !== exception || frames.length !== 0) {
    return null;
  }
  return body;
}

/** Streams request body incrementally so chunked oversized requests abort before buffering in RAM. */
async function readJsonBounded(request, maxBytes) {
  const len = Number(request.headers.get('content-length') || '0');
  if (Number.isFinite(len) && len > maxBytes) return { error: 413 };
  if (!request.body) return { error: 400 };
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value) continue;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel().catch(() => {});
        return { error: 413 };
      }
      chunks.push(value);
    }
  } catch {
    return { error: 400 };
  }
  if (total === 0) return { error: 400 };
  const combined = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    combined.set(chunk, offset);
    offset += chunk.byteLength;
  }
  try {
    const text = new TextDecoder('utf-8', { fatal: true }).decode(combined);
    return { data: JSON.parse(text) };
  } catch {
    return { error: 400 };
  }
}

function checkRateLimit(bucketKey, limit) {
  const now = Date.now();
  if (rateBuckets.size >= RATE_MAX_BUCKETS) {
    for (const [k, v] of rateBuckets) {
      if (now - v.start >= RATE_WINDOW_MS) rateBuckets.delete(k);
    }
    while (rateBuckets.size >= RATE_MAX_BUCKETS) {
      const oldestKey = rateBuckets.keys().next().value;
      if (oldestKey === undefined) break;
      rateBuckets.delete(oldestKey);
    }
  }
  const entry = rateBuckets.get(bucketKey);
  if (!entry || now - entry.start >= RATE_WINDOW_MS) {
    rateBuckets.delete(bucketKey);
    rateBuckets.set(bucketKey, { start: now, count: 1 });
    return true;
  }
  if (entry.count >= limit) return false;
  entry.count += 1;
  return true;
}

async function constantTimeEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length === 0 || b.length === 0) return false;
  const ha = await sha256Hex(a);
  const hb = await sha256Hex(b);
  let diff = 0;
  for (let i = 0; i < ha.length; i++) diff |= ha.charCodeAt(i) ^ hb.charCodeAt(i);
  return diff === 0;
}

function securityHeaders(contentType = null) {
  const headers = {
    'X-Content-Type-Options': 'nosniff',
    'X-Frame-Options': 'DENY',
    'Referrer-Policy': 'no-referrer',
    'Cache-Control': 'no-store',
  };
  if (contentType) headers['Content-Type'] = contentType;
  return headers;
}

// A missing counter row must not open unlimited capacity. Count the retained rows
// in the same statement until the next schema initialization restores the counter.
// Targetless UPSERTs also work on pre-migration keys, where the version guard
// prevents one label from overwriting or incrementing another label's group.
async function writeReport(statement) {
  const { meta } = await statement.run();
  return new Response(null, { status: meta.changes > 0 ? 204 : 503, headers: securityHeaders() });
}

async function handlePing(request, env) {
  const parsed = await readJsonBounded(request, MAX_PING_BYTES);
  if (parsed.error) return new Response(null, { status: parsed.error, headers: securityHeaders() });
  const ping = validatePing(parsed.data);
  if (!ping) return new Response(null, { status: 400, headers: securityHeaders() });

  const day = new Date().toISOString().slice(0, 10);
  return writeReport(env.DB.prepare(
    `INSERT INTO daily_stats (day, version_code, version_name, android_api, webview_major, abi, lang, dau, mau, first_installs)
     SELECT ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10
     WHERE COALESCE((SELECT rows_used FROM telemetry_row_counts WHERE metric = 'daily'),
                    (SELECT COUNT(*) FROM daily_stats)) < ${MAX_DAILY_BUCKETS}
        OR EXISTS (SELECT 1 FROM daily_stats WHERE day=?1 AND version_code=?2 AND version_name=?3 AND android_api=?4
                   AND webview_major=?5 AND abi=?6 AND lang=?7)
     ON CONFLICT DO UPDATE SET
       dau = dau + excluded.dau,
       mau = mau + excluded.mau,
       first_installs = first_installs + excluded.first_installs
       WHERE daily_stats.version_name = excluded.version_name`,
  ).bind(day, ping.vc, ping.v, ping.api, ping.wv, ping.abi, ping.lang, ping.daily, ping.monthly, ping.first));
}

async function handleCrash(request, env) {
  const parsed = await readJsonBounded(request, MAX_CRASH_BYTES);
  if (parsed.error) return new Response(null, { status: parsed.error, headers: securityHeaders() });
  const crash = validateCrash(parsed.data);
  if (!crash) return new Response(null, { status: 400, headers: securityHeaders() });

  const fingerprint = await computeFingerprint(crash.kind, crash.exception, crash.frames);
  const nowIso = new Date().toISOString();
  return writeReport(env.DB.prepare(
    `INSERT INTO crash_groups (
       fingerprint, version_code, kind, version_name, exception_class,
       sample_message, sample_stack, android_api, webview_major, abi, last_screen,
       count, first_seen, last_seen
     ) SELECT ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, 1, ?12, ?12
     WHERE COALESCE((SELECT rows_used FROM telemetry_row_counts WHERE metric = 'crash'),
                    (SELECT COUNT(*) FROM crash_groups)) < ${MAX_CRASH_GROUPS}
        OR EXISTS (SELECT 1 FROM crash_groups WHERE fingerprint=?1 AND version_code=?2 AND version_name=?4)
     ON CONFLICT DO UPDATE SET
       count = count + 1,
       last_seen = excluded.last_seen,
       android_api = excluded.android_api,
       webview_major = excluded.webview_major,
       abi = excluded.abi,
       last_screen = excluded.last_screen,
       sample_message = '',
       sample_stack = excluded.sample_stack
       WHERE crash_groups.version_name = excluded.version_name`,
  )
    .bind(
      fingerprint,
      crash.vc,
      crash.kind,
      crash.v,
      crash.exception,
      '', // Keep the original NOT NULL D1 column empty on existing installations.
      JSON.stringify(crash.frames),
      crash.api,
      crash.wv,
      crash.abi,
      crash.screen,
      nowIso,
    ));
}

// An existing D1 database may contain legacy records. Never return free-form fields.
function publicCrash(row) {
  let frames;
  try { frames = JSON.parse(row.sample_stack); } catch { return null; }
  const parsed = validateCrash({
    kind: row.kind, v: row.version_name, vc: row.version_code, api: row.android_api,
    wv: row.webview_major, abi: row.abi, screen: row.last_screen, exception: row.exception_class, frames,
  });
  if (!parsed) return null;
  const { sample_stack, ...safe } = row;
  return { ...safe, frames };
}

// Old rows can pass the SQL prefilter and still fail validation of individual frames.
async function recentCrashes(db) {
  const crashes = [];
  let cursor;
  // Normally one page. Bound work even if a legacy database exceeds today's cap.
  for (let scanned = 0; scanned < MAX_CRASH_GROUPS;) {
    const pageSize = Math.min(cursor ? 250 : SUMMARY_LIMIT, MAX_CRASH_GROUPS - scanned);
    const query = db.prepare(
      `SELECT rowid AS cursor_id, fingerprint, version_code, version_name, kind, exception_class,
              sample_stack, android_api, webview_major, abi, last_screen, count, first_seen, last_seen
       FROM crash_groups
       WHERE sample_message = '' AND substr(sample_stack, 1, 1) = '[' AND length(sample_stack) <= ${MAX_CRASH_BYTES}
       ${cursor ? 'AND (last_seen, count, rowid) < (?1, ?2, ?3)' : ''}
       ORDER BY last_seen DESC, count DESC, rowid DESC
       LIMIT ${pageSize}`,
    );
    const page = await (cursor ? query.bind(cursor.last_seen, cursor.count, cursor.cursor_id) : query).all();
    const rows = page.results || [];
    for (const { cursor_id, ...row } of rows) {
      const sample = publicCrash(row);
      if (sample) crashes.push(sample);
      if (crashes.length === SUMMARY_LIMIT) return crashes;
    }
    if (rows.length < pageSize) break;
    scanned += rows.length;
    cursor = rows.at(-1);
  }
  return crashes;
}

async function handleAdminSummary(request, env) {
  const auth = request.headers.get('authorization') || '';
  const token = auth.startsWith('Bearer ') ? auth.slice(7).trim() : '';
  if (!env.ADMIN_TOKEN || !(await constantTimeEqual(token, env.ADMIN_TOKEN))) {
    return new Response(JSON.stringify({ error: 'unauthorized' }), {
      status: 401,
      headers: securityHeaders('application/json; charset=utf-8'),
    });
  }

  const generatedAt = new Date().toISOString();
  const day = generatedAt.slice(0, 10);
  const [dailyRows, versionRows, apiRows, webviewRows, langRows, crashes, crashTotalRow, monthRow] = await Promise.all([
    env.DB.prepare(
      `SELECT day, SUM(dau) AS dau, SUM(mau) AS mau, SUM(first_installs) AS first_reports
       FROM daily_stats
       WHERE day BETWEEN date(?1, '-29 days') AND ?1
       GROUP BY day
       ORDER BY day DESC`,
    ).bind(day).all(),
    env.DB.prepare(
      `SELECT version_code, version_name, SUM(dau) AS dau, SUM(mau) AS mau
       FROM daily_stats
       WHERE day BETWEEN date(?1, '-29 days') AND ?1
       GROUP BY version_code, version_name
       ORDER BY dau DESC, version_code DESC, version_name
       LIMIT ${SUMMARY_LIMIT}`,
    ).bind(day).all(),
    env.DB.prepare(
      `SELECT android_api, SUM(dau) AS dau
       FROM daily_stats
       WHERE day BETWEEN date(?1, '-29 days') AND ?1
       GROUP BY android_api
       ORDER BY dau DESC`,
    ).bind(day).all(),
    env.DB.prepare(
      `SELECT webview_major, SUM(dau) AS dau
       FROM daily_stats
       WHERE day BETWEEN date(?1, '-29 days') AND ?1
       GROUP BY webview_major
       ORDER BY dau DESC
       LIMIT 20`,
    ).bind(day).all(),
    env.DB.prepare(
      `SELECT lang, SUM(dau) AS dau
       FROM daily_stats
       WHERE day BETWEEN date(?1, '-29 days') AND ?1
       GROUP BY lang
       ORDER BY dau DESC`,
    ).bind(day).all(),
    recentCrashes(env.DB),
    env.DB.prepare('SELECT COALESCE(SUM(count), 0) AS total FROM crash_groups').all(),
    env.DB.prepare(
      `SELECT COALESCE(SUM(mau), 0) AS total FROM daily_stats
       WHERE day BETWEEN date(?1, 'start of month') AND ?1`,
    ).bind(day).all(),
  ]);

  const daily = dailyRows.results || [];
  const today = daily.find((row) => row.day === day);
  return new Response(
    JSON.stringify({
      generatedAt,
      todayReports: Number(today?.dau || 0),
      monthReports: Number(monthRow.results?.[0]?.total || 0),
      daily,
      versions: versionRows.results || [],
      androidApis: apiRows.results || [],
      webviews: webviewRows.results || [],
      languages: langRows.results || [],
      crashes,
      totalEvents: Number(crashTotalRow.results?.[0]?.total || 0),
    }),
    { status: 200, headers: securityHeaders('application/json; charset=utf-8') },
  );
}

const ADMIN_HTML = `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>Pure Browser Telemetry</title>
<style>
  :root { color-scheme: light dark; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; }
  body { max-width: 980px; margin: 0 auto; padding: 20px 16px 48px; line-height: 1.5; }
  h1, h2 { margin: 20px 0 10px; }
  .bar { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; margin-bottom: 16px; }
  input { padding: 8px 10px; min-width: 260px; font-size: 14px; }
  button { padding: 8px 14px; font-size: 14px; cursor: pointer; }
  .cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 10px; margin: 12px 0; }
  .card { border: 1px solid color-mix(in srgb, currentColor 18%, transparent); border-radius: 10px; padding: 12px; }
  .num { font-size: 26px; font-weight: 700; }
  .muted { opacity: 0.7; font-size: 12px; }
  table { width: 100%; border-collapse: collapse; margin: 8px 0 20px; font-size: 13px; }
  th, td { text-align: left; padding: 6px 8px; border-bottom: 1px solid color-mix(in srgb, currentColor 14%, transparent); vertical-align: top; }
  pre { white-space: pre-wrap; word-break: break-word; font-size: 12px; padding: 10px; border-radius: 8px; background: color-mix(in srgb, currentColor 7%, transparent); max-height: 360px; overflow: auto; }
  details { margin: 4px 0; }
  .err { color: #c62828; }
</style>
</head>
<body>
  <h1>Pure Browser 匿名统计与崩溃看板</h1>
  <div class="bar">
    <input id="tok" type="password" placeholder="输入 ADMIN_TOKEN" />
    <button id="load">加载</button>
    <button id="clear">退出</button>
    <span id="status" class="muted"></span>
  </div>
  <div id="out"></div>
<script>
const tokInput = document.getElementById('tok');
const statusEl = document.getElementById('status');
const outEl = document.getElementById('out');
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
tokInput.value = sessionStorage.getItem('pb_admin_token') || '';
let loadGeneration = 0;
async function load() {
  const generation = ++loadGeneration;
  outEl.innerHTML = '';
  const token = tokInput.value.trim();
  if (!token) { statusEl.textContent = '请输入 ADMIN_TOKEN'; return; }
  statusEl.textContent = '加载中...';
  try {
    const res = await fetch('/admin/api/summary', { headers: { Authorization: 'Bearer ' + token } });
    if (generation !== loadGeneration) return;
    if (!res.ok) {
      const rejected = res.status === 401 || res.status === 403;
      if (rejected) sessionStorage.removeItem('pb_admin_token');
      statusEl.textContent = (rejected ? '鉴权失败' : '请求失败，请稍后重试') + ' (' + res.status + ')';
      return;
    }
    const d = await res.json();
    if (generation !== loadGeneration) return;
    sessionStorage.setItem('pb_admin_token', token);
    statusEl.textContent = '更新时间: ' + d.generatedAt;
    const firstReports = d.daily.reduce((sum, row) => sum + Number(row.first_reports || 0), 0);
    const tbl = (cols, rows) => '<table><thead><tr>' + cols.map((c) => '<th>' + esc(c) + '</th>').join('') + '</tr></thead><tbody>' +
      rows.map((r) => '<tr>' + r.map((v) => '<td>' + v + '</td>').join('') + '</tr>').join('') + '</tbody></table>';
    outEl.innerHTML =
      '<div class="cards">' +
        '<div class="card"><div class="muted">今日上报 (UTC)</div><div class="num">' + esc(d.todayReports) + '</div></div>' +
        '<div class="card"><div class="muted">本月首报</div><div class="num">' + esc(d.monthReports) + '</div></div>' +
        '<div class="card"><div class="muted">近 30 天本地首次上报</div><div class="num">' + esc(firstReports) + '</div></div>' +
        '<div class="card"><div class="muted">保留的崩溃及异常总次数</div><div class="num">' + esc(d.totalEvents) + '</div></div>' +
      '</div>' +
      '<h2>近 30 天上报 (UTC)</h2><p class="muted">计数由客户端按本地记录标记，未使用设备标识去重。升级或清除数据后也可能出现本地首次上报。</p>' + tbl(['日期', '当日上报', '当月首报', '本地首次上报'], d.daily.map((r) => [esc(r.day), esc(r.dau), esc(r.mau), esc(r.first_reports)])) +
      '<h2>版本分布 (近 30 天)</h2>' + tbl(['版本', '版本号', '上报人日', '当月首报次数'], d.versions.map((r) => [esc(r.version_name), esc(r.version_code), esc(r.dau), esc(r.mau)])) +
      '<h2>Android API / WebView / 语言 (近 30 天)</h2>' +
      tbl(['Android API', '上报人日'], d.androidApis.map((r) => ['API ' + esc(r.android_api), esc(r.dau)])) +
      tbl(['WebView 主版本', '上报人日'], d.webviews.map((r) => [esc(r.webview_major), esc(r.dau)])) +
      tbl(['语言', '上报人日'], d.languages.map((r) => [esc(r.lang), esc(r.dau)])) +
      '<h2>最近崩溃 / 异常 (Top 50)</h2>' +
      (d.crashes.length === 0 ? '<p class="muted">暂无崩溃记录</p>' : d.crashes.map((c) =>
        '<div class="card" style="margin-bottom:10px">' +
        '<div><strong>[' + esc(c.kind) + '] ' + esc(c.exception_class) + '</strong> × ' + esc(c.count) + '</div>' +
        '<div class="muted">v' + esc(c.version_name) + ' (' + esc(c.version_code) + ') · API ' + esc(c.android_api) +
        ' · WebView ' + esc(c.webview_major) + ' · ' + esc(c.abi || 'unknown') + ' · 页面 ' + esc(c.last_screen) +
        ' · 指纹 ' + esc(c.fingerprint) + ' · 最近 ' + esc(c.last_seen) + '</div>' +
        (c.frames.length ? '<details><summary>查看调用栈</summary><pre>' +
          esc(c.frames.map(([owner, method, line]) => owner + '.' + method + ' (' + line + ')').join('\\n')) +
          '</pre></details>' : '') +
        '</div>'
      ).join(''));
  } catch (e) {
    if (generation !== loadGeneration) return;
    statusEl.innerHTML = '<span class="err">请求失败</span>';
  }
}
document.getElementById('load').onclick = load;
document.getElementById('clear').onclick = () => {
  ++loadGeneration;
  sessionStorage.removeItem('pb_admin_token');
  tokInput.value = '';
  outEl.innerHTML = '';
  statusEl.textContent = '';
};
if (tokInput.value) load();
</script>
</body>
</html>`;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;
    const method = request.method.toUpperCase();

    if (method === 'GET' && path === '/health') {
      return new Response(JSON.stringify({ ok: true }), {
        status: 200,
        headers: securityHeaders('application/json; charset=utf-8'),
      });
    }

    // Ephemeral rate-limit key; IP is hashed in memory with current day and never persisted/logged.
    const rawIp = request.headers.get('cf-connecting-ip') || 'local';
    const daySalt = new Date().toISOString().slice(0, 10);
    const rateKeyPrefix = (await sha256Hex(`${daySalt}:${rawIp}`)).slice(0, 16);

    if (method === 'POST' && path === '/v1/ping') {
      if (!checkRateLimit(`p:${rateKeyPrefix}`, RATE_LIMIT_PING)) {
        return new Response(null, { status: 429, headers: securityHeaders() });
      }
      return handlePing(request, env);
    }

    if (method === 'POST' && path === '/v1/crash') {
      if (!checkRateLimit(`c:${rateKeyPrefix}`, RATE_LIMIT_CRASH)) {
        return new Response(null, { status: 429, headers: securityHeaders() });
      }
      return handleCrash(request, env);
    }

    if (method === 'GET' && path === '/admin') {
      return new Response(ADMIN_HTML, {
        status: 200,
        headers: {
          ...securityHeaders('text/html; charset=utf-8'),
          'Content-Security-Policy': "default-src 'none'; frame-ancestors 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'",
        },
      });
    }

    if (method === 'GET' && path === '/admin/api/summary') {
      if (!checkRateLimit(`a:${rateKeyPrefix}`, RATE_LIMIT_ADMIN)) {
        return new Response(null, { status: 429, headers: securityHeaders() });
      }
      return handleAdminSummary(request, env);
    }

    return new Response(null, { status: 404, headers: securityHeaders() });
  },

  async scheduled(_controller, env) {
    await Promise.all([
      env.DB.prepare("DELETE FROM crash_groups WHERE last_seen < strftime('%Y-%m-%dT%H:%M:%fZ', 'now', '-90 days')").run(),
      env.DB.prepare("DELETE FROM daily_stats WHERE day < date('now', '-400 days')").run(),
    ]);
  },
};
