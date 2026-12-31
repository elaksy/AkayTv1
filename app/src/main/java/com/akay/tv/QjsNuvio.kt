package com.akay.tv

// QuickJS motoru (NuvioTV ile aynı kütüphane: quickjs-kt-android türevi).
// Sağlayıcı betikleri WebView'siz, hafif ve arka planda çalışır; WebView motoru
// Nuvio.kt'de yedek olarak durur. Betiklerin beklediği ortam (fetch, cheerio,
// URL, atob/btoa, AbortController, crypto-js) burada sağlanır.
import android.util.Base64
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import okhttp3.Call
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

object QjsNuvio {

    /** Sağlayıcı başına üst sınır (WebView motorundakiyle aynı); toplam bekleme sağlayıcı sayısına bağlı değildir, hepsi paralel çalışır. */
    private const val SCRAPER_TIMEOUT_MS = 15_000L
    private const val MAX_FETCH_RESPONSE_BYTES = 2_000_000
    private const val MAX_FETCH_BODY_CHARS = 2_000_000
    private const val MAX_FETCH_HEADER_VALUE_CHARS = 8 * 1024
    private const val FETCH_TRUNCATION_SUFFIX = "\n...[truncated]"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private val gson = Gson()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .cookieJar(Nuvio.cookieJar)   // WebView yoluyla aynı oturum çerezi deposu
        .dispatcher(okhttp3.Dispatcher(Executors.newFixedThreadPool(16) { r ->
            Thread(r, "akay-qjs-fetch").apply { isDaemon = true }
        }))
        .build()

    private val containsRegex = Regex(""":contains\(["']([^"']+)["']\)""")

    @Volatile private var polyfillBytecode: ByteArray? = null
    @Volatile private var cryptoJsBytecode: ByteArray? = null
    @Volatile private var cryptoJsMissing = false
    @Volatile private var supportState: Boolean? = null

    /** Motorun bu cihazda başlatılabildiğini dener (tek seferlik, sonuç hatırlanır). */
    fun supported(): Boolean {
        supportState?.let { return it }
        val ok = try {
            val q = QuickJs.create(Dispatchers.IO)
            q.close()
            true
        } catch (e: Throwable) {
            Diag.log("qjs", "QuickJS başlatma denemesi başarısız: ${e.message}")
            false
        }
        supportState = ok
        return ok
    }

    /** Tüm sağlayıcı betiklerini paralel çalıştırır; başlatılamazsa çağırana hata fırlatır (WebView yedeğine geçilir). */
    suspend fun scrape(scripts: List<String>, vid: String, type: String): Pair<List<JsonObject>, String> {
        if (scripts.isEmpty()) return emptyList<JsonObject>() to "sağlayıcı betikleri alınamadı"
        if (!supported()) throw IllegalStateException("QuickJS motoru bu cihazda başlatılamadı")
        val args = Nuvio.parseCallArgs(vid, type)
        val t0 = System.currentTimeMillis()
        val all = coroutineScope {
            scripts.map { s -> async(Dispatchers.IO) { runOne(s, args) } }
        }.awaitAll().flatten()
        val secs = (System.currentTimeMillis() - t0) / 1000
        if (all.isEmpty()) return all to "${scripts.size} sağlayıcı sonuç vermedi (${secs}sn)"
        return all to ""
    }

