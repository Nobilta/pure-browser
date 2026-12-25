// Shared text boundaries for detached extraction and the isolated reader view.
function __pureReaderParagraphs(body) {
  var paragraphs = [], run = [];
  var flush = function () {
    var text = run.map(function (node) { return node.textContent; }).join('').replace(/\s+/g, ' ').trim();
    if (text) paragraphs.push({ text: text, nodes: run });
    run = [];
  };
  var blocks = /^(ADDRESS|ARTICLE|ASIDE|BLOCKQUOTE|DIV|DL|DT|DD|FIGURE|FIGCAPTION|FOOTER|H[1-6]|HEADER|HR|LI|MAIN|OL|P|PRE|SECTION|TABLE|THEAD|TBODY|TFOOT|TR|TD|TH|UL|BR)$/;
  var walk = function (node) {
    if (node.nodeType === 3) { run.push(node); return; }
    if (node.nodeType !== 1) return;
    var boundary = blocks.test(node.tagName);
    if (boundary) flush();
    Array.from(node.childNodes).forEach(walk);
    if (boundary) flush();
  };
  walk(body); flush();
  return paragraphs;
}
