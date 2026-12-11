package com.keyiflerolsun

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.network.WebViewResolver
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.Response

/**
 * DiziPal sayfaları Cloudflare doğrulamasının arkasında.
 *
 * 1) Otomatik: CloudStream'in CloudflareKiller'ı gibi siteyi görünmez bir WebView'de açar; Cloudflare tıklama
 *    istemeden geçirirse cf_clearance çerezi oluşur. CloudflareKiller'dan farkı: çerezi yönlendirmeden SONRAKİ
 *    adreste arar (domain 1602 -> 1603 gibi değişince eski adreste arayıp her istekte 60 sn bekliyordu).
 * 2) Elle: Otomatik geçiş olmazsa kullanıcı eklentinin ⚙ simgesiyle açılan pencerede kutuyu kendisi işaretler.
 *
 * Her iki durumda çerez uygulamanın ortak CookieManager'ına yazılır; sayfa istekleri bu çerezi ve aynı
 * WebView User-Agent'ını kullanır.
 */
object DiziPalDogrulama {
    private const val TAG = "DiziPal"

    /** Varsayılan WebView User-Agent'ını okumak için uygulama bağlamı (eklenti yüklenirken atanır). */
    var baglam: Context? = null

    /** Otomatik denemenin en fazla süresi (CloudStream varsayılanı 60 sn). */
    private const val OTOMATIK_SURE_MS = 30_000L

    /** Otomatik deneme başarısız olursa bu süre boyunca tekrar denenmez; her istek 30 sn beklemesin. */
    private const val BEKLEME_SURESI_MS = 3 * 60_000L

    @Volatile
    private var sonBasarisizDeneme = 0L
    private val kilit = Any()