    private suspend fun runOne(code: String, args: Nuvio.CallArgs): List<JsonObject> {
        var resultJson = "[]"
        val documentCache = ConcurrentHashMap<String, Document>()
        val loadedDocIds = java.util.Collections.synchronizedList(mutableListOf<String>())
        val elementCache = ConcurrentHashMap<String, Element>()
        val inFlightCalls = ConcurrentHashMap.newKeySet<Call>()

        val job = coroutineContext[Job]
        val reg = job?.invokeOnCompletion { cause ->
            if (cause is CancellationException) inFlightCalls.forEach { it.cancel() }
        }
        return try {
            withTimeoutOrNull(SCRAPER_TIMEOUT_MS) {
                quickJs(Dispatchers.IO) {
                    val q = this
                    q.define("console") {
                        function("log") { a -> Diag.log("qjs", a.joinToString(" ") { it?.toString() ?: "null" }); null }
                        function("error") { a -> Diag.log("qjs", "hata: " + a.joinToString(" ") { it?.toString() ?: "null" }); null }
                        function("warn") { a -> null }
                        function("info") { a -> null }
                        function("debug") { a -> null }
                    }
                    q.function("__native_fetch") { a -> nativeFetch(a, inFlightCalls) }
                    q.function("__parse_url") { a -> parseUrl(a.getOrNull(0)?.toString() ?: "") }
                    q.function("__cheerio_load") { a -> cheerioLoad(a, documentCache, loadedDocIds, elementCache) }
                    q.function("__cheerio_select") { a -> cheerioSelect(a, documentCache, elementCache) }
                    q.function("__cheerio_find") { a -> cheerioFind(a, elementCache) }
                    q.function("__cheerio_text") { a ->
                        val ids = (a.getOrNull(1)?.toString() ?: "").split(",").filter { it.isNotEmpty() }
                        ids.mapNotNull { elementCache[it]?.text() }.joinToString(" ")
                    }
                    q.function("__cheerio_html") { a ->
                        val docId = a.getOrNull(0)?.toString() ?: ""
                        val elementId = a.getOrNull(1)?.toString() ?: ""
                        if (elementId.isEmpty()) documentCache[docId]?.html() ?: "" else elementCache[elementId]?.html() ?: ""
                    }
                    q.function("__cheerio_inner_html") { a -> elementCache[a.getOrNull(1)?.toString() ?: ""]?.html() ?: "" }
                    q.function("__cheerio_attr") { a ->
                        val v = elementCache[a.getOrNull(1)?.toString() ?: ""]?.attr(a.getOrNull(2)?.toString() ?: "")
                        if (v.isNullOrEmpty()) "__UNDEFINED__" else v
                    }
                    q.function("__cheerio_next") { a -> cheerioSibling(a, elementCache, true) }
                    q.function("__cheerio_prev") { a -> cheerioSibling(a, elementCache, false) }
                    q.function("__capture_result") { a ->
                        resultJson = a.getOrNull(0)?.toString() ?: "[]"
                        null
                    }
                    q.function("__get_scraper_id") { "akaytv" }
                    q.function("__get_scraper_settings") { "{}" }
                    q.function("__get_tmdb_api_key") { BuildConfig.TMDB_KEY }
                    q.evaluate<Any?>(polyfill())
                    cryptoJs()?.let { q.evaluate<Any?>(it) }
                    // Betik kendi değişkenlerini dışarı sızdırmasın diye IIFE içinde sarılır;
                    // module.exports getStreams'in bulunacağı yer.
                    q.evaluate<Any?>("var module={exports:{}};var exports=module.exports;(function(){\n" + code + "\n})();")
                    q.function("__get_call_args") {
                        gson.toJson(mapOf("tmdbId" to args.id, "mediaType" to args.mediaType, "season" to args.season, "episode" to args.episode))
                    }
                    q.evaluate<Any?>(CALL_JS)
                }
                parseList(resultJson)
            } ?: emptyList()
        } catch (e: Exception) {
            Diag.log("qjs", "sağlayıcı betiği hatası: ${e.message}")
            emptyList()
        } finally {
            reg?.dispose()
            inFlightCalls.forEach { it.cancel() }
            inFlightCalls.clear()
        }
    }

    // ===== cheerio köprüsü (Jsoup) =====

    private fun cheerioLoad(a: Array<Any?>, documentCache: ConcurrentHashMap<String, Document>, loadedDocIds: MutableList<String>, elementCache: ConcurrentHashMap<String, Element>): String {
        val html = a.getOrNull(0)?.toString() ?: ""
        val docId = UUID.randomUUID().toString()
        val doc = Jsoup.parse(html)
        documentCache[docId] = doc
        loadedDocIds.add(docId)
        // Belleği sınırla: en fazla 8 etkin belge, en eskisi atılır.
        if (loadedDocIds.size > 8) {
            val evictedId = try { loadedDocIds.removeAt(0) } catch (e: Exception) { null }
            if (evictedId != null) {
                documentCache.remove(evictedId)
                elementCache.keys.filter { it.startsWith("$evictedId:") }.forEach { elementCache.remove(it) }
            }
        }
        return docId
    }

    private fun cheerioSelect(a: Array<Any?>, documentCache: ConcurrentHashMap<String, Document>, elementCache: ConcurrentHashMap<String, Element>): String {
        val docId = a.getOrNull(0)?.toString() ?: ""
        var selector = a.getOrNull(1)?.toString() ?: ""
        val doc = documentCache[docId] ?: return "[]"
        return try {
            selector = selector.replace(containsRegex, ":contains($1)")
            val elements = if (selector.isEmpty()) org.jsoup.select.Elements() else doc.select(selector)
            val ids = elements.mapIndexed { index, el ->
                val elId = "$docId:$index:${el.hashCode()}"
                elementCache[elId] = el
                elId
            }
            "[" + ids.joinToString(",") { "\"" + it.replace("\"", "\\\"") + "\"" } + "]"
        } catch (e: Exception) {
            "[]"
        }
    }

    private fun cheerioFind(a: Array<Any?>, elementCache: ConcurrentHashMap<String, Element>): String {
        val docId = a.getOrNull(0)?.toString() ?: ""
        val elementId = a.getOrNull(1)?.toString() ?: ""
        var selector = a.getOrNull(2)?.toString() ?: ""
        val element = elementCache[elementId] ?: return "[]"
        return try {
            selector = selector.replace(containsRegex, ":contains($1)")
            val elements = element.select(selector)
            val ids = elements.mapIndexed { index, el ->
                val elId = "$docId:find:$index:${el.hashCode()}"
                elementCache[elId] = el
                elId
            }
            "[" + ids.joinToString(",") { "\"" + it.replace("\"", "\\\"") + "\"" } + "]"
        } catch (e: Exception) {
            "[]"
        }
    }

    private fun cheerioSibling(a: Array<Any?>, elementCache: ConcurrentHashMap<String, Element>, next: Boolean): String {
        val docId = a.getOrNull(0)?.toString() ?: ""
        val elementId = a.getOrNull(1)?.toString() ?: ""
        val el = elementCache[elementId] ?: return "__NONE__"
        val sibling = if (next) el.nextElementSibling() else el.previousElementSibling()
        sibling ?: return "__NONE__"
        val id = "$docId:${if (next) "next" else "prev"}:${sibling.hashCode()}"
        elementCache[id] = sibling
        return id
    }

