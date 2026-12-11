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
import okhttp3.Request

/**
 * DiziPal sayfaları Cloudflare doğrulamasının arkasında (arama API'si değil).
 *
 * Sayfalar şu sırayla alınır (bkz. DiziPal.sayfaGetir):
 *  1) Doğrudan istek (varsa WebView'in doğrulama çerezi ve User-Agent'ı ile)
 *  2) Reddedilirse sayfa, doğrulamayı kendiliğinden geçen görünmez WebView'in içinden çekilir (DiziPalTarayici)
 *  3) WebView de geçemezse (kutu işaretlemek gerekiyorsa) kullanıcı ⚙ simgesiyle açılan pencerede kendisi doğrular
 */
object DiziPalDogrulama {
    private const val TAG = "DiziPal"

    /** WebView ve varsayılan User-Agent için uygulama bağlamı (eklenti yüklenirken atanır). */
    var baglam: Context? = null

    /** Doğrudan istek en son ne zaman doğrulamaya takıldı (bir süre tekrar denenmez). */
    @Volatile
    var dogrudanIstekEngeli = 0L

    private var varsayilanUa: String? = null

    private fun webViewUa(): String? {
        varsayilanUa?.let { return it }
        return try {
            baglam?.let { WebSettings.getDefaultUserAgent(it) }?.also { varsayilanUa = it }
        } catch (e: Exception) {
            null
        }
    }

    /** Adres için WebView çerezlerinde cf_clearance var mı? */
    fun cerezVar(url: String): Boolean = try {
        CookieManager.getInstance().getCookie(url)?.contains("cf_clearance") == true
    } catch (e: Exception) {
        false
    }

    /** WebView'de alınmış doğrulama çerezini ve aynı User-Agent'ı isteğe ekler (yoksa isteği değiştirmez). */
    fun cerezleriEkle(request: Request): Request {
        return try {
            val cerez = CookieManager.getInstance().getCookie(request.url.toString())
            if (cerez.isNullOrBlank() || !cerez.contains("cf_clearance")) return request
            // cf_clearance, alındığı tarayıcının User-Agent'ına bağlı
            val userAgent = webViewUa() ?: return request

            // OkHttp başlık değerinde ASCII dışı karakter kabul etmiyor; öyle çerezleri atla
            val temiz = cerez.split(";")
                .map { it.trim() }
                .filter { parca -> parca.isNotEmpty() && parca.all { it.code in 0x20..0x7e } }
                .joinToString("; ")

            request.newBuilder()
                .header("Cookie", temiz)
                .header("User-Agent", userAgent) // header() aynı isimli tüm başlıkları değiştirir
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "--> Çerez eklenemedi: ${e.message}")
            request
        }
    }

    /** Yanıt Cloudflare doğrulama sayfası mı? */
    fun cloudflareMi(durum: Int, cfMitigated: String?, govde: String): Boolean {
        if (cfMitigated.equals("challenge", ignoreCase = true)) return true
        if (durum != 403 && durum != 503) return false
        return govde.contains("Just a moment") || govde.contains("_cf_chl_opt")
    }

    /** Eklentinin ⚙ simgesinden açılan, gerekirse kullanıcının doğrulamayı kendisinin yaptığı pencere. */
    @SuppressLint("SetJavaScriptEnabled")
    fun goster(context: Context, url: String) {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)

        val webView = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // User-Agent değiştirilmiyor: görünmez WebView ile aynı kalmalı.
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.7).toInt()
            )
        }
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        var bildirildi = false
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, sayfaUrl: String?) {
                super.onPageFinished(view, sayfaUrl)
                val hala = view?.title?.contains("Just a moment", ignoreCase = true) == true
                if (!bildirildi && !hala && sayfaUrl?.startsWith("http") == true) {
                    bildirildi = true
                    cookieManager.flush()
                    // Yeni doğrulamayla baştan başla
                    dogrudanIstekEngeli = 0L
                    DiziPalTarayici.kapat()
                    Log.d(TAG, "--> Site pencerede açıldı: $sayfaUrl")
                    Toast.makeText(
                        context,
                        "Site açıldı. Pencereyi kapatıp DiziPal'i yenileyebilirsiniz.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        val pencere = AlertDialog.Builder(context)
            .setTitle("DiziPal – site doğrulaması")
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
