const { readAsset } = require('./assets.cjs');
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { JSDOM } = require('jsdom');
const fixture = fs.readFileSync(path.join(__dirname, '../fixtures/reader-fixture.html'), 'utf8');

function source(html = fixture) {
  return new JSDOM(html, {url: 'https://example.test/article', runScripts: 'outside-only'});
}

function extract(w) {
  return w.eval(['(function () { var module;', readAsset('readability.js'), readAsset('reader-text.js'),
    readAsset('reader-extract.js'), 'return __pureReaderExtract(); })()'].join('\n'));
}

test('extraction leaves the live DOM, styles, title, forms and iframe untouched', () => {
  const dom = source(), w = dom.window;
  try {
    w.document.title = '';
    const input = w.document.createElement('input'); input.value = 'unsaved draft'; w.document.body.append(input);
    const iframe = w.document.createElement('iframe'); w.document.body.append(iframe);
    iframe.contentDocument.body.textContent = 'frame draft';
    const frame = iframe.contentWindow, body = w.document.body;
    const before = w.document.documentElement.outerHTML;
    const article = extract(w);
    assert.ok(article.content.includes('Pure Browser renders an article'));
    assert.equal(article.language, 'en');
    assert.equal(w.document.documentElement.outerHTML, before);
    assert.equal(w.document.body, body);
    assert.equal(input.value, 'unsaved draft');
    assert.equal(iframe.contentWindow, frame);
    assert.equal(frame.document.body.textContent, 'frame draft');
    assert.equal(w.document.title, '');
    assert.equal(w.__pureReaderState, undefined);
    assert.equal(w.__pureReaderExtract, undefined);
    assert.equal(w.__pureReaderParagraphs, undefined);
    const pageFunction = () => { throw new Error('page binding called'); };
    w.__pureReaderExtract = w.__pureReaderParagraphs = pageFunction;
    assert.equal(extract(w).content, article.content);
    assert.equal(w.__pureReaderExtract, pageFunction);
    assert.equal(w.__pureReaderParagraphs, pageFunction);
    assert.equal(w.document.querySelector('#__pure_reader'), null);
  } finally { w.close(); }
});

test('extracted markup drops page execution and resolves article resources', () => {
  const dom = source(), w = dom.window;
  try {
    const paragraph = w.document.querySelector('p');
    paragraph.innerHTML += '<a href="javascript:alert(1)" onclick="alert(1)">bad</a>' +
      '<a href="/next">next</a><img src="/image.png" onerror="alert(1)"><iframe src="/frame"></iframe>';
    const result = extract(w);
    assert.doesNotMatch(result.content, /javascript:|onerror|onclick|<iframe|<script|<style/i);
    assert.match(result.content, /https:\/\/example.test\/image.png/);
    assert.match(result.content, /https:\/\/example.test\/next/);
  } finally { w.close(); }
});

