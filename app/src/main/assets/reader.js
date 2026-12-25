// Trusted presentation code evaluated only in the isolated article WebView.
(function () {
  var paletteFor = function (paper) {
    if (paper === "warm") {
      return { bg: "#f4ecd8", fg: "#2b241d", muted: "#7a6f5f", link: "#8a5a1e",
               codeBg: "#e8dcc4", quote: "#5b5143", border: "#d6c9b2",
               speakingBg: "#9e8353", speakingFg: "#1f180f", speakingLink: "#271800" };
    }
    if (paper === "dark") {
      return { bg: "#121212", fg: "#e6e3de", muted: "#a8a29a", link: "#8ab4f8",
               codeBg: "#1e1e1e", quote: "#b9b3aa", border: "#444444",
               speakingBg: "#4d6478", speakingFg: "#e6e3de", speakingLink: "#f2f7ff" };
    }
    return { bg: "#f6f6f4", fg: "#1b1b1b", muted: "#777777", link: "#0b6bcb",
             codeBg: "#ececea", quote: "#555555", border: "#cccccc",
             speakingBg: "#7a90a8", speakingFg: "#1b1b1b", speakingLink: "#102340" };
  };
  var normalizeStyle = function (input) {
    var source = input || {};
    var size = typeof source.size === "number" ? source.size : 18;
    var lineHeight = typeof source.lineHeight === "number" ? source.lineHeight : 1.75;
    var paper = source.paper === "warm" || source.paper === "dark" ? source.paper : "light";
    return {
      paper: paper,
      size: Math.max(14, Math.min(26, size)),
      lineHeight: Math.max(1.4, Math.min(2.2, lineHeight))
    };
  };
  var buildCss = function (style) {
    var palette = paletteFor(style.paper);
    var scheme = style.paper === "dark" ? "dark" : "light";
    var bottom = 24;
    return "html{background:" + palette.bg + "!important;color-scheme:" + scheme + "!important}" +
      "body{margin:0!important;background:" + palette.bg + "!important}" +
      "#__pure_reader{max-width:42em!important;margin:0 auto!important;padding:24px 18px " + bottom + "px!important;" +
      "color:" + palette.fg + "!important;font:" + style.size + "px/" + style.lineHeight +
      " -apple-system,'Noto Serif SC','Songti SC',serif!important;overflow-wrap:anywhere!important}" +
      "#__pure_reader h1{font-size:1.6em!important;line-height:1.35!important;margin:0 0 8px!important;color:" + palette.fg + "!important}" +
      "#__pure_reader .reader-meta{font-size:.78em!important;color:" + palette.muted + "!important;margin:0 0 28px!important}" +
      "#__pure_reader .reader-body p{margin:0 0 1em!important}" +
      "#__pure_reader .reader-body img,#__pure_reader .reader-body video{max-width:100%!important;height:auto!important}" +
      "#__pure_reader .reader-body figure{margin:0 0 24px!important}" +
      "#__pure_reader .reader-body a{color:" + palette.link + "!important}" +
      "#__pure_reader .reader-body pre{white-space:pre-wrap!important;overflow-x:auto!important;" +
      "background:" + palette.codeBg + "!important;color:" + palette.fg + "!important;padding:10px!important;border-radius:6px!important}" +
      "#__pure_reader .reader-body code{font-family:ui-monospace,monospace!important}" +
      "#__pure_reader .reader-body blockquote{margin:0 0 20px!important;padding-left:14px!important;" +
      "border-left:3px solid " + palette.border + "!important;color:" + palette.quote + "!important}" +
      "#__pure_reader .reader-body table{border-collapse:collapse!important;display:block!important;max-width:100%!important;overflow-x:auto!important}" +
      "#__pure_reader .reader-body td,#__pure_reader .reader-body th{border:1px solid " + palette.border + "!important;" +
      "padding:4px 8px!important}" +
      "#__pure_reader [data-pure-speaking]{background:" + palette.speakingBg + "!important;color:" + palette.speakingFg + "!important;" +
      "text-decoration:underline!important;text-decoration-thickness:2px!important;text-underline-offset:.18em!important}" +
      "#__pure_reader a [data-pure-speaking]{color:" + palette.speakingLink + "!important;text-decoration-style:double!important}";
  };

  var reader = document.getElementById('__pure_reader');
  if (!reader) return false;
  window.__pureReaderState = { active: true, reader: reader, style: normalizeStyle(window.__pureReaderStyle) };
  window.__pureReaderApply = function (options) {
    var state = window.__pureReaderState;
    state.style = normalizeStyle(options);
    document.getElementById('reader-style').textContent = buildCss(state.style);
    return true;
  };
  // Mark only the isolated article. The original page and serialized extraction
  // remain unchanged, so highlighting does not reduce the article size budget.
  window.__pureReaderParagraphs(reader.querySelector('.reader-body')).forEach(function (paragraph, index) {
    paragraph.nodes.forEach(function (node) {
      var span = document.createElement('span');
      span.setAttribute('data-pure-speech', index);
      node.parentNode.replaceChild(span, node);
      span.appendChild(node);
    });
  });
  var highlighted = [];
  window.__pureReaderHighlight = function (paragraph) {
    highlighted.forEach(function (node) { node.removeAttribute('data-pure-speaking'); });
    highlighted = Array.from(reader.querySelectorAll('[data-pure-speech="' + paragraph + '"]'));
    highlighted.forEach(function (node) { node.setAttribute('data-pure-speaking', ''); });
  };
  return window.__pureReaderApply(window.__pureReaderStyle);
})();
