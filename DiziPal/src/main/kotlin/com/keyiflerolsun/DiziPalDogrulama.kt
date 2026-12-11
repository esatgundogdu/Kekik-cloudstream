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
import okhttp3.Request
import okhttp3.Response

/**
 * DiziPal sayfaları tıklama isteyen bir Cloudflare doğrulamasının arkasında.
 * CloudStream'in gizli WebView çözücüsü bu kutuyu işaretleyemediği için her istekte 60 sn bekleyip vazgeçiyor.
 *
 * Çözüm: Doğrulamayı kullanıcı, eklentinin ⚙ (ayarlar) simgesiyle açılan uygulama içi WebView'de kendisi yapar.
 * Oluşan cf_clearance çerezi uygulamanın ortak CookieManager'ına yazılır; sayfa istekleri bu çerezi
 * ve aynı WebView User-Agent'ını kullanır.
 */
object DiziPalDogrulama {
    private const val TAG = "DiziPal"

    /** Varsayılan WebView User-Agent'ını okumak için uygulama bağlamı (eklenti yüklenirken atanır). */
    var baglam: Context? = null

    const val DOGRULAMA_MESAJI =
        "Cloudflare doğrulaması gerekiyor. Ayarlar › Eklentiler'de (ya da ana sayfadaki kaynak listesinde) " +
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