    // ===== fetch köprüsü (OkHttp) =====

    private fun nativeFetch(a: Array<Any?>, inFlightCalls: MutableSet<Call>): String {
        val url = a.getOrNull(0)?.toString() ?: ""
        val method = a.getOrNull(1)?.toString() ?: "GET"
        val headersJson = a.getOrNull(2)?.toString() ?: "{}"
        val bodyKind = a.getOrNull(3)?.toString() ?: "none"
        val body = a.getOrNull(4)?.toString() ?: ""
        val followRedirects = a.getOrNull(5)?.toString()?.let { !it.equals("false", ignoreCase = true) } ?: true
        return try {
            val requestBytes = when (bodyKind) {
                "base64" -> base64Decode(body)
                "text" -> body.toByteArray(Charsets.UTF_8)
                "none" -> ByteArray(0)
                else -> error("Desteklenmeyen fetch gövde türü: $bodyKind")
            }
            val headers = mutableMapOf<String, String>()
            try {
                val headersMap = gson.fromJson(headersJson, Map::class.java)
                headersMap?.forEach { (k, v) ->
                    if (k != null && v != null) {
                        val key = k.toString()
                        // Accept-Encoding el ile verilirse OkHttp otomatik açamaz; kaldır ki kendisi pazarlık etsin.
                        if (!key.equals("Accept-Encoding", ignoreCase = true)) headers[key] = v.toString()
                    }
                }
            } catch (e: Exception) { }
            if (!headers.containsKey("User-Agent")) headers["User-Agent"] = UA
            val requestBuilder = Request.Builder()
                .url(url)
                .headers(Headers.headersOf(*headers.flatMap { listOf(it.key, it.value) }.toTypedArray()))
            when (method.uppercase()) {
                // ByteArray gövdesiyle: OkHttp Content-Type'a "; charset=utf-8" eklemez;
                // imza doğrulayan sunucular için önemli.
                "POST" -> requestBuilder.post(requestBytes.toRequestBody((headers["Content-Type"] ?: "application/x-www-form-urlencoded").toMediaType()))
                "PUT" -> requestBuilder.put(requestBytes.toRequestBody((headers["Content-Type"] ?: "application/json").toMediaType()))
                "PATCH" -> requestBuilder.patch(requestBytes.toRequestBody((headers["Content-Type"] ?: "application/json").toMediaType()))
                "DELETE" -> if (bodyKind == "none") requestBuilder.delete()
                    else requestBuilder.delete(requestBytes.toRequestBody((headers["Content-Type"] ?: "application/json").toMediaType()))
                else -> requestBuilder.get()
            }
            val request = requestBuilder.build()
            val client = if (followRedirects) httpClient
                else httpClient.newBuilder().followRedirects(false).followSslRedirects(false).build()
            val call = client.newCall(request)
            inFlightCalls.add(call)
            try {
                val response = call.execute()
                response.use { httpResponse ->
                    val bodyContentType = httpResponse.body?.contentType()
                    val contentEncoding = httpResponse.header("Content-Encoding")?.lowercase()?.trim()
                    val decodedRead = try {
                        val stream = httpResponse.body?.byteStream()
                        if (stream == null) BoundedReadResult(ByteArray(0), false)
                        else {
                            val decodeStream: InputStream = when (contentEncoding) {
                                "gzip" -> GZIPInputStream(stream)
                                "deflate" -> InflaterInputStream(stream)
                                else -> stream
                            }
                            decodeStream.use { readAtMostBytes(it, MAX_FETCH_RESPONSE_BYTES) }
                        }
                    } catch (e: Exception) {
                        BoundedReadResult(ByteArray(0), false)
                    }
                    val charset = bodyContentType?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                    val responseBody = decodeBodyToSafeString(decodedRead.bytes, charset)
                    gson.toJson(mapOf(
                        "ok" to httpResponse.isSuccessful,
                        "status" to httpResponse.code,
                        "statusText" to httpResponse.message,
                        "url" to httpResponse.request.url.toString(),
                        "body" to responseBody,
                        "bodyBase64" to base64Encode(decodedRead.bytes),
                        "headers" to httpResponse.headers.toPluginResponseHeaders(),
                        "truncated" to decodedRead.truncated
                    ))
                }
            } finally {
                inFlightCalls.remove(call)
            }
        } catch (e: Exception) {
            gson.toJson(mapOf(
                "ok" to false,
                "status" to 0,
                "statusText" to (e.message ?: "Fetch failed"),
                "url" to url,
                "body" to "",
                "bodyBase64" to "",
                "headers" to emptyMap<String, String>()
            ))
        }
    }

    private fun okhttp3.Headers.toPluginResponseHeaders(): Map<String, String> =
        toMultimap().mapKeys { it.key.lowercase() }
            .mapValues { truncateString(it.value.joinToString(","), MAX_FETCH_HEADER_VALUE_CHARS) }

    private data class BoundedReadResult(val bytes: ByteArray, val truncated: Boolean)

    private fun decodeBodyToSafeString(bytes: ByteArray, charset: java.nio.charset.Charset): String {
        val decoded = try { String(bytes, charset) } catch (e: Exception) { String(bytes, Charsets.UTF_8) }
        return truncateString(decoded, MAX_FETCH_BODY_CHARS)
    }