test('isolated reader applies typography and highlights the extracted speech paragraphs', () => {
  const sourceDom = source(), article = extract(sourceDom.window);
  const dom = new JSDOM('<html lang="en"><head><style id="reader-style"></style></head><body><main id="__pure_reader"><h1>Reader fixture</h1><div class="reader-body">' + article.content + '</div></main></body></html>', {runScripts:'outside-only'});
  const w = dom.window;
  try {
    w.eval(readAsset('reader-text.js'));
    w.eval(readAsset('reader.js'));
    const css = () => w.document.getElementById('reader-style').textContent;
    assert.ok(article.paragraphs.join(' ').includes('Pure Browser renders an article'));
    assert.equal(w.__pureReaderSpeech, undefined);
    w.__pureReaderApply({paper:'dark', size:24, lineHeight:2});
    assert.match(css(), /24px\/2/);
    assert.match(css(), /#121212/);
    assert.match(css(), /padding:24px 18px 24px/);
    const before = w.document.querySelector('.reader-body').textContent;
    w.__pureReaderHighlight(1);
    let marked = w.document.querySelectorAll('[data-pure-speaking]');
    assert.ok(marked.length > 0);
    assert.ok(Array.from(marked).every(n => n.dataset.pureSpeech === '1'));
    w.__pureReaderHighlight(2);
    marked = w.document.querySelectorAll('[data-pure-speaking]');
    assert.ok(Array.from(marked).every(n => n.dataset.pureSpeech === '2'));
    w.__pureReaderApply({paper:'warm'});
    assert.equal(w.document.querySelectorAll('[data-pure-speaking]').length, marked.length);
    assert.match(css(), /text-decoration:underline/);
    w.__pureReaderHighlight(-1);
    assert.equal(w.document.querySelectorAll('[data-pure-speaking]').length, 0);
    assert.equal(w.document.querySelector('.reader-body').textContent, before);
  } finally { w.close(); sourceDom.window.close(); }
});

test('unsupported extraction returns no article without changing the page', () => {
  const dom = source(), w = dom.window;
  try {
    w.document.body.innerHTML = '<input value="draft"><p>Too short</p>';
    const before = w.document.documentElement.outerHTML;
    assert.equal(extract(w), null);
    assert.equal(w.document.documentElement.outerHTML, before);
  } finally { w.close(); }
});

test('speech paragraphs preserve inline text, block boundaries and reader marker identity', () => {
  const dom = source(), w = dom.window;
  try {
    const article = w.document.querySelector('article') || w.document.body;
    article.insertAdjacentHTML('beforeend', '<div>Before <strong>inline emphasis</strong><br>After break.</div>' +
      '<ul><li>First item<p>Nested paragraph</p>Last item text</li><li>Second item</li></ul>');
    const extracted = extract(w);
    w.eval(readAsset('reader-text.js'));
    const copy = w.document.createElement('div'); copy.innerHTML = extracted.content;
    for (const expected of ['Before inline emphasis', 'After break.', 'First item', 'Nested paragraph', 'Last item text', 'Second item']) {
      assert.ok(extracted.paragraphs.includes(expected), expected);
    }
    extracted.paragraphs.forEach((text, index) => {
      const paragraph = w.__pureReaderParagraphs(copy)[index];
      assert.equal(paragraph.text, text);
    });
    assert.equal(w.document.querySelector('[data-pure-speech]'), null);
    assert.equal(copy.querySelector('[data-pure-speech]'), null);
  } finally { w.close(); }
});

test('legacy tags, images and bilingual text keep article content and reader markup intact', () => {
  const para = 'This is a sentence of article text that is long enough to pass the readability character threshold. ';
  const html = '<!doctype html><html lang="zh-CN"><head><title>双语文章</title></head><body><article>' +
    '<center><font face="Arial"><h1>双语文章</h1></font></center>' +
    '<p>' + para.repeat(3) + '</p>' +
    '<p>' + para.repeat(2) + '<a href="/next">relative link</a><a href="mailto:a@b.test">mail</a>' +
    '<img src="/figure.png" alt="figure" width="320"></p>' +
    '<p>中文段落：这里是双语文档的中文正文，确认中英文混排时内容完整保留，链接 <a href="https://example.test/zh">中文链接</a> 正常。</p>' +
    '<noembed>embed fallback</noembed><noframes>frame fallback</noframes>' +
    '<xmp><b>literal xmp</b></xmp><listing>listing text</listing>' +
    '</article></body></html>';
  // A page whose last element is a legacy <plaintext>: the parser reads the rest as its raw text.
  const legacyHtml = '<!doctype html><html><head><title>Legacy</title></head><body><article>' +
    '<p>' + para.repeat(3) + '</p><plaintext>legacy <b>bold</b> tail';
  const dom = source(legacyHtml);
  const w = dom.window;
  let article;
  try {
    article = extract(w);
  } finally { w.close(); }
  assert.ok(article);
  assert.ok(article.paragraphs.some(text => text.includes('legacy <b>bold</b> tail')));
  assert.doesNotMatch(article.content, /<plaintext|<\/body>|<\/main>|<\/html>/i);

  const readerDom = new JSDOM('<!doctype html><html><head><style id="reader-style"></style></head><body>' +
    '<main id="__pure_reader"><h1>Legacy</h1><div class="reader-body">' + article.content +
    '</div></main><footer id="after-reader">after</footer></body></html>', {runScripts: 'outside-only'});
  const rw = readerDom.window;
  try {
    rw.eval(readAsset('reader-text.js'));
    rw.eval(readAsset('reader.js'));
    assert.equal(rw.document.getElementById('after-reader').textContent, 'after');
    assert.equal(rw.document.getElementById('after-reader').parentNode, rw.document.body);
    const speech = rw.document.querySelectorAll('[data-pure-speech]');
    assert.ok(speech.length > 0);
    assert.match(rw.document.getElementById('__pure_reader').textContent, /legacy <b>bold<\/b> tail/);
    assert.doesNotMatch(rw.document.getElementById('__pure_reader').textContent, /<\/div>|<\/main>|<\/html>/i);
  } finally { readerDom.window.close(); }

  // Ordinary article with obsolete markup, an image and mixed Chinese/English paragraphs.
  const mixed = source(html);
  const mw = mixed.window;
  let original;
  try {
    original = extract(mw);
  } finally { mixed.window.close(); }
  assert.ok(original);
  assert.equal(original.language, 'zh-CN');
  assert.ok(original.content.includes('https://example.test/figure.png'));
  assert.ok(original.content.includes('https://example.test/next'));
  assert.doesNotMatch(original.content, /mailto:/);
  assert.ok(original.paragraphs.some(text => text.includes('中文段落')));
  assert.ok(original.content.includes('embed fallback'));
  assert.ok(original.content.includes('frame fallback'));
  assert.ok(original.content.includes('&lt;b&gt;literal xmp&lt;/b&gt;'));
  assert.doesNotMatch(original.content, /<(?:noembed|noframes|xmp)\b/i);
  assert.ok(original.content.includes('listing text'));
});
