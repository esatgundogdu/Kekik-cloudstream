package com.keyiflerolsun

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class DiziPalPlugin: Plugin() {
    override fun load(context: Context) {
        DiziPalDogrulama.baglam = context.applicationContext
        val diziPal = DiziPal()
        registerMainAPI(diziPal)
        registerExtractorAPI(DizipalPlayer())

        // ! ⚙ simgesi: Cloudflare doğrulamasını kullanıcının uygulama içinde yapması için
        openSettings = { ctx -> DiziPalDogrulama.goster(ctx, diziPal.mainUrl) }
    }
}
