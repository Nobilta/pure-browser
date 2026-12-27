//! EasyList network-rule filter for Android WebView `shouldInterceptRequest`.
//!
//! This is the Rust half: parsing, indexing, and wildcard matching. The Kotlin side feeds
//! it URLs from the WebView callbacks and gets back "block" / "allow" decisions.
//!
//! The Kotlin class is `com.purebrowser.filter.NativeFilter`. Each instance owns a
//! `FilterEngine` via an opaque handle (the pointer cast to `jlong`). The engine contains the
//! network `Matcher`, cosmetic matcher and document cache. Reads are thread-safe once loaded,
//! but `addList` must finish before any `shouldBlock` calls happen.

pub mod cosmetic;
mod documents;
pub mod engine;
pub mod matcher;
pub mod rule;

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring};
use jni::JNIEnv;
use matcher::Matcher;
use rule::ResourceType;

// Share the same PSL/IDNA code and tables with the browser's site identity queries.
#[no_mangle]
pub extern "system" fn Java_com_purebrowser_core_UrlUtils_nativeRegistrableDomain(
    mut env: JNIEnv,
    _class: JClass,
    host: JString,
) -> jstring {
    let host: String = match env.get_string(&host) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let Some(domain) = site_identity::registrable_domain(&host) else {
        return std::ptr::null_mut();
    };
    env.new_string(domain)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_purebrowser_core_UrlUtils_nativeCanonicalHost(
    mut env: JNIEnv,
    _class: JClass,
    host: JString,
) -> jstring {
    let host: String = match env.get_string(&host) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let Some(canonical) = site_identity::canonical_host(&host) else {
        return std::ptr::null_mut();
    };
    env.new_string(canonical.as_ref())
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[derive(Default)]
struct FilterEngine {
    network: Matcher,
    cosmetic: cosmetic::CosmeticMatcher,
    documents: std::sync::Mutex<documents::Documents>,
    unsupported: usize,
    refused: usize,
}

/// Create a new empty engine. Returns an opaque handle (FilterEngine pointer as jlong).
#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeNew(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    let matcher = Box::new(FilterEngine::default());
    Box::into_raw(matcher) as jlong
}

/// Free the engine. The handle becomes invalid.
#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeFree(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            let _ = Box::from_raw(handle as *mut FilterEngine);
        }
    }
}

/// Largest filter list accepted from the app. The five base subscription fixtures are ~4 MiB in total and the
/// app caps each download at 8 MiB; this only refuses a payload that is already pathological.
const MAX_LIST_BYTES: usize = 16 * 1024 * 1024;
// FilterController joins up to FilterListFormat.MAX_LISTS lists with a newline between them.
const MAX_EXPLAIN_BYTES: usize = 32 * 1024 * 1024 + 39;

/// Parse `text` as an EasyList-syntax filter list and add its network rules.
/// Returns the total rule count after loading, or -1 on failure.
#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeAddList(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    text: JString,
) -> jint {
    if handle == 0 {
        return -1;
    }

    let chars = match env.get_string(&text) {
        Ok(s) => s,
        Err(_) => return -1,
    };
    let text: std::borrow::Cow<'_, str> = (&chars).into();
    if text.len() > MAX_LIST_BYTES {
        return -1;
    }

    let engine = unsafe { &mut *(handle as *mut FilterEngine) };
    let loaded = engine.network.load(&text);
    engine.unsupported += loaded.skipped_unsupported;
    engine.refused += loaded.refused_by_limit;
    engine.refused += engine.cosmetic.load(&text);
    engine.network.rule_count().min(jint::MAX as usize) as jint
}

/// Count the network and cosmetic rules a filter list would contribute, using temporary
/// matchers. Validation uses this so the Kotlin side does not keep a second copy of the
/// EasyList line grammar. Packed as `network << 32 | cosmetic`; -1 means no usable rules.
#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeListStats(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
) -> jlong {
    let chars = match env.get_string(&text) {
        Ok(s) => s,
        Err(_) => return -1,
    };
    let text: std::borrow::Cow<'_, str> = (&chars).into();
    if text.len() > MAX_LIST_BYTES {
        return -1;
    }
    let Some((network, cosmetic)) = engine::list_stats(&text) else {
        return -1;
    };
    (((network as u64).min(u32::MAX as u64)) << 32 | (cosmetic as u64).min(u32::MAX as u64))
        as jlong
}

