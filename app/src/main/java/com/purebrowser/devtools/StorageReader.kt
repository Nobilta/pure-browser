package com.purebrowser.devtools

import android.annotation.SuppressLint
import android.webkit.CookieManager
import androidx.core.net.toUri
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import org.json.JSONObject

/**
 * Reads Cookies, Local Storage and Session Storage from the page currently on screen.
 *
 * Cookies go through CookieManagerCompat.getCookieInfo first: document.cookie cannot see
 * HttpOnly cookies and cannot report Domain/Path/SameSite. The API is URL-scoped, so the
 * interface never claims to list every cookie of the site. Storage is read in the page's own
 * context, with each value bounded; the full value is fetched only when the user asks for it.
 */
internal class StorageReader(private val session: DevToolsSession) {

    private val documentMarker = "__pureStorage_" + java.util.UUID.randomUUID().toString().replace("-", "")

    enum class Kind(val js: String) { LOCAL("localStorage"), SESSION("sessionStorage") }

    @SuppressLint("RequiresFeature")
    private fun cookieManager(): CookieManager? = try {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.getProfile(session.view)?.cookieManager
        } else CookieManager.getInstance()
    } catch (_: RuntimeException) {
        null
    }

    @SuppressLint("RequiresFeature")
    suspend fun cookies(url: String): PageResult<CookieResult> {
        if (url.length > DevToolsBudgets.URL_CHARS ||
            (!url.startsWith("http://") && !url.startsWith("https://"))) return PageResult.Failed(null)
        val expected = session.documentId
        // Resolve the manager on the WebView's thread, but do the cookie IPC off it.
        val manager = withContext(Dispatchers.Main.immediate) {
            if (session.isCurrentDocument(expected)) cookieManager() else null
        } ?: return PageResult.Unavailable
        val result = withContext(Dispatchers.IO) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
                val info = try {
                    CookieManagerCompat.getCookieInfo(manager, url)
                } catch (_: RuntimeException) {
                    return@withContext PageResult.Failed(null)
                }
                PageResult.Ok(CookieResult(
                    cookies = info.mapNotNull(::parseCookieInfoLine).sortedBy { it.name.lowercase() },
                    richAttributes = true,
                    url = url, documentId = expected,
                ))
            } else {
                val header = try {
                    manager.getCookie(url)
                } catch (_: RuntimeException) {
                    return@withContext PageResult.Failed(null)
                }
                PageResult.Ok(CookieResult(
                    cookies = parseCookieHeader(header.orEmpty()).sortedBy { it.name.lowercase() },
                    richAttributes = false,
                    url = url, documentId = expected,
                ))
            }
        }
        return if (session.isCurrentDocument(expected)) result else PageResult.Unavailable
    }

    /** Enumerate the current URL at confirmation time, including cookies added since the list was shown. */
    suspend fun clearVisibleCookies(snapshot: CookieResult): PageResult<Unit> {
        if (!session.isCurrentDocument(snapshot.documentId)) return PageResult.Unavailable
        val fresh = when (val result = cookies(snapshot.url)) {
            is PageResult.Ok -> result.value
            is PageResult.Failed -> return result
            PageResult.Invalid, PageResult.Unavailable -> return PageResult.Unavailable
        }
        if (!fresh.richAttributes) return PageResult.Unavailable
        for (cookie in fresh.cookies) {
            val result = writeCookie(fresh, cookie.name, null, cookie)
            if (result !is PageResult.Ok) return result
        }
        return PageResult.Ok(Unit)
    }

    /** Mutations retain the inspected URL, document and WebView Profile. */
    suspend fun writeCookie(snapshot: CookieResult, name: String, value: String?, cookie: CookieRow? = null): PageResult<Unit> {
        val header = cookieHeader(snapshot, name, value, cookie) ?: return PageResult.Invalid
        return withContext(Dispatchers.Main.immediate) {
            if (!session.isCurrentDocument(snapshot.documentId)) return@withContext PageResult.Unavailable
            val manager = cookieManager() ?: return@withContext PageResult.Unavailable
            suspendCancellableCoroutine<PageResult<Unit>> { continuation ->
                try {
                    manager.setCookie(snapshot.url, header) { accepted ->
                        if (continuation.isActive) continuation.resume(when {
                            !session.isCurrentDocument(snapshot.documentId) -> PageResult.Unavailable
                            accepted -> PageResult.Ok(Unit)
                            else -> PageResult.Failed(null)
                        })
                    }
                } catch (_: RuntimeException) {
                    if (continuation.isActive) continuation.resume(PageResult.Failed(null))
                }
            }
        }
    }

    suspend fun list(kind: Kind, offset: Int = 0, query: String = ""): PageResult<StorageSnapshot> {
        val expected = session.documentId
        val script = listScript(kind, offset, query, expected)
        val raw = session.evaluateInDocument(script) ?: return PageResult.Unavailable
        if (!session.isCurrentDocument(expected)) return PageResult.Unavailable
        val payload = DevToolsJs.decode(raw) ?: return PageResult.Unavailable
        return withContext(Dispatchers.Default) {
            val json = runCatching { JSONObject(payload) }.getOrNull()
                ?: return@withContext PageResult.Failed(null)
            if (!json.optBoolean("ok")) {
                return@withContext PageResult.Failed(json.optString("error").take(256))
            }
            val array = json.optJSONArray("entries") ?: return@withContext PageResult.Ok(
                StorageSnapshot(json.optString("origin").take(512), emptyList(), 0, false)
            )
            val entries = ArrayList<StorageEntry>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONArray(index) ?: continue
                val name = item.optString(0)
                val value = item.optString(1).take(DevToolsBudgets.STORAGE_VALUE_PREVIEW_CHARS)
                val chars = item.optInt(2, value.length).coerceAtLeast(0)
                entries += StorageEntry(name, value, chars, chars > value.length)
            }
            PageResult.Ok(
                StorageSnapshot(
                    origin = json.optString("origin").take(512),
                    entries = entries,
                    total = json.optInt("total", entries.size).coerceAtLeast(entries.size),
                    truncated = json.optBoolean("truncated"),
                    nextOffset = if (json.isNull("nextOffset")) null
                    else json.optInt("nextOffset", -1).takeIf { it >= 0 },
                    keysToken = json.optString("keysToken").take(64),
                    documentId = expected,
                )
            )
        }
    }

    suspend fun value(kind: Kind, name: String, offset: Int, expectedTotal: Int? = null): PageResult<StorageValue> {
        val expected = session.documentId
        val script = valueScript(kind, name, offset, expectedTotal)
        val raw = session.evaluateInDocument(script) ?: return PageResult.Unavailable
        if (!session.isCurrentDocument(expected)) return PageResult.Unavailable
        val payload = DevToolsJs.decode(raw) ?: return PageResult.Unavailable
        return withContext(Dispatchers.Default) {
            val json = runCatching { JSONObject(payload) }.getOrNull()
                ?: return@withContext PageResult.Failed(null)
            if (!json.optBoolean("ok")) {
                return@withContext PageResult.Failed(json.optString("error").take(256))
            }
            if (json.optBoolean("missing")) return@withContext PageResult.Invalid
            val value = json.optString("value")
            val total = json.optInt("totalChars", value.length)
            PageResult.Ok(
                StorageValue(
                    name = name,
                    value = value,
                    offset = json.optInt("offset", offset),
                    totalChars = total,
                    truncated = json.optInt("offset", offset) + value.length < total,
                )
            )
        }
    }

    /** The snapshot owns the edit; a navigation must be rejected before executing it. */
    suspend fun write(kind: Kind, snapshot: StorageSnapshot, name: String? = null, value: String? = null): PageResult<Unit> {
        val operation = when {
            name == null -> "s.clear();"
            value == null -> "s.removeItem(${JSONObject.quote(name)});"
            else -> "s.setItem(${JSONObject.quote(name)},${JSONObject.quote(value)});"
        }
        val script = """
            (function(){try{
            if(location.origin!==${JSONObject.quote(snapshot.origin)} ||
                window[${JSONObject.quote(documentMarker)}]!==${JSONObject.quote("${snapshot.documentId}")})
                return JSON.stringify({invalid:true});
            var s=window.${kind.js};$operation
            return JSON.stringify({ok:true});
            }catch(e){return JSON.stringify({error:String(e.message||e)});}})()
        """.trimIndent()
        val raw = session.evaluateInDocument(script, snapshot.documentId) ?: return PageResult.Unavailable
        return DevToolsJs.mutationResult(raw)
    }

    private fun listScript(kind: Kind, offset: Int, query: String, documentId: Long): String = """
        (function(){try{
        window[${JSONObject.quote(documentMarker)}]=${JSONObject.quote("$documentId")};
        var s=window.${kind.js};var out=[];var total=s.length;var totalChars=0;
        var limit=${DevToolsBudgets.STORAGE_ITEMS};
        var perValue=${DevToolsBudgets.STORAGE_VALUE_PREVIEW_CHARS};
        var budget=${DevToolsBudgets.STORAGE_TOTAL_PREVIEW_CHARS};
        var needle=${JSONObject.quote(query.lowercase().take(200))};
        function keyStamp(){var h=2166136261;for(var n=0;n<total;n++){var key=String(s.key(n));
          for(var c=0;c<key.length;c++){h^=key.charCodeAt(c);h=Math.imul(h,16777619);}h^=31;h=Math.imul(h,16777619);}
          return (h>>>0).toString(36)+':'+total;}
        var keysToken=keyStamp();
        var start=Math.max(0,Math.min(total,$offset));
        var nextOffset=null;var truncated=false;var matched=0;
        if(needle){
          var scanBudget=4*1024*1024;var scanned=0;
          for(var i=0;i<total;i++){
            var k2=s.key(i);var v2=s.getItem(k2);if(v2===null)v2='';
            var keyHit=String(k2).toLowerCase().indexOf(needle)>=0;
            var valueHit=false;
            if(!keyHit){
              if(v2.length>1048576){truncated=true;continue;}
              scanned+=v2.length;
              if(scanned>scanBudget){truncated=true;break;}
              valueHit=v2.toLowerCase().indexOf(needle)>=0;
            }
            if(!keyHit&&!valueHit)continue;
            matched++;
            if(out.length>=limit){truncated=true;continue;}
            if(k2.length>perValue){truncated=true;continue;}
            var chars2=v2.length;var preview2=chars2>perValue?v2.slice(0,perValue):v2;
            if(totalChars+k2.length+preview2.length>budget){truncated=true;continue;}
            totalChars+=k2.length+preview2.length;
            out.push([k2,preview2,chars2]);
          }
          total=matched;
        }else{
          for(var j=start;j<total&&out.length<limit;j++){
            var k=s.key(j);var v=s.getItem(k);if(v===null)v='';
            var chars=v.length;var preview=chars>perValue?v.slice(0,perValue):v;
            // Keys use the same preview limit as values, but must stay whole for editing.
            if(k.length>perValue){truncated=true;nextOffset=j+1;continue;}
            if(totalChars+k.length+preview.length>budget){truncated=true;break;}
            totalChars+=k.length+preview.length;
            out.push([k,preview,chars]);
            nextOffset=j+1;
          }
          if(nextOffset!==null&&nextOffset>=total)nextOffset=null;
          truncated=truncated||nextOffset!==null;
        }
        return JSON.stringify({ok:true,origin:location.origin,entries:out,total:total,
          truncated:truncated,nextOffset:nextOffset,keysToken:keysToken});
        }catch(e){return JSON.stringify({ok:false,error:String((e&&e.name)||e)+
          (e&&e.message?': '+e.message:'')});}})()
    """.trimIndent()

    private fun valueScript(kind: Kind, name: String, offset: Int, expectedTotal: Int?): String = """
        (function(){try{
        var s=window.${kind.js};var v=s.getItem(${JSONObject.quote(name)});
        if(v===null)return JSON.stringify({ok:true,missing:true});
        var start=Math.max(0,Math.min(v.length,$offset));
        var expected=$expectedTotal;
        if(expected!==null&&expected!==v.length)start=0;
        var size=${DevToolsBudgets.STORAGE_VALUE_READ_CHARS};
        return JSON.stringify({ok:true,offset:start,value:v.slice(start,start+size),totalChars:v.length});
        }catch(e){return JSON.stringify({ok:false,error:String((e&&e.name)||e)+
          (e&&e.message?': '+e.message:'')});}})()
    """.trimIndent()

    companion object {
        /** Preserve cookie identity and flags; never guess a path hidden by an older provider. */
        internal fun cookieHeader(snapshot: CookieResult, name: String, value: String?, cookie: CookieRow? = null): String? {
            val url = snapshot.url.toUri()
            val host = url.host ?: return null
            if (url.scheme !in listOf("http", "https") || name.isEmpty() ||
                name.any { it <= ' ' || it >= '\u007f' || it in "()<>@,;:\\\"/[]?={}" } ||
                value?.any { it < ' ' || it >= '\u007f' || it in ";\\\"" } == true) return null
            if (cookie != null && (!snapshot.richAttributes || cookie !in snapshot.cookies || cookie.name != name)) return null
            if (cookie == null && value == null) return null
            val path = if (cookie == null) "/" else cookie.path ?: return null
            if (!path.startsWith('/') || path.any { it < ' ' || it == ';' || it >= '\u007f' }) return null
            val domain = cookie?.domain
            if (cookie != null && domain.isNullOrBlank()) return null
            if (domain != null && !host.equals(domain.removePrefix("."), true) &&
                !(domain.startsWith('.') && host.endsWith(domain, true))) return null
            return buildString {
                append(name).append('=').append(value.orEmpty()).append("; Path=").append(path)
                // Chromium serializes domain cookies with a leading dot; omit Domain for host-only cookies.
                if (domain?.startsWith('.') == true) append("; Domain=").append(domain)
                if (value == null) append("; Max-Age=0")
                else cookie?.attribute("expires")?.let { append("; Expires=").append(it) }
                if (cookie?.secure != null || cookie == null && url.scheme == "https") append("; Secure")
                if (cookie?.httpOnly != null) append("; HttpOnly")
                cookie?.sameSite?.let { append("; SameSite=").append(it) }
                if (cookie?.attribute("partitioned") != null) append("; Partitioned")
            }
        }

        /** Parses one `name=value; Path=/; Secure` line without splitting on commas. */
        internal fun parseCookieInfoLine(line: String): CookieRow? {
            val segments = line.split(';')
            val first = segments.firstOrNull()?.trim().orEmpty()
            if (first.isEmpty()) return null
            val equals = first.indexOf('=')
            val name = if (equals < 0) first else first.substring(0, equals)
            if (name.isEmpty()) return null
            val value = if (equals < 0) "" else first.substring(equals + 1)
            val attributes = HashMap<String, String?>()
            for (segment in segments.drop(1)) {
                val trimmed = segment.trim()
                if (trimmed.isEmpty()) continue
                val at = trimmed.indexOf('=')
                val key = (if (at < 0) trimmed else trimmed.substring(0, at)).trim().lowercase()
                if (key.isEmpty()) continue
                attributes[key] = if (at < 0) "true" else trimmed.substring(at + 1).trim()
            }
            return CookieRow(name, value, attributes)
        }

        /** Parses a Cookie header value; repeated names are kept and `=` inside values survives. */
        internal fun parseCookieHeader(header: String): List<CookieRow> {
            if (header.isBlank()) return emptyList()
            return header.split(';').mapNotNull { segment ->
                val trimmed = segment.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                val at = trimmed.indexOf('=')
                val name = (if (at < 0) trimmed else trimmed.substring(0, at)).trim()
                if (name.isEmpty()) return@mapNotNull null
                CookieRow(name, if (at < 0) "" else trimmed.substring(at + 1).trim(), emptyMap())
            }
        }
    }
}
