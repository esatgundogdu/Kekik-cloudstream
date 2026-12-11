package com.keyiflerolsun

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Sayfaları görünmez bir WebView'in İÇİNDEN (aynı site kökünde `fetch`) çeker.
 *
 * Neden: Site Cloudflare doğrulamasının arkasında. WebView doğrulamayı kendiliğinden geçiyor, ama aynı çerezle
 * OkHttp'den yapılan istekler yine reddediliyor (çerez tarayıcının ağ parmak izine bağlı). İstekleri doğrulamayı
 * geçen tarayıcının kendisi yapınca bu sorun kalmıyor.
 *
 * Bu dosya bilerek sadece Android + coroutines kullanır (CloudStream API'sine bağlı değil).
 */
object DiziPalTarayici {
    private const val TAG = "DiziPal"

    /** Doğrulama sayfasının geçmesi için beklenen en uzun süre. */
    private const val OTURUM_SURE_MS = 25_000L
    /** Tek bir sayfa isteği için en uzun süre. */
    private const val ISTEK_SURE_MS  = 20_000L
    /** Oturum açılamazsa bu süre boyunca tekrar denenmez (her istek ayrı ayrı beklemesin). */
    private const val BASARISIZ_BEKLEME_MS = 2 * 60_000L
    /** Son kullanımdan bu kadar sonra WebView kapatılır. */
    private const val BOSTA_KAPAT_MS = 90_000L

    class Sonuc(
        val durum: Int,          // HTTP durum kodu (istek hiç yapılamadıysa 0)
        val adres: String,       // yönlendirmelerden sonraki adres
        val govde: String,
        val cloudflare: Boolean, // yanıt hâlâ Cloudflare doğrulama sayfası mı
        val hata: String? = null
    ) {
        val basarili get() = hata == null && !cloudflare && durum in 200..299
    }

    private val anaIs  = Handler(Looper.getMainLooper())
    private val kilit  = Mutex()
    private val sayac  = AtomicInteger(0)
    private val bekleyenler = ConcurrentHashMap<Int, CompletableDeferred<Sonuc>>()

    @Volatile private var webView: WebView? = null
    @Volatile private var hazirKok: String? = null   // oturumun açık olduğu site kökü (https://host)
    @Volatile private var sonKullanim = 0L
    @Volatile private var sonBasarisizlik = 0L

    /** Son başarısız oturum denemesinin özeti (tanı mesajı için). */
    @Volatile var sonDurum: String = "henüz denenmedi"
        private set

    private val bostaKapat = Runnable {
        if (System.currentTimeMillis() - sonKullanim >= BOSTA_KAPAT_MS - 500) kapat()
    }

    private fun kokAl(url: String): String? = Regex("""^https?://[^/]+""").find(url)?.value

    /** dizipal1603.com -> dizipal1604.com ya da site.com -> www.site.com gibi geçişler aynı site sayılır. */
    private fun ayniAile(kok1: String, kok2: String): Boolean {
        fun sade(kok: String) = kok.substringAfter("://").removePrefix("www.").replace(Regex("""\d+"""), "").lowercase()
        return sade(kok1) == sade(kok2) || (kok1.contains("dizipal", true) && kok2.contains("dizipal", true))
    }

    /** [url] sayfasını WebView içinden çeker. [kok] verilmezse url'in kökü kullanılır. */
    suspend fun getir(context: Context, url: String, kok: String? = null): Sonuc {
        val istenenKok = kok ?: kokAl(url) ?: return Sonuc(0, url, "", false, "geçersiz adres")

        var sonuc = tekIstek(context, url, istenenKok, yenile = false)
        if (sonuc.cloudflare) {
            // Doğrulamanın süresi dolmuş olabilir: oturumu yenileyip bir kez daha dene
            Log.d(TAG, "--> WebView isteği doğrulamaya takıldı, oturum yenileniyor")
            sonuc = tekIstek(context, url, istenenKok, yenile = true)
        }
        return sonuc
    }

    private suspend fun tekIstek(context: Context, url: String, kok: String, yenile: Boolean): Sonuc {
        val oturumKoku = kilit.withLock { oturumAc(context, kok, yenile) }
            ?: return Sonuc(0, url, "", false, "oturum açılamadı ($sonDurum)")

        sonKullanim = System.currentTimeMillis()
        anaIs.removeCallbacks(bostaKapat)
        anaIs.postDelayed(bostaKapat, BOSTA_KAPAT_MS)

        // Site başka bir adrese yönlendirdiyse (domain değişimi) isteği oturumun köküne taşı
        val hedef = if (url.startsWith(kok) && oturumKoku != kok) oturumKoku + url.removePrefix(kok) else url

        val kimlik = sayac.incrementAndGet()
        val bekleyen = CompletableDeferred<Sonuc>()
        bekleyenler[kimlik] = bekleyen

        val js = """
            (function(id, u){
              try {
                fetch(u, {credentials: 'include', redirect: 'follow'}).then(function(r){
                  return r.text().then(function(t){
                    DiziPalKopru.sonuc(id, r.status, r.url || u, r.headers.get('cf-mitigated') || '', t);
                  });
                }).catch(function(e){ DiziPalKopru.hata(id, String(e)); });
              } catch (e) { DiziPalKopru.hata(id, String(e)); }
            })($kimlik, ${JSONArray().put(hedef).toString().removeSurrounding("[", "]")});
        """.trimIndent()

        withContext(Dispatchers.Main) {
            val wv = webView
            if (wv == null) bekleyen.complete(Sonuc(0, hedef, "", false, "webview kapandı"))
            else wv.evaluateJavascript(js, null)
        }

        val sonuc = withTimeoutOrNull(ISTEK_SURE_MS) { bekleyen.await() }
        bekleyenler.remove(kimlik)
        return sonuc ?: Sonuc(0, hedef, "", false, "istek zaman aşımı")
    }

    /** JS tarafının sonuçları ilettiği köprü (WebView'in kendi iş parçacığında çağrılır). */
    class Kopru {
        @JavascriptInterface
        fun sonuc(kimlik: Int, durum: Int, adres: String, cfMitigated: String, govde: String) {
            val cf = cfMitigated.equals("challenge", ignoreCase = true) ||
                ((durum == 403 || durum == 503) && (govde.contains("Just a moment") || govde.contains("_cf_chl_opt")))
            bekleyenler.remove(kimlik)?.complete(Sonuc(durum, adres, govde, cf))
        }

        @JavascriptInterface
        fun hata(kimlik: Int, mesaj: String) {
            bekleyenler.remove(kimlik)?.complete(Sonuc(0, "", "", false, "fetch hatası: $mesaj"))
        }
    }

    /**
     * WebView'i [kok] sitesinde, doğrulaması geçilmiş hâlde hazırlar.
     * @return oturumun gerçek kökü (yönlendirme olduysa yeni adres) ya da başarısızsa null
     */
    private suspend fun oturumAc(context: Context, kok: String, yenile: Boolean): String? {
        val mevcut = hazirKok
        if (!yenile && webView != null && mevcut != null) return mevcut

        if (System.currentTimeMillis() - sonBasarisizlik < BASARISIZ_BEKLEME_MS) return null

        val sonuc = withTimeoutOrNull(2 * OTURUM_SURE_MS + 15_000L) { oturumAcIc(context, kok) }
        if (sonuc == null) sonBasarisizlik = System.currentTimeMillis()
        if (sonuc == null && hazirKok == null && !sonDurum.startsWith("doğrulama") && !sonDurum.startsWith("site")
            && !sonDurum.startsWith("webview")) {
            sonDurum = "oturum zaman aşımı"
        }
        return sonuc
    }

    private suspend fun oturumAcIc(context: Context, kok: String): String? {
        return withContext(Dispatchers.Main) {
            try {
                val wv = webView ?: olustur(context.applicationContext).also { webView = it }
                hazirKok = null
                sonDurum = "oturum açılıyor"

                // 1) Ana sayfaya git: Cloudflare doğrulaması (varsa) burada, gerçek tarayıcıda geçilir
                wv.loadUrl("$kok/")
                var durum = sayfaDurumu(wv)
                val bitis = System.currentTimeMillis() + OTURUM_SURE_MS
                var hataSayfasi = 0
                while (!durum.hazir && System.currentTimeMillis() < bitis) {
                    delay(400)
                    durum = sayfaDurumu(wv)
                    // Tarayıcının kendi hata sayfası (site açılmıyor / internet yok): boşuna bekleme
                    if (durum.adres.startsWith("chrome-error")) { if (++hataSayfasi >= 3) break } else hataSayfasi = 0
                }
                if (!durum.hazir && durum.adres.startsWith("chrome-error")) {
                    sonDurum = "site açılamadı (ağ hatası); başlık='${durum.baslik.take(40)}'"
                    Log.w(TAG, "--> WebView oturumu açılamadı: $sonDurum")
                    return@withContext null
                }
                if (!durum.hazir) {
                    sonDurum = "doğrulama ${OTURUM_SURE_MS / 1000} sn'de geçmedi; başlık='${durum.baslik.take(40)}' " +
                        "cf=${durum.cloudflare} adres='${durum.adres.take(50)}'"
                    Log.w(TAG, "--> WebView oturumu açılamadı: $sonDurum")
                    return@withContext null
                }
                val gercekKok = kokAl(durum.adres) ?: kok
                try { CookieManager.getInstance().flush() } catch (_: Exception) { }

                // 2) Reklam/betik çalıştırmayan hafif bir sayfaya geç (aynı site kökü yeterli)
                wv.loadUrl("$gercekKok/robots.txt")
                val hafifBitis = System.currentTimeMillis() + 6_000L
                while (System.currentTimeMillis() < hafifBitis) {
                    delay(250)
                    val d = sayfaDurumu(wv)
                    if (d.adres.endsWith("/robots.txt") && d.yuklendi) break
                }

                // Hafif sayfaya geçilemediyse (hata sayfası vb.) ana sayfaya dönüp orada kal
                val son = sayfaDurumu(wv)
                if (!son.adres.startsWith(gercekKok)) {
                    wv.loadUrl("$gercekKok/")
                    val donusBitis = System.currentTimeMillis() + OTURUM_SURE_MS
                    var d = sayfaDurumu(wv)
                    while (!(d.hazir && d.adres.startsWith(gercekKok)) && System.currentTimeMillis() < donusBitis) {
                        delay(400)
                        d = sayfaDurumu(wv)
                    }
                    if (!(d.hazir && d.adres.startsWith(gercekKok))) {
                        sonDurum = "site sayfası açılamadı; adres='${d.adres.take(60)}'"
                        return@withContext null
                    }
                }

                hazirKok = gercekKok
                sonDurum = "hazır ($gercekKok)"
                Log.d(TAG, "--> WebView oturumu hazır: $gercekKok")
                gercekKok
            } catch (e: Exception) {
                sonDurum = "webview hatası: ${e.javaClass.simpleName}: ${e.message}"
                Log.e(TAG, "--> $sonDurum")
                null
            }
        }
    }

    private class SayfaDurumu(val baslik: String, val adres: String, val yuklendi: Boolean, val cloudflare: Boolean) {
        val hazir get() = yuklendi && !cloudflare && adres.startsWith("http")
    }

    /** Ana iş parçacığında çağrılmalı. Sayfa değişirken geri çağrı düşebildiği için süre sınırı var. */
    private suspend fun sayfaDurumu(wv: WebView): SayfaDurumu {
        val bos = SayfaDurumu("", "", false, false)
        val bekleyen = CompletableDeferred<SayfaDurumu>()
        val js = "(function(){return JSON.stringify([document.title||'', location.href, document.readyState, " +
                 "(typeof window._cf_chl_opt !== 'undefined')]);})()"
        try {
            wv.evaluateJavascript(js) { ham ->
                val durum = try {
                    // evaluateJavascript sonucu JSON dizesi olarak verir: önce dizeyi, sonra içindeki diziyi çöz
                    val dizi = JSONArray(JSONArray("[$ham]").getString(0))
                    val baslik = dizi.getString(0)
                    SayfaDurumu(
                        baslik     = baslik,
                        adres      = dizi.getString(1),
                        yuklendi   = dizi.getString(2) != "loading",
                        cloudflare = dizi.getBoolean(3) || baslik.contains("Just a moment", ignoreCase = true)
                    )
                } catch (e: Exception) {
                    bos
                }
                bekleyen.complete(durum)
            }
        } catch (e: Exception) {
            return bos
        }
        return withTimeoutOrNull(2_000L) { bekleyen.await() } ?: bos
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun olustur(context: Context): WebView {
        val cerezler = CookieManager.getInstance()
        cerezler.setAcceptCookie(true)
        return WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // User-Agent değiştirilmiyor: Cloudflare varsayılan WebView UA'sı ile sorunsuz çalışıyor.
            cerezler.setAcceptThirdPartyCookies(this, true)
            addJavascriptInterface(Kopru(), "DiziPalKopru")
            webViewClient = object : WebViewClient() {
                // Reklam vb. başka sitelere gitmeyi engelle; sadece aynı site içinde kal
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame) return false
                    val hedefKok = kokAl(request.url.toString()) ?: return true
                    val simdiki  = kokAl(view.url ?: "") ?: return false
                    return !ayniAile(hedefKok, simdiki)
                }
            }
        }
    }

    /** WebView'i kapatır (boşta kalınca ya da elle doğrulamadan sonra oturumu yenilemek için). */
    fun kapat() {
        sonBasarisizlik = 0L
        anaIs.post {
            try {
                webView?.stopLoading()
                webView?.destroy()
            } catch (_: Exception) { }
            webView = null
            hazirKok = null
            Log.d(TAG, "--> WebView oturumu kapatıldı")
        }
    }
}