    private fun truncateString(value: String, maxChars: Int): String =
        if (value.length <= maxChars) value else value.take(maxChars) + FETCH_TRUNCATION_SUFFIX

    private fun readAtMostBytes(stream: InputStream, maxBytes: Int): BoundedReadResult {
        val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buffer = ByteArray(8 * 1024)
        var remaining = maxBytes
        var truncated = false
        while (remaining > 0) {
            val read = stream.read(buffer, 0, minOf(buffer.size, remaining))
            if (read <= 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
        if (remaining == 0) truncated = stream.read() != -1
        return BoundedReadResult(out.toByteArray(), truncated)
    }

    private fun normalizeBase64(input: String): String {
        var s = input.trim().replace("\n", "").replace("\r", "").replace(" ", "")
        s = s.replace('-', '+').replace('_', '/')
        val mod = s.length % 4
        if (mod != 0) s += "=".repeat(4 - mod)
        return s
    }

    private fun base64Decode(input: String): ByteArray = Base64.decode(normalizeBase64(input), Base64.NO_WRAP)
    private fun base64Encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun parseUrl(urlString: String): String {
        return try {
            val url = URL(urlString)
            gson.toJson(mapOf(
                "protocol" to "${url.protocol}:",
                "host" to if (url.port > 0) "${url.host}:${url.port}" else url.host,
                "hostname" to url.host,
                "port" to if (url.port > 0) url.port.toString() else "",
                "pathname" to (url.path ?: "/"),
                "search" to if (url.query != null) "?${url.query}" else "",
                "hash" to if (url.ref != null) "#${url.ref}" else ""
            ))
        } catch (e: Exception) {
            gson.toJson(mapOf(
                "protocol" to "", "host" to "", "hostname" to "", "port" to "",
                "pathname" to "/", "search" to "", "hash" to ""
            ))
        }
    }

    private fun parseList(json: String): List<JsonObject> = try {
        JsonParser.parseString(json).asJsonArray.mapNotNull { it.takeIf { x -> x.isJsonObject }?.asJsonObject }
    } catch (e: Exception) { emptyList() }

    // ===== bytecode önbellekleri =====

    private fun polyfill(): ByteArray {
        polyfillBytecode?.let { return it }
        synchronized(this) {
            polyfillBytecode?.let { return it }
            val b = quickJs(Dispatchers.IO) { compile(POLYFILL_JS, "polyfill.js", false) }
            polyfillBytecode = b
            return b
        }
    }

    private fun cryptoJs(): ByteArray? {
        cryptoJsBytecode?.let { return it }
        if (cryptoJsMissing) return null
        synchronized(this) {
            cryptoJsBytecode?.let { return it }
            if (cryptoJsMissing) return null
            val src = loadCryptoJsSource()
            if (src == null) { cryptoJsMissing = true; return null }
            val compiled = try { quickJs(Dispatchers.IO) { compile(src, "crypto-js.js", false) } } catch (e: Exception) { null }
            if (compiled == null) cryptoJsMissing = true
            cryptoJsBytecode = compiled
            return compiled
        }
    }

    private fun loadCryptoJsSource(): String? {
        val cl = this::class.java.classLoader ?: return null
        val paths = listOf(
            "META-INF/resources/webjars/crypto-js/4.2.0/crypto-js.min.js",
            "META-INF/resources/webjars/crypto-js/4.2.0/crypto-js.js",
            "META-INF/resources/webjars/crypto-js/4.2.0/crypto-js/crypto-js.min.js",
            "META-INF/resources/webjars/crypto-js/4.2.0/crypto-js/crypto-js.js"
        )
        for (path in paths) {
            try {
                cl.getResourceAsStream(path)?.use { return it.readBytes().toString(Charsets.UTF_8) }
            } catch (e: Exception) { }
        }
        return null
    }

    // ===== sabit JavaScript =====

    private val CALL_JS = """
        (async function() {
            try {
                var getStreams = module.exports.getStreams || globalThis.getStreams;
                if (!getStreams) {
                    __capture_result(JSON.stringify([]));
                    return;
                }
                var args = JSON.parse(__get_call_args());
                var result = await getStreams(args.tmdbId, args.mediaType, args.season, args.episode);
                __capture_result(JSON.stringify(result || []));
            } catch (e) {
                __capture_result(JSON.stringify([]));
            }
        })();
    """.trimIndent()

    private val POLYFILL_JS = """
        // Global constants (using globalThis to avoid redeclaration errors)
        globalThis.SCRAPER_ID = __get_scraper_id();
        globalThis.SCRAPER_SETTINGS = JSON.parse(__get_scraper_settings());
        if (typeof TMDB_API_KEY === 'undefined') {
            globalThis.TMDB_API_KEY = __get_tmdb_api_key();
        }
        if (typeof globalThis.global === 'undefined') {
            globalThis.global = globalThis;
        }
        if (typeof globalThis.window === 'undefined') {
            globalThis.window = globalThis;
        }
        if (typeof globalThis.self === 'undefined') {
            globalThis.self = globalThis;
        }

        // Fetch implementation (async)
        function __fetch_bytes_to_base64(bytes) {
            var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
            var out = '';
            for (var i = 0; i < bytes.length; i += 3) {
                var a = bytes[i];
                var hasB = i + 1 < bytes.length;
                var hasC = i + 2 < bytes.length;
                var b = hasB ? bytes[i + 1] : 0;
                var c = hasC ? bytes[i + 2] : 0;
                out += chars.charAt(a >> 2);
                out += chars.charAt(((a & 3) << 4) | (b >> 4));
                out += hasB ? chars.charAt(((b & 15) << 2) | (c >> 6)) : '=';
                out += hasC ? chars.charAt(c & 63) : '=';
            }
            return out;
        }

        function __fetch_base64_to_bytes(value) {
            var binary = atob(value || '');
            var bytes = new Uint8Array(binary.length);
            for (var i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
            return bytes;
        }

        function __normalize_fetch_body(body) {
            if (body === undefined || body === null) return { kind: 'none', value: '' };
            if (typeof body === 'string') return { kind: 'text', value: body };

            var bytes = null;
            if (typeof ArrayBuffer !== 'undefined' && body instanceof ArrayBuffer) {
                bytes = new Uint8Array(body);
            } else if (typeof ArrayBuffer !== 'undefined' &&
                       typeof ArrayBuffer.isView === 'function' && ArrayBuffer.isView(body)) {
                bytes = new Uint8Array(body.buffer, body.byteOffset, body.byteLength);
            }
            if (bytes !== null) {
                return { kind: 'base64', value: __fetch_bytes_to_base64(bytes) };
            }
            return { kind: 'text', value: String(body) };
        }

        var fetch = async function(url, options) {
            options = options || {};
            var method = (options.method || 'GET').toUpperCase();
            var headers = options.headers || {};
            var body = __normalize_fetch_body(options.body);
            var signal = options.signal || null;
            var followRedirects = options.redirect !== 'manual';

            if (signal && signal.aborted) {
                var preErr = new Error('The operation was aborted.');
                preErr.name = 'AbortError';
                throw preErr;
            }

            // Add default User-Agent
            if (!headers['User-Agent']) {
                headers['User-Agent'] = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36';
            }

            var result = __native_fetch(url, method, JSON.stringify(headers), body.kind, body.value, followRedirects);
            var parsed = JSON.parse(result);
            var responseBytes = __fetch_base64_to_bytes(parsed.bodyBase64);

            if (signal && signal.aborted) {
                var postErr = new Error('The operation was aborted.');
                postErr.name = 'AbortError';
                throw postErr;
            }

            return {
                ok: parsed.ok,
                status: parsed.status,
                statusText: parsed.statusText,
                url: parsed.url,
                headers: {
                    get: function(name) {
                        return parsed.headers[name.toLowerCase()] || null;
                    }
                },
                arrayBuffer: function() {
                    var copy = new Uint8Array(responseBytes.length);
                    copy.set(responseBytes);
                    return Promise.resolve(copy.buffer);
                },
                text: function() {
                    return Promise.resolve(parsed.body);
                },
                json: function() {
                    try {
                        if (parsed.body === null || parsed.body === undefined || parsed.body === '') {
                            return Promise.resolve(null);
                        }
                        return Promise.resolve(JSON.parse(parsed.body));
                    } catch (e) {
                        console.error('fetch.json parse error:', e && e.message ? e.message : e);
                        return Promise.resolve(null);
                    }
                }
            };
        };

        // AbortController/AbortSignal minimal polyfill
        if (typeof AbortSignal === 'undefined') {
            var AbortSignal = function() {
                this.aborted = false;
                this.reason = undefined;
                this._listeners = [];
            };
            AbortSignal.prototype.addEventListener = function(type, listener) {
                if (type !== 'abort' || typeof listener !== 'function') return;
                this._listeners.push(listener);
            };
            AbortSignal.prototype.removeEventListener = function(type, listener) {
                if (type !== 'abort') return;
                this._listeners = this._listeners.filter(function(l) { return l !== listener; });
            };
            AbortSignal.prototype.dispatchEvent = function(event) {
                if (!event || event.type !== 'abort') return true;
                for (var i = 0; i < this._listeners.length; i++) {
                    try { this._listeners[i].call(this, event); } catch (e) {}
                }
                return true;
            };
            globalThis.AbortSignal = AbortSignal;
        }
        if (typeof AbortController === 'undefined') {
            var AbortController = function() {
                this.signal = new AbortSignal();
            };
            AbortController.prototype.abort = function(reason) {
                if (this.signal.aborted) return;
                this.signal.aborted = true;
                this.signal.reason = reason;
                this.signal.dispatchEvent({ type: 'abort' });
            };
            globalThis.AbortController = AbortController;
        }

        // atob/btoa polyfills
        if (typeof atob === 'undefined') {
            globalThis.atob = function(input) {
                var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=';
                var str = String(input).replace(/=+$/, '');
                if (str.length % 4 === 1) {
                    throw new Error('InvalidCharacterError');
                }
                var output = '';
                var bc = 0, bs, buffer, idx = 0;
                while ((buffer = str.charAt(idx++))) {
                    buffer = chars.indexOf(buffer);
                    if (buffer === -1) continue;
                    bs = bc % 4 ? bs * 64 + buffer : buffer;
                    if (bc++ % 4) {
                        output += String.fromCharCode(255 & (bs >> ((-2 * bc) & 6)));
                    }
                }
                return output;
            };
        }
        if (typeof btoa === 'undefined') {
            globalThis.btoa = function(input) {
                var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=';
                var str = String(input);
                var output = '';
                for (
                    var block, charCode, idx = 0, map = chars;
                    str.charAt(idx | 0) || (map = '=', idx % 1);
                    output += map.charAt(63 & (block >> (8 - (idx % 1) * 8)))
                ) {
                    charCode = str.charCodeAt(idx += 3 / 4);
                    if (charCode > 0xFF) {
                        throw new Error('InvalidCharacterError');
                    }
                    block = (block << 8) | charCode;
                }
                return output;
            };
        }

        // URL class
        var URL = function(urlString, base) {
            var fullUrl = urlString;
            if (base && !/^https?:\/\//i.test(urlString)) {
                // Resolve relative URL against base
                var b = typeof base === 'string' ? base : base.href;
                if (urlString.charAt(0) === '/') {
                    var m = b.match(/^(https?:\/\/[^\/]+)/);
                    fullUrl = m ? m[1] + urlString : urlString;
                } else {
                    fullUrl = b.replace(/\/[^\/]*$/, '/') + urlString;
                }
            }
            var parsed = __parse_url(fullUrl);
            var data = JSON.parse(parsed);
            this.href = fullUrl;
            this.protocol = data.protocol;
            this.host = data.host;
            this.hostname = data.hostname;
            this.port = data.port;
            this.pathname = data.pathname;
            this.search = data.search;
            this.hash = data.hash;
            this.origin = data.protocol + '//' + data.host;
            // Build searchParams from search string
            this.searchParams = new URLSearchParams(data.search || '');
        };
        URL.prototype.toString = function() { return this.href; };

        // URLSearchParams class
        var URLSearchParams = function(init) {
            this._params = {};
            var self = this;
            if (init && typeof init === 'object' && !Array.isArray(init)) {
                Object.keys(init).forEach(function(key) {
                    self._params[key] = String(init[key]);
                });
            } else if (typeof init === 'string') {
                init.replace(/^\?/, '').split('&').forEach(function(pair) {
                    var parts = pair.split('=');
                    if (parts[0]) {
                        self._params[decodeURIComponent(parts[0])] = decodeURIComponent(parts[1] || '');
                    }
                });
            }
        };
        URLSearchParams.prototype.toString = function() {
            var self = this;
            return Object.keys(this._params).map(function(key) {
                return encodeURIComponent(key) + '=' + encodeURIComponent(self._params[key]);
            }).join('&');
        };
        URLSearchParams.prototype.get = function(key) {
            return this._params.hasOwnProperty(key) ? this._params[key] : null;
        };
        URLSearchParams.prototype.set = function(key, value) {
            this._params[key] = String(value);
        };
        URLSearchParams.prototype.append = function(key, value) {
            this._params[key] = String(value);
        };
        URLSearchParams.prototype.has = function(key) {
            return this._params.hasOwnProperty(key);
        };
        URLSearchParams.prototype.delete = function(key) {
            delete this._params[key];
        };
        URLSearchParams.prototype.keys = function() {
            return Object.keys(this._params);
        };
        URLSearchParams.prototype.values = function() {
            var self = this;
            return Object.keys(this._params).map(function(k) { return self._params[k]; });
        };
        URLSearchParams.prototype.entries = function() {
            var self = this;
            return Object.keys(this._params).map(function(k) { return [k, self._params[k]]; });
        };
        URLSearchParams.prototype.forEach = function(callback) {
            var self = this;
            Object.keys(this._params).forEach(function(key) {
                callback(self._params[key], key, self);
            });
        };
        URLSearchParams.prototype.getAll = function(key) {
            return this._params.hasOwnProperty(key) ? [this._params[key]] : [];
        };
        URLSearchParams.prototype.sort = function() {
            var sorted = {};
            var self = this;
            Object.keys(this._params).sort().forEach(function(k) { sorted[k] = self._params[k]; });
            this._params = sorted;
        };

        // Cheerio implementation
        var cheerio = {
            load: function(html) {
                var docId = __cheerio_load(html);

                var $ = function(selector, context) {
                    // Handle $(wrapper) - return wrapper as-is
                    if (selector && selector._elementIds) {
                        return selector;
                    }
                    // Handle $(selector, context) pattern
                    if (context && context._elementIds && context._elementIds.length > 0) {
                        // Search within context element
                        var allIds = [];
                        for (var i = 0; i < context._elementIds.length; i++) {
                            var childIdsJson = __cheerio_find(docId, context._elementIds[i], selector);
                            var childIds = JSON.parse(childIdsJson);
                            allIds = allIds.concat(childIds);
                        }
                        return createCheerioWrapperFromIds(docId, allIds);
                    }
                    // Standard $(selector) call
                    return createCheerioWrapper(docId, selector);
                };

                $.html = function(el) {
                    if (el && el._elementIds && el._elementIds.length > 0) {
                        return __cheerio_html(docId, el._elementIds[0]);
                    }
                    return __cheerio_html(docId, '');
                };

                return $;
            }
        };

        function createCheerioWrapper(docId, selector) {
            var elementIds;
            if (typeof selector === 'string') {
                var idsJson = __cheerio_select(docId, selector);
                elementIds = JSON.parse(idsJson);
            } else {
                elementIds = [];
            }

            var wrapper = {
                _docId: docId,
                _elementIds: elementIds,
                length: elementIds.length,

                each: function(callback) {
                    for (var i = 0; i < elementIds.length; i++) {
                        var elWrapper = createCheerioWrapperFromIds(docId, [elementIds[i]]);
                        callback.call(elWrapper, i, elWrapper);
                    }
                    return wrapper;
                },

                find: function(sel) {
                    var allIds = [];
                    for (var i = 0; i < elementIds.length; i++) {
                        var childIdsJson = __cheerio_find(docId, elementIds[i], sel);
                        var childIds = JSON.parse(childIdsJson);
                        allIds = allIds.concat(childIds);
                    }
                    return createCheerioWrapperFromIds(docId, allIds);
                },

                text: function() {
                    if (elementIds.length === 0) return '';
                    return __cheerio_text(docId, elementIds.join(','));
                },

                html: function() {
                    if (elementIds.length === 0) return '';
                    return __cheerio_inner_html(docId, elementIds[0]);
                },

                attr: function(name) {
                    if (elementIds.length === 0) return undefined;
                    var val = __cheerio_attr(docId, elementIds[0], name);
                    return val === '__UNDEFINED__' ? undefined : val;
                },

                first: function() {
                    return createCheerioWrapperFromIds(docId, elementIds.length > 0 ? [elementIds[0]] : []);
                },

                last: function() {
                    return createCheerioWrapperFromIds(docId, elementIds.length > 0 ? [elementIds[elementIds.length - 1]] : []);
                },

                next: function() {
                    var nextIds = [];
                    for (var i = 0; i < elementIds.length; i++) {
                        var nextId = __cheerio_next(docId, elementIds[i]);
                        if (nextId && nextId !== '__NONE__') {
                            nextIds.push(nextId);
                        }
                    }
                    return createCheerioWrapperFromIds(docId, nextIds);
                },

                prev: function() {
                    var prevIds = [];
                    for (var i = 0; i < elementIds.length; i++) {
                        var prevId = __cheerio_prev(docId, elementIds[i]);
                        if (prevId && prevId !== '__NONE__') {
                            prevIds.push(prevId);
                        }
                    }
                    return createCheerioWrapperFromIds(docId, prevIds);
                },

                eq: function(index) {
                    if (index >= 0 && index < elementIds.length) {
                        return createCheerioWrapperFromIds(docId, [elementIds[index]]);
                    }
                    return createCheerioWrapperFromIds(docId, []);
                },

                get: function(index) {
                    if (typeof index === 'number') {
                        if (index >= 0 && index < elementIds.length) {
                            return createCheerioWrapperFromIds(docId, [elementIds[index]]);
                        }
                        return undefined;
                    }
                    return elementIds.map(function(id) {
                        return createCheerioWrapperFromIds(docId, [id]);
                    });
                },

                map: function(callback) {
                    var results = [];
                    for (var i = 0; i < elementIds.length; i++) {
                        var elWrapper = createCheerioWrapperFromIds(docId, [elementIds[i]]);
                        var result = callback.call(elWrapper, i, elWrapper);
                        if (result !== undefined && result !== null) {
                            results.push(result);
                        }
                    }
                    // Return object with get() for cheerio compatibility
                    return {
                        length: results.length,
                        get: function(index) {
                            if (typeof index === 'number') {
                                return results[index];
                            }
                            return results;
                        },
                        toArray: function() {
                            return results;
                        }
                    };
                },

                filter: function(selectorOrCallback) {
                    if (typeof selectorOrCallback === 'function') {
                        var filteredIds = [];
                        for (var i = 0; i < elementIds.length; i++) {
                            var elWrapper = createCheerioWrapperFromIds(docId, [elementIds[i]]);
                            var result = selectorOrCallback.call(elWrapper, i, elWrapper);
                            if (result) {
                                filteredIds.push(elementIds[i]);
                            }
                        }
                        return createCheerioWrapperFromIds(docId, filteredIds);
                    }
                    return wrapper;
                },

                children: function(sel) {
                    return this.find(sel || '*');
                },

                parent: function() {
                    return createCheerioWrapperFromIds(docId, []);
                },

                toArray: function() {
                    return elementIds.map(function(id) {
                        return createCheerioWrapperFromIds(docId, [id]);
                    });
                }
            };

            return wrapper;
        }

        function createCheerioWrapperFromIds(docId, ids) {
            var wrapper = {
                _docId: docId,
                _elementIds: ids,
                length: ids.length,

                each: function(callback) {
                    for (var i = 0; i < ids.length; i++) {
                        var elWrapper = createCheerioWrapperFromIds(docId, [ids[i]]);
                        callback.call(elWrapper, i, elWrapper);
                    }
                    return wrapper;
                },

                find: function(sel) {
                    var allIds = [];
                    for (var i = 0; i < ids.length; i++) {
                        var childIdsJson = __cheerio_find(docId, ids[i], sel);
                        var childIds = JSON.parse(childIdsJson);
                        allIds = allIds.concat(childIds);
                    }
                    return createCheerioWrapperFromIds(docId, allIds);
                },

                text: function() {
                    if (ids.length === 0) return '';
                    return __cheerio_text(docId, ids.join(','));
                },

                html: function() {
                    if (ids.length === 0) return '';
                    return __cheerio_inner_html(docId, ids[0]);
                },

                attr: function(name) {
                    if (ids.length === 0) return undefined;
                    var val = __cheerio_attr(docId, ids[0], name);
                    return val === '__UNDEFINED__' ? undefined : val;
                },

                first: function() {
                    return createCheerioWrapperFromIds(docId, ids.length > 0 ? [ids[0]] : []);
                },

                last: function() {
                    return createCheerioWrapperFromIds(docId, ids.length > 0 ? [ids[ids.length - 1]] : []);
                },

                next: function() {
                    var nextIds = [];
                    for (var i = 0; i < ids.length; i++) {
                        var nextId = __cheerio_next(docId, ids[i]);
                        if (nextId && nextId !== '__NONE__') {
                            nextIds.push(nextId);
                        }
                    }
                    return createCheerioWrapperFromIds(docId, nextIds);
                },

                prev: function() {
                    var prevIds = [];
                    for (var i = 0; i < ids.length; i++) {
                        var prevId = __cheerio_prev(docId, ids[i]);
                        if (prevId && prevId !== '__NONE__') {
                            prevIds.push(prevId);
                        }
                    }
                    return createCheerioWrapperFromIds(docId, prevIds);
                },

                eq: function(index) {
                    if (index >= 0 && index < ids.length) {
                        return createCheerioWrapperFromIds(docId, [ids[index]]);
                    }
                    return createCheerioWrapperFromIds(docId, []);
                },

                get: function(index) {
                    if (typeof index === 'number') {
                        if (index >= 0 && index < ids.length) {
                            return createCheerioWrapperFromIds(docId, [ids[index]]);
                        }
                        return undefined;
                    }
                    return ids.map(function(id) {
                        return createCheerioWrapperFromIds(docId, [id]);
                    });
                },

                map: function(callback) {
                    var results = [];
                    for (var i = 0; i < ids.length; i++) {
                        var elWrapper = createCheerioWrapperFromIds(docId, [ids[i]]);
                        var result = callback.call(elWrapper, i, elWrapper);
                        if (result !== undefined && result !== null) {
                            results.push(result);
                        }
                    }
                    // Return object with get() for cheerio compatibility
                    return {
                        length: results.length,
                        get: function(index) {
                            if (typeof index === 'number') {
                                return results[index];
                            }
                            return results;
                        },
                        toArray: function() {
                            return results;
                        }
                    };
                },

                filter: function(selectorOrCallback) {
                    if (typeof selectorOrCallback === 'function') {
                        var filteredIds = [];
                        for (var i = 0; i < ids.length; i++) {
                            var elWrapper = createCheerioWrapperFromIds(docId, [ids[i]]);
                            var result = selectorOrCallback.call(elWrapper, i, elWrapper);
                            if (result) {
                                filteredIds.push(ids[i]);
                            }
                        }
                        return createCheerioWrapperFromIds(docId, filteredIds);
                    }
                    return wrapper;
                },

                children: function(sel) {
                    return this.find(sel || '*');
                },

                parent: function() {
                    return createCheerioWrapperFromIds(docId, []);
                },

                toArray: function() {
                    return ids.map(function(id) {
                        return createCheerioWrapperFromIds(docId, [id]);
                    });
                }
            };

            return wrapper;
        }

        // Require function for CommonJS modules
        var require = function(moduleName) {
            if (moduleName === 'cheerio' || moduleName === 'cheerio-without-node-native' || moduleName === 'react-native-cheerio') {
                return cheerio;
            }
            if (moduleName === 'crypto-js') {
                if (globalThis.CryptoJS) return globalThis.CryptoJS;
                throw new Error("Module 'crypto-js' failed to load");
            }
            throw new Error("Module '" + moduleName + "' is not available");
        };

        // Array.prototype.flat polyfill
        if (!Array.prototype.flat) {
            Array.prototype.flat = function(depth) {
                depth = depth === undefined ? 1 : Math.floor(depth);
                if (depth < 1) return Array.prototype.slice.call(this);
                return (function flatten(arr, d) {
                    return d > 0
                        ? arr.reduce(function(acc, val) {
                            return acc.concat(Array.isArray(val) ? flatten(val, d - 1) : val);
                        }, [])
                        : arr.slice();
                })(this, depth);
            };
        }

        // Array.prototype.flatMap polyfill
        if (!Array.prototype.flatMap) {
            Array.prototype.flatMap = function(callback, thisArg) {
                return this.map(callback, thisArg).flat();
            };
        }

        // Object.entries polyfill
        if (!Object.entries) {
            Object.entries = function(obj) {
                var result = [];
                for (var key in obj) {
                    if (obj.hasOwnProperty(key)) {
                        result.push([key, obj[key]]);
                    }
                }
                return result;
            };
        }

        // Object.fromEntries polyfill
        if (!Object.fromEntries) {
            Object.fromEntries = function(entries) {
                var result = {};
                for (var i = 0; i < entries.length; i++) {
                    result[entries[i][0]] = entries[i][1];
                }
                return result;
            };
        }

        // String.prototype.replaceAll polyfill
        if (!String.prototype.replaceAll) {
            String.prototype.replaceAll = function(search, replace) {
                if (search instanceof RegExp) {
                    if (!search.global) {
                        throw new TypeError('replaceAll must be called with a global RegExp');
                    }
                    return this.replace(search, replace);
                }
                return this.split(search).join(replace);
            };
        }
    """.trimIndent()
}