/// True if this request should be blocked.
#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeShouldBlock(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request_url: JString,
    document_url: JString,
    resource_type_ordinal: jint,
) -> jboolean {
    if handle == 0 {
        return 0;
    }

    let request_chars = match env.get_string(&request_url) {
        Ok(s) => s,
        Err(_) => return 0,
    };
    let document_chars = match env.get_string(&document_url) {
        Ok(s) => s,
        Err(_) => return 0,
    };
    let request_url: std::borrow::Cow<'_, str> = (&request_chars).into();
    let document_url: std::borrow::Cow<'_, str> = (&document_chars).into();
    if request_url.len() > 32 * 1024 || document_url.len() > 32 * 1024 {
        return 0;
    }

    let resource_type = resource_from_ordinal(resource_type_ordinal);
    let engine = unsafe { &*(handle as *const FilterEngine) };
    let document = engine
        .documents
        .lock()
        .ok()
        .map(|mut cache| cache.get_or_prepare(&document_url));
    let blocked = match document {
        Some(context) => engine
            .network
            .should_block_context(&request_url, &context, resource_type),
        None => engine
            .network
            .should_block(&request_url, &document_url, resource_type),
    };
    u8::from(blocked)
}

/// Returns 0=allow, 1=block, or 2..=9 for built-in `$redirect` / `$redirect-rule` stubs.
#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeMatchAction(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request_url: JString,
    document_url: JString,
    resource_type_ordinal: jint,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let request_chars = match env.get_string(&request_url) {
        Ok(s) => s,
        Err(_) => return 0,
    };
    let document_chars = match env.get_string(&document_url) {
        Ok(s) => s,
        Err(_) => return 0,
    };
    let request_url: std::borrow::Cow<'_, str> = (&request_chars).into();
    let document_url: std::borrow::Cow<'_, str> = (&document_chars).into();
    if request_url.len() > 32 * 1024 || document_url.len() > 32 * 1024 {
        return 0;
    }
    let resource_type = resource_from_ordinal(resource_type_ordinal);
    let engine = unsafe { &*(handle as *const FilterEngine) };
    let document = engine
        .documents
        .lock()
        .ok()
        .map(|mut cache| cache.get_or_prepare(&document_url));
    let action = match document {
        Some(context) => engine
            .network
            .match_action_context(&request_url, &context, resource_type),
        None => engine
            .network
            .match_action(&request_url, &document_url, resource_type),
    };
    action.to_jni_code()
}

