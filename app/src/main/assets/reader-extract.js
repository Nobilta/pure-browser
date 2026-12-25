// Readability works only on a detached original-text copy, including on translated pages.
function __pureReaderExtract() {
  var copy = window.__pureTranslateOriginalDocument
    ? window.__pureTranslateOriginalDocument() : document.cloneNode(true);
  var sourceImages = document.querySelectorAll('img');
  var copiedImages = copy.querySelectorAll('img');
  sourceImages.forEach(function (image, index) {
    if (image.currentSrc && copiedImages[index]) copiedImages[index].setAttribute('src', image.currentSrc);
  });
  var article = new Readability(copy, {
    charThreshold: 200,
    serializer: function (element) { return element; },
    keepClasses: false,
    classesToPreserve: ['caption', 'emoji', 'hidden', 'invisible', 'sr-only', 'visually-hidden']
  }).parse();
  if (!article || !article.content || !article.textContent || article.textContent.length < 200 ||
      article.textContent.length > 1000000) return null;

  // The new viewer accepts article markup, not page execution, forms or embedded documents.
  var body = article.content;
  // Serialize legacy raw text as ordinary escaped text so reparsing the article in the
  // reader preserves literal markup and cannot consume the viewer's closing tags.
  body.querySelectorAll('plaintext,xmp,noembed,noframes').forEach(function (node) {
    node.replaceWith(node.ownerDocument.createTextNode(node.textContent));
  });
  body.querySelectorAll('script,style,link,meta,base,iframe,frame,object,embed,form,input,textarea,select,button,svg,math,video,audio,source,template,noscript,frameset,portal,applet,canvas,track,area,basefont').forEach(function (node) { node.remove(); });
  body.querySelectorAll('*').forEach(function (node) {
    Array.from(node.attributes).forEach(function (attribute) {
      if (!['href', 'src', 'alt', 'title', 'id', 'lang', 'dir', 'colspan', 'rowspan', 'width', 'height'].includes(attribute.name)) {
        node.removeAttribute(attribute.name);
      }
    });
    ['href', 'src'].forEach(function (name) {
      var value = node.getAttribute(name);
      if (!value) { node.removeAttribute(name); return; }
      try {
        var url = new URL(value, document.baseURI);
        if (url.protocol === 'https:' || url.protocol === 'http:' ||
            (name === 'src' && node.tagName === 'IMG' &&
              (url.protocol === 'blob:' || /^data:image\//i.test(value)))) {
          node.setAttribute(name, url.href);
        } else node.removeAttribute(name);
      } catch (_) { node.removeAttribute(name); }
    });
  });
  var paragraphs = __pureReaderParagraphs(body).map(function (paragraph) { return paragraph.text; });
  if (!paragraphs.length) return null;
  var content = body.innerHTML;
  if (content.length > 2000000) return null;
  return { title: (article.title || document.title).slice(0, 512),
    language: (article.lang || document.documentElement.lang || '').slice(0, 64),
    byline: article.byline || '', siteName: article.siteName || '', content: content, paragraphs: paragraphs };
}
