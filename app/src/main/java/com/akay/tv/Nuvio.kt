package com.akay.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.LinkedHashSet
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Bir scraper'ın bulduğu altyazı dosyası: VTT/SRT bağlantısı, dil kodu ve görünen adı. */
data class NuvioSub(val url: String, val lang: String = "", val label: String = "", val hdrs: Map<String, String> = emptyMap())

/** Bir Nuvio scraper'ının bulduğu akış: adres + sunucunun istediği başlıklar + altyazılar.
 *  [lang]: akış adındaki dublaj/dil bilgisinden çıkarılan ses dili kodu ("tr", "en", …); bilinmiyorsa "". */
data class NuvioStream(val name: String, val url: String, val quality: String, val headers: Map<String, String>, val subtitles: List<NuvioSub> = emptyList(), val lang: String = "") {
    /** Oynatıcının anladığı Kodi biçimi: "adres|Referer=X&User-Agent=Y" */
    fun toRaw(): String = if (headers.isEmpty()) url else url + "|" + headers.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
}

/** resolve() sonucu: bulunan akışlar; akış yoksa nedenin kısa açıklaması (not). */
data class NuvioResult(val streams: List<NuvioStream>, val note: String = "")

/**
 * Nuvio biçimli eklentilerin scraper JS'lerini gizli bir WebView'de çalıştırır.
 * Sağlayıcılar yalnızca `fetch` kullanır; fetch, OkHttp'e köprülenir (CORS yok),
 * böylece akış adresleri cihazda bulunur. Sunucu tarafında akış API'si yoktur.
 */
object Nuvio {

    private var view: WebView? = null
    private var runId = 0
    internal val cookieJar = MemCookieJar()
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(18, TimeUnit.SECONDS)
        .followRedirects(true).followSslRedirects(true)
        .cookieJar(cookieJar).build()