/// Strips tracking query parameters matched by `$removeparam`, returning null if unchanged.
#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeCleanUrl(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request_url: JString,
    document_url: JString,
    resource_type_ordinal: jint,
) -> jstring {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    let request_chars = match env.get_string(&request_url) {
        Ok(s) => s,
        Err(_) => return std::ptr::null_mut(),
    };
    let document_chars = match env.get_string(&document_url) {
        Ok(s) => s,
        Err(_) => return std::ptr::null_mut(),
    };
    let request_url: std::borrow::Cow<'_, str> = (&request_chars).into();
    let document_url: std::borrow::Cow<'_, str> = (&document_chars).into();
    if request_url.len() > 32 * 1024 || document_url.len() > 32 * 1024 {
        return std::ptr::null_mut();
    }
    let resource_type = resource_from_ordinal(resource_type_ordinal);
    let engine = unsafe { &*(handle as *const FilterEngine) };
    let cleaned = match engine
        .documents
        .lock()
        .ok()
        .map(|mut cache| cache.get_or_prepare(&document_url))
    {
        Some(context) => engine
            .network
            .clean_url(&request_url, &context, resource_type),
        None => engine.network.clean_url(
            &request_url,
            &matcher::DocumentContext::new(&document_url),
            resource_type,
        ),
    };
    let Some(cleaned) = cleaned else {
        return std::ptr::null_mut();
    };
    env.new_string(cleaned)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn resource_from_ordinal(value: jint) -> ResourceType {
    match value {
        0 => ResourceType::Document,
        1 => ResourceType::Subdocument,
        2 => ResourceType::Script,
        3 => ResourceType::Stylesheet,
        4 => ResourceType::Image,
        5 => ResourceType::Font,
        6 => ResourceType::Media,
        7 => ResourceType::XmlHttpRequest,
        8 => ResourceType::Ping,
        9 => ResourceType::WebSocket,
        _ => ResourceType::Other,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeRefusedCount(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let engine = unsafe { &*(handle as *const FilterEngine) };
    engine.refused.min(jint::MAX as usize) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeUnsupportedCount(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let engine = unsafe { &*(handle as *const FilterEngine) };
    engine.unsupported.min(jint::MAX as usize) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeExplainList(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
    request: JString,
    document: JString,
    resource: jint,
) -> jstring {
    let text: String = match env.get_string(&text) {
        Ok(v) => v.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let request: String = match env.get_string(&request) {
        Ok(v) => v.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let document: String = match env.get_string(&document) {
        Ok(v) => v.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    if text.len() > MAX_EXPLAIN_BYTES || request.len() > 32 * 1024 || document.len() > 32 * 1024 {
        return std::ptr::null_mut();
    }
    let (blocking, exception) =
        Matcher::explain(&text, &request, &document, resource_from_ordinal(resource));
    let result = format!(
        "{}\n{}",
        blocking.unwrap_or_default(),
        exception.unwrap_or_default()
    );
    env.new_string(result)
        .map(|value| value.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// Return the number of network rules currently loaded.
#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeRuleCount(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return 0;
    }
    let engine = unsafe { &*(handle as *const FilterEngine) };
    engine.network.rule_count().min(jint::MAX as usize) as jint
}

fn combined_cosmetic_policy(
    engine: &FilterEngine,
    frame_url: &str,
    top_url: &str,
) -> matcher::PagePolicy {
    let mut policy = engine.network.page_policy(frame_url);
    if !top_url.is_empty()
        && top_url != frame_url
        && top_url.len() <= cosmetic::MAX_COSMETIC_URL_BYTES
    {
        let top = engine.network.page_policy(top_url);
        policy.document |= top.document;
        policy.elemhide |= top.elemhide;
        policy.generichide |= top.generichide;
    }
    policy
}

#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeCosmeticCss(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    url: JString,
    top_url: JString,
) -> jstring {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    let url: String = match env.get_string(&url) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let top_url: String = env.get_string(&top_url).map(Into::into).unwrap_or_default();
    let engine = unsafe { &*(handle as *const FilterEngine) };
    if url.len() > cosmetic::MAX_COSMETIC_URL_BYTES {
        return std::ptr::null_mut();
    }
    let policy = combined_cosmetic_policy(engine, &url, &top_url);
    // `$document` disables filtering for the whole page, including cosmetic injection.
    let css: std::sync::Arc<str> = if policy.document {
        std::sync::Arc::from("")
    } else {
        engine
            .cosmetic
            .css_for_policy(&url, policy.elemhide, policy.generichide)
    };
    env.new_string(css.as_ref())
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeCosmeticScriptlets(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    url: JString,
    top_url: JString,
) -> jstring {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    let url: String = match env.get_string(&url) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let top_url: String = env.get_string(&top_url).map(Into::into).unwrap_or_default();
    let engine = unsafe { &*(handle as *const FilterEngine) };
    if url.len() > cosmetic::MAX_COSMETIC_URL_BYTES {
        return std::ptr::null_mut();
    }
    let policy = combined_cosmetic_policy(engine, &url, &top_url);
    let json = engine.cosmetic.scriptlets_json(&url, policy.document);
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_purebrowser_filter_NativeFilter_nativeCosmeticProcedural(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    url: JString,
    top_url: JString,
) -> jstring {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    let url: String = match env.get_string(&url) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let top_url: String = env.get_string(&top_url).map(Into::into).unwrap_or_default();
    let engine = unsafe { &*(handle as *const FilterEngine) };
    if url.len() > cosmetic::MAX_COSMETIC_URL_BYTES {
        return std::ptr::null_mut();
    }
    let policy = combined_cosmetic_policy(engine, &url, &top_url);
    let json = engine
        .cosmetic
        .procedural_json(&url, policy.document || policy.elemhide);
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// Keep CRLF as a single break and also support lists saved with bare CR.
fn filter_lines(text: &str) -> impl Iterator<Item = &str> {
    text.split_terminator('\n')
        .flat_map(|line| line.strip_suffix('\r').unwrap_or(line).split('\r'))
}