    /** Adres için CookieManager'daki cf_clearance değeri (yoksa null). */
    fun cfCerezi(url: String): String? {
        val cerez = try {
            CookieManager.getInstance().getCookie(url)
        } catch (e: Exception) {
            null
        } ?: return null
        return cerez.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("cf_clearance=") }
            ?.removePrefix("cf_clearance=")
    }

    /**
     * Siteyi görünmez WebView'de açıp Cloudflare'in kendiliğinden geçirmesini bekler.
     * @return eskiCerez'den farklı yeni bir cf_clearance oluştuysa true
     */
    fun otomatikDogrula(url: String, eskiCerez: String?): Boolean {
        fun yeniCerezVar(): Boolean = cfCerezi(url)?.let { it != eskiCerez } == true

        if (System.currentTimeMillis() - sonBasarisizDeneme < BEKLEME_SURESI_MS) return false

        synchronized(kilit) {
            // Beklerken başka bir istek doğrulamayı tamamlamış olabilir
            if (yeniCerezVar()) return true
            if (System.currentTimeMillis() - sonBasarisizDeneme < BEKLEME_SURESI_MS) return false

            Log.d(TAG, "--> Otomatik Cloudflare doğrulaması deneniyor: $url")
            try {
                runBlocking {
                    WebViewResolver(
                        interceptUrl   = Regex(".^"),        // adres ile durma, sadece çerezi bekle
                        additionalUrls = listOf(Regex(".")),
                        userAgent      = null,               // Cloudflare varsayılan WebView UA istiyor
                        useOkhttp      = false,
                        timeout        = OTOMATIK_SURE_MS
                    ).resolveUsingWebView(url) { yeniCerezVar() }
                }
            } catch (e: Exception) {
                Log.w(TAG, "--> Otomatik doğrulama hatası: ${e.message}")
            }

            val basarili = yeniCerezVar()
            if (basarili) {
                try { CookieManager.getInstance().flush() } catch (_: Exception) { }
                Log.d(TAG, "--> Otomatik Cloudflare doğrulaması başarılı")
            } else {
                sonBasarisizDeneme = System.currentTimeMillis()
                Log.w(TAG, "--> Otomatik doğrulama olmadı; ⚙ ile elle doğrulama gerekiyor")
            }
            return basarili
        }
    }

    /** Elle doğrulama yapıldığında bekleme süresini sıfırla. */
    fun elleDogrulandi() {
        sonBasarisizDeneme = 0L
    }

    const val DOGRULAMA_MESAJI =
        "Cloudflare doğrulaması otomatik geçilemedi. Ayarlar › Eklentiler'de (ya da ana sayfadaki kaynak listesinde) " +
        "DiziPal'in ⚙ simgesine basın, açılan sayfadaki kutuyu işaretleyin, sonra sayfayı yenileyin."

    /** Kullanıcının uygulama içi WebView'de geçtiği doğrulamanın çerezini ve User-Agent'ını isteğe ekler. */
    fun cerezleriEkle(request: Request): Request {
        val cerez = try {
            CookieManager.getInstance().getCookie(request.url.toString())
        } catch (e: Exception) {
            null
        }
        if (cerez.isNullOrBlank() || !cerez.contains("cf_clearance")) return request

        // cf_clearance, doğrulamanın yapıldığı WebView'in User-Agent'ına bağlı; aynısını göndermek gerekiyor.
        val userAgent = WebViewResolver.webViewUserAgent ?: try {
            baglam?.let { WebSettings.getDefaultUserAgent(it) }
        } catch (e: Exception) {
            null
        } ?: return request

        val mevcutCerez = request.header("Cookie")
        val birlesikCerez = if (mevcutCerez.isNullOrBlank()) cerez else "$mevcutCerez; $cerez"

        return request.newBuilder()
            .header("Cookie", birlesikCerez)
            .header("User-Agent", userAgent) // header() aynı isimli tüm başlıkları değiştirir, çift UA gitmez
            .build()
    }

    /** Yanıt Cloudflare doğrulama sayfası mı? */
    fun cloudflareMi(response: Response): Boolean {
        if (response.header("cf-mitigated").equals("challenge", ignoreCase = true)) return true
        if (response.code != 403 && response.code != 503) return false
        val govde = try {
            response.peekBody(64 * 1024).string()
        } catch (e: Exception) {
            ""
        }
        return govde.contains("Just a moment") || govde.contains("challenge-platform")
    }

    /** Doğrulama sayfası geldiyse kullanıcıya ne yapacağını söyleyen hatayı fırlatır (60 sn beklemek yerine). */
    fun dogrulamaGerekiyorsaUyar(sayfaBasligi: String?) {
        if (sayfaBasligi?.contains("Just a moment", ignoreCase = true) == true) {
            throw ErrorLoadingException(DOGRULAMA_MESAJI)
        }
    }

    /** Eklentinin ⚙ simgesinden açılan, kullanıcının doğrulamayı kendisinin yaptığı uygulama içi pencere. */
    @SuppressLint("SetJavaScriptEnabled")
    fun goster(context: Context, url: String) {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)

        val webView = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // User-Agent değiştirilmiyor: CloudStream'in kullandığı varsayılan WebView UA ile aynı kalmalı.
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.7).toInt()
            )
        }
        cookieManager.setAcceptThirdPartyCookies(webView, true)
        WebViewResolver.webViewUserAgent = webView.settings.userAgentString

        var bildirildi = false
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, sayfaUrl: String?) {
                super.onPageFinished(view, sayfaUrl)
                val cerez = sayfaUrl?.let { cookieManager.getCookie(it) }
                val hala = view?.title?.contains("Just a moment", ignoreCase = true) == true
                if (!bildirildi && !hala && cerez?.contains("cf_clearance") == true) {
                    bildirildi = true
                    cookieManager.flush()
                    elleDogrulandi()
                    Log.d(TAG, "--> Cloudflare doğrulaması tamamlandı: $sayfaUrl")
                    Toast.makeText(
                        context,
                        "Doğrulama tamam. Pencereyi kapatıp DiziPal'i yenileyebilirsiniz.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        val pencere = AlertDialog.Builder(context)
            .setTitle("DiziPal – Cloudflare doğrulaması")
            .setView(webView)
            .setPositiveButton("Kapat", null)
            .create()
        pencere.setOnDismissListener {
            cookieManager.flush()
            webView.destroy()
        }
        pencere.show()
        webView.loadUrl(url)
    }
}