    // Bazı siteler oturum çerezi ister; scraper istekleri arasında bellekte tutulur.
    // QuickJS motoru da aynı depoyu kullanır (bkz. QjsNuvio).
    internal class MemCookieJar : okhttp3.CookieJar {
        private val store = java.util.concurrent.ConcurrentHashMap<String, MutableList<okhttp3.Cookie>>()
        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
            val list = store.getOrPut(url.host) { java.util.Collections.synchronizedList(mutableListOf()) }
            kotlin.synchronized(list) {
                cookies.forEach { c ->
                    list.removeAll { it.name == c.name && it.path == c.path }
                    list.add(c)
                }
            }
        }
        override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> =
            store[url.host]?.toList()?.filter { it.matches(url) } ?: emptyList()
    }

    private val bridge = Bridge()

    private class Bridge {
        // İstek başına iş parçacığı açmak (ve her yanıtı belleğe almak) OOM'a yol açıyordu;
        // sabit havuz + yanıt boyutu sınırı belleği denetim altında tutar. 16 iş parçacığı
        // 15 sağlayıcının isteklerinin kuyrukta bekleyip yavaşlamasını önler.
        private val pool = java.util.concurrent.Executors.newFixedThreadPool(16)

        // WebView'in JS iş parçacığında çağrılır; ağ isteğini havuza alır,
        // yanıtı ana iş parçacığı üzerinden JS'e geri verir.
        @JavascriptInterface
        fun req(id: Int, method: String, url: String, opts: String) {
            pool.execute {
                val out = JsonObject()
                try {
                    val o = try { JsonParser.parseString(opts).asJsonObject } catch (e: Exception) { JsonObject() }
                    val hdrs = o.obj("headers")
                    val rb = Request.Builder().url(url)
                    var ct = "application/json"
                    hdrs?.entrySet()?.forEach { (k, v) ->
                        val key = k ?: return@forEach
                        val value = try { v?.asString ?: "" } catch (e: Exception) { "" }
                        // OkHttp gzip'i kendi yönetir; host ve uzunluk da oto eklenir.
                        if (key.equals("accept-encoding", true) || key.equals("host", true) || key.equals("content-length", true)) return@forEach
                        if (key.equals("content-type", true)) ct = value else rb.header(key, value)
                    }
                    val body = o.str("body")
                    if (method.equals("post", true) && body.isNotBlank()) rb.post(body.toRequestBody(ct.toMediaType()))
                    else rb.method(method, null)
                    client.newCall(rb.build()).execute().use { r ->
                        val h = JsonObject()
                        r.headers.names().forEach { n -> h.addProperty(n.lowercase(), r.header(n).orEmpty()) }
                        // Gövde en çok 2 MB okunur; scraper'lar sayfa/JSON okur, dev yanıtlar belleği patlatmasın.
                        val bodyText = runCatching { r.peekBody(2_000_000L).string() }.getOrElse { "" }
                        out.addProperty("status", r.code)
                        out.addProperty("ok", r.isSuccessful)
                        out.addProperty("url", r.request.url.toString())
                        out.addProperty("body", bodyText)
                        out.add("headers", h)
                    }
                } catch (e: Exception) {
                    out.addProperty("error", e.message ?: "ağ hatası")
                }
                val payload = out.toString()
                Handler(Looper.getMainLooper()).post {
                    try { view?.evaluateJavascript("window.__akayResolveReq($id,$payload)", null) } catch (e: Exception) { }
                }
            }
        }
    }

    // fetch köprüsü: JS tarafında Promise, ağ tarafında OkHttp. Yanıtlar metin olarak gelir (base64 yok:
    // gereksiz kopyaları ve TextDecoder bağımlılığını önler).
    private val BRIDGE_JS = """
        (function(){
          window.__akayScrapers = [];
          window.__akayDone = null;
          window.__akayReqSeq = 0;
          var pend = {};
          function makeResp(r){
            var hd = r.headers||{};
            var body = r.body||"";
            return {
              ok: !!r.ok, status: r.status||200, statusText:"", url: r.url||"",
              redirected:false, type:"basic",
              headers:{ get: function(n){ var v=hd[String(n).toLowerCase()]; return v==null?null:String(v); },
                        forEach: function(fn){ for(var k in hd) fn(hd[k], k); } },
              text: function(){ return Promise.resolve(body); },
              json: function(){ return Promise.resolve(JSON.parse(body||"null")); },
              arrayBuffer: function(){ var u=new Uint8Array(body.length); for(var i=0;i<body.length;i++)u[i]=body.charCodeAt(i); return Promise.resolve(u.buffer); },
              blob: function(){ var u=new Uint8Array(body.length); for(var i=0;i<body.length;i++)u[i]=body.charCodeAt(i); return Promise.resolve(new Blob([u])); }
            };
          }
          window.__akayResolveReq = function(id, r){
            var p = pend[id]; if(!p) return;
            delete pend[id];
            if(r && r.error) p.rej(new Error(r.error)); else p.res(makeResp(r));
          };
          window.fetch = function(url, opts){
            opts = opts||{};
            var method = (opts.method||"GET").toUpperCase();
            var headers = {};
            var hd = opts.headers||{};
            if(hd && typeof hd.forEach==="function"){ hd.forEach(function(v,k){ headers[String(k).toLowerCase()]=String(v); }); }
            else { for(var k in hd) headers[k.toLowerCase()]=String(hd[k]); }
            var body = null;
            if(opts.body!=null){ body = (typeof opts.body==="string")?opts.body:String(opts.body); }
            return new Promise(function(res,rej){
              var id = ++window.__akayReqSeq;
              pend[id] = {res:res, rej:rej};
              try { window.__akay.req(id, method, String(url), JSON.stringify({headers:headers, body:body})); }
              catch(e){ delete pend[id]; rej(e); }
            });
          };
        })();
    """.trimIndent()

    private fun ensure(ctx: Context): WebView? {
        view?.let { return it }
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 26 && WebView.getCurrentWebViewPackage() == null) return null
            val v = WebView(ctx.applicationContext)
            v.settings.javaScriptEnabled = true
            v.settings.domStorageEnabled = true
            v.addJavascriptInterface(bridge, "__akay")
            v.loadUrl("about:blank")
            view = v
            v
        } catch (e: Exception) { null }
    }

    /** Scraper'ın çalışırken biriktirdiği çerezleri "Cookie" başlığı biçiminde döndürür;
     *  bazı sağlayıcılar akış adresini yalnızca o oturum çereziyle açar. */
    fun cookiesFor(url: String): String? = try {
        val h = url.toHttpUrlOrNull() ?: return null
        val list = client.cookieJar.loadForRequest(h)
        if (list.isEmpty()) null else list.joinToString("; ") { "${it.name}=${it.value}" }
    } catch (e: Exception) { null }

    /** Kısa süreli sonuç önbelleği: aynı içerik tekrar açıldığında tarama yapılmadan hemen oynatılır. */
    private data class ResolveCache(val streams: List<NuvioStream>, val note: String, val at: Long)
    private val resolveCache = java.util.concurrent.ConcurrentHashMap<String, ResolveCache>()
    private const val RESOLVE_CACHE_MS = 10 * 60_000L

    /** Sağlayıcı çağrı biçimi (NuvioTV ile aynı): sayısal kimlik, tür "movie"/"tv", sezon/bölüm gerçek değerler (filmde null). */
    internal data class CallArgs(val id: String, val mediaType: String, val season: Int?, val episode: Int?)

    internal fun parseCallArgs(vid: String, type: String): CallArgs {
        val parts = vid.trim().split(':')
        val prefix = parts.getOrNull(0)?.lowercase()
        // Anime mutlak bölüm kimlikleri: kitsu:6448:68 → sezon null, bölüm 68
        if (parts.size == 3 && prefix in setOf("kitsu", "mal", "anilist", "anidb")) {
            val ep = parts[2].toIntOrNull()
            if (ep != null && parts[1].toLongOrNull() != null) return CallArgs(parts[1], "tv", null, ep)
        }
        // Bölüm kimlikleri kimlik:sezon:bölüm biçimindedir: tmdb:337372:1:2 → 337372, S1E2
        if (parts.size >= 4) {
            val s = parts[2].toIntOrNull(); val e = parts[3].toIntOrNull()
            if (s != null && e != null) return CallArgs(parts[1], "tv", s, e)
        }
        val id = if (parts.size >= 2 && prefix in setOf("tmdb", "movie", "series")) parts[1] else vid
        val mt = if (type == "series") "tv" else "movie"
        return CallArgs(id, mt, null, null)
    }

    /** Kurulu ve açık Nuvio biçimli eklentilerden akış adreslerini toplar; tercih edilen ses diline,
     *  ardından kaliteye göre sıralar.
     *  [base], içeriğin geldiği katalog eklentisinin adresidir: güncellemeden önce kurulan katalogların
     *  kardeş izleme eklentisi hesabı bulunmayabilir; o zaman kardeş adres geçici olarak kullanılır. */
    suspend fun resolve(ctx: Context, st: AppState, vid: String, type: String, base: String = ""): NuvioResult {
        // Ayarlar > Eklentiler > Kaynak motoru: 0=QuickJS (varsayılan), 1=WebView (eski yedek)
        val engine = if (st.prefs.int("scrapeEngine", 0) == 1) "webview" else "quickjs"
        val ck = "$vid|$type|$base|$engine"
        resolveCache[ck]?.takeIf { System.currentTimeMillis() - it.at < RESOLVE_CACHE_MS }?.let {
            return NuvioResult(it.streams, it.note)
        }
        val plugins = st.accounts.filter { it.type == "addon" && st.prefs.bool("accOn_${it.id}", true) }
            .filter { runCatching { AddonApi(it).isPlugin() }.getOrDefault(false) }
        val extra = if (base.isNotBlank()) AddonApi.siblingPlugin(base)?.takeIf { cand ->
            plugins.none { it.url.trim().trimEnd('/') == cand.trim().trimEnd('/') }
        }?.let { Account("tmp-" + java.util.UUID.randomUUID().toString(), "İzleme eklentisi", "addon", url = it) } else null
        if (plugins.isEmpty() && extra == null) return NuvioResult(emptyList(), "izleme eklentisi bulunamadı")
        val notes = LinkedHashSet<String>()
        val all = (plugins + listOfNotNull(extra)).flatMap { p ->
            val (list, note) = runCatching { AddonApi(p).nuvioStreams(ctx, vid, type, engine) }
                .getOrElse { emptyList<NuvioStream>() to (it.message ?: "hata") }
            if (note.isNotBlank()) notes.add("${p.name}: $note")
            list
        }
        val seen = LinkedHashSet<String>()
        // Tercih edilen ses dili (Ayarlar > Tercih edilen ses dili) önce gelir, sonra kalite:
        // dublajlı sürüm, yüksek çözünürlüklü orijinal sesli sürüme yenilmez. Dil bilinmiyorsa yalnızca kalite sıralar.
        val want = st.prefs.str("audioLang", "tr")
        fun langRank(s: NuvioStream): Int = when {
            want.isBlank() || s.lang.isBlank() -> 1
            s.lang.equals(want, true) -> 2
            else -> 0
        }
        val streams = all.filter { seen.add(it.url) }
            .sortedWith(compareByDescending<NuvioStream> { langRank(it) }.thenByDescending { qualityScore(it.quality) })
        val res = NuvioResult(streams, if (streams.isEmpty()) notes.joinToString(" · ") else "")
        if (streams.isNotEmpty()) resolveCache[ck] = ResolveCache(streams, res.note, System.currentTimeMillis())
        return res
    }

    /** Akış adındaki dublaj/dil bilgisini ayrı alana çıkarır: "Film (2023) Türkçe Dublaj 1080p" → "tr".
     *  Dil adı + dublaj → o dil; tek başına "Dublaj" → "tr" (TR sitelerinin geleneği);
     *  yalnızca "Altyazılı" → ses orijinal dildedir → ""; bilinmiyorsa "". */
    fun langFromName(name: String): String {
        val s = name.lowercase().replace("\u0307", "")
        val dub = Regex("\\b(dublaj\\w*|dubbed|dub)\\b").containsMatchIn(s)
        val sub = Regex("\\b(altyaz\\w*|subtitled|subbed|subs?)\\b").containsMatchIn(s)
        val named = listOf(
            "tr" to listOf("türkçe", "turkce", "türkce", "turkçe", "turkish"),
            "en" to listOf("ingilizce", "english"),
            "de" to listOf("almanca", "german", "deutsch"),
            "fr" to listOf("fransızca", "fransizca", "french"),
            "ar" to listOf("arapça", "arapca", "arabic"),
            "ru" to listOf("rusça", "rusca", "russian")
        ).firstOrNull { (_, words) -> words.any { it in s } }?.first
        return when {
            dub && named != null -> named
            dub -> "tr"
            sub -> ""
            named != null -> named
            else -> ""
        }
    }

    /** Dil değerini ISO-639-1 koduna çevirir: "Türkçe", "Turkish", "tur", "tr-TR" → "tr".
     *  Sağlayıcılar altyazı/ses dilini her biçimde gönderebilir; ExoPlayer standart kod bekler.
     *  Tanınmayan değerde boş döner. */
    fun langCode(raw: String): String {
        val s = raw.trim().lowercase().replace("\u0307", "")
        if (s.isEmpty()) return ""
        val w = s.replace('_', '-').substringBefore('-')
        val byCode = mapOf(
            "tr" to "tr", "tur" to "tr",
            "en" to "en", "eng" to "en",
            "de" to "de", "deu" to "de", "ger" to "de",
            "fr" to "fr", "fra" to "fr", "fre" to "fr",
            "es" to "es", "spa" to "es",
            "it" to "it", "ita" to "it",
            "pt" to "pt", "por" to "pt",
            "ru" to "ru", "rus" to "ru",
            "ar" to "ar", "ara" to "ar",
            "fa" to "fa", "fas" to "fa", "per" to "fa",
            "hi" to "hi", "hin" to "hi",
            "ur" to "ur", "urd" to "ur",
            "ja" to "ja", "jpn" to "ja",
            "ko" to "ko", "kor" to "ko",
            "zh" to "zh", "zho" to "zh", "chi" to "zh",
            "nl" to "nl", "nld" to "nl", "dut" to "nl",
            "pl" to "pl", "pol" to "pl",
            "el" to "el", "ell" to "el", "gre" to "el",
            "he" to "he", "heb" to "he",
            "sv" to "sv", "swe" to "sv",
            "no" to "no", "nor" to "no",
            "da" to "da", "dan" to "da",
            "fi" to "fi", "fin" to "fi",
            "cs" to "cs", "ces" to "cs", "cze" to "cs",
            "hu" to "hu", "hun" to "hu",
            "ro" to "ro", "ron" to "ro", "rum" to "ro",
            "bg" to "bg", "bul" to "bg",
            "uk" to "uk", "ukr" to "uk",
            "sr" to "sr", "srp" to "sr",
            "hr" to "hr", "hrv" to "hr",
            "sk" to "sk", "slk" to "sk", "slo" to "sk",
            "sl" to "sl", "slv" to "sl",
            "id" to "id", "ind" to "id",
            "th" to "th", "tha" to "th",
            "vi" to "vi", "vie" to "vi"
        )
        byCode[w]?.let { return it }
        // Adla yazılmış diller (İngilizce/Türkçe adlar): "Turkish", "Türkçe", "English"…
        val names = mapOf(
            "turkish" to "tr", "türkçe" to "tr", "turkce" to "tr", "türk" to "tr", "turk" to "tr",
            "english" to "en", "ingilizce" to "en",
            "german" to "de", "deutsch" to "de", "almanca" to "de",
            "french" to "fr", "français" to "fr", "fransızca" to "fr", "fransizca" to "fr",
            "spanish" to "es", "español" to "es", "ispanyolca" to "es",
            "italian" to "it", "italiano" to "it", "italyanca" to "it",
            "portuguese" to "pt", "português" to "pt", "portekizce" to "pt",
            "russian" to "ru", "rusça" to "ru", "rusca" to "ru",
            "arabic" to "ar", "arapça" to "ar", "arapca" to "ar",
            "persian" to "fa", "farsi" to "fa", "farsça" to "fa", "farsca" to "fa",
            "hindi" to "hi", "urdu" to "ur",
            "japanese" to "ja", "japonca" to "ja",
            "korean" to "ko", "korece" to "ko",
            "chinese" to "zh", "çince" to "zh", "cince" to "zh",
            "dutch" to "nl", "flemenkçe" to "nl", "hollandaca" to "nl",
            "polish" to "pl", "lehçe" to "pl", "polonyaca" to "pl",
            "greek" to "el", "yunanca" to "el",
            "hebrew" to "he", "ibranice" to "he", "i̇branice" to "he",
            "swedish" to "sv", "isvecce" to "sv", "i̇sveççe" to "sv",
            "norwegian" to "no", "norvecce" to "no", "norveççe" to "no",
            "danish" to "da", "danca" to "da",
            "finnish" to "fi", "fince" to "fi",
            "czech" to "cs", "cekce" to "cs", "çekçe" to "cs",
            "hungarian" to "hu", "macarca" to "hu",
            "romanian" to "ro", "romence" to "ro",
            "bulgarian" to "bg", "bulgarca" to "bg",
            "ukrainian" to "uk", "ukraynaca" to "uk",
            "serbian" to "sr", "sirpca" to "sr", "sırpça" to "sr",
            "croatian" to "hr", "hirvatca" to "hr", "hırvatça" to "hr",
            "slovak" to "sk", "slovakca" to "sk", "slovakça" to "sk",
            "slovene" to "sl", "slovence" to "sl",
            "indonesian" to "id", "endonezce" to "id",
            "thai" to "th", "tayca" to "th",
            "vietnamese" to "vi", "vietnamca" to "vi"
        )
        return names[s] ?: ""
    }

    private fun qualityScore(q: String): Int {
        val s = q.lowercase()
        return when {
            "4k" in s || "2160" in s -> 4000
            "1080" in s || "fhd" in s -> 1080
            "800" in s -> 800
            "720" in s || "hd" in s -> 720
            "480" in s -> 480
            "360" in s -> 360
            else -> 0
        }
    }

    /** evaluateJavascript'in geri çağrısını bekleyen sarmalayıcı (sıralı çalıştırma için). */
    private suspend fun evalJs(v: WebView, js: String): String = suspendCancellableCoroutine { cont ->
        try { v.evaluateJavascript(js) { res -> if (cont.isActive) cont.resume(res ?: "null") } }
        catch (e: Exception) { if (cont.isActive) cont.resume("null") }
    }

    private fun webViewVer(): String = try {
        if (android.os.Build.VERSION.SDK_INT >= 26) WebView.getCurrentWebViewPackage()?.versionName ?: "yok" else "eski Android"
    } catch (e: Exception) { "?" }

    /** Sağlayıcı betiklerini çalıştırır. Varsayılan motor QuickJS'tir (hafif, arka planda, NuvioTV ile aynı);
     *  motor başlatılamazsa eski WebView motoruna otomatik dönülür. Ayar ile kalıcı WebView seçilebilir. */
    suspend fun scrape(ctx: Context, scripts: List<String>, vid: String, type: String, engine: String = "quickjs"): Pair<List<JsonObject>, String> {
        if (engine == "webview") return scrapeWebview(ctx, scripts, vid, type)
        return try {
            val r = QjsNuvio.scrape(scripts, vid, type)
            Diag.log("nuvio", "QuickJS motoru: ${r.first.size} akış (${scripts.size} sağlayıcı)")
            r
        } catch (e: Exception) {
            Diag.log("nuvio", "QuickJS motoru kullanılamadı, WebView yedeğine geçiliyor: ${e.message}")
            scrapeWebview(ctx, scripts, vid, type)
        }
    }

    /** Eski WebView motoru (yedek): QuickJS'in yetersiz kaldığı durumlarda geri dönüş yolu. */
    private suspend fun scrapeWebview(ctx: Context, scripts: List<String>, vid: String, type: String): Pair<List<JsonObject>, String> {
        if (scripts.isEmpty()) return emptyList<JsonObject>() to "sağlayıcı betikleri alınamadı"
        return withContext(Dispatchers.Main) {
            val v = ensure(ctx) ?: return@withContext emptyList<JsonObject>() to "WebView kullanılamıyor (bileşen: ${webViewVer()})"
            val t0 = System.currentTimeMillis()
            try {
                v.evaluateJavascript(BRIDGE_JS, null)
                v.evaluateJavascript("window.__akayScrapers.length=0; window.__akayDone=null; window.__akayReqSeq=0; window.__akayStats=null;", null)
                val g = Gson()
                for (s in scripts) {
                    val js = g.toJson(s)
                    // Her betik globalThis.getStreams tanımlar; yakalayıp silerek sonraki betiğin üzerine yazmasını önle.
                    evalJs(v, "(function(){try{ eval($js); if(typeof globalThis!=='undefined'&&typeof globalThis.getStreams==='function'){ window.__akayScrapers.push(globalThis.getStreams); } }catch(e){} try{ delete globalThis.getStreams; }catch(e){} return 0;})()")
                }
                val loaded = (evalJs(v, "window.__akayScrapers.length").trim().toIntOrNull() ?: 0)
                if (loaded == 0) return@withContext emptyList<JsonObject>() to "sağlayıcı betikleri çalıştırılamadı (0/${scripts.size} yüklendi, WebView: ${webViewVer()})"
                val callArgs = parseCallArgs(vid, type)
                val jsVid = g.toJson(callArgs.id); val jsType = g.toJson(callArgs.mediaType)
                val jsSeason = g.toJson(callArgs.season); val jsEpisode = g.toJson(callArgs.episode)
                val run = ++runId
                v.evaluateJavascript("window.__akayRun=$run;", null)
                // NuvioTV gibi tüm sağlayıcıların bitmesi beklenir: böylece dublaj ve altyazılı
                // sürümler de dahil bütün kaynaklar listelenir. Her sağlayıcı 15 sn ile
                // sınırlandığından en kötü durumda bekleme 15 sn'dir.
                val call = "(function(){ var N=$run; var n=window.__akayScrapers.length; var flat=[]; var seen=0; var withS=0; var foundAt=0; var finished=false;" +
                    "function finish(){ if(finished||window.__akayRun!==N) return; finished=true; window.__akayStats={total:n,withStreams:withS}; window.__akayDone=JSON.stringify(flat); }" +
                    "function one(f){ return new Promise(function(res){ var done=false; var t=setTimeout(function(){ if(!done){done=true; res([]);} },15000);" +
                    "Promise.resolve().then(function(){ return f($jsVid,$jsType,$jsSeason,$jsEpisode); }).then(function(r){ if(!done){done=true; clearTimeout(t); res(Array.isArray(r)?r:[]);} })" +
                    ".catch(function(){ if(!done){done=true; clearTimeout(t); res([]);} }); }); }" +
                    "window.__akayScrapers.forEach(function(f){ one(f).then(function(r){ if(window.__akayRun!==N||finished) return;" +
                    "if(r.length>0){ if(foundAt===0) foundAt=Date.now(); withS++; } flat=flat.concat(r); seen++;" +
                    "var allDone=seen===n; var grace=foundAt>0&&(Date.now()-foundAt)>=15000;" +
                    "if(allDone||grace) finish(); }); });" +
                    "})();"
                v.evaluateJavascript(call, null)
                val raw = withTimeoutOrNull(60000) { awaitDone(v) }
                if (raw == null) return@withContext emptyList<JsonObject>() to "zaman aşımı (${scripts.size} sağlayıcı, 60 sn)"
                val list = try {
                    JsonParser.parseString(raw).asJsonArray.mapNotNull { it.takeIf { x -> x.isJsonObject }?.asJsonObject }
                } catch (e: Exception) {
                    return@withContext emptyList<JsonObject>() to "sonuç okunamadı"
                }
                if (list.isEmpty()) {
                    val secs = (System.currentTimeMillis() - t0) / 1000
                    val stats = runCatching {
                        JsonParser.parseString(evalJs(v, "window.__akayStats?JSON.stringify(window.__akayStats):'{}'")).asJsonObject
                    }.getOrNull()
                    val total = stats?.get("total")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                    val with = stats?.get("withStreams")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                    val bridgeOk = runCatching { evalJs(v, "typeof window.__akay") }.getOrNull()?.trim() == "object"
                    val note = when {
                        !bridgeOk -> "fetch köprüsü kurulamadı (WebView arayüzü kapalı olabilir, WebView: ${webViewVer()})"
                        total > 0 && with > 0 -> "$with/$total sağlayıcı akış döndürdü ama adres alınamadı (${secs}sn)"
                        total > 0 -> "$total sağlayıcı çalıştı, hiçbiri akış döndürmedi (${secs}sn)"
                        else -> "${scripts.size} sağlayıcı sonuç vermedi (${secs}sn)"
                    }
                    return@withContext emptyList<JsonObject>() to note
                }
                list to ""
            } catch (e: Exception) {
                emptyList<JsonObject>() to (e.message ?: "beklenmeyen hata")
            }
        }
    }

    private suspend fun awaitDone(v: WebView): String = suspendCancellableCoroutine { cont ->
        val start = System.currentTimeMillis()
        val handler = Handler(Looper.getMainLooper())
        val poll = object : Runnable {
            override fun run() {
                if (!cont.isActive) return
                if (System.currentTimeMillis() - start > 60000) { cont.resume("[]"); return }
                try {
                    v.evaluateJavascript("window.__akayDone || null") { s ->
                        if (!cont.isActive) return@evaluateJavascript
                        val el = try { JsonParser.parseString(s ?: "null") } catch (e: Exception) { null }
                        val str = el?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                        if (str != null) cont.resume(str) else handler.postDelayed(this, 250)
                    }
                } catch (e: Exception) { cont.resume("[]") }
            }
        }
        handler.post(poll)
    }
}
