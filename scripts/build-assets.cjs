// Generate the packaged assets; source scripts and third-party notices stay readable.
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { spawnSync } = require('node:child_process');
const { minify } = require('../validation/node_modules/terser');
const root = path.resolve(__dirname, '..');
const sourceDir = path.join(root, 'app/src/main/assets');
const outputDir = path.resolve(process.argv[2] || path.join(root, 'app/build/generated/browserAssets'));
const pythonCommand = process.argv[3] || process.env.PYTHON || (process.platform === 'win32' ? 'python' : 'python3');
const expressions = new Set(['cosmetic-style.js', 'devtools-capture.js', 'element-picker.js', 'playback-probe.js', 'userscript-runtime.js']);
function sourceAssets() {
  const result = spawnSync(pythonCommand, [path.join(root, 'release/source.py'), '--list-browser-assets'], {
    cwd: root, encoding: 'utf8', maxBuffer: 16 * 1024 * 1024,
  });
  if (result.error) throw result.error;
  if (result.status !== 0) throw new Error('Asset source preflight failed:\n' + (result.stderr || result.stdout));
  return JSON.parse(result.stdout);
}
async function build() {
  const assets = sourceAssets();
  fs.rmSync(outputDir, { recursive: true, force: true });
  fs.mkdirSync(outputDir, { recursive: true });
  for (const relative of assets) {
    const parts = relative.split('/');
    const input = path.join(sourceDir, ...parts), output = path.join(outputDir, ...parts);
    fs.mkdirSync(path.dirname(output), { recursive: true });
    if (relative.includes('/') || !relative.endsWith('.js')) { fs.copyFileSync(input, output); continue; }
    const source = fs.readFileSync(input, 'utf8');
    const expression = expressions.has(relative);
    const result = await minify(expression ? source.trim().replace(/;$/, '') : source, {
      compress: { defaults: true, unsafe: false, toplevel: false, expression: true },
      mangle: { toplevel: false }, keep_fnames: true, keep_classnames: true,
      format: { comments: /@license|@preserve|copyright|licensed|Apache|Mozilla|Arc90|code is heavily based/i },
    });
    let generated = expression ? '(' + result.code.replace(/;$/, '') + ')' : result.code;
    if (relative === 'readability.js') generated = '/* Modified by Pure Browser: minified with Terser. */\n' + source.match(/^(?:\s*\/\*[\s\S]*?\*\/)+/)[0] + '\n' + generated;
    new vm.Script(expression ? '(' + generated + ')' : generated, { filename: relative });
    fs.writeFileSync(output, generated + '\n');
  }
}
build().catch(error => { console.error(error); process.exitCode = 1; });
