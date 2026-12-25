//! Bounded HTML/JS/CSS highlighting. Offsets are UTF-16 code units, as in Android text.
//! This lexer never changes source text and does not attempt compiler-level syntax validation.
mod character;

use character::{digit, letter, whitespace};
use jni::objects::{JCharArray, JClass, JIntArray};
use jni::sys::{jboolean, jint, jintArray};
use jni::JNIEnv;

const MAX_CHARS: usize = 1_000_000;
const MAX_BLOCKS: usize = 4_096;
const MAX_BLOCK_CHARS: usize = 768;
const MAX_SPANS: usize = 384;
// SourceToken ordinals are the JNI contract.
const TAG: i32 = 0;
const ATTRIBUTE: i32 = 1;
const STRING: i32 = 2;
const COMMENT: i32 = 3;
const KEYWORD: i32 = 4;
const NUMBER: i32 = 5;
const PUNCTUATION: i32 = 6;

#[no_mangle]
pub extern "system" fn Java_com_purebrowser_ui_devtools_SourceHighlighter_nativeSpans(
    env: JNIEnv,
    _class: JClass,
    input: JCharArray,
    block_ends: JIntArray,
    javascript: jboolean,
) -> jintArray {
    let result = (|| {
        let length = env.get_array_length(&input)? as usize;
        let count = env.get_array_length(&block_ends)? as usize;
        if length > MAX_CHARS || count > MAX_BLOCKS {
            return Ok(None);
        }
        let mut units = vec![0; length];
        let mut ends = vec![0; count];
        env.get_char_array_region(&input, 0, &mut units)?;
        env.get_int_array_region(&block_ends, 0, &mut ends)?;
        let Some(spans) = highlight(&units, &ends, javascript != 0) else {
            return Ok(None);
        };
        let result = env.new_int_array(spans.len() as i32)?;
        env.set_int_array_region(&result, 0, &spans)?;
        Ok::<_, jni::errors::Error>(Some(result.into_raw()))
    })();
    match result {
        Ok(Some(value)) => value,
        Ok(None) => std::ptr::null_mut(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Scan the prefix for lexical context, retaining spans only for the editor's visible range.
#[no_mangle]
pub extern "system" fn Java_com_purebrowser_ui_devtools_SourceHighlighter_nativeScriptSpans(
    env: JNIEnv,
    _class: JClass,
    input: JCharArray,
    start: jint,
) -> jintArray {
    let result = (|| {
        let raw_length = env.get_array_length(&input)?;
        if raw_length < 0 || start < 0 || start > raw_length {
            return Ok(None);
        }
        let length = raw_length as usize;
        let mut units = Vec::new();
        if units.try_reserve_exact(length).is_err() {
            return Ok(None);
        }
        units.resize(length, 0);
        env.get_char_array_region(&input, 0, &mut units)?;
        let Some(spans) = script_spans(&units, start as usize) else {
            return Ok(None);
        };
        let Ok(span_len) = i32::try_from(spans.len()) else {
            return Ok(None);
        };
        let result = env.new_int_array(span_len)?;
        env.set_int_array_region(&result, 0, &spans)?;
        Ok::<_, jni::errors::Error>(Some(result.into_raw()))
    })();
    match result {
        Ok(Some(value)) => value,
        Ok(None) => std::ptr::null_mut(),
        Err(_) => {
            let _ = env.exception_clear();
            std::ptr::null_mut()
        }
    }
}

fn is_high_surrogate(unit: u16) -> bool {
    (0xD800..=0xDBFF).contains(&unit)
}

fn is_low_surrogate(unit: u16) -> bool {
    (0xDC00..=0xDFFF).contains(&unit)
}

fn script_spans(input: &[u16], start: usize) -> Option<Vec<i32>> {
    let mut aligned_start = start.min(input.len());
    if aligned_start > 0
        && aligned_start < input.len()
        && is_high_surrogate(input[aligned_start - 1])
        && is_low_surrogate(input[aligned_start])
    {
        aligned_start -= 1;
    }
    let mut ends = Vec::new();
    let approx_blocks = ((input.len().saturating_sub(aligned_start)) / MAX_BLOCK_CHARS) + 2;
    if ends.try_reserve(approx_blocks).is_err() {
        return None;
    }
    let mut offset = aligned_start;
    while offset < input.len() {
        let mut next = (offset + MAX_BLOCK_CHARS).min(input.len());
        if next < input.len()
            && next > offset
            && is_high_surrogate(input[next - 1])
            && is_low_surrogate(input[next])
        {
            next -= 1;
        }
        if next == offset {
            next = (offset + 2).min(input.len());
        }
        let end_i32 = i32::try_from(next).ok()?;
        if ends.try_reserve(1).is_err() {
            return None;
        }
        ends.push(end_i32);
        offset = next;
    }
    let mut paint = Painter {
        ends: &ends,
        start: aligned_start,
        block: 0,
        count: 0,
        spans: Vec::new(),
    };
    code(input, 0, input.len(), false, &mut paint);
    Some(paint.spans)
}

fn starts(input: &[u16], at: usize, text: &[u8], ignore_case: bool) -> bool {
    input.get(at..at + text.len()).is_some_and(|slice| {
        slice.iter().zip(text).all(|(&unit, &byte)| {
            unit == u16::from(byte)
                || (ignore_case && unit <= 127 && (unit as u8).eq_ignore_ascii_case(&byte))
        })
    })
}

fn find(input: &[u16], at: usize, text: &[u8], ignore_case: bool) -> Option<usize> {
    (at..input.len()).find(|&i| starts(input, i, text, ignore_case))
}

fn closing(input: &[u16], at: usize, text: &[u8]) -> usize {
    find(input, at, text, false).map_or(input.len(), |i| i + text.len())
}

fn quoted(input: &[u16], at: usize, escapes: bool) -> usize {
    let quote = input[at];
    let mut next = at + 1;
    while next < input.len() {
        let unit = input[next];
        next += 1;
        if escapes && unit == u16::from(b'\\') && next < input.len() {
            next += 1;
        } else if unit == quote {
            break;
        }
    }
    next
}

fn among(unit: u16, bytes: &[u8]) -> bool {
    unit < 128 && bytes.contains(&(unit as u8))
}

fn keyword(word: &[u16]) -> bool {
    // ASCII keywords fit on the stack; no per-identifier String allocation.
    let mut bytes = [0_u8; 10];
    if word.len() > bytes.len() {
        return false;
    }
    for (slot, &unit) in bytes.iter_mut().zip(word) {
        if unit > 127 {
            return false;
        }
        *slot = unit as u8;
    }
    matches!(
        &bytes[..word.len()],
        b"async"
            | b"await"
            | b"break"
            | b"case"
            | b"catch"
            | b"class"
            | b"const"
            | b"continue"
            | b"debugger"
            | b"default"
            | b"delete"
            | b"do"
            | b"else"
            | b"export"
            | b"extends"
            | b"false"
            | b"finally"
            | b"for"
            | b"from"
            | b"function"
            | b"get"
            | b"if"
            | b"import"
            | b"in"
            | b"instanceof"
            | b"let"
            | b"new"
            | b"null"
            | b"of"
            | b"return"
            | b"set"
            | b"static"
            | b"super"
            | b"switch"
            | b"this"
            | b"throw"
            | b"true"
            | b"try"
            | b"typeof"
            | b"undefined"
            | b"var"
            | b"void"
            | b"while"
            | b"with"
            | b"yield"
    )
}

struct Painter<'a> {
    ends: &'a [i32],
    start: usize,
    block: usize,
    count: usize,
    spans: Vec<i32>,
}

impl Painter<'_> {
    fn paint(&mut self, from: usize, until: usize, token: i32) {
        let from = from.max(self.start);
        if from >= until {
            return;
        }
        while self.block < self.ends.len() && self.ends[self.block] as usize <= from {
            self.block += 1;
            self.count = 0;
        }
        let mut cursor = from;
        while cursor < until && self.block < self.ends.len() {
            let end = self.ends[self.block] as usize;
            let stop = until.min(end);
            if self.count < MAX_SPANS {
                self.spans
                    .extend_from_slice(&[cursor as i32, stop as i32, token]);
                self.count += 1;
            }
            cursor = stop;
            if cursor >= end {
                self.block += 1;
                self.count = 0;
            }
        }
    }
}

fn code(input: &[u16], from: usize, until: usize, css: bool, paint: &mut Painter<'_>) {
    let input = &input[..until];
    let mut cursor = from;
    while cursor < until {
        let start = cursor;
        let unit = input[cursor];
        if starts(input, cursor, b"/*", false) {
            cursor = closing(input, cursor + 2, b"*/");
            paint.paint(start, cursor, COMMENT);
        } else if !css && starts(input, cursor, b"//", false) {
            cursor = find(input, cursor + 2, b"\n", false).unwrap_or(until);
            paint.paint(start, cursor, COMMENT);
        } else if among(unit, b"\"'") || (!css && unit == u16::from(b'`')) {
            cursor = quoted(input, cursor, true);
            paint.paint(start, cursor, STRING);
        } else if digit(unit) || (css && unit == u16::from(b'#')) {
            cursor += 1;
            while cursor < until
                && (letter(input[cursor]) || digit(input[cursor]) || among(input[cursor], b".%_"))
            {
                cursor += 1;
            }
            paint.paint(start, cursor, NUMBER);
        } else if letter(unit) || among(unit, b"_$") || (css && among(unit, b"-@")) {
            cursor += 1;
            while cursor < until
                && (letter(input[cursor])
                    || digit(input[cursor])
                    || among(input[cursor], b"_$")
                    || (css && input[cursor] == u16::from(b'-')))
            {
                cursor += 1;
            }
            if css || keyword(&input[start..cursor]) {
                let mut next = cursor;
                while next < until && whitespace(input[next]) {
                    next += 1;
                }
                paint.paint(
                    start,
                    cursor,
                    if css && input.get(next) == Some(&u16::from(b':')) {
                        ATTRIBUTE
                    } else {
                        KEYWORD
                    },
                );
            }
        } else {
            cursor += 1;
            if among(unit, b"{}[]();:.,=+*/!?&|<>%-") {
                paint.paint(start, cursor, PUNCTUATION);
            }
        }
    }
}

fn highlight(input: &[u16], ends: &[i32], javascript: bool) -> Option<Vec<i32>> {
    if input.len() > MAX_CHARS || ends.len() > MAX_BLOCKS {
        return None;
    }
    let mut previous = 0;
    for &end in ends {
        if end <= previous || end as usize > input.len() || end - previous > MAX_BLOCK_CHARS as i32
        {
            return None;
        }
        previous = end;
    }
    if previous as usize != input.len() {
        return None;
    }
    let mut paint = Painter {
        ends,
        start: 0,
        block: 0,
        count: 0,
        spans: Vec::with_capacity(input.len().min(48 * 1024)),
    };
    if javascript {
        code(input, 0, input.len(), false, &mut paint);
        return Some(paint.spans);
    }
    let mut position = 0;
    while position < input.len() {
        let start = position;
        if starts(input, position, b"<!--", false) {
            position = closing(input, position + 4, b"-->");
            paint.paint(start, position, COMMENT);
        } else if starts(input, position, b"<!", false) || starts(input, position, b"<?", false) {
            position = closing(input, position + 2, b">");
            paint.paint(start, position, KEYWORD);
        } else if input[position] == u16::from(b'<')
            && input
                .get(position + 1)
                .is_some_and(|&c| letter(c) || c == u16::from(b'/'))
        {
            position += 1;
            let is_closing = input[position] == u16::from(b'/');
            if is_closing {
                position += 1;
            }
            let name_start = position;
            while position < input.len()
                && (letter(input[position])
                    || digit(input[position])
                    || among(input[position], b"_$-:"))
            {
                position += 1;
            }
            let name = &input[name_start..position];
            let script = name.len() == 6 && starts(name, 0, b"script", true);
            let style = name.len() == 5 && starts(name, 0, b"style", true);
            paint.paint(start, position, TAG);
            let mut self_closing = false;
            while position < input.len() && input[position] != u16::from(b'>') {
                let attribute_start = position;
                let unit = input[position];
                if whitespace(unit) {
                    position += 1;
                } else if among(unit, b"\"'") {
                    position = quoted(input, position, false);
                    paint.paint(attribute_start, position, STRING);
                } else if unit == u16::from(b'=') {
                    position += 1;
                    paint.paint(attribute_start, position, PUNCTUATION);
                    while position < input.len() && whitespace(input[position]) {
                        position += 1;
                    }
                    // A slash in an unquoted attribute belongs to its value, even before '>'.
                    if position < input.len() && !among(input[position], b"\"'>") {
                        let value_start = position;
                        while position < input.len()
                            && !whitespace(input[position])
                            && input[position] != u16::from(b'>')
                        {
                            position += 1;
                        }
                        paint.paint(value_start, position, STRING);
                    }
                } else if unit == u16::from(b'/') {
                    position += 1;
                    self_closing = input.get(position) == Some(&u16::from(b'>'));
                    paint.paint(attribute_start, position, TAG);
                } else {
                    position += 1;
                    while position < input.len()
                        && !whitespace(input[position])
                        && !among(input[position], b"=/>\"'")
                    {
                        position += 1;
                    }
                    paint.paint(attribute_start, position, ATTRIBUTE);
                }
            }
            if position < input.len() {
                paint.paint(position, position + 1, TAG);
                position += 1;
            }
            if !is_closing && !self_closing && (script || style) {
                let close: &[u8] = if script { b"</script" } else { b"</style" };
                let raw_end = (position..input.len())
                    .find(|&i| {
                        starts(input, i, close, true)
                            && input
                                .get(i + close.len())
                                .is_none_or(|&c| whitespace(c) || among(c, b">/"))
                    })
                    .unwrap_or(input.len());
                code(input, position, raw_end, style, &mut paint);
                position = raw_end;
            }
        } else if input[position] == u16::from(b'&') {
            position += 1;
            while position < input.len().min(start + 32)
                && (letter(input[position])
                    || digit(input[position])
                    || input[position] == u16::from(b'#'))
            {
                position += 1;
            }
            if input.get(position) == Some(&u16::from(b';')) {
                position += 1;
                paint.paint(start, position, NUMBER);
            }
        } else {
            position += 1;
        }
    }
    Some(paint.spans)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn spans(source: &str) -> Vec<(String, i32)> {
        let input: Vec<u16> = source.encode_utf16().collect();
        highlight(&input, &[input.len() as i32], false)
            .unwrap()
            .as_chunks::<3>()
            .0
            .iter()
            .map(|s| {
                (
                    String::from_utf16_lossy(&input[s[0] as usize..s[1] as usize]),
                    s[2],
                )
            })
            .collect()
    }

    #[test]
    fn standalone_script_highlights_comments_and_keywords_without_html_wrappers() {
        let input: Vec<u16> = "// 😀\nconst html = '</script>';".encode_utf16().collect();
        let spans = highlight(&input, &[input.len() as i32], true).unwrap();
        let tokens: Vec<_> = spans
            .as_chunks::<3>()
            .0
            .iter()
            .map(|s| {
                (
                    String::from_utf16(&input[s[0] as usize..s[1] as usize]).unwrap(),
                    s[2],
                )
            })
            .collect();
        assert!(tokens.contains(&("// 😀".into(), COMMENT)));
        assert!(tokens.contains(&("const".into(), KEYWORD)));
        assert!(tokens.contains(&("'</script>'".into(), STRING)));
    }

    #[test]
    fn mixed_html_js_css_and_unicode() {
        let tokens = spans("😀<!--广告--><DIV title='😀'><script>const 名字=23;/*note*/</script><style>.x{color:#fff}</style>&amp;</DIV>");
        for (text, token) in [
            ("<!--广告-->", COMMENT),
            ("<DIV", TAG),
            ("title", ATTRIBUTE),
            ("'😀'", STRING),
            ("const", KEYWORD),
            ("23", NUMBER),
            ("/*note*/", COMMENT),
            ("color", ATTRIBUTE),
            ("#fff", NUMBER),
            ("&amp;", NUMBER),
        ] {
            assert!(tokens.contains(&(text.into(), token)), "missing {text}");
        }
    }

    #[test]
    fn slashes_inside_unquoted_values_do_not_close_script_or_style_tags() {
        for (tag, value, code, expected, token) in [
            ("script", "text/javascript", "const n=1", "const", KEYWORD),
            ("style", "text/css", "p{color:red}", "color", ATTRIBUTE),
            ("script", "/assets/", "let n=2", "let", KEYWORD),
        ] {
            let html = format!("<{tag} type = {value}>{code}</{tag}>");
            let tokens = spans(&html);
            assert!(tokens.contains(&(value.into(), STRING)), "{html}");
            assert!(tokens.contains(&(expected.into(), token)), "{html}");
        }
        for attr in ["", " type='text/javascript'", " type=text/javascript "] {
            let html = format!("<script{attr}/>const text<p>tail</p>");
            let tokens = spans(&html);
            assert!(!tokens.contains(&("const".into(), KEYWORD)), "{html}");
            assert!(tokens.contains(&("<p".into(), TAG)), "{html}");
        }
    }

    #[test]
    fn unicode_classification_matches_the_legacy_kotlin_lexer() {
        // No/Nl numbers (½, ², Ⅳ) never join a NUMBER token; Nd digits like ٣ still do.
        for (source, number) in [
            ("<script>1½</script>", "1"),
            ("<script>2²</script>", "2"),
            ("<script>1.5e3²</script>", "1.5e3"),
            ("<script>1Ⅳ</script>", "1"),
        ] {
            let numbers = spans(source)
                .into_iter()
                .filter(|(_, token)| *token == NUMBER)
                .collect::<Vec<_>>();
            assert_eq!(numbers, vec![(number.into(), NUMBER)], "{source}");
        }
        assert!(spans("<script>٣</script>").contains(&("٣".into(), NUMBER)));
        // CSS keeps `px` a separate KEYWORD after a No digit.
        let css_width = spans("<style>width:1²px{color:#fff}</style>");
        assert!(css_width.contains(&("1".into(), NUMBER)));
        assert!(css_width.contains(&("px".into(), KEYWORD)));
        // A combining mark (Mn) is not a letter: `const` keeps KEYWORD highlighting.
        let combining = spans("<script>const\u{05B0} x=1;</script>");
        assert!(combining.contains(&("const".into(), KEYWORD)));
        assert!(combining.contains(&("1".into(), NUMBER)));
        // U+0085 is not whitespace (KEYWORD), U+001C..U+001F are (ATTRIBUTE).
        let nel = spans("<style>width\u{0085}:1px</style>");
        assert!(nel.contains(&("width".into(), KEYWORD)));
        for unit in ['\u{001C}', '\u{001D}', '\u{001E}', '\u{001F}'] {
            let separators = spans(&format!("<style>width{unit}:1px</style>"));
            assert!(
                separators.contains(&("width".into(), ATTRIBUTE)),
                "U+{:04X}",
                unit as u32
            );
        }
        // Non-breaking spaces stay whitespace in both lexers.
        assert!(spans("<style>width\u{00A0}:1px</style>").contains(&("width".into(), ATTRIBUTE)));
        assert!(spans("<style>width\u{2007}:1px</style>").contains(&("width".into(), ATTRIBUTE)));
    }

    #[test]
    fn quoted_comments_and_unterminated_tokens_do_not_escape_the_document() {
        assert!(
            spans("<script>let x='/* not comment */';//comment\n`template\\`tail`</script>")
                .contains(&("'/* not comment */'".into(), STRING))
        );
        assert_eq!(
            spans("<!--unclosed"),
            vec![("<!--unclosed".into(), COMMENT)]
        );
        assert!(spans("<script>const x='unfinished").contains(&("'unfinished".into(), STRING)));
        assert!(
            spans("<script>const x=1;</scriptx>const y=2;</script>")
                .iter()
                .filter(|(s, t)| s == "const" && *t == KEYWORD)
                .count()
                == 2
        );
    }

    #[test]
    fn limits_and_arbitrary_utf16_are_bounded() {
        assert!(highlight(&[1, 2], &[0, 2], false).is_none());
        assert!(highlight(&[1, 2], &[3], false).is_none());
        assert!(highlight(&[1, 2], &[1], false).is_none());
        let input: Vec<u16> = ("<script>".to_owned() + &";".repeat(1528))
            .encode_utf16()
            .collect();
        let result = highlight(&input, &[768, 1536], false).unwrap();
        assert!(result.len() / 3 <= 2 * MAX_SPANS);
        let mut seed = 7_u32;
        for length in 0..768 {
            let data: Vec<u16> = (0..length)
                .map(|_| {
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    seed as u16
                })
                .collect();
            let ends = if length == 0 { vec![] } else { vec![length] };
            let output = highlight(&data, &ends, false).unwrap();
            for span in output.as_chunks::<3>().0 {
                assert!(span[0] >= 0 && span[0] < span[1] && span[1] <= length);
            }
        }
    }

    #[test]
    fn script_spans_preserves_surrogate_pairs_and_prefix_context() {
        // Place a 4-byte emoji right across the MAX_BLOCK_CHARS boundary inside a string.
        let prefix = "/* multi\nline */ const msg = '".to_owned()
            + &"a".repeat(MAX_BLOCK_CHARS - 31)
            + "😀tail';\nconst x = 42;";
        let units: Vec<u16> = prefix.encode_utf16().collect();
        let spans = script_spans(&units, 0).unwrap();
        for chunk in spans.as_chunks::<3>().0 {
            let s = chunk[0] as usize;
            let e = chunk[1] as usize;
            assert!(s < e && e <= units.len());
            if s > 0 {
                assert!(!(is_high_surrogate(units[s - 1]) && is_low_surrogate(units[s])));
            }
            if e < units.len() {
                assert!(!(is_high_surrogate(units[e - 1]) && is_low_surrogate(units[e])));
            }
        }
        // Starting inside the emoji's low surrogate aligns back to the high surrogate.
        let emoji_pos = units.iter().position(|&u| is_high_surrogate(u)).unwrap();
        let mid_spans = script_spans(&units, emoji_pos + 1).unwrap();
        assert!(mid_spans
            .as_chunks::<3>()
            .0
            .iter()
            .any(|c| c[0] as usize == emoji_pos && c[2] == STRING));
    }
}
